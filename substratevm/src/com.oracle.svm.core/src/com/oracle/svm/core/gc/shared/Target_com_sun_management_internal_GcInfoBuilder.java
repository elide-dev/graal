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

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.MemoryUsage;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.annotate.TargetElement;
import com.sun.management.GcInfo;

/**
 * Replaces the natives of the JDK's {@code GcInfoBuilder}, which call into HotSpot's
 * {@code jmm_GetGCExtAttributeInfo} and {@code jmm_GetLastGCStat}. Only the
 * {@link NativeGCGarbageCollectorMXBean}s create a {@code GcInfoBuilder}.
 */
@TargetClass(className = "com.sun.management.internal.GcInfoBuilder", onlyWith = UseNativeGC.class)
final class Target_com_sun_management_internal_GcInfoBuilder {
    @Alias
    @TargetElement(name = TargetElement.CONSTRUCTOR_NAME)
    native void constructor(GarbageCollectorMXBean gc, String[] poolNames);

    @Alias
    native GcInfo getLastGcInfo();

    /** Like HotSpot, there is one extension attribute: the number of GC threads. */
    @Substitute
    @SuppressWarnings({"unused", "static-method"})
    private int getNumGcExtAttributes(GarbageCollectorMXBean gc) {
        return 1;
    }

    @Substitute
    @SuppressWarnings({"unused", "static-method"})
    private void fillGcAttributeInfo(GarbageCollectorMXBean gc, int numAttributes, String[] attributeNames, char[] types, String[] descriptions) {
        if (numAttributes > 0) {
            attributeNames[0] = "GcThreadCount";
            types[0] = 'I';
            descriptions[0] = "Number of GC threads";
        }
    }

    @Substitute
    @SuppressWarnings("unused")
    private GcInfo getLastGcInfo0(GarbageCollectorMXBean gc, int numExtAtts, Object[] extAttValues, char[] extAttTypes, MemoryUsage[] before, MemoryUsage[] after) {
        return ((NativeGCGarbageCollectorMXBean) gc).getLastGcInfo(this, extAttValues, before, after);
    }
}

@TargetClass(value = GcInfo.class, onlyWith = UseNativeGC.class)
final class Target_com_sun_management_GcInfo {
    @Alias
    @TargetElement(name = TargetElement.CONSTRUCTOR_NAME)
    native void constructor(Target_com_sun_management_internal_GcInfoBuilder builder, long index, long startTime, long endTime, MemoryUsage[] muBeforeGc, MemoryUsage[] muAfterGc,
                    Object[] extAttributes);
}
