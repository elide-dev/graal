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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.oracle.svm.shared.NeverInline;

public class RuntimeCallsTest {
    @Test
    public void overlappingPrimitiveCopies() {
        checkCopy(2, 7, 257);
        checkCopy(8, 1, 263);
    }

    @NeverInline("Keep offsets and length dynamic for both disjoint and overlapping copies.")
    private static void checkCopy(int from, int to, int length) {
        int[] values = new int[272];
        for (int i = 0; i < values.length; i++) {
            values[i] = 0x12340000 + i;
        }
        int[] range = Arrays.copyOfRange(values, from, from + length);
        System.arraycopy(values, from, values, to, length);
        for (int i = 0; i < length; i++) {
            assertEquals(0x12340000 + from + i, range[i]);
        }
        for (int i = 0; i < values.length; i++) {
            int source = i >= to && i < to + length ? from + i - to : i;
            assertEquals(0x12340000 + source, values[i]);
        }
    }

    @Test
    public void failedArrayStoreCopiesOnlyCompatiblePrefix() {
        Object[] source = {"first", 42, "last"};
        String[] target = {"a", "b", "c"};
        assertThrows(ArrayStoreException.class, () -> System.arraycopy(source, 0, target, 0, source.length));
        assertArrayEquals(new String[]{"first", "b", "c"}, target);
    }

    private static class Payload implements Cloneable {
        Object reference = new Object();
        long value = 0x1122334455667788L;

        @Override
        @NeverInline("Keep the receiver polymorphic so cloning uses its runtime layout.")
        public Payload clone() throws CloneNotSupportedException {
            return (Payload) super.clone();
        }
    }

    private static final class ExtendedPayload extends Payload {
        Object extra = new Object();
    }

    @Test
    public void clonePreservesReferencesAndPrimitiveFields() throws CloneNotSupportedException {
        for (Payload original : new Payload[]{new Payload(), new ExtendedPayload()}) {
            Payload copy = original.clone();
            assertNotSame(original, copy);
            assertSame(original.getClass(), copy.getClass());
            assertSame(original.reference, copy.reference);
            assertEquals(original.value, copy.value);
            if (original instanceof ExtendedPayload extended) {
                assertSame(extended.extra, ((ExtendedPayload) copy).extra);
            }
        }
    }

    @NeverInline("Keep the dimensions of the multianewarray instruction dynamic.")
    private static int[][][] allocate(int planes, int rows, int columns) {
        return new int[planes][rows][columns];
    }

    @Test
    public void multiArrayUsesEveryDimension() {
        int[][][] array = allocate(2, 3, 5);
        assertEquals(2, array.length);
        assertEquals(3, array[1].length);
        assertEquals(5, array[1][2].length);
        array[1][2][4] = 42;
        assertEquals(0, array[0][2][4]);
        assertEquals(0, array[1][1][4]);
        assertEquals(0, allocate(2, 0, 5)[1].length);
        assertThrows(NegativeArraySizeException.class, () -> allocate(1, -1, 3));
    }

    @NeverInline(NeverInline.CALLER_CATCHES_IMPLICIT_EXCEPTIONS)
    private static int readElement(int[] array, int index) {
        return array[index];
    }

    @Test
    public void implicitExceptionStartsAtFaultingMethod() {
        int[] values = {42};
        assertEquals(42, readElement(values, 0));
        ArrayIndexOutOfBoundsException exception = assertThrows(ArrayIndexOutOfBoundsException.class, () -> readElement(values, 1));
        StackTraceElement[] trace = exception.getStackTrace();
        assertTrue(trace.length > 0);
        assertEquals(RuntimeCallsTest.class.getName(), trace[0].getClassName());
        assertEquals("readElement", trace[0].getMethodName());
    }

    @Test
    public void waitRestoresRecursiveOwnership() throws InterruptedException {
        checkMonitor(Thread.ofPlatform().daemon());
        checkMonitor(Thread.ofVirtual());
    }

    private static void checkMonitor(Thread.Builder builder) throws InterruptedException {
        boolean[] signalled = {false};
        Thread notifier;
        synchronized (signalled) {
            notifier = builder.start(() -> {
                synchronized (signalled) {
                    signalled[0] = Thread.holdsLock(signalled);
                    signalled.notifyAll();
                }
            });
            awaitSignal(signalled);
            assertTrue(Thread.holdsLock(signalled));
        }
        assertFalse(Thread.holdsLock(signalled));
        notifier.join(10_000);
        assertFalse(notifier.isAlive());
    }

    @NeverInline("Keep the recursive monitor entry distinct from the outer one.")
    private static void awaitSignal(boolean[] signalled) throws InterruptedException {
        synchronized (signalled) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!signalled[0]) {
                long remaining = deadline - System.nanoTime();
                assertTrue("Notifier did not acquire the released monitor", remaining > 0);
                TimeUnit.NANOSECONDS.timedWait(signalled, remaining);
            }
            assertTrue(Thread.holdsLock(signalled));
        }
    }
}
