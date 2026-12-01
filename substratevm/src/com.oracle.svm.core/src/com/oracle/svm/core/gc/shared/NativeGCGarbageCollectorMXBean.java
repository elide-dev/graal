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

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.Arrays;

import javax.management.ObjectName;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.gc.shared.NativeGCStructs.LastGCStatistics;
import com.oracle.svm.core.gc.shared.NativeGCStructs.MemoryPoolUsage;
import com.oracle.svm.core.heap.AbstractMXBean;
import com.oracle.svm.core.jdk.management.VMManagementBean;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;
import com.oracle.svm.shared.util.TimeUtils;
import com.oracle.svm.shared.util.VMError;
import com.sun.management.GarbageCollectorMXBean;
import com.sun.management.GcInfo;

import sun.management.Util;

/**
 * A memory manager of a native GC, see {@link NativeGCMXBeanSupport}. Like in HotSpot,
 * {@link #getLastGcInfo()} is built by the JDK's {@code GcInfoBuilder}, whose natives are
 * substituted in {@link Target_com_sun_management_internal_GcInfoBuilder}. GC notifications are not
 * supported yet.
 */
public final class NativeGCGarbageCollectorMXBean extends AbstractMXBean implements GarbageCollectorMXBean, VMManagementBean {
    private final NativeGCMXBeanSupport support;
    private final int managerIndex;
    private final String name;
    private final String[] poolNames;
    /**
     * All pools of the GC library in the order of {@code MemoryService}, which the {@link GcInfo}
     * describes (HotSpot's {@link GcInfo} also describes all pools).
     */
    private final String[] allPoolNames;
    private Target_com_sun_management_internal_GcInfoBuilder gcInfoBuilder;

    @Platforms(Platform.HOSTED_ONLY.class)
    NativeGCGarbageCollectorMXBean(NativeGCMXBeanSupport support, int managerIndex, String name, String[] poolNames, String[] allPoolNames) {
        this.support = support;
        this.managerIndex = managerIndex;
        this.name = name;
        this.poolNames = poolNames;
        this.allPoolNames = allPoolNames;
    }

    @Override
    public long getCollectionCount() {
        return support.getCollectionCount(managerIndex);
    }

    @Override
    public long getCollectionTime() {
        return support.getCollectionTime(managerIndex);
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isValid() {
        return true;
    }

    @Override
    public String[] getMemoryPoolNames() {
        return Arrays.copyOf(poolNames, poolNames.length);
    }

    @Override
    public ObjectName getObjectName() {
        return Util.newObjectName(ManagementFactory.GARBAGE_COLLECTOR_MXBEAN_DOMAIN_TYPE, name);
    }

    @Override
    public GcInfo getLastGcInfo() {
        return getGcInfoBuilder().getLastGcInfo();
    }

    private synchronized Target_com_sun_management_internal_GcInfoBuilder getGcInfoBuilder() {
        if (gcInfoBuilder == null) {
            Target_com_sun_management_internal_GcInfoBuilder builder = new Target_com_sun_management_internal_GcInfoBuilder();
            builder.constructor(this, allPoolNames);
            gcInfoBuilder = builder;
        }
        return gcInfoBuilder;
    }

    /**
     * Fills {@code before} and {@code after} with the pool usages and {@code extAttValues} with the
     * GC thread count of the last GC, like HotSpot's {@code jmm_GetLastGCStat}.
     *
     * @return the GC info or {@code null} if this manager did not complete a GC yet
     */
    GcInfo getLastGcInfo(Target_com_sun_management_internal_GcInfoBuilder builder, Object[] extAttValues, MemoryUsage[] before, MemoryUsage[] after) {
        int poolCount = before.length;
        VMError.guarantee(poolCount == allPoolNames.length && after.length == poolCount && poolCount <= NativeGCMXBeanSupport.MAX_POOLS);
        LastGCStatistics stat = UnsafeStackValue.get(LastGCStatistics.class);
        MemoryPoolUsage usageBeforeGC = UnsafeStackValue.get(NativeGCMXBeanSupport.MAX_POOLS, MemoryPoolUsage.class);
        MemoryPoolUsage usageAfterGC = UnsafeStackValue.get(NativeGCMXBeanSupport.MAX_POOLS, MemoryPoolUsage.class);
        support.getLastGCStatistics(managerIndex, stat, usageBeforeGC, usageAfterGC, poolCount);
        if (stat.index() == 0) {
            return null;
        }
        for (int i = 0; i < poolCount; i++) {
            before[i] = NativeGCMemoryPoolMXBean.toMemoryUsage(usageBeforeGC.addressOf(i));
            after[i] = NativeGCMemoryPoolMXBean.toMemoryUsage(usageAfterGC.addressOf(i));
        }
        if (extAttValues.length > 0) {
            extAttValues[0] = stat.gcThreads();
        }
        long startTime = millisSinceIsolateStart(stat.startTime());
        long endTime = millisSinceIsolateStart(stat.endTime());
        Target_com_sun_management_GcInfo info = new Target_com_sun_management_GcInfo();
        info.constructor(builder, stat.index(), startTime, endTime, before, after, extAttValues);
        return (GcInfo) (Object) info;
    }

    /** Rounds like {@link Isolates#getUptimeMillis()}, so that GC times and uptimes are comparable. */
    private static long millisSinceIsolateStart(long nanos) {
        return TimeUtils.millisSinceNanos(nanos, Isolates.getStartTimeNanos());
    }
}
