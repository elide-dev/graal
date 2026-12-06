/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright Amazon.com Inc. or its affiliates. All Rights Reserved.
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

import static com.oracle.svm.test.junit.nativeimage.gc.GCTestSupport.before;
import static com.oracle.svm.test.junit.nativeimage.gc.GCTestSupport.deadline;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.jvmstat.PerfDataSupport;

/**
 * Regression tests for the GC performance counters ({@code -XX:+UsePerfData}), which the native
 * GCs write from C++ into image heap objects. The tests trigger GCs and read the published counters
 * the same way as {@code jstat}.
 */
public class PerfDataTest {
    private static final long TIMEOUT_MS = 5000;
    private static final String[] VM_OPTIONS = {"-Xmx128m", "-XX:+UsePerfData", "-XX:PerfDataSamplingInterval=10"};

    static volatile Object sink;

    /** Collector counters count GC invocations and their duration. */
    @Test
    public void collectorCounters() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "collectorCounters", VM_OPTIONS)) {
            return;
        }
        Map<String, Object> start = await(_ -> true);
        long invocations = sum(start, "sun.gc.collector.", ".invocations");
        long time = sum(start, "sun.gc.collector.", ".time");
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        Map<String, Object> counters = await(c -> sum(c, "sun.gc.collector.", ".invocations") >= invocations + 3);
        Assert.assertTrue("GC time did not increase: " + counters, sum(counters, "sun.gc.collector.", ".time") > time);
        for (int i = 0; counters.containsKey("sun.gc.collector." + i + ".name"); i++) {
            String prefix = "sun.gc.collector." + i + ".";
            /* While a GC phase is running, its entry time is more recent than its exit time. */
            if ((long) counters.get(prefix + "invocations") > 0 && counters.containsKey(prefix + "lastEntryTime")) {
                Assert.assertTrue(prefix + " entry/exit times are not set: " + counters,
                                (long) counters.get(prefix + "lastEntryTime") > 0 && (long) counters.get(prefix + "lastExitTime") > 0);
            }
        }
    }

    /** Generation and space counters describe the heap layout, its capacity and its live objects. */
    @Test
    public void heapCounters() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "heapCounters", VM_OPTIONS)) {
            return;
        }
        long liveBytes = 32L * 1024 * 1024;
        byte[][] live = new byte[32][];
        for (int i = 0; i < live.length; i++) {
            live[i] = new byte[(int) (liveBytes / live.length)];
        }
        sink = live;
        System.gc();
        Map<String, Object> counters = await(c -> sum(c, "sun.gc.generation.", ".used") >= liveBytes);
        Assert.assertTrue("no heap capacity: " + counters, sum(counters, "sun.gc.generation.", ".capacity") > 0);
        for (int g = 0; counters.containsKey("sun.gc.generation." + g + ".name"); g++) {
            String generation = "sun.gc.generation." + g + ".";
            for (int s = 0; s < (long) counters.get(generation + "spaces"); s++) {
                Assert.assertTrue(generation + "space." + s + " is missing: " + counters, counters.containsKey(generation + "space." + s + ".name"));
            }
            /* The maximum capacity is written once at startup (which got lost before). */
            Object max = counters.get(generation + "maxCapacity");
            Assert.assertTrue(generation + "maxCapacity is too small: " + counters, (long) max >= (long) counters.get(generation + "capacity"));
        }
        for (String name : counters.keySet()) {
            if (name.startsWith("sun.gc.generation.") && name.endsWith(".used")) {
                /* Serial has no space capacities, so fall back to the generation capacity. */
                String space = name.substring(0, name.length() - "used".length());
                String generation = space.substring(0, space.indexOf(".space.") + 1);
                Object capacity = counters.getOrDefault(space + "capacity", counters.get(generation + "capacity"));
                Assert.assertTrue(name + " exceeds its capacity: " + counters, (long) counters.get(name) <= (long) capacity);
            }
        }
    }

    /** The GC cause and the TLAB counters are updated by the native GCs (Serial has neither). */
    @Test
    public void causeAndTLABCounters() throws Exception {
        Assume.assumeFalse("Serial has no GC cause and TLAB counters", SubstrateOptions.useSerialGC());
        if (!GCTestSupport.runInChild(getClass(), "causeAndTLABCounters", VM_OPTIONS)) {
            return;
        }
        GCTestSupport.allocateGarbage(100_000, 64);
        System.gc();
        /* During a GC, lastCause is the cause before that GC, which may be "No GC". */
        Map<String, Object> counters = await(c -> (!"No GC".equals(c.get("sun.gc.cause")) || !"No GC".equals(c.get("sun.gc.lastCause"))) &&
                        (long) c.get("sun.gc.tlab.fills") > 0);
        Assert.assertTrue("no TLAB allocations: " + counters, (long) counters.get("sun.gc.tlab.alloc") > 0);
    }

    /** Waits until the published counters fulfill {@code condition} and returns them. */
    private static Map<String, Object> await(Predicate<Map<String, Object>> condition) throws Exception {
        long end = deadline(TIMEOUT_MS);
        Map<String, Object> counters;
        do {
            counters = readCounters();
            if (condition.test(counters)) {
                return counters;
            }
            Thread.sleep(10);
        } while (before(end));
        throw new AssertionError("counters did not reach the expected state: " + counters);
    }

    private static long sum(Map<String, Object> counters, String prefix, String suffix) {
        long sum = 0;
        for (Map.Entry<String, Object> entry : counters.entrySet()) {
            if (entry.getKey().startsWith(prefix) && entry.getKey().endsWith(suffix)) {
                sum += (long) entry.getValue();
            }
        }
        return sum;
    }

    /** Parses the performance data memory (see {@code PerfDataPrologue} and {@code PerfDataEntry}). */
    private static Map<String, Object> readCounters() throws Exception {
        ByteBuffer memory = PerfDataSupport.singleton().attach(0).order(ByteOrder.nativeOrder());
        Map<String, Object> counters = new HashMap<>();
        int entry = memory.getInt(24);
        for (int i = memory.getInt(28); i > 0; i--) {
            String name = cString(memory, entry + memory.getInt(entry + 4));
            int value = entry + memory.getInt(entry + 16);
            counters.put(name, memory.get(entry + 12) == 'J' ? (Object) memory.getLong(value) : cString(memory, value));
            entry += memory.getInt(entry);
        }
        return counters;
    }

    private static String cString(ByteBuffer memory, int offset) {
        int end = offset;
        while (memory.get(end) != 0) {
            end++;
        }
        byte[] bytes = new byte[end - offset];
        memory.get(offset, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
