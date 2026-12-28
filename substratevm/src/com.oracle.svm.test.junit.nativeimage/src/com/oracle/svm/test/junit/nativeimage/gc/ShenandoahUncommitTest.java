/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.test.junit.nativeimage.gc;

import java.util.Arrays;

import org.graalvm.nativeimage.Platform;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;

/** Check committed heap capacity independently of page residency and other process memory. */
public class ShenandoahUncommitTest {
    private static final long MIB = 1024L * 1024;

    @Test
    public void returnEmptyRegionsAndReuseThem() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        if (GCTestSupport.runInChild(getClass(), "returnEmptyRegionsAndReuseThem", "-Xms32m", "-Xmx256m")) {
            for (int i = 0; i < 3; i++) {
                long filled = fillHeap(true);
                System.gc();
                long empty = Runtime.getRuntime().totalMemory();
                Assert.assertTrue("Below minimum heap: " + empty, empty >= 32 * MIB);
                // Leave slack for the test harness, alignment and partially occupied regions.
                Assert.assertTrue("No significant shrinkage: " + filled + " -> " + empty, empty <= filled - 32 * MIB);
            }
        }
    }

    @Test
    public void idleAfterBurst() throws Exception {
        Assume.assumeTrue("Requires controller support", SubstrateOptions.useShenandoahGC() && (ShenandoahOptions.isSingleGenerationSATB() || ShenandoahOptions.isAdaptiveSVM()));
        // Static heuristics keep the burst below the normal collection threshold.
        if (GCTestSupport.runInChild(getClass(), "idleAfterBurst", "-Xms32m", "-Xmx256m", "-XX:ShenandoahGCHeuristics=static", "-XX:ShenandoahUncommitDelay=500")) {
            byte[] survivor = new byte[1024];
            for (int i = 0; i < 2; i++) {
                survivor[i] = (byte) (i + 1);
                long filled = fillHeap(false);
                long start = System.nanoTime();
                while (Runtime.getRuntime().totalMemory() > filled - 32 * MIB && System.nanoTime() - start < 15_000_000_000L) {
                    Thread.sleep(50);
                }
                long empty = Runtime.getRuntime().totalMemory();
                Assert.assertTrue("No idle shrinkage: " + filled + " -> " + empty, empty <= filled - 32 * MIB);
                Assert.assertTrue("Below minimum heap: " + empty, empty >= 32 * MIB);
                Assert.assertEquals(i + 1, survivor[i]);
            }
        }
    }

    @Test
    public void disableUncommit() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        if (GCTestSupport.runInChild(getClass(), "disableUncommit", "-Xms32m", "-Xmx256m", "-XX:-ShenandoahUncommit")) {
            long filled = fillHeap(true);
            System.gc();
            Assert.assertTrue(Runtime.getRuntime().totalMemory() >= filled);
        }
    }

    @Test
    public void shrinkFromMaximumInitialHeap() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        // Reproduce the initial sizing of a small heap on a large host without depending on host RAM.
        if (GCTestSupport.runInChild(getClass(), "shrinkFromMaximumInitialHeap", "-XX:MinHeapSize=32m", "-XX:InitialHeapSize=128m", "-Xmx128m")) {
            Runtime runtime = Runtime.getRuntime();
            System.gc();
            long committed = runtime.totalMemory();
            Assert.assertTrue("Below minimum heap: " + committed, committed >= 32 * MIB);
            Assert.assertTrue("Heap did not shrink from its initial maximum: " + committed, committed <= runtime.maxMemory() - 32 * MIB);
        }
    }

    @Test
    public void shrinkAfterHugePageHint() throws Exception {
        Assume.assumeTrue("Linux adaptive-svm only", Platform.includedIn(Platform.LINUX.class) && SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (GCTestSupport.runInChild(getClass(), "shrinkAfterHugePageHint", "-XX:MinHeapSize=32m", "-XX:InitialHeapSize=128m", "-Xmx256m", "-XX:+ShenandoahInitialHeapTHP")) {
            Assert.assertTrue(ShenandoahOptions.ShenandoahInitialHeapTHP.getValue());
            // The kernel can decline the hint. In either case, check that the initial
            // mapping can shrink and the released regions can be reused.
            for (int i = 0; i < 2; i++) {
                long filled = fillHeap(true);
                System.gc();
                long empty = Runtime.getRuntime().totalMemory();
                Assert.assertTrue(empty >= 32 * MIB && empty <= filled - 32 * MIB);
            }
        }
    }

    @Test
    public void preserveFixedHeap() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        if (GCTestSupport.runInChild(getClass(), "preserveFixedHeap", "-Xms256m", "-Xmx256m")) {
            fillHeap(true);
            System.gc();
            Assert.assertTrue(Runtime.getRuntime().totalMemory() >= 256 * MIB);
        }
    }

    private static long fillHeap(boolean explicitGC) {
        // Touch 96 MiB across regular regions. Keep every array live through the first GC.
        byte[][] blocks = new byte[768][];
        for (int i = 0; i < blocks.length; i++) {
            blocks[i] = new byte[128 * 1024];
            Arrays.fill(blocks[i], (byte) (i + 1));
        }
        if (explicitGC) {
            System.gc();
        }
        long filled = Runtime.getRuntime().totalMemory();
        Assert.assertTrue(filled >= 96 * MIB);
        for (int i = 0; i < blocks.length; i++) {
            for (int offset = 0; offset < blocks[i].length; offset += 4096) {
                Assert.assertEquals((byte) (i + 1), blocks[i][offset]);
            }
        }
        return filled;
    }
}
