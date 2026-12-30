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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

import java.util.concurrent.FutureTask;

import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.type.CIntPointer;
import org.junit.Test;

public class StackValueTest {
    @Test
    public void distinctCallSitesHaveIndependentSlots() {
        CIntPointer first = StackValue.get(Integer.BYTES);
        CIntPointer second = StackValue.get(Integer.BYTES);
        assertNotEquals(first.rawValue(), second.rawValue());
        first.write(17);
        second.write(42);
        assertEquals(17, first.read());
        assertEquals(42, second.read());
    }

    @Test
    public void loopIterationsReuseOneSlot() {
        long address = 0;
        for (int i = 0; i < 8; i++) {
            CIntPointer slot = StackValue.get(Integer.BYTES);
            if (i == 0) {
                address = slot.rawValue();
            } else {
                assertEquals(address, slot.rawValue());
            }
        }
    }

    @Test
    public void recursiveCallsHaveIndependentSlots() {
        checkRecursiveSlots(4);
    }

    private static void checkRecursiveSlots(int depth) {
        CIntPointer slot = StackValue.get(Integer.BYTES);
        slot.write(depth);
        if (depth > 0) {
            checkRecursiveSlots(depth - 1);
        }
        assertEquals(depth, slot.read());
    }

    @Test
    public void virtualThreadCanCatchStackAllocationAtCallSite() throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> {
            try {
                CIntPointer slot = StackValue.get(Integer.BYTES);
                slot.write(42);
                throw new AssertionError("Virtual thread allocated a stack slot");
            } catch (IllegalThreadStateException expected) {
                return null;
            }
        });
        Thread.startVirtualThread(check);
        check.get();
    }

    private static int roundTrip(int value) {
        CIntPointer slot = StackValue.get(Integer.BYTES);
        slot.write(value);
        return slot.read();
    }

    @Test
    public void callerCanCatchStackAllocation() throws Exception {
        assertEquals(42, roundTrip(42));
        FutureTask<Void> check = new FutureTask<>(() -> {
            try {
                throw new AssertionError("Virtual thread used a stack slot with value " + roundTrip(17));
            } catch (IllegalThreadStateException expected) {
                return null;
            }
        });
        Thread.startVirtualThread(check);
        check.get();
    }

    @Test
    public void virtualThreadRejectsStackAllocation() throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> assertThrows(IllegalThreadStateException.class, () -> StackValue.get(Integer.BYTES)), null);
        Thread.startVirtualThread(check);
        check.get();
    }
}
