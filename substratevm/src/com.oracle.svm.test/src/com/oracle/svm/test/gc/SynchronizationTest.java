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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for hangs and crashes of synchronization primitives while many threads request
 * GCs: lost wakeups in locks, conditions and barriers, and monitors on objects that the GC moves.
 * In every round, all threads meet, request a GC and meet again; a hang fails the child process.
 */
public class SynchronizationTest {
    private static final int ROUNDS = 10;
    private static final long DURATION_MS = 1000;

    interface Barrier {
        void await() throws Exception;
    }

    /** Runs {@link #ROUNDS} rounds in which all threads meet, request a GC and meet again. */
    private static void gcRounds(int threads, Barrier barrier) throws Exception {
        GCTestSupport.runThreads(threads, "gc-worker", index -> {
            for (int round = 0; round < ROUNDS; round++) {
                barrier.await();
                GCTestSupport.allocateGarbage(16, 128);
                GCTestSupport.fullGC();
                barrier.await();
            }
        });
    }

    /** All threads requesting a GC at once and waiting at a {@link CyclicBarrier} (AQS-based). */
    @Test
    public void cyclicBarrier() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "cyclicBarrier", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(16);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        gcRounds(threads, barrier::await);
    }

    static final class ConditionBarrier implements Barrier {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition condition = lock.newCondition();
        private final int parties;
        private int waiting;
        private int generation;

        ConditionBarrier(int parties) {
            this.parties = parties;
        }

        @Override
        public void await() throws InterruptedException {
            lock.lock();
            try {
                int current = generation;
                if (++waiting == parties) {
                    waiting = 0;
                    generation++;
                    condition.signalAll();
                } else {
                    while (current == generation) {
                        condition.await();
                    }
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** The same with a barrier built from {@link ReentrantLock} and {@link Condition}. */
    @Test
    public void conditionBarrier() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "conditionBarrier", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(16);
        gcRounds(threads, new ConditionBarrier(threads));
    }

    static final class MonitorBarrier implements Barrier {
        private final int parties;
        private int waiting;
        private int generation;

        MonitorBarrier(int parties) {
            this.parties = parties;
        }

        @Override
        public synchronized void await() throws InterruptedException {
            int current = generation;
            if (++waiting == parties) {
                waiting = 0;
                generation++;
                notifyAll();
            } else {
                while (current == generation) {
                    wait();
                }
            }
        }
    }

    /** The same with a barrier built from a monitor and {@code wait/notifyAll}. */
    @Test
    public void monitorBarrier() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "monitorBarrier", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(16);
        gcRounds(threads, new MonitorBarrier(threads));
    }

    static final class ParkBarrier implements Barrier {
        private final int parties;
        private final AtomicInteger arrived = new AtomicInteger();
        private final AtomicInteger generation = new AtomicInteger();
        private final AtomicReferenceArray<Thread> waiters;

        ParkBarrier(int parties) {
            this.parties = parties;
            this.waiters = new AtomicReferenceArray<>(parties);
        }

        @Override
        public void await() {
            int current = generation.get();
            int index = arrived.getAndIncrement();
            if (index == parties - 1) {
                Thread[] wake = new Thread[parties - 1];
                for (int i = 0; i < wake.length; i++) {
                    while (waiters.get(i) == null) {
                        Thread.onSpinWait();
                    }
                    wake[i] = waiters.getAndSet(i, null);
                }
                arrived.set(0);
                generation.incrementAndGet();
                for (Thread waiter : wake) {
                    LockSupport.unpark(waiter);
                }
            } else {
                waiters.set(index, Thread.currentThread());
                while (generation.get() == current) {
                    LockSupport.park(this);
                }
            }
        }
    }

    /** The same with a barrier built from an atomic counter and {@code park/unpark}. */
    @Test
    public void parkBarrier() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "parkBarrier", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(16);
        gcRounds(threads, new ParkBarrier(threads));
    }

    /** A queue lock (CLH/MCS style) like the AQS queue: a node per acquisition, linked via getAndSet. */
    static final class QueueLock {
        static final class QNode {
            volatile Thread owner;
            volatile QNode next;
            volatile boolean released;
        }

        private final AtomicReference<QNode> tail = new AtomicReference<>();
        private QNode current;

        void lock() {
            QNode me = new QNode();
            me.owner = Thread.currentThread();
            QNode pred = tail.getAndSet(me);
            if (pred != null) {
                pred.next = me;
                while (!pred.released) {
                    LockSupport.parkNanos(this, TimeUnit.MILLISECONDS.toNanos(100));
                }
            }
            current = me;
        }

        void unlock() {
            QNode me = current;
            me.released = true;
            QNode next = me.next;
            if (next == null) {
                if (tail.compareAndSet(me, null)) {
                    return;
                }
                while ((next = me.next) == null) {
                    Thread.onSpinWait();
                }
            }
            LockSupport.unpark(next.owner);
        }
    }

    /** Allocations inside the critical section of a queue lock; the lock must stay exclusive. */
    @Test
    public void queueLockWithAllocations() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "queueLockWithAllocations", "-Xmx64m")) {
            return;
        }
        QueueLock lock = new QueueLock();
        AtomicInteger owners = new AtomicInteger();
        long[] counter = new long[1];
        AtomicLong acquisitions = new AtomicLong();
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(16), "locker", index -> {
            while (before(end)) {
                lock.lock();
                try {
                    Assert.assertEquals("two threads hold the lock", 1, owners.incrementAndGet());
                    GCTestSupport.allocateGarbage(64, 128);
                    counter[0]++;
                    owners.decrementAndGet();
                } finally {
                    lock.unlock();
                }
                acquisitions.incrementAndGet();
                if ((index & 3) == 0) {
                    GCTestSupport.fullGC();
                }
            }
        });
        Assert.assertEquals("lost updates under the lock", acquisitions.get(), counter[0]);
    }

    /** Pairs of threads that alternate with {@code park/unpark} must not lose a wakeup. */
    @Test
    public void parkUnparkPingPong() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "parkUnparkPingPong", "-Xmx64m")) {
            return;
        }
        int pairs = GCTestSupport.threads(8);
        AtomicLong[] progress = new AtomicLong[pairs];
        Thread[][] threads = new Thread[pairs][2];
        AtomicBoolean stop = new AtomicBoolean();
        for (int p = 0; p < pairs; p++) {
            int pair = p;
            progress[p] = new AtomicLong();
            for (int s = 0; s < 2; s++) {
                int side = s;
                threads[p][s] = new Thread(() -> {
                    while (!stop.get()) {
                        while (!stop.get() && (progress[pair].get() & 1) != side) {
                            LockSupport.park();
                        }
                        progress[pair].incrementAndGet();
                        LockSupport.unpark(threads[pair][1 - side]);
                    }
                }, "pair-" + p + "-" + s);
            }
        }
        for (Thread[] pair : threads) {
            pair[0].start();
            pair[1].start();
        }
        long[] last = new long[pairs];
        for (int round = 0; round < ROUNDS; round++) {
            GCTestSupport.fullGC();
            for (int p = 0; p < pairs; p++) {
                long stalled = deadline(5_000);
                while (progress[p].get() == last[p] && before(stalled)) {
                    Thread.sleep(1);
                }
                Assert.assertNotEquals("pair " + p + " stalled (lost unpark)", last[p], progress[p].get());
                last[p] = progress[p].get();
            }
        }
        stop.set(true);
        for (Thread[] pair : threads) {
            for (Thread thread : pair) {
                LockSupport.unpark(thread);
                thread.join();
            }
        }
    }

    static final class Value {
        final Object previous;
        final long id;

        Value(Object previous, long id) {
            this.previous = previous;
            this.id = id;
        }
    }

    /** {@link ConcurrentHashMap} locks its bins with monitors on nodes that the GC moves. */
    @Test
    public void concurrentHashMap() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "concurrentHashMap", "-Xmx64m")) {
            return;
        }
        ConcurrentHashMap<Integer, Object> shared = new ConcurrentHashMap<>();
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "map", index -> {
            AtomicReference<Object> ref = new AtomicReference<>(new Value(null, 0));
            ConcurrentHashMap<Integer, Object> local = new ConcurrentHashMap<>();
            for (long i = 0; before(end); i++) {
                Object old = ref.get();
                /* Keep chains short, so that the live set stays small. */
                Value value = new Value(((Value) old).previous == null ? old : null, i);
                ref.compareAndSet(old, value);
                int key = (int) ((i * 31 + index) & 0x3fff);
                shared.put(key, value);
                local.put(key, value);
                Assert.assertSame("lost map update", value, local.get(key));
                if ((i & 0x1ff) == 0) {
                    shared.remove((int) (((i - 1024) * 31 + index) & 0x3fff));
                    local.clear();
                }
            }
        });
    }
}
