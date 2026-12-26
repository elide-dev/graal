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
package com.oracle.svm.test.junit.nativeimage.gc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;

/** Exercise contiguous region reuse with both retained and short-lived humongous objects. */
public class ShenandoahHumongousAllocationTest {
    // The array header pushes the allocation into a third 1 MiB region.
    private static final int PAYLOAD = 2 * 1024 * 1024;
    private static final int ALLOCATIONS = 384;

    @Test
    public void recycleHumongousRegions() throws Exception {
        Assume.assumeTrue("Shenandoah-specific", SubstrateOptions.useShenandoahGC());
        // Leave the heuristic unspecified so single-generation images exercise the default policy.
        if (GCTestSupport.runInChild(getClass(), "recycleHumongousRegions", "-Xms32m", "-Xmx256m")) {
            GarbageCollectorMXBean cycles = ManagementFactory.getGarbageCollectorMXBeans().stream().filter(bean -> bean.getName().equals("Shenandoah Cycles")).findFirst().orElseThrow();
            long before = cycles.getCollectionCount();
            byte[][] keep = new byte[4][];
            for (int i = 0; i < ALLOCATIONS; i++) {
                byte[] next = new byte[PAYLOAD];
                Arrays.fill(next, (byte) i);
                int slot = i % keep.length;
                if (keep[slot] != null) {
                    checkContents(keep[slot], i - keep.length);
                }
                keep[slot] = next;
            }
            for (int sequence = ALLOCATIONS - keep.length; sequence < ALLOCATIONS; sequence++) {
                checkContents(keep[sequence % keep.length], sequence);
            }
            Assert.assertTrue("Expected automatic collection under allocation pressure", cycles.getCollectionCount() > before);
        }
    }

    private static void checkContents(byte[] bytes, int sequence) {
        for (int offset = 0; offset < bytes.length; offset += 4096) {
            Assert.assertEquals((byte) sequence, bytes[offset]);
        }
        Assert.assertEquals((byte) sequence, bytes[bytes.length - 1]);
    }
}
