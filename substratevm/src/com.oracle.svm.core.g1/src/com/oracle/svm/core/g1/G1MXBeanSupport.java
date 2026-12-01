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
package com.oracle.svm.core.g1;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.gc.shared.NativeGCMXBeanSupport;
import com.oracle.svm.core.gc.shared.NativeGCStructs.LastGCStatistics;
import com.oracle.svm.core.gc.shared.NativeGCStructs.MemoryPoolUsage;
import com.oracle.svm.core.g1.nativelib.G1Library;

/**
 * The memory managers and pools of G1, with the same names and relations as in HotSpot (see
 * {@code G1MonitoringSupport::initialize_serviceability()}).
 */
final class G1MXBeanSupport extends NativeGCMXBeanSupport {
    /** Young and mixed collections, see {@code G1YoungGCMonitoringScope}. */
    static final String YOUNG_GENERATION = "G1 Young Generation";
    /** Full collections, see {@code G1FullGCMonitoringScope}. */
    static final String OLD_GENERATION = "G1 Old Generation";
    /** The remark and cleanup pauses of concurrent cycles, see {@code G1ConcGCMonitoringScope}. */
    static final String CONCURRENT_GC = "G1 Concurrent GC";
    static final String EDEN_SPACE = "G1 Eden Space";
    static final String SURVIVOR_SPACE = "G1 Survivor Space";
    static final String OLD_GEN = "G1 Old Gen";

    /** In the order of {@code G1MonitoringSupport::memory_managers()}. */
    static final String[] MANAGER_NAMES = {YOUNG_GENERATION, OLD_GENERATION, CONCURRENT_GC};
    /** The pools of each manager. */
    static final String[][] MANAGER_POOL_NAMES = {{EDEN_SPACE, SURVIVOR_SPACE, OLD_GEN}, {EDEN_SPACE, SURVIVOR_SPACE, OLD_GEN}, {OLD_GEN}};
    /** In the order of {@code G1MonitoringSupport::memory_pools()}. */
    static final String[] POOL_NAMES = {EDEN_SPACE, SURVIVOR_SPACE, OLD_GEN};
    /** The managers of each pool, in the order in which they add the pool. */
    static final String[][] POOL_MANAGER_NAMES = {{OLD_GENERATION, YOUNG_GENERATION}, {OLD_GENERATION, YOUNG_GENERATION}, {OLD_GENERATION, CONCURRENT_GC, YOUNG_GENERATION}};

    @Platforms(Platform.HOSTED_ONLY.class)
    G1MXBeanSupport() {
    }

    @Override
    public void getHeapMemoryUsage(MemoryPoolUsage result) {
        G1Library.getHeapMemoryUsage(result);
    }

    @Override
    protected long getCollectionCount(int managerIndex) {
        return G1Library.getCollectionCount(managerIndex);
    }

    @Override
    protected long getCollectionTime(int managerIndex) {
        return G1Library.getCollectionTime(managerIndex);
    }

    @Override
    protected void getMemoryPoolUsage(int poolIndex, MemoryPoolUsage result) {
        G1Library.getMemoryPoolUsage(poolIndex, result);
    }

    @Override
    protected void getMemoryPoolPeakUsage(int poolIndex, MemoryPoolUsage result) {
        G1Library.getMemoryPoolPeakUsage(poolIndex, result);
    }

    @Override
    protected void getMemoryPoolCollectionUsage(int poolIndex, MemoryPoolUsage result) {
        G1Library.getMemoryPoolCollectionUsage(poolIndex, result);
    }

    @Override
    protected void resetMemoryPoolPeakUsage(int poolIndex) {
        G1Library.resetMemoryPoolPeakUsage(poolIndex);
    }

    @Override
    protected void getLastGCStatistics(int managerIndex, LastGCStatistics result, MemoryPoolUsage usageBeforeGC, MemoryPoolUsage usageAfterGC, int poolCount) {
        G1Library.getLastGCStat(managerIndex, result, usageBeforeGC, usageAfterGC, poolCount);
    }
}
