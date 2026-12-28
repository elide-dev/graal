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
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;

/** Keep primitive arrays reachable through the completion queue while their producers allocate. */
public class ShenandoahBufferHandoffTest {
    private static final int WORKERS = 4;
    private static final int SLOTS = 1024;

    private static final class Batch {
        private final byte[][] payloads = new byte[SLOTS][];
        private final long[] addresses = new long[SLOTS];
        private final WeakReference<byte[]> alias;

        Batch(int sequence) {
            try {
                for (int i = 0; i < SLOTS; i++) {
                    // Include an array that spans regions, as well as ordinary short arrays.
                    int length = i == 0 ? 2 * 1024 * 1024 : 512 + i;
                    byte[] payload = new byte[length];
                    payload[0] = (byte) sequence;
                    payload[length - 1] = (byte) i;
                    payloads[i] = payload;

                    int size = 128 << (i & 3);
                    Pointer buffer = UnmanagedMemory.malloc(size);
                    addresses[i] = buffer.rawValue();
                    buffer.writeInt(0, sequence);
                    buffer.writeInt(size - Integer.BYTES, i);
                }
                alias = new WeakReference<>(payloads[0]);
            } catch (Throwable t) {
                release();
                throw t;
            }
        }

        void verify(int sequence) {
            Assert.assertSame(payloads[0], alias.get());
            for (int i = 0; i < SLOTS; i++) {
                byte[] payload = payloads[i];
                Assert.assertEquals((byte) sequence, payload[0]);
                Assert.assertEquals((byte) i, payload[payload.length - 1]);
                Pointer buffer = WordFactory.pointer(addresses[i]);
                Assert.assertEquals(sequence, buffer.readInt(0));
                Assert.assertEquals(i, buffer.readInt((128 << (i & 3)) - Integer.BYTES));
            }
        }

        void release() {
            for (long address : addresses) {
                if (address != 0) {
                    UnmanagedMemory.free(WordFactory.pointer(address));
                }
            }
        }
    }

    @Test
    public void concurrentFirstAllocations() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.deferServiceThreads());
        if (!GCTestSupport.runInChild(getClass(), "concurrentFirstAllocations", "-Xmx64m")) {
            return;
        }

        // Race the first allocation-driven startup. Other mutators must leave enough space for
        // the two attaching daemons to name themselves and run their thread listeners.
        int lanes = 16;
        CyclicBarrier start = new CyclicBarrier(lanes);
        try (ExecutorService producers = Executors.newFixedThreadPool(lanes)) {
            List<Callable<byte[][]>> tasks = new ArrayList<>();
            for (int i = 0; i < lanes; i++) {
                tasks.add(() -> {
                    byte[][] live = new byte[32][];
                    start.await();
                    for (int sequence = 0; sequence < 1024; sequence++) {
                        byte[] bytes = new byte[8192 + (sequence & 255)];
                        bytes[0] = (byte) sequence;
                        live[sequence % live.length] = bytes;
                    }
                    return live;
                });
            }
            for (Future<byte[][]> result : producers.invokeAll(tasks)) {
                byte[][] live = result.get();
                for (int i = 0; i < live.length; i++) {
                    Assert.assertEquals((byte) (1024 - live.length + i), live[i][0]);
                }
            }
        }
    }

    @Test
    public void parallelEvacuation() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (!GCTestSupport.runInChild(getClass(), "parallelEvacuation", "-Xmx64m", "-XX:ParallelGCThreads=8", "-XX:ConcGCThreads=1", "-XX:+ShenandoahVerify")) {
            return;
        }

        GarbageCollectorMXBean cycles = ManagementFactory.getGarbageCollectorMXBeans().stream().filter(bean -> bean.getName().equals("Shenandoah Cycles")).findFirst().orElseThrow();
        long before = cycles.getCollectionCount();
        // Spread about 12 MiB of small payloads across partially live regions. Keep every fourth
        // buffer across all collections and replace the rest while the other producers allocate.
        int[][][] live = new int[8][8192][];
        for (int round = 1; round <= 4; round++) {
            int generation = round;
            CyclicBarrier start = new CyclicBarrier(live.length);
            GCTestSupport.runThreads(live.length, "producer", lane -> {
                start.await();
                for (int i = 0; i < live[lane].length; i++) {
                    if (generation == 1 || i % 4 != 0) {
                        int[] buffer = new int[32 + i % 32];
                        buffer[0] = lane * live[lane].length + i;
                        buffer[buffer.length - 1] = generation;
                        live[lane][i] = buffer;
                        GCTestSupport.allocateGarbage(1, 1024);
                    }
                }
            });
            System.gc();
            for (int lane = 0; lane < live.length; lane++) {
                for (int i = 0; i < live[lane].length; i++) {
                    int[] buffer = live[lane][i];
                    Assert.assertEquals(32 + i % 32, buffer.length);
                    Assert.assertEquals(lane * live[lane].length + i, buffer[0]);
                    Assert.assertEquals(i % 4 == 0 ? 1 : round, buffer[buffer.length - 1]);
                }
            }
        }
        Assert.assertTrue("Expected repeated collections under allocation pressure", cycles.getCollectionCount() >= before + 2);
    }

    @Test
    public void releaseOnConsumer() throws Exception {
        Assume.assumeTrue(SubstrateOptions.useShenandoahGC() && ShenandoahOptions.isAdaptiveSVM());
        if (!GCTestSupport.runInChild(getClass(), "releaseOnConsumer", "-Xmx128m", "-XX:ParallelGCThreads=4", "-XX:ConcGCThreads=1", "-XX:+ShenandoahVerify")) {
            return;
        }

        try (ExecutorService producers = Executors.newFixedThreadPool(WORKERS)) {
            for (int round = 0; round < 8; round++) {
                List<Callable<Batch>> tasks = new ArrayList<>();
                for (int i = 0; i < WORKERS; i++) {
                    int sequence = round * WORKERS + i;
                    tasks.add(() -> new Batch(sequence));
                }
                // Each future keeps the managed graph and native addresses live across collection.
                List<Future<Batch>> pending = producers.invokeAll(tasks);
                try {
                    System.gc();
                    for (int i = 0; i < WORKERS; i++) {
                        pending.get(i).get().verify(round * WORKERS + i);
                    }
                } finally {
                    for (Future<Batch> result : pending) {
                        if (result.state() == Future.State.SUCCESS) {
                            result.resultNow().release();
                        }
                    }
                }
            }
        }
    }
}
