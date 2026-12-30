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
package com.oracle.svm.test.junit.nativeimage;

import static org.junit.Assert.assertTrue;

import java.text.DecimalFormat;

import org.junit.Test;

import com.oracle.svm.core.allocationprofile.AllocationSite;
import com.oracle.svm.core.log.StringBuilderLog;
import com.oracle.svm.test.api.NativeImageBuildArgs;

@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+AllocationProfiling",
                "-R:AllocationProfilingThreshold=100",
                "-H:-UnlockExperimentalVMOptions"
})
public class AllocationProfilingTest {
    private static final int ALLOCATIONS = 37;
    private static volatile Object sink;

    private static final class Item {
    }

    /** The only writers of the reported count and size are allocation snippets. */
    @Test
    public void reportsInstanceAndArrayAllocations() {
        for (int i = 0; i < ALLOCATIONS; i++) {
            sink = new Item();
            sink = new Item[3 + (i & 1)];
        }

        StringBuilderLog log = new StringBuilderLog();
        AllocationSite.dumpProfilingResults(log);
        String report = log.getResult();
        String count = new DecimalFormat("###,###,###,###").format(ALLOCATIONS);
        // The threshold also excludes entries whose size was incorrectly folded to zero.
        for (Class<?> type : new Class<?>[]{Item.class, Item[].class}) {
            assertTrue("Missing allocation counts for " + type.getTypeName(), report.contains(";" + type.getTypeName() + ";" + count + ";"));
        }
    }
}
