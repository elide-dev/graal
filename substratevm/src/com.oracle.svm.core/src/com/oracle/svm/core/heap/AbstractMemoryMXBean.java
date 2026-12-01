/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.heap;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;

import javax.management.ObjectName;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.GCRelatedMXBeans;
import com.oracle.svm.core.jdk.management.VMManagementBean;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues.Origin;
import com.oracle.svm.guest.staging.SubstrateGCOptions;

import sun.management.Util;

public abstract class AbstractMemoryMXBean extends AbstractMXBean implements MemoryMXBean, VMManagementBean {

    @Platforms(Platform.HOSTED_ONLY.class)
    public AbstractMemoryMXBean() {
    }

    @Override
    public ObjectName getObjectName() {
        return Util.newObjectName(ManagementFactory.MEMORY_MXBEAN_NAME);
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getObjectPendingFinalizationCount() {
        // SVM does not have any finalization support.
        return 0;
    }

    /**
     * Like in HotSpot, the non-heap usage is the sum of the usages of all non-heap pools. The
     * initial and maximum sizes are undefined if they are undefined for any of the pools (e.g., for
     * the code cache pools).
     */
    @Override
    public MemoryUsage getNonHeapMemoryUsage() {
        long init = 0;
        long used = 0;
        long committed = 0;
        long max = 0;
        boolean undefinedInit = false;
        boolean undefinedMax = false;
        @SuppressWarnings("unchecked")
        List<MemoryPoolMXBean> pools = (List<MemoryPoolMXBean>) GCRelatedMXBeans.mxBeans().get(MemoryPoolMXBean.class);
        for (MemoryPoolMXBean pool : pools) {
            if (pool.getType() == MemoryType.NON_HEAP) {
                MemoryUsage usage = pool.getUsage();
                used += usage.getUsed();
                committed += usage.getCommitted();
                undefinedInit |= usage.getInit() == UNDEFINED_MEMORY_USAGE;
                init += usage.getInit();
                undefinedMax |= usage.getMax() == UNDEFINED_MEMORY_USAGE;
                max += usage.getMax();
            }
        }
        return new MemoryUsage(undefinedInit ? UNDEFINED_MEMORY_USAGE : init, used, committed, undefinedMax ? UNDEFINED_MEMORY_USAGE : max);
    }

    @Override
    public boolean isVerbose() {
        return SubstrateGCOptions.PrintGC.getValue();
    }

    @Override
    public void setVerbose(boolean value) {
        SubstrateGCOptions.PrintGC.update(value, Origin.Runtime);
    }

    @Override
    public void gc() {
        System.gc();
    }
}
