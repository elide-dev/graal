/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright Amazon.com Inc. or its affiliates. All Rights Reserved.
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
package com.oracle.svm.test.gc;

import static com.oracle.svm.test.gc.GCTestSupport.before;
import static com.oracle.svm.test.gc.GCTestSupport.deadline;

import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for objects that the GC corrupted while threads allocated concurrently: fresh
 * objects that were not zeroed, contents or identity hash codes that changed when objects moved, and
 * array copies across GCs. Threads allocate in a small heap while other threads request GCs.
 * The zero-init bug (the first field of slow-path allocations was not zeroed) only shows with
 * additional object header bytes, so also run these tests with
 * {@code mx native-unittest --build-args -H:AdditionalHeaderBytes=4 -- <tests>}.
 */
public class ObjectIntegrityTest {
    private static final long DURATION_MS = 1000;

    static final class Node {
        volatile Object a;
        volatile Object b;
        volatile int status;
        volatile long l;
        int x;
        int y;
    }

    /** Slow-path allocations must zero all fields (the first field was left uninitialized). */
    @Test
    public void freshObjectsAreZeroed() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "freshObjectsAreZeroed", "-Xmx64m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = startGCThread(stop);
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(4), "allocator", index -> {
            for (long it = 0; before(end); it++) {
                Node n = new Node();
                if (n.a != null || n.b != null || n.status != 0 || n.l != 0 || n.x != 0 || n.y != 0) {
                    Assert.fail("fresh object is not zeroed: status=" + n.status + " l=" + n.l + " x=" + n.x + " y=" + n.y);
                }
                long[] array = new long[9 + (int) (it % 23)];
                for (long value : array) {
                    Assert.assertEquals("fresh array is not zeroed", 0, value);
                }
                Object[] objects = new Object[3 + (int) (it % 17)];
                for (Object value : objects) {
                    Assert.assertNull("fresh object array is not zeroed", value);
                }
            }
        });
        stop.set(true);
        gc.join();
    }

    /** Objects keep their contents while the GC moves them, including humongous arrays. */
    @Test
    public void contentsSurviveGC() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "contentsSurviveGC", "-Xmx128m")) {
            return;
        }
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "allocator", index -> {
            SplittableRandom random = new SplittableRandom(index);
            Object[] live = new Object[64];
            int[] seeds = new int[live.length];
            for (int it = 0; before(end); it++) {
                int slot = random.nextInt(live.length);
                int seed = random.nextInt();
                int kind = it % 3;
                int length = (it & 1023) == 1023 ? 512 * 1024 : random.nextInt(1, 1024);
                live[slot] = kind == 0 ? filledBytes(length, seed) : kind == 1 ? filledLongs(length / 8 + 1, seed) : filledObjects(length / 32 + 1, seed);
                seeds[slot] = seed;
                if ((it & 255) == 0) {
                    for (int i = 0; i < live.length; i++) {
                        if (live[i] != null) {
                            check(live[i], seeds[i]);
                        }
                    }
                }
            }
        });
    }

    /** Identity hash codes must not change when the GC moves objects. */
    @Test
    public void identityHashCodesAreStable() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "identityHashCodesAreStable", "-Xmx64m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = startGCThread(stop);
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(4), "hasher", index -> {
            while (before(end)) {
                Object[] objects = new Object[128];
                int[] hashes = new int[objects.length];
                for (int k = 0; k < objects.length; k++) {
                    objects[k] = k % 3 == 0 ? new Object() : k % 3 == 1 ? new int[7 + k % 11] : new StringBuilder("x" + k);
                    hashes[k] = System.identityHashCode(objects[k]);
                }
                for (int round = 0; round < 8; round++) {
                    GCTestSupport.allocateGarbage(64, 4096);
                    for (int k = 0; k < objects.length; k++) {
                        Assert.assertEquals("identity hash code changed", hashes[k], System.identityHashCode(objects[k]));
                    }
                }
            }
        });
        stop.set(true);
        gc.join();
    }

    static final class SmallObject {
        final int intField;
        final Object objectField;

        SmallObject(int intField, Object objectField) {
            this.intField = intField;
            this.objectField = objectField;
        }
    }

    /** An object array copy between GCs must copy all references correctly. */
    @Test
    public void arrayCopyAcrossGC() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "arrayCopyAcrossGC", "-Xmx64m")) {
            return;
        }
        Object shared = new Object();
        for (int round = 0; round < 20; round++) {
            int length = 17 + round;
            SmallObject[] destination = smallObjects(length, round, shared);
            GCTestSupport.fullGC();
            SmallObject[] source = smallObjects(length, round + 1000, shared);
            System.arraycopy(source, 0, destination, 0, length);
            GCTestSupport.fullGC();
            for (int i = 0; i < length; i++) {
                Assert.assertSame("array copy lost an element", source[i], destination[i]);
                Assert.assertEquals(round + 1000 + i, destination[i].intField);
                Assert.assertSame(shared, destination[i].objectField);
            }
        }
    }

    private static SmallObject[] smallObjects(int length, int base, Object shared) {
        SmallObject[] result = new SmallObject[length];
        for (int i = 0; i < length; i++) {
            result[i] = new SmallObject(base + i, shared);
        }
        return result;
    }

    /**
     * Starts a thread that requests full GCs until {@code stop} is set. It pauses briefly between
     * GCs, because back-to-back stop-the-world GCs would starve the other threads.
     */
    static Thread startGCThread(AtomicBoolean stop) {
        Thread thread = new Thread(() -> {
            while (!stop.get()) {
                GCTestSupport.fullGC();
                GCTestSupport.pause();
            }
        }, "gc");
        thread.start();
        return thread;
    }

    private static byte[] filledBytes(int length, int seed) {
        byte[] result = new byte[length];
        for (int i = 0; i < length; i++) {
            result[i] = (byte) (seed + i);
        }
        return result;
    }

    private static long[] filledLongs(int length, int seed) {
        long[] result = new long[length];
        for (int i = 0; i < length; i++) {
            result[i] = seed * 31L + i;
        }
        return result;
    }

    private static Object[] filledObjects(int length, int seed) {
        Object[] result = new Object[length];
        for (int i = 0; i < length; i++) {
            result[i] = Integer.valueOf(seed + i);
        }
        return result;
    }

    private static void check(Object object, int seed) {
        if (object instanceof byte[] bytes) {
            for (int i = 0; i < bytes.length; i++) {
                Assert.assertEquals("byte array corrupted", (byte) (seed + i), bytes[i]);
            }
        } else if (object instanceof long[] longs) {
            for (int i = 0; i < longs.length; i++) {
                Assert.assertEquals("long array corrupted", seed * 31L + i, longs[i]);
            }
        } else {
            Object[] objects = (Object[]) object;
            for (int i = 0; i < objects.length; i++) {
                Assert.assertEquals("object array corrupted", Integer.valueOf(seed + i), objects[i]);
            }
        }
    }
}
