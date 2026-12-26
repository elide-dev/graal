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

package com.oracle.svm.test.junit.nativeimage.foreign;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

import org.graalvm.nativeimage.ImageInfo;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.core.heap.Heap;

public class ValueLayoutFoldingTest {
    private static final class Layouts {
        static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
        static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT.withByteAlignment(1).withOrder(ByteOrder.BIG_ENDIAN);
        static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN).withByteAlignment(1);
        static final boolean INITIALIZED_AT_RUN_TIME = ImageInfo.inImageRuntimeCode();
    }

    @Test
    public void testLayoutConstants() {
        assertTrue(Layouts.INITIALIZED_AT_RUN_TIME);
        if (SubstrateOptions.isForeignAPIEnabled()) {
            /* A successful read alone would also pass with the generic method handle fallback. */
            assertTrue(Heap.getHeap().isInImageHeap(Layouts.SHORT));
            assertTrue(Heap.getHeap().isInImageHeap(Layouts.INT));
            assertTrue(Heap.getHeap().isInImageHeap(Layouts.LONG));
        }

        MemorySegment heap = MemorySegment.ofArray(new byte[9]);
        checkAccess(heap);
        MemorySegment nativeSegment;
        try (Arena arena = Arena.ofConfined()) {
            nativeSegment = arena.allocate(9, 8);
            checkAccess(nativeSegment);
        }
        assertThrows(IllegalStateException.class, () -> nativeSegment.get(Layouts.INT, 1));
    }

    private static void checkAccess(MemorySegment segment) {
        segment.set(Layouts.LONG, 1, 0x0102030405060708L);
        assertEquals(0x0708, segment.get(Layouts.SHORT, 1));
        assertEquals(0x08070605, segment.asReadOnly().get(Layouts.INT, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> segment.get(Layouts.LONG, 2));
        assertThrows(IllegalArgumentException.class, () -> segment.asReadOnly().set(Layouts.INT, 1, 0));
    }

    @Test
    public void testInvalidLayoutArguments() {
        assertThrows(IllegalArgumentException.class, () -> ValueLayout.JAVA_INT.withByteAlignment(3));
        assertThrows(NullPointerException.class, () -> ValueLayout.JAVA_INT.withOrder(null));
    }
}
