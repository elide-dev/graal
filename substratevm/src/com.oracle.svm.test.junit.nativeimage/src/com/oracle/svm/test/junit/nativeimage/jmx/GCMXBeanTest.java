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
package com.oracle.svm.test.junit.nativeimage.jmx;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryManagerMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.graalvm.nativeimage.Platform;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;
import com.oracle.svm.test.junit.nativeimage.gc.GCTestSupport;
import com.sun.management.GcInfo;

/**
 * Regression tests for the GC and memory pool MXBeans. For the native GCs, the values are the
 * statistics that HotSpot's {@code TraceMemoryManagerStats} and memory pools record in C++. The
 * tests trigger GCs and check the bean layout, the collection counts and times, the pool usages,
 * the last GC info, and that the {@code MemoryMXBean} usages are consistent with the pools.
 */
public class GCMXBeanTest {
    private static final String[] VM_OPTIONS = {"-Xmx256m"};
    private static final long LIVE_BYTES = 32L * 1024 * 1024;
    /** Allocations between two reads of the usages can add a TLAB chunk or region. */
    private static final long TOLERANCE = 2L * 1024 * 1024;

    private static final String CYCLES = "Shenandoah Cycles";
    private static final String PAUSES = "Shenandoah Pauses";
    private static final String G1_YOUNG = "G1 Young Generation";
    private static final String G1_OLD = "G1 Old Generation";
    private static final String G1_CONCURRENT = "G1 Concurrent GC";
    private static final String G1_EDEN = "G1 Eden Space";
    private static final String G1_SURVIVOR = "G1 Survivor Space";
    private static final String G1_OLD_GEN = "G1 Old Gen";

    private static final String IMAGE_HEAP_MANAGER = "image heap manager";
    private static final String METASPACE_MANAGER = "metaspace manager";
    private static final String METASPACE = "metaspace";
    private static final String CODE_CACHE_MANAGER = "code cache";
    private static final int METASPACE_ARRAYS = 32;
    private static final int METASPACE_ARRAY_SIZE = 64 * 1024;

    static volatile Object sink;
    static volatile long spinCount;

    private static boolean useNativeGC() {
        return SubstrateOptions.useG1GC() || SubstrateOptions.useShenandoahGC();
    }

    /**
     * The G1 memory pool and GC beans need native functions that Oracle's G1 library interface
     * (250502) does not have, and EE images link that library, so this fork does not register them.
     */
    private static void assumeNotG1() {
        Assume.assumeFalse("G1 does not register memory pool and GC beans in this fork", SubstrateOptions.useG1GC());
    }

    private static boolean isGenerationalShenandoah() {
        return SubstrateOptions.useShenandoahGC() && heapPools().size() > 1;
    }

    /** The managers that count an explicit (full) GC. */
    private static Set<String> explicitGCManagers() {
        return SubstrateOptions.useShenandoahGC() ? Set.of(CYCLES, PAUSES) : Set.of(G1_OLD);
    }

    /** The manager that records the pool usage before and after an explicit GC. */
    private static String explicitGCUsageManager() {
        return SubstrateOptions.useShenandoahGC() ? CYCLES : G1_OLD;
    }

    /** The image heap pools of the current GC. */
    private static List<String> imageHeapPoolNames() {
        if (useNativeGC()) {
            return List.of("image heap (closed)", "image heap (open)");
        }
        List<String> names = new ArrayList<>(List.of("image heap (read-only)", "image heap (writable)"));
        if (Platform.includedIn(Platform.LINUX.class) || Platform.includedIn(Platform.DARWIN.class)) {
            names.add("auxiliary image heap");
        }
        return names;
    }

