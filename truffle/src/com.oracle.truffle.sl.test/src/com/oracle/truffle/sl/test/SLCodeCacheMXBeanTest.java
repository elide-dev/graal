/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright Amazon.com Inc. or its affiliates. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.sl.test;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryManagerMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.Arrays;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Value;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.truffle.api.TruffleOptions;
import com.oracle.truffle.sl.test.SLRuntimeCompiledCodeGCTest.CompilationLog;

/**
 * Tests the code cache memory manager and pools of a native image, which describe the machine code
 * and the metadata of runtime-compiled code. The test compiles SL functions with the Graal compiler
 * that is part of the image, then drops the engine so that the GC unloads the code, and checks
 * that the pools (and the non-heap usage of the MemoryMXBean) follow the installed and freed code.
 * <p>
 * The test only runs in a native image with an optimizing Truffle runtime, e.g.:
 *
 * <pre>
 * mx --dynamicimports /substratevm native-unittest com.oracle.truffle.sl.test.SLCodeCacheMXBeanTest --build-args --macro:truffle [--gc=G1|--gc=shenandoah]
 * </pre>
 */
public class SLCodeCacheMXBeanTest {
    private static final String CODE_CACHE_MANAGER = "code cache";
    private static final String CODE_AND_DATA = "runtime code cache (code and data)";
    private static final String NATIVE_METADATA = "runtime code cache (native metadata)";
    private static final int FUNCTIONS = 16;
    /** The maximum time it may take until the GC unloads the code of a dropped engine. */
    private static final long UNLOADING_TIMEOUT_MILLIS = 60_000;

    @Before
    public void checkRuntime() {
        Assume.assumeTrue("Tests the code cache of a native image", TruffleOptions.AOT);
        Assume.assumeTrue("Needs an optimizing Truffle runtime", TruffleTestAssumptions.isOptimizingRuntime());
    }

    private static String function(String name) {
        // @formatter:off
        return "function " + name + "(n) {\n" +
               "  s = 0;\n" +
               "  i = 0;\n" +
               "  while (i < n) {\n" +
               "    s = s + i * 3;\n" +
               "    i = i + 1;\n" +
               "  }\n" +
               "  return s;\n" +
               "}\n";
        // @formatter:on
    }

    /** The code cache manager is not a GC and manages the two code cache pools. */
    @Test
    public void testLayout() {
        MemoryManagerMXBean manager = null;
        for (MemoryManagerMXBean m : ManagementFactory.getMemoryManagerMXBeans()) {
            if (m.getName().equals(CODE_CACHE_MANAGER)) {
                Assert.assertNull("duplicate code cache manager", manager);
                manager = m;
            }
        }
        Assert.assertNotNull("no code cache manager", manager);
        Assert.assertFalse("the code cache manager is a GC", manager instanceof GarbageCollectorMXBean);
        Assert.assertTrue(manager.isValid());
        Assert.assertEquals(List.of(CODE_AND_DATA, NATIVE_METADATA), Arrays.asList(manager.getMemoryPoolNames()));
        Assert.assertEquals(ManagementFactory.MEMORY_MANAGER_MXBEAN_DOMAIN_TYPE + ",name=" + CODE_CACHE_MANAGER, manager.getObjectName().toString());

        for (String name : List.of(CODE_AND_DATA, NATIVE_METADATA)) {
            MemoryPoolMXBean pool = pool(name);
            Assert.assertEquals(name, MemoryType.NON_HEAP, pool.getType());
            Assert.assertTrue(name, pool.isValid());
            Assert.assertEquals(name, List.of(CODE_CACHE_MANAGER), Arrays.asList(pool.getMemoryManagerNames()));
            Assert.assertEquals(ManagementFactory.MEMORY_POOL_MXBEAN_DOMAIN_TYPE + ",name=" + name, pool.getObjectName().toString());
            Assert.assertFalse(name, pool.isUsageThresholdSupported());
            Assert.assertFalse(name, pool.isCollectionUsageThresholdSupported());
            /* The code cache is not collected, so there is no collection usage. */
            Assert.assertEquals(name, 0, pool.getCollectionUsage().getUsed());
            MemoryUsage usage = pool.getUsage();
            /* Like HotSpot's code heaps, the initial and maximum sizes are undefined. */
            Assert.assertEquals(name + ": " + usage, -1, usage.getInit());
            Assert.assertEquals(name + ": " + usage, -1, usage.getMax());
            Assert.assertEquals(name + ": " + usage, usage.getUsed(), usage.getCommitted());
        }
    }

