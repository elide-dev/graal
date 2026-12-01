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
package com.oracle.svm.test.junit.nativeimage.continuations;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.Test;

/**
 * Many virtual threads that allocate and yield, so that GCs run while their frames are frozen into
 * and thawed out of the heap. With a concurrent, moving GC (Shenandoah), a frame that comes back
 * with a stale reference (to an evacuated object's old copy) or with a corrupted null fails the
 * checks below or crashes. Covers the barriers on freezing and thawing.
 */
public class VirtualThreadGCStressTest {
    private static final int THREADS = 2000;
    private static final int ITERATIONS = 200;
    private static final int ROUNDS = 5;

    static volatile Object sink;
    /** Never written: read into a local so that the compiler keeps a null in the frame. */
    static volatile Object alwaysNull;

    /** Mutated after every yield, so an evacuated copy that a stale reference points to is outdated. */
    static final class Counter {
        int value;
    }

    @Test
    public void yieldWhileAllocating() throws InterruptedException {
        AtomicInteger failures = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        /*
         * Keep GCs running regardless of the heap size, so that frames are frozen and thawed while
         * a cycle is in progress (with Shenandoah, System.gc() starts a concurrent cycle). Pause
         * briefly between GCs: with a stop-the-world GC, back-to-back System.gc() calls can keep
         * re-entering the safepoint before the carrier threads get to run, so the test never ends.
         */
        Thread gcThread = Thread.ofPlatform().daemon().start(() -> {
            while (!done.get()) {
                System.gc();
                LockSupport.parkNanos(1_000_000);
            }
        });
        try {
            for (int round = 0; round < ROUNDS; round++) {
                List<Thread> threads = new ArrayList<>(THREADS);
                for (int i = 0; i < THREADS; i++) {
                    threads.add(Thread.ofVirtual().start(() -> run(failures)));
                }
                for (Thread t : threads) {
                    t.join();
                }
            }
        } finally {
            done.set(true);
            gcThread.join();
        }
        assertEquals("virtual threads saw stale or corrupted frame references", 0, failures.get());
    }

    private static void run(AtomicInteger failures) {
        Counter counter = new Counter();
        int[] keep = new int[16];
        Object nothing = alwaysNull;
        for (int k = 0; k < ITERATIONS; k++) {
            sink = new byte[256 + (k & 63)];
            if ((k & 3) == 0) {
                Thread.yield();
            } else {
                LockSupport.parkNanos(1000);
            }
            if (counter.value != k || keep.length != 16 || nothing != null) {
                failures.incrementAndGet();
                return;
            }
            counter.value++;
        }
    }
}