    /** The managers and pools of the native GCs have the same names and relations as in HotSpot. */
    @Test
    public void beanLayout() throws Exception {
        assumeNotG1();
        Assume.assumeTrue("Checks the native GC beans", useNativeGC());
        if (!GCTestSupport.runInChild(getClass(), "beanLayout", VM_OPTIONS)) {
            return;
        }
        List<String> pools = new ArrayList<>();
        Map<String, List<String>> poolManagers = new LinkedHashMap<>();
        for (MemoryPoolMXBean pool : heapPools()) {
            pools.add(pool.getName());
            poolManagers.put(pool.getName(), Arrays.asList(pool.getMemoryManagerNames()));
            Assert.assertTrue(pool.getName() + " is not valid", pool.isValid());
            Assert.assertEquals(ManagementFactory.MEMORY_POOL_MXBEAN_DOMAIN_TYPE + ",name=" + pool.getName(), pool.getObjectName().toString());
        }
        Map<String, List<String>> managerPools = new LinkedHashMap<>();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            managerPools.put(gc.getName(), Arrays.asList(gc.getMemoryPoolNames()));
            Assert.assertTrue(gc.getName() + " is not valid", gc.isValid());
            Assert.assertEquals(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE + ",name=" + gc.getName(), gc.getObjectName().toString());
        }