    /**
     * The pools grow when code is installed and shrink when the GC unloads it. The peak usage keeps
     * the maximum until it is reset to the current usage.
     */
    @Test
    @SuppressWarnings("try")
    public void testInstallAndUnload() throws Exception {
        long codeBefore = used(CODE_AND_DATA);
        long metadataBefore = used(NATIVE_METADATA);
        long nonHeapBefore = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed();

        long codeInstalled;
        long metadataInstalled;
        CompilationLog log = new CompilationLog();
        try (Engine engine = SLRuntimeCompiledCodeGCTest.newEngine(log); Context context = SLRuntimeCompiledCodeGCTest.newContext(engine)) {
            for (int i = 0; i < FUNCTIONS; i++) {
                String name = "codeCache" + i;
                Value f = SLRuntimeCompiledCodeGCTest.function(context, name, function(name));
                SLRuntimeCompiledCodeGCTest.runUntilCompiled(log, name, () -> Assert.assertEquals(135, f.execute(10).asLong()));
            }
            log.assertNoFailures();

            codeInstalled = used(CODE_AND_DATA);
            metadataInstalled = used(NATIVE_METADATA);
            String desc = "code " + codeBefore + " -> " + codeInstalled + ", metadata " + metadataBefore + " -> " + metadataInstalled;
            Assert.assertTrue("installed code is missing: " + desc, codeInstalled > codeBefore);
            Assert.assertTrue("installed metadata is missing: " + desc, metadataInstalled > metadataBefore);
            Assert.assertTrue("peak is below the usage: " + desc, peak(CODE_AND_DATA) >= codeInstalled && peak(NATIVE_METADATA) >= metadataInstalled);

            /* The non-heap usage of the MemoryMXBean contains the code cache pools. */
            long nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed();
            Assert.assertTrue("non-heap usage misses the code cache: " + nonHeapBefore + " -> " + nonHeap + ", " + desc,
                            nonHeap - nonHeapBefore >= (codeInstalled - codeBefore) + (metadataInstalled - metadataBefore));
        }

        /* The code of the dropped engine is unloaded by the GC, the peak keeps the maximum. */
        long deadline = System.currentTimeMillis() + UNLOADING_TIMEOUT_MILLIS;
        while (used(CODE_AND_DATA) >= codeInstalled || used(NATIVE_METADATA) >= metadataInstalled) {
            Assert.assertTrue("code was not unloaded: code " + codeInstalled + " -> " + used(CODE_AND_DATA) + ", metadata " + metadataInstalled + " -> " + used(NATIVE_METADATA),
                            System.currentTimeMillis() < deadline);
            System.gc();
            Thread.sleep(10);
        }
        long codeUnloaded = used(CODE_AND_DATA);
        long metadataUnloaded = used(NATIVE_METADATA);
        Assert.assertTrue("peak was lost: " + peak(CODE_AND_DATA) + " < " + codeInstalled, peak(CODE_AND_DATA) >= codeInstalled);
        Assert.assertTrue("peak was lost: " + peak(NATIVE_METADATA) + " < " + metadataInstalled, peak(NATIVE_METADATA) >= metadataInstalled);

        /* A reset sets the peak to the current usage (not to 0). */
        for (String name : List.of(CODE_AND_DATA, NATIVE_METADATA)) {
            pool(name).resetPeakUsage();
            long peak = peak(name);
            long used = used(name);
            long installed = name.equals(CODE_AND_DATA) ? codeInstalled : metadataInstalled;
            long unloaded = name.equals(CODE_AND_DATA) ? codeUnloaded : metadataUnloaded;
            Assert.assertTrue(name + ": peak " + peak + " is below the usage " + used + " after a reset", peak >= used);
            Assert.assertTrue(name + ": peak " + peak + " was not reset (installed " + installed + ", unloaded " + unloaded + ")", peak < installed);
        }
    }

    private static MemoryPoolMXBean pool(String name) {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getName().equals(name)) {
                return pool;
            }
        }
        throw new AssertionError("no pool " + name);
    }

    private static long used(String name) {
        return pool(name).getUsage().getUsed();
    }

    private static long peak(String name) {
        return pool(name).getPeakUsage().getUsed();
    }
}
