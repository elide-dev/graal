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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for references on thread stacks and in registers that the GC did not update or
 * keep alive when it moved objects: of running, parked and newly attached or detaching threads.
 * Threads hold private objects on their stacks while GCs run and then compare them with the copies
 * that are reachable from the heap.
 */
public class ThreadRootsTest {
    private static final int GCS = 10;
    private static final long DURATION_MS = 1000;

    static final class Canary {
        final int id;
        final long[] data;
        final Canary self;

        Canary(int id) {
            this.id = id;
            this.data = new long[8];
            for (int i = 0; i < data.length; i++) {
                data[i] = id * 31L + i;
            }
            this.self = this;
        }

        void check(int expectedId, Canary master) {
            Assert.assertSame("stale reference to canary " + expectedId, master, this);
            Assert.assertEquals(expectedId, id);
            Assert.assertSame("canary " + id + " has a stale self reference", this, self);
            for (int i = 0; i < data.length; i++) {
                Assert.assertEquals("canary " + id + " data corrupted", id * 31L + i, data[i]);
            }
        }
    }

    /** Runs GCS full GCs with some garbage in between, so that the GC moves the canaries. */
    private static void collect() {
        for (int i = 0; i < GCS; i++) {
            GCTestSupport.allocateGarbage(256, 1024);
            GCTestSupport.fullGC();
        }
    }

    private static volatile boolean go;
    private static volatile long sinkLong;

    /** A running thread uses a reference in a register across the safepoint polls of a hot loop. */
    @Test
    public void runningThreads() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "runningThreads", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        AtomicReferenceArray<Canary> master = new AtomicReferenceArray<>(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        go = false;
        Thread collector = new Thread(() -> {
            try {
                ready.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            collect();
            go = true;
        }, "collector");
        collector.start();
        GCTestSupport.runThreads(threads, "spinner", index -> {
            Canary mine = new Canary(index);
            master.set(index, mine);
            ready.countDown();
            long sum = 0;
            for (int spins = 1; !go; spins++) {
                sum += mine.data[(int) (sum & 7)] & 1;
                if ((spins & 1023) == 0) {
                    /* The loop alone reaches safepoints only after a long delay in this image. */
                    Thread.yield();
                }
            }
            sinkLong = sum;
            mine.check(index, master.get(index));
        });
        collector.join();
    }

    /** Parked threads hold references in many frames. */
    @Test
    public void parkedThreads() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "parkedThreads", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        AtomicReferenceArray<Canary> master = new AtomicReferenceArray<>(threads);
        CountDownLatch parked = new CountDownLatch(threads);
        AtomicBoolean release = new AtomicBoolean();
        Thread collector = new Thread(() -> {
            try {
                parked.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            collect();
            release.set(true);
        }, "collector");
        collector.start();
        GCTestSupport.runThreads(threads, "parker", index -> {
            Canary mine = new Canary(index);
            master.set(index, mine);
            parkDeep(32, mine, index, master, parked, release);
            mine.check(index, master.get(index));
        });
        collector.join();
    }

    private static void parkDeep(int depth, Canary canary, int index, AtomicReferenceArray<Canary> master, CountDownLatch parked, AtomicBoolean release) {
        Canary local = canary.self;
        if (depth > 0) {
            parkDeep(depth - 1, canary, index, master, parked, release);
        } else {
            parked.countDown();
            while (!release.get()) {
                LockSupport.parkNanos(1_000_000);
            }
        }
        canary.check(index, master.get(index));
        local.check(index, master.get(index));
    }

    /** Objects that are only reachable from the stack of a thread must survive GCs. */
    @Test
    public void stackOnlyObjects() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "stackOnlyObjects", "-Xmx64m")) {
            return;
        }
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "holder", index -> {
            for (int round = 0; before(end); round++) {
                long[] a = filled(index, round, 1);
                long[] b = filled(index, round, 2);
                Object[] c = {filled(index, round, 3), filled(index, round, 4)};
                GCTestSupport.allocateGarbage(512, 1024);
                if ((round & 7) == 0) {
                    GCTestSupport.fullGC();
                }
                check(a, index, round, 1);
                check(b, index, round, 2);
                check((long[]) c[0], index, round, 3);
                check((long[]) c[1], index, round, 4);
            }
        });
    }

    private static long[] filled(int thread, int round, int which) {
        long[] result = new long[16];
        for (int i = 0; i < result.length; i++) {
            result[i] = ((long) thread << 40) + ((long) round << 8) + which * 16 + i;
        }
        return result;
    }

    private static void check(long[] array, int thread, int round, int which) {
        for (int i = 0; i < array.length; i++) {
            Assert.assertEquals("stack-only object corrupted", ((long) thread << 40) + ((long) round << 8) + which * 16 + i, array[i]);
        }
    }

    /** {@link Thread#currentThread()} must return the current copy of the thread object. */
    @Test
    public void currentThread() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "currentThread", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        AtomicReferenceArray<Thread> master = new AtomicReferenceArray<>(threads);
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = ObjectIntegrityTest.startGCThread(stop);
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(threads, "current", index -> {
            master.set(index, Thread.currentThread());
            while (before(end)) {
                Assert.assertSame("Thread.currentThread() returned a stale copy", master.get(index), Thread.currentThread());
                GCTestSupport.allocateGarbage(1, 256);
            }
        });
        stop.set(true);
        gc.join();
    }

    /** Threads that attach while GCs run must see and use the current copies of new objects. */
    @Test
    public void attachingThreads() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "attachingThreads", "-Xmx64m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = ObjectIntegrityTest.startGCThread(stop);
        int threads = GCTestSupport.threads(8);
        AtomicReferenceArray<Canary> master = new AtomicReferenceArray<>(threads);
        long end = deadline(DURATION_MS);
        for (int wave = 0; wave == 0 || before(end); wave++) {
            GCTestSupport.runThreads(threads, "wave-" + wave, index -> {
                Canary mine = new Canary(index);
                master.set(index, mine);
                for (int k = 0; k < 20_000; k++) {
                    mine.data[k & 7] = index * 31L + (k & 7);
                    Canary current = master.get(index);
                    Assert.assertSame("new thread uses a stale copy", current, mine);
                    Assert.assertSame(mine, mine.self);
                }
                mine.check(index, master.get(index));
            });
        }
        stop.set(true);
        gc.join();
    }

    /** Parked threads keep their references while other threads attach and detach. */
    @Test
    public void detachingThreads() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "detachingThreads", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        AtomicReferenceArray<Canary> master = new AtomicReferenceArray<>(threads);
        CountDownLatch parked = new CountDownLatch(threads);
        AtomicBoolean release = new AtomicBoolean();
        Thread churner = new Thread(() -> {
            try {
                parked.await();
                long end = deadline(DURATION_MS);
                for (int i = 0; before(end); i++) {
                    Thread t = new Thread(() -> GCTestSupport.allocateGarbage(16, 1024));
                    t.start();
                    t.join();
                    if ((i & 15) == 0) {
                        GCTestSupport.fullGC();
                    }
                }
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            } finally {
                release.set(true);
            }
        }, "churner");
        churner.start();
        GCTestSupport.runThreads(threads, "parker", index -> {
            Canary mine = new Canary(index);
            master.set(index, mine);
            parkDeep(4, mine, index, master, parked, release);
            mine.check(index, master.get(index));
        });
        churner.join();
    }
}
