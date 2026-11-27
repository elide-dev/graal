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

import java.util.BitSet;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for atomic reference operations racing concurrent GCs: missing SATB barriers on
 * CAS (lost old values), CAS against stale copies, null CAS values, and a miscompiled getAndSet.
 * Threads update shared atomics in a small heap while the GC runs, and then check the results.
 */
public class AtomicReferenceTest {
    private static final long DURATION_MS = 1000;

    static final class Node {
        final int id;
        final byte[] data;
        Node next;

        Node(int id, Node next) {
            this.id = id;
            this.next = next;
            this.data = new byte[1 + (id & 63)];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) (id + i);
            }
        }

        void check() {
            Assert.assertEquals("node data has wrong length", 1 + (id & 63), data.length);
            for (int i = 0; i < data.length; i++) {
                Assert.assertEquals("node data corrupted", (byte) (id + i), data[i]);
            }
        }
    }

    /** The value that a CAS replaces must stay alive (the SATB barrier must record it). */
    @Test
    public void compareAndSetKeepsReplacedValueAlive() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "compareAndSetKeepsReplacedValueAlive", "-Xmx64m")) {
            return;
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        AtomicReference<Node>[] refs = new AtomicReference[1024];
        for (int i = 0; i < refs.length; i++) {
            refs[i] = new AtomicReference<>(new Node(i, null));
        }
        AtomicInteger ids = new AtomicInteger(refs.length);
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "cas", index -> {
            SplittableRandom random = new SplittableRandom(index);
            Node[] kept = new Node[4096];
            for (int it = 0; before(end); it++) {
                AtomicReference<Node> ref = refs[random.nextInt(refs.length)];
                Node current = ref.get();
                Node fresh = new Node(ids.incrementAndGet(), null);
                if (ref.compareAndSet(current, fresh)) {
                    kept[random.nextInt(kept.length)] = current;
                }
                if ((it & 4095) == 0) {
                    for (Node node : kept) {
                        if (node != null) {
                            node.check();
                        }
                    }
                }
            }
        });
    }

    /** Concurrent CAS pushes onto a lock-free stack must neither lose nor duplicate nodes. */
    @Test
    public void treiberStack() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "treiberStack", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        int pushes = 2_000;
        AtomicReference<Node> top = new AtomicReference<>();
        GCTestSupport.runThreads(threads, "push", index -> {
            for (int i = 0; i < pushes; i++) {
                Node node = new Node(index * pushes + i, null);
                Node old;
                do {
                    old = top.get();
                    node.next = old;
                } while (!top.compareAndSet(old, node));
                GCTestSupport.allocateGarbage(4, 512);
            }
        });
        BitSet seen = new BitSet();
        int count = 0;
        for (Node node = top.get(); node != null; node = node.next) {
            node.check();
            Assert.assertFalse("node pushed twice: " + node.id, seen.get(node.id));
            seen.set(node.id);
            count++;
        }
        Assert.assertEquals("lost pushes", threads * pushes, count);
    }

    /** Every value that getAndSet installs must be returned by exactly one later getAndSet. */
    @Test
    public void getAndSetChain() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "getAndSetChain", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        int swaps = 10_000;
        AtomicReference<Node> tail = new AtomicReference<>();
        int[][] predecessors = new int[threads][swaps];
        GCTestSupport.runThreads(threads, "swap", index -> {
            for (int i = 0; i < swaps; i++) {
                Node pred = tail.getAndSet(new Node(1 + index * swaps + i, null));
                predecessors[index][i] = pred == null ? 0 : pred.id;
                GCTestSupport.allocateGarbage(4, 512);
            }
        });
        BitSet seen = new BitSet();
        for (int[] ids : predecessors) {
            for (int id : ids) {
                Assert.assertFalse("getAndSet returned a value twice: " + id, seen.get(id));
                seen.set(id);
            }
        }
        seen.set(tail.get().id);
        Assert.assertEquals("getAndSet lost values", threads * swaps + 1, seen.cardinality());
    }

    /** getAndSet and compareAndExchange on the same field must return the expected witnesses. */
    @Test
    public void getAndSetAndCompareAndExchange() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "getAndSetAndCompareAndExchange", "-Xmx64m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread gc = ObjectIntegrityTest.startGCThread(stop);
        AtomicReference<Object> ref = new AtomicReference<>(new Object());
        Object current = new Object();
        long end = deadline(DURATION_MS);
        for (int i = 0; i < 1_000_000 && before(end); i++) {
            Object previous = ref.getAndSet(current);
            Object witness = ref.compareAndExchange(current, previous);
            Assert.assertSame("compareAndExchange returned the wrong witness", current, witness);
            Assert.assertSame("compareAndExchange did not install the new value", previous, ref.get());
            current = previous;
            if ((i & 1023) == 0) {
                GCTestSupport.allocateGarbage(8, 1024);
            }
        }
        stop.set(true);
        gc.join();
    }

    /** CAS with null expected or new values, which the SATB barrier must handle as null. */
    @Test
    public void compareAndSetWithNull() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "compareAndSetWithNull", "-Xmx64m")) {
            return;
        }
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "cas", index -> {
            AtomicReference<Object> ref = new AtomicReference<>();
            SplittableRandom random = new SplittableRandom(index);
            while (before(end)) {
                Object value = new byte[64];
                Assert.assertTrue("CAS from null failed", ref.compareAndSet(null, value));
                Assert.assertTrue("CAS to null failed", ref.compareAndSet(value, null));
                Assert.assertNull(ref.get());
                GCTestSupport.allocateGarbage(1, random.nextInt(64, 576));
            }
        });
    }

    /** CAS on array elements: a successful CAS must be visible and must not be lost. */
    @Test
    public void arrayElementCompareAndSet() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "arrayElementCompareAndSet", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        int slots = 16;
        AtomicReferenceArray<Node> array = new AtomicReferenceArray<>(slots);
        AtomicInteger[] successes = new AtomicInteger[slots];
        for (int i = 0; i < slots; i++) {
            successes[i] = new AtomicInteger();
        }
        AtomicInteger ids = new AtomicInteger();
        GCTestSupport.runThreads(threads, "cas", index -> {
            SplittableRandom random = new SplittableRandom(index);
            for (int i = 0; i < 2_000; i++) {
                int slot = random.nextInt(slots);
                Node loaded = array.get(slot);
                Node fresh = new Node(ids.incrementAndGet(), loaded);
                if (array.compareAndSet(slot, loaded, fresh)) {
                    successes[slot].incrementAndGet();
                }
                GCTestSupport.allocateGarbage(2, 512);
            }
        });
        for (int slot = 0; slot < slots; slot++) {
            int length = 0;
            for (Node node = array.get(slot); node != null; node = node.next) {
                node.check();
                length++;
            }
            Assert.assertEquals("successful CAS was lost in slot " + slot, successes[slot].get(), length);
        }
    }
}
