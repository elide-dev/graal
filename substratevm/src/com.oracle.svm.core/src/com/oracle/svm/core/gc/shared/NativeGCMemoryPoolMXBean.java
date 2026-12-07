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
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.Arrays;

import javax.management.ObjectName;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.gc.shared.NativeGCStructs.MemoryPoolUsage;
import com.oracle.svm.core.heap.AbstractMXBean;
import com.oracle.svm.core.jdk.management.VMManagementBean;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;

import sun.management.Util;

/**
 * A memory pool of a native GC, see {@link NativeGCMXBeanSupport}. The heap pools are collected,
 * the non-heap pools (image heap and metaspace) are not. Usage thresholds are not supported yet.
 */
public final class NativeGCMemoryPoolMXBean extends AbstractMXBean implements MemoryPoolMXBean, VMManagementBean {
    private final NativeGCMXBeanSupport support;
    private final int poolIndex;
    private final String name;
    private final MemoryType type;
    private final String[] managerNames;

    @Platforms(Platform.HOSTED_ONLY.class)
    NativeGCMemoryPoolMXBean(NativeGCMXBeanSupport support, int poolIndex, String name, MemoryType type, String[] managerNames) {
        this.support = support;
        this.poolIndex = poolIndex;
        this.name = name;
        this.type = type;
        this.managerNames = managerNames;
    }

    static MemoryUsage toMemoryUsage(MemoryPoolUsage usage) {
        return new MemoryUsage(usage.init(), usage.used(), usage.committed(), usage.max());
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String[] getMemoryManagerNames() {
        return Arrays.copyOf(managerNames, managerNames.length);
    }

    @Override
    public ObjectName getObjectName() {
        return Util.newObjectName(ManagementFactory.MEMORY_POOL_MXBEAN_DOMAIN_TYPE + ",name=" + name);
    }

    @Override
    public MemoryType getType() {
        return type;
    }

    @Override
    public boolean isValid() {
        return true;
    }

    @Override
    public MemoryUsage getUsage() {
        MemoryPoolUsage usage = UnsafeStackValue.get(MemoryPoolUsage.class);
        support.getMemoryPoolUsage(poolIndex, usage);
        return toMemoryUsage(usage);
    }

    @Override
    public MemoryUsage getPeakUsage() {
        MemoryPoolUsage usage = UnsafeStackValue.get(MemoryPoolUsage.class);
        support.getMemoryPoolPeakUsage(poolIndex, usage);
        return toMemoryUsage(usage);
    }

    @Override
    public MemoryUsage getCollectionUsage() {
        if (type == MemoryType.NON_HEAP) {
            /* Like in HotSpot, there is no collection usage for pools that are not collected. */
            return null;
        }
        MemoryPoolUsage usage = UnsafeStackValue.get(MemoryPoolUsage.class);
        support.getMemoryPoolCollectionUsage(poolIndex, usage);
        return toMemoryUsage(usage);
    }

    @Override
    public void resetPeakUsage() {
        support.resetMemoryPoolPeakUsage(poolIndex);
    }

    @Override
    public boolean isUsageThresholdSupported() {
        return false;
    }

    @Override
    public long getUsageThreshold() {
        throw new UnsupportedOperationException("Usage threshold is not supported");
    }

    @Override
    public void setUsageThreshold(long threshold) {
        throw new UnsupportedOperationException("Usage threshold is not supported");
    }

    @Override
    public boolean isUsageThresholdExceeded() {
        throw new UnsupportedOperationException("Usage threshold is not supported");
    }

    @Override
    public long getUsageThresholdCount() {
        throw new UnsupportedOperationException("Usage threshold is not supported");
    }

    @Override
    public boolean isCollectionUsageThresholdSupported() {
        return false;
    }

    @Override
    public long getCollectionUsageThreshold() {
        throw new UnsupportedOperationException("Collection usage threshold is not supported");
    }

    @Override
    public void setCollectionUsageThreshold(long threshold) {
        throw new UnsupportedOperationException("Collection usage threshold is not supported");
    }

    @Override
    public boolean isCollectionUsageThresholdExceeded() {
        throw new UnsupportedOperationException("Collection usage threshold is not supported");
    }

    @Override
    public long getCollectionUsageThresholdCount() {
        throw new UnsupportedOperationException("Collection usage threshold is not supported");
    }
}