        /* HotSpot orders the managers of a pool by the order in which they add the pool. */
        Map<String, List<String>> expectedPoolManagers = new LinkedHashMap<>();
        Map<String, List<String>> expectedManagerPools = new LinkedHashMap<>();
        if (SubstrateOptions.useShenandoahGC()) {
            Assert.assertTrue("unexpected heap pools: " + pools, pools.equals(List.of("Shenandoah")) || pools.equals(List.of("Shenandoah Young Gen", "Shenandoah Old Gen")));
            for (String pool : pools) {
                expectedPoolManagers.put(pool, List.of(CYCLES, PAUSES));
            }
            expectedManagerPools.put(CYCLES, pools);
            expectedManagerPools.put(PAUSES, pools);
        } else {
            expectedPoolManagers.put(G1_EDEN, List.of(G1_OLD, G1_YOUNG));
            expectedPoolManagers.put(G1_SURVIVOR, List.of(G1_OLD, G1_YOUNG));
            expectedPoolManagers.put(G1_OLD_GEN, List.of(G1_OLD, G1_CONCURRENT, G1_YOUNG));
            expectedManagerPools.put(G1_YOUNG, List.of(G1_EDEN, G1_SURVIVOR, G1_OLD_GEN));
            expectedManagerPools.put(G1_OLD, List.of(G1_EDEN, G1_SURVIVOR, G1_OLD_GEN));
            expectedManagerPools.put(G1_CONCURRENT, List.of(G1_OLD_GEN));
        }
        Assert.assertEquals(expectedPoolManagers, poolManagers);
        Assert.assertEquals(expectedManagerPools, managerPools);
    }

    /**
     * The image heap and metaspace pools are non-heap pools of non-GC managers. Their initial and
     * maximum sizes are defined by the image, and the image heap pools never change.
     */
    @Test
    public void nonHeapPools() throws Exception {
        assumeNotG1();
        if (!GCTestSupport.runInChild(getClass(), "nonHeapPools", VM_OPTIONS)) {
            return;
        }
        Map<String, List<String>> poolManagers = new LinkedHashMap<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.NON_HEAP) {
                poolManagers.put(pool.getName(), Arrays.asList(pool.getMemoryManagerNames()));
            }
        }
        Map<String, List<String>> managerPools = new LinkedHashMap<>();
        for (MemoryManagerMXBean manager : ManagementFactory.getMemoryManagerMXBeans()) {
            if (!(manager instanceof GarbageCollectorMXBean)) {
                managerPools.put(manager.getName(), Arrays.asList(manager.getMemoryPoolNames()));
            }
        }
        Map<String, List<String>> expectedPoolManagers = new LinkedHashMap<>();
        expectedPoolManagers.put("runtime code cache (code and data)", List.of(CODE_CACHE_MANAGER));
        expectedPoolManagers.put("runtime code cache (native metadata)", List.of(CODE_CACHE_MANAGER));
        for (String pool : imageHeapPoolNames()) {
            expectedPoolManagers.put(pool, List.of(IMAGE_HEAP_MANAGER));
        }
        Map<String, List<String>> expectedManagerPools = new LinkedHashMap<>();
        expectedManagerPools.put(CODE_CACHE_MANAGER, List.of("runtime code cache (code and data)", "runtime code cache (native metadata)"));
        expectedManagerPools.put(IMAGE_HEAP_MANAGER, imageHeapPoolNames());
        if (RuntimeClassLoading.isSupported()) {
            expectedPoolManagers.put(METASPACE, List.of(METASPACE_MANAGER));
            expectedManagerPools.put(METASPACE_MANAGER, List.of(METASPACE));
        }
        Assert.assertEquals(expectedPoolManagers, poolManagers);
        Assert.assertEquals(expectedManagerPools, managerPools);

        Map<String, MemoryUsage> imageHeapUsages = new LinkedHashMap<>();
        for (String name : imageHeapPoolNames()) {
            MemoryPoolMXBean pool = pool(name);
            MemoryUsage usage = pool.getUsage();
            Assert.assertTrue(name + ": " + usage, usage.getUsed() <= usage.getCommitted());
            Assert.assertEquals(name + ": init " + usage, usage.getCommitted(), usage.getInit());
            Assert.assertEquals(name + ": max " + usage, usage.getCommitted(), usage.getMax());
            Assert.assertEquals(name + ": peak", usage.toString(), pool.getPeakUsage().toString());
            Assert.assertNull(name + " has a collection usage", pool.getCollectionUsage());
            Assert.assertFalse(pool.isUsageThresholdSupported());
            Assert.assertFalse(pool.isCollectionUsageThresholdSupported());
            imageHeapUsages.put(name, usage);
        }
        /* The image heap always contains read-only and writable (or closed and open) objects. */
        Assert.assertTrue("image heap is empty: " + imageHeapUsages, imageHeapUsages.get(imageHeapPoolNames().get(0)).getUsed() > 0);
        Assert.assertTrue("image heap is empty: " + imageHeapUsages, imageHeapUsages.get(imageHeapPoolNames().get(1)).getUsed() > 0);

        long metaspaceUsed = 0;
        if (RuntimeClassLoading.isSupported()) {
            MemoryUsage usage = pool(METASPACE).getUsage();
            Assert.assertEquals("metaspace init: " + usage, 0, usage.getInit());
            Assert.assertTrue("metaspace max: " + usage, usage.getMax() > 0 && usage.getCommitted() <= usage.getMax());
            Assert.assertTrue("metaspace: " + usage, usage.getUsed() <= usage.getCommitted());
            Assert.assertNull("metaspace has a collection usage", pool(METASPACE).getCollectionUsage());
            metaspaceUsed = usage.getUsed();
            /* Small arrays, because the metaspace of Serial only consists of aligned chunks. */
            byte[][] metaspaceArrays = new byte[METASPACE_ARRAYS][];
            for (int i = 0; i < metaspaceArrays.length; i++) {
                metaspaceArrays[i] = Metaspace.singleton().allocateByteArray(METASPACE_ARRAY_SIZE);
            }
            sink = metaspaceArrays;
        }

        sink = allocateLive();
        System.gc();
        for (String name : imageHeapPoolNames()) {
            Assert.assertEquals(name + " changed", imageHeapUsages.get(name).toString(), pool(name).getUsage().toString());
        }
        if (RuntimeClassLoading.isSupported()) {
            MemoryUsage usage = pool(METASPACE).getUsage();
            /* Serial reports the bytes of the metaspace chunks, so the increase is chunk-granular. */
            long minIncrease = useNativeGC() ? (long) METASPACE_ARRAYS * METASPACE_ARRAY_SIZE : 1;
            Assert.assertTrue("metaspace allocation is missing: " + metaspaceUsed + " -> " + usage, usage.getUsed() >= metaspaceUsed + minIncrease);
            Assert.assertEquals("metaspace peak", usage.getUsed(), pool(METASPACE).getPeakUsage().getUsed());
        }
    }

    /**
     * The MemoryMXBean usages are consistent with the pools: the non-heap usage is the sum of the
     * non-heap pools and the heap usage matches the heap pools. Neither the heap pools nor the heap
     * usage contain the image heap or the metaspace.
     */
    @Test
    public void memoryMXBeanMatchesPools() throws Exception {
        assumeNotG1();
        if (!GCTestSupport.runInChild(getClass(), "memoryMXBeanMatchesPools", VM_OPTIONS)) {
            return;
        }
        sink = allocateLive();
        System.gc();

        /* Non-heap: the sum of the non-heap pools, init and max are undefined for the code cache. */
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        long nonHeapUsed = 0;
        long nonHeapCommitted = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.NON_HEAP) {
                nonHeapUsed += pool.getUsage().getUsed();
                nonHeapCommitted += pool.getUsage().getCommitted();
            }
        }
        Assert.assertEquals("non-heap used " + nonHeap, nonHeapUsed, nonHeap.getUsed());
        Assert.assertEquals("non-heap committed " + nonHeap, nonHeapCommitted, nonHeap.getCommitted());
        Assert.assertEquals("non-heap init " + nonHeap, -1, nonHeap.getInit());
        Assert.assertEquals("non-heap max " + nonHeap, -1, nonHeap.getMax());
        long imageHeapUsed = 0;
        for (String name : imageHeapPoolNames()) {
            imageHeapUsed += pool(name).getUsage().getUsed();
        }
        Assert.assertTrue("non-heap usage misses the image heap: " + nonHeap, nonHeap.getUsed() >= imageHeapUsed);

        /* Heap: the heap pools, read between two reads of the heap usage. */
        MemoryUsage heapBefore = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long used = sumUsed(heapPools(), MemoryPoolMXBean::getUsage);
        long committed = 0;
        long max = 0;
        for (MemoryPoolMXBean pool : heapPools()) {
            committed += pool.getUsage().getCommitted();
            max = (max == -1 || pool.getUsage().getMax() == -1) ? -1 : max + pool.getUsage().getMax();
        }
        MemoryUsage heapAfter = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        String desc = "heap " + heapBefore + " / " + heapAfter + ", pools used = " + used + ", committed = " + committed + ", max = " + max;
        assertBetween(desc + ": used", used, heapBefore.getUsed(), heapAfter.getUsed());
        if (useNativeGC() && !isGenerationalShenandoah()) {
            assertBetween(desc + ": committed", committed, heapBefore.getCommitted(), heapAfter.getCommitted());
            if (max != -1) {
                Assert.assertEquals(desc + ": max", max, heapAfter.getMax());
            }
        } else if (!useNativeGC()) {
            /* The heap usage of Serial also contains the unused chunks, which no pool contains. */
            Assert.assertTrue(desc + ": committed", committed <= Math.max(heapBefore.getCommitted(), heapAfter.getCommitted()) + TOLERANCE);
        }

        /* The heap usage is the Java heap of the Runtime methods (without image heap and metaspace). */
        Runtime runtime = Runtime.getRuntime();
        long total = runtime.totalMemory();
        long free = runtime.freeMemory();
        Assert.assertTrue("free " + free + " > total " + total, 0 <= free && free <= total);
        Assert.assertTrue("total " + total + " > max " + runtime.maxMemory(), total <= runtime.maxMemory());
        Assert.assertEquals(desc + ": max", runtime.maxMemory(), heapAfter.getMax());
        assertBetween(desc + ": used vs. total " + total + " - free " + free, total - free, heapBefore.getUsed(), heapAfter.getUsed());
        if (useNativeGC()) {
            assertBetween(desc + ": committed vs. total " + total, total, heapBefore.getCommitted(), heapAfter.getCommitted());
        }
    }

    /** Every explicit GC is counted and its duration is accumulated. */
    @Test
    public void collectionCountAndTime() throws Exception {
        assumeNotG1();
        if (!GCTestSupport.runInChild(getClass(), "collectionCountAndTime", VM_OPTIONS)) {
            return;
        }
        List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
        Assert.assertFalse("no GC beans", gcs.isEmpty());
        sink = allocateLive();
        long[] counts = new long[gcs.size()];
        long time = 0;
        for (int i = 0; i < counts.length; i++) {
            counts[i] = gcs.get(i).getCollectionCount();
            time += gcs.get(i).getCollectionTime();
        }
        int collections = 3;
        for (int i = 0; i < collections; i++) {
            System.gc();
        }
        long count = 0;
        long newTime = 0;
        for (int i = 0; i < counts.length; i++) {
            GarbageCollectorMXBean gc = gcs.get(i);
            long increase = gc.getCollectionCount() - counts[i];
            Assert.assertTrue(gc.getName() + " count decreased by " + increase, increase >= 0);
            if (useNativeGC() && explicitGCManagers().contains(gc.getName())) {
                Assert.assertTrue(gc.getName() + " only counted " + increase + " GCs", increase >= collections);
            }
            count += increase;
            newTime += gc.getCollectionTime();
        }
        Assert.assertTrue("only counted " + count + " GCs", count >= collections);
        Assert.assertTrue("GC time decreased: " + time + " -> " + newTime, newTime >= time);
        if (useNativeGC()) {
            /* The full GCs of the native GCs take more than a millisecond (Serial's may not). */
            Assert.assertTrue("GC time did not increase: " + time + " -> " + newTime, newTime > time);
        }
    }

    /** The pools report the current, peak and after-GC usage of the heap. */
    @Test
    public void poolUsage() throws Exception {
        assumeNotG1();
        Assume.assumeTrue("Checks the native GC beans", useNativeGC());
        if (!GCTestSupport.runInChild(getClass(), "poolUsage", VM_OPTIONS)) {
            return;
        }
        Object live = allocateLive();
        sink = live;
        System.gc();
        Assert.assertTrue("usage after GC is too small", sumUsed(heapPools(), MemoryPoolMXBean::getCollectionUsage) >= LIVE_BYTES);
        if (SubstrateOptions.useG1GC()) {
            /* A full GC moves all live objects to the old generation. */
            for (MemoryPoolMXBean pool : heapPools()) {
                long collectionUsed = pool.getCollectionUsage().getUsed();
                if (pool.getName().equals(G1_OLD_GEN)) {
                    Assert.assertTrue(pool.getName() + ": usage after GC is too small: " + collectionUsed, collectionUsed >= LIVE_BYTES);
                } else {
                    Assert.assertEquals(pool.getName() + ": usage after GC", 0, collectionUsed);
                }
            }
        }

        /* Allocations after the GC must be reflected in the current and the peak usage. */
        Object more = allocateLive();
        sink = new Object[]{live, more};
        long used = sumUsed(heapPools(), MemoryPoolMXBean::getUsage);
        Assert.assertTrue("current usage is too small: " + used, used >= 2 * LIVE_BYTES);
        for (MemoryPoolMXBean pool : heapPools()) {
            MemoryUsage usage = pool.getUsage();
            MemoryUsage peak = pool.getPeakUsage();
            Assert.assertTrue(pool.getName() + ": peak " + peak + " is below the usage " + usage, peak.getUsed() >= usage.getUsed());
            Assert.assertTrue(pool.getName() + ": peak " + peak, peak.getCommitted() >= usage.getCommitted());
            Assert.assertFalse(pool.isUsageThresholdSupported());
            Assert.assertFalse(pool.isCollectionUsageThresholdSupported());
        }
        long peak = sumUsed(heapPools(), MemoryPoolMXBean::getPeakUsage);

        /* After a reset, the peak usage drops to the current usage. */
        sink = null;
        live = null;
        more = null;
        System.gc();
        for (MemoryPoolMXBean pool : heapPools()) {
            pool.resetPeakUsage();
        }
        long resetPeak = sumUsed(heapPools(), MemoryPoolMXBean::getPeakUsage);
        Assert.assertTrue("peak usage was not reset: " + peak + " -> " + resetPeak, resetPeak < peak - LIVE_BYTES);
    }

    /**
     * {@link System#gc()} returns after a collection of the whole heap that started after the
     * call. A second thread keeps requesting GCs, so that a cycle is usually running when the main
     * thread calls {@link System#gc()}. That cycle can not reclaim the garbage, because the garbage
     * was still reachable when it started. Generational Shenandoah used to return as soon as the
     * next cycle had started (elide-dev/graal#315). That happened when the main thread woke up
     * late, so busy threads compete with it for the CPUs.
     */
    @Test
    public void explicitGCReclaimsGarbage() throws Exception {
        assumeNotG1();
        Assume.assumeTrue("Checks the native GC beans", useNativeGC());
        if (!GCTestSupport.runInChild(getClass(), "explicitGCReclaimsGarbage", VM_OPTIONS)) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        /*
         * Start the busy threads before the baseline. A thread that starts while a cycle is
         * running leaves a mostly empty allocation buffer region in use for the next cycles
         * (elide-dev/graal#507). With one such region per processor, these regions alone can
         * exceed the margin of the assertion below.
         */
        List<Thread> spinners = new ArrayList<>();
        CountDownLatch spinning = new CountDownLatch(Runtime.getRuntime().availableProcessors());
        for (int i = 0; i < Runtime.getRuntime().availableProcessors(); i++) {
            Thread spinner = new Thread(() -> {
                spinning.countDown();
                long count = 0;
                while (!stop.get()) {
                    count++;
                }
                spinCount += count;
            });
            spinner.start();
            spinners.add(spinner);
        }
        spinning.await();
        System.gc();
        long baseline = sumUsed(heapPools(), MemoryPoolMXBean::getUsage);
        Thread requester = new Thread(() -> {
            while (!stop.get()) {
                System.gc();
                try {
                    /* Leave the CPU to the other threads between the requests. */
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        requester.start();
        try {
            for (int i = 0; i < 25; i++) {
                sink = allocateLive();
                sink = null;
                System.gc();
                long used = sumUsed(heapPools(), MemoryPoolMXBean::getUsage);
                Assert.assertTrue("iteration " + i + ": the garbage was not reclaimed: " + baseline + " -> " + used, used < baseline + LIVE_BYTES / 2);
            }
        } finally {
            stop.set(true);
            requester.join();
            for (Thread spinner : spinners) {
                spinner.join();
            }
        }
    }

    /** The last GC info describes the most recent GC and the heap usage before and after it. */
    @Test
    public void lastGcInfo() throws Exception {
        assumeNotG1();
        Assume.assumeTrue("Checks the native GC beans", useNativeGC());
        if (!GCTestSupport.runInChild(getClass(), "lastGcInfo", VM_OPTIONS)) {
            return;
        }
        sink = allocateLive();
        long uptimeBefore = ManagementFactory.getRuntimeMXBean().getUptime();
        System.gc();
        long uptimeAfter = ManagementFactory.getRuntimeMXBean().getUptime();
        /* Like in HotSpot, the GC info describes all pools (except the Java-only code cache pools). */
        Set<String> pools = new HashSet<>();
        Set<String> heapPoolNames = new HashSet<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (!Arrays.asList(pool.getMemoryManagerNames()).contains(CODE_CACHE_MANAGER)) {
                pools.add(pool.getName());
            }
            if (pool.getType() == MemoryType.HEAP) {
                heapPoolNames.add(pool.getName());
            }
        }
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long countBefore = gc.getCollectionCount();
            GcInfo info = ((com.sun.management.GarbageCollectorMXBean) gc).getLastGcInfo();
            long countAfter = gc.getCollectionCount();
            boolean explicitGC = explicitGCManagers().contains(gc.getName());
            if (info == null) {
                /* G1's young and concurrent collections may not have happened yet. */
                Assert.assertFalse(gc.getName() + " has no last GC info", explicitGC);
                Assert.assertEquals(gc.getName() + " has no last GC info", 0, countBefore);
                continue;
            }
            String desc = gc.getName() + " [" + info.getId() + ", " + info.getStartTime() + ", " + info.getEndTime() + "]";
            Assert.assertTrue(desc + " has an unexpected id " + countBefore + " " + countAfter, 0 < info.getId() && countBefore <= info.getId() && info.getId() <= countAfter);
            if (explicitGC) {
                /* Background GCs can run later, but not much later than the explicit GC. */
                Assert.assertTrue(desc + " started before uptime " + uptimeBefore, info.getStartTime() >= uptimeBefore);
            }
            Assert.assertTrue(desc + " started before the isolate", info.getStartTime() >= 0);
            Assert.assertTrue(desc + " ended before it started", info.getEndTime() >= info.getStartTime());
            Assert.assertTrue(desc + " ended after uptime " + ManagementFactory.getRuntimeMXBean().getUptime(),
                            info.getEndTime() <= ManagementFactory.getRuntimeMXBean().getUptime());
            Assert.assertEquals(desc, info.getEndTime() - info.getStartTime(), info.getDuration());
            Assert.assertTrue(desc + " has no GC threads", (Integer) info.get("GcThreadCount") > 0);

            Map<String, MemoryUsage> before = info.getMemoryUsageBeforeGc();
            Map<String, MemoryUsage> after = info.getMemoryUsageAfterGc();
            Assert.assertEquals(desc, pools, before.keySet());
            Assert.assertEquals(desc, pools, after.keySet());
            if (gc.getName().equals(explicitGCUsageManager()) && info.getEndTime() <= uptimeAfter) {
                /* The live data survives the explicit GC (Shenandoah's pauses do not record the usage). */
                Assert.assertTrue(desc + ": usage before GC is too small: " + before, sum(before, heapPoolNames) >= LIVE_BYTES);
                Assert.assertTrue(desc + ": usage after GC is too small: " + after, sum(after, heapPoolNames) >= LIVE_BYTES);
                /* The image heap does not change during a GC. */
                for (String name : imageHeapPoolNames()) {
                    Assert.assertEquals(desc + ": " + name, before.get(name).toString(), after.get(name).toString());
                }
            }
        }
    }

    /**
     * The basic {@link ManagementFactory} queries return sane, non-zero values, and an explicit GC
     * increases the collection counts.
     */
    @Test
    public void basicValuesAndSystemGC() throws Exception {
        assumeNotG1();
        if (!GCTestSupport.runInChild(getClass(), "basicValuesAndSystemGC", VM_OPTIONS)) {
            return;
        }
        sink = allocateLive();

        List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
        Assert.assertFalse("no memory pools", pools.isEmpty());
        long heapPoolsUsed = 0;
        long heapPoolsCommitted = 0;
        for (MemoryPoolMXBean pool : pools) {
            MemoryUsage usage = pool.getUsage();
            Assert.assertNotNull(pool.getName(), usage);
            Assert.assertTrue(pool.getName() + ": " + usage, usage.getUsed() >= 0 && usage.getUsed() <= usage.getCommitted());
            Assert.assertTrue(pool.getName() + ": " + usage, usage.getMax() == -1 || usage.getCommitted() <= usage.getMax());
            Assert.assertTrue(pool.getName() + " has no managers", pool.getMemoryManagerNames().length > 0);
            if (pool.getType() == MemoryType.HEAP) {
                /* A single pool can be empty, e.g., the old generation of generational Shenandoah. */
                heapPoolsUsed += usage.getUsed();
                heapPoolsCommitted += usage.getCommitted();
            }
        }
        Assert.assertTrue("heap pools are empty: used " + heapPoolsUsed, heapPoolsUsed >= LIVE_BYTES);
        Assert.assertTrue("heap pools have no committed memory: " + heapPoolsCommitted, heapPoolsCommitted >= heapPoolsUsed);

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Assert.assertTrue("heap: " + heap, heap.getUsed() >= LIVE_BYTES);
        Assert.assertTrue("heap: " + heap, heap.getUsed() <= heap.getCommitted());
        Assert.assertTrue("heap: " + heap, heap.getCommitted() <= heap.getMax());
        Assert.assertEquals("heap max " + heap, Runtime.getRuntime().maxMemory(), heap.getMax());

        List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
        Assert.assertFalse("no GC beans", gcs.isEmpty());
        long[] counts = new long[gcs.size()];
        long total = 0;
        for (int i = 0; i < counts.length; i++) {
            counts[i] = gcs.get(i).getCollectionCount();
            Assert.assertTrue(gcs.get(i).getName() + ": count " + counts[i], counts[i] >= 0);
            Assert.assertTrue(gcs.get(i).getName() + ": time", gcs.get(i).getCollectionTime() >= 0);
            Assert.assertTrue(gcs.get(i).getName() + " has no pools", gcs.get(i).getMemoryPoolNames().length > 0);
            total += counts[i];
        }
        System.gc();
        long newTotal = 0;
        for (int i = 0; i < counts.length; i++) {
            GarbageCollectorMXBean gc = gcs.get(i);
            long count = gc.getCollectionCount();
            Assert.assertTrue(gc.getName() + ": count decreased " + counts[i] + " -> " + count, count >= counts[i]);
            if (SubstrateOptions.useShenandoahGC()) {
                /* An explicit GC is a full cycle that both Shenandoah managers count. */
                Assert.assertTrue(gc.getName() + ": count did not increase " + counts[i] + " -> " + count, count > counts[i]);
            }
            newTotal += count;
        }
        Assert.assertTrue("System.gc() was not counted: " + total + " -> " + newTotal, newTotal > total);
        Assert.assertTrue("heap is empty after GC", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >= LIVE_BYTES);
    }

    private static Object allocateLive() {
        byte[][] live = new byte[32][];
        for (int i = 0; i < live.length; i++) {
            live[i] = new byte[(int) (LIVE_BYTES / live.length)];
        }
        return live;
    }

    private static List<MemoryPoolMXBean> heapPools() {
        List<MemoryPoolMXBean> pools = new ArrayList<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pools.add(pool);
            }
        }
        Assert.assertFalse("no heap pools", pools.isEmpty());
        return pools;
    }

    private static long sumUsed(List<MemoryPoolMXBean> pools, Function<MemoryPoolMXBean, MemoryUsage> getter) {
        long sum = 0;
        for (MemoryPoolMXBean pool : pools) {
            MemoryUsage usage = getter.apply(pool);
            Assert.assertNotNull(pool.getName(), usage);
            Assert.assertTrue(pool.getName() + ": " + usage, usage.getUsed() <= usage.getCommitted());
            sum += usage.getUsed();
        }
        return sum;
    }

    private static long sum(Map<String, MemoryUsage> usages, Set<String> poolNames) {
        long sum = 0;
        for (Map.Entry<String, MemoryUsage> entry : usages.entrySet()) {
            if (poolNames.contains(entry.getKey())) {
                sum += entry.getValue().getUsed();
            }
        }
        return sum;
    }

    private static MemoryPoolMXBean pool(String name) {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getName().equals(name)) {
                return pool;
            }
        }
        throw new AssertionError("no pool " + name);
    }

    /** Asserts that {@code value} is between {@code a} and {@code b} (in any order) within the tolerance. */
    private static void assertBetween(String message, long value, long a, long b) {
        Assert.assertTrue(message, Math.min(a, b) - TOLERANCE <= value && value <= Math.max(a, b) + TOLERANCE);
    }
}
