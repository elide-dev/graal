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
package com.oracle.svm.core.gc.shenandoah;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.gc.shared.NativeGCMXBeanSupport;
import com.oracle.svm.core.gc.shared.NativeGCStructs.LastGCStatistics;
import com.oracle.svm.core.gc.shared.NativeGCStructs.MemoryPoolUsage;
import com.oracle.svm.core.gc.shenandoah.nativelib.ShenandoahLibrary;

/**
 * The memory managers and pools of Shenandoah, with the same names and relations as in HotSpot
 * (see {@code ShenandoahHeap::initialize_serviceability()}).
 */
final class ShenandoahMXBeanSupport extends NativeGCMXBeanSupport {
    static final String CYCLES = "Shenandoah Cycles";
    static final String PAUSES = "Shenandoah Pauses";
    static final String SHENANDOAH = "Shenandoah";
    static final String YOUNG_GEN = "Shenandoah Young Gen";
    static final String OLD_GEN = "Shenandoah Old Gen";

    /** In the order of {@code ShenandoahHeap::memory_managers()}. */
    static final String[] MANAGER_NAMES = {CYCLES, PAUSES};

    @Platforms(Platform.HOSTED_ONLY.class)
    ShenandoahMXBeanSupport() {
    }

    /** In the order of {@code ShenandoahHeap::memory_pools()}. The mode is fixed at build time. */
    @Platforms(Platform.HOSTED_ONLY.class)
    static String[] getPoolNames() {
        return ShenandoahOptions.isGenerational() ? new String[]{YOUNG_GEN, OLD_GEN} : new String[]{SHENANDOAH};
    }

    /** Both managers manage all pools. */
    @Platforms(Platform.HOSTED_ONLY.class)
    static String[][] getPoolManagerNames(String[] poolNames) {
        String[][] result = new String[poolNames.length][];
        for (int i = 0; i < poolNames.length; i++) {
            result[i] = MANAGER_NAMES;
        }
        return result;
    }

    /** Both managers manage all pools. */
    @Platforms(Platform.HOSTED_ONLY.class)
    static String[][] getManagerPoolNames(String[] poolNames) {
        return new String[][]{poolNames, poolNames};
    }

    @Override
    public void getHeapMemoryUsage(MemoryPoolUsage result) {
        ShenandoahLibrary.getHeapMemoryUsage(result);
    }

    @Override
    protected long getCollectionCount(int managerIndex) {
        return ShenandoahLibrary.getCollectionCount(managerIndex);
    }

    @Override
    protected long getCollectionTime(int managerIndex) {
        return ShenandoahLibrary.getCollectionTime(managerIndex);
    }

    @Override
    protected void getMemoryPoolUsage(int poolIndex, MemoryPoolUsage result) {
        ShenandoahLibrary.getMemoryPoolUsage(poolIndex, result);
    }

    @Override
    protected void getMemoryPoolPeakUsage(int poolIndex, MemoryPoolUsage result) {
        ShenandoahLibrary.getMemoryPoolPeakUsage(poolIndex, result);
    }

    @Override
    protected void getMemoryPoolCollectionUsage(int poolIndex, MemoryPoolUsage result) {
        ShenandoahLibrary.getMemoryPoolCollectionUsage(poolIndex, result);
    }

    @Override
    protected void resetMemoryPoolPeakUsage(int poolIndex) {
        ShenandoahLibrary.resetMemoryPoolPeakUsage(poolIndex);
    }

    @Override
    protected void getLastGCStatistics(int managerIndex, LastGCStatistics result, MemoryPoolUsage usageBeforeGC, MemoryPoolUsage usageAfterGC, int poolCount) {
        ShenandoahLibrary.getLastGCStat(managerIndex, result, usageBeforeGC, usageAfterGC, poolCount);
    }
}
