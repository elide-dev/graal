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
package com.oracle.svm.core.gc.shared;

import java.lang.management.MemoryManagerMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.gc.shared.NativeGCStructs.LastGCStatistics;
import com.oracle.svm.core.gc.shared.NativeGCStructs.MemoryPoolUsage;
import com.oracle.svm.core.heap.SubstrateMemoryManagerMXBean;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.jdk.management.ManagementSupport;
import com.sun.management.GarbageCollectorMXBean;

/**
 * Creates the {@link GarbageCollectorMXBean}s, {@link MemoryPoolMXBean}s and
 * {@link MemoryManagerMXBean}s of a native GC and reads their values from the GC library. The
 * values are maintained by HotSpot's {@code GCMemoryManager} and {@code MemoryPool} code, which
 * identifies managers and pools by their index in {@code MemoryService}. The pool list starts with
 * the non-heap pools of the image heap and the metaspace (see
 * {@code MemoryService::add_svm_memory_pools()}), followed by the heap pools in the order of
 * {@code CollectedHeap::memory_pools()}. The manager list only contains the GC managers in the
 * order of {@code CollectedHeap::memory_managers()}. Each native GC implements the accessors with
 * calls into its library.
 */
public abstract class NativeGCMXBeanSupport {
    public static final String IMAGE_HEAP_CLOSED = "image heap (closed)";
    public static final String IMAGE_HEAP_OPEN = "image heap (open)";

    /** The maximum number of pools of a native GC (G1 has three heap pools). */
    static final int MAX_POOLS = 8;

    @Platforms(Platform.HOSTED_ONLY.class)
    protected NativeGCMXBeanSupport() {
    }

    /**
     * Creates and registers the pool and manager beans.
     *
     * @param heapPoolNames the heap pool names in the order of {@code CollectedHeap::memory_pools()}
     * @param heapPoolManagerNames the manager names of each heap pool, in the order in which HotSpot
     *            adds the pool to the managers (which determines HotSpot's order)
     * @param managerNames the GC manager names in the order of
     *            {@code CollectedHeap::memory_managers()}
     * @param managerPoolNames the pool names of each GC manager
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public void registerMXBeans(ManagementSupport.MXBeans beans, String[] heapPoolNames, String[][] heapPoolManagerNames, String[] managerNames, String[][] managerPoolNames) {
        assert heapPoolManagerNames.length == heapPoolNames.length && managerPoolNames.length == managerNames.length;

        /* The metaspace exists if runtime class loading is supported (see the GC features). */
        boolean hasMetaspace = RuntimeClassLoading.isSupported();
        List<String> allPoolNames = new ArrayList<>(List.of(IMAGE_HEAP_CLOSED, IMAGE_HEAP_OPEN));
        if (hasMetaspace) {
            allPoolNames.add(SubstrateMemoryManagerMXBean.METASPACE_POOL);
        }
        int nonHeapPools = allPoolNames.size();
        allPoolNames.addAll(List.of(heapPoolNames));
        assert allPoolNames.size() <= MAX_POOLS;

        List<MemoryPoolMXBean> pools = new ArrayList<>();
        String[] imageHeapManager = {SubstrateMemoryManagerMXBean.IMAGE_HEAP_MANAGER};
        pools.add(new NativeGCMemoryPoolMXBean(this, 0, IMAGE_HEAP_CLOSED, MemoryType.NON_HEAP, imageHeapManager));
        pools.add(new NativeGCMemoryPoolMXBean(this, 1, IMAGE_HEAP_OPEN, MemoryType.NON_HEAP, imageHeapManager));
        if (hasMetaspace) {
            pools.add(new NativeGCMemoryPoolMXBean(this, 2, SubstrateMemoryManagerMXBean.METASPACE_POOL, MemoryType.NON_HEAP, new String[]{SubstrateMemoryManagerMXBean.METASPACE_MANAGER}));
        }
        for (int i = 0; i < heapPoolNames.length; i++) {
            pools.add(new NativeGCMemoryPoolMXBean(this, nonHeapPools + i, heapPoolNames[i], MemoryType.HEAP, heapPoolManagerNames[i]));
        }

        String[] gcInfoPoolNames = allPoolNames.toArray(new String[0]);
        List<GarbageCollectorMXBean> collectors = new ArrayList<>();
        for (int i = 0; i < managerNames.length; i++) {
            collectors.add(new NativeGCGarbageCollectorMXBean(this, i, managerNames[i], managerPoolNames[i], gcInfoPoolNames));
        }

        List<MemoryManagerMXBean> managers = new ArrayList<>();
        managers.add(new SubstrateMemoryManagerMXBean(SubstrateMemoryManagerMXBean.IMAGE_HEAP_MANAGER, IMAGE_HEAP_CLOSED, IMAGE_HEAP_OPEN));
        if (hasMetaspace) {
            managers.add(new SubstrateMemoryManagerMXBean(SubstrateMemoryManagerMXBean.METASPACE_MANAGER, SubstrateMemoryManagerMXBean.METASPACE_POOL));
        }

        beans.addList(MemoryPoolMXBean.class, pools);
        beans.addList(GarbageCollectorMXBean.class, collectors);
        beans.addList(MemoryManagerMXBean.class, managers);
    }

    /** Returns the usage of the Java heap ({@code CollectedHeap::memory_usage()}). */
    public abstract void getHeapMemoryUsage(MemoryPoolUsage result);

    protected abstract long getCollectionCount(int managerIndex);

    /** Returns the accumulated collection time in milliseconds. */
    protected abstract long getCollectionTime(int managerIndex);

    protected abstract void getMemoryPoolUsage(int poolIndex, MemoryPoolUsage result);

    protected abstract void getMemoryPoolPeakUsage(int poolIndex, MemoryPoolUsage result);

    protected abstract void getMemoryPoolCollectionUsage(int poolIndex, MemoryPoolUsage result);

    protected abstract void resetMemoryPoolPeakUsage(int poolIndex);

    /** Fills {@code result} and the {@code poolCount} pool usages before and after the last GC. */
    protected abstract void getLastGCStatistics(int managerIndex, LastGCStatistics result, MemoryPoolUsage usageBeforeGC, MemoryPoolUsage usageAfterGC, int poolCount);
}
