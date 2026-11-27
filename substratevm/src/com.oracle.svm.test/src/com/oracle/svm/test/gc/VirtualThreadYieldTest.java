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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.shared.NeverInline;

/**
 * Regression test for GC barriers that corrupted the frames of virtual threads when they were frozen
 * into the heap (a raw 0 for null references in uncompressed frame slots). Virtual threads keep
 * objects and nulls in their frames, yield while the GC runs, and check them after every resume.
 */
public class VirtualThreadYieldTest {
    static final class Payload {
        final long id;
        final long[] data;

        Payload(long id) {
            this.id = id;
            this.data = new long[16];
            for (int i = 0; i < data.length; i++) {
                data[i] = id * 31 + i;
            }
        }

        void check(long expectedId) {
            Assert.assertEquals("payload id changed", expectedId, id);
            for (int i = 0; i < data.length; i++) {
                Assert.assertEquals("payload " + id + " corrupted", id * 31 + i, data[i]);
            }
        }
    }

    /** Always null, but the compiler cannot know that. */
    private static volatile Object alwaysNull;
    private static volatile Object sink;

    /** Many shallow virtual threads (Shenandoah applies the barriers while it has forwarded objects). */
    @Test
    public void manyShallowVirtualThreads() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "manyShallowVirtualThreads", "-Xmx128m")) {
            run(32, 300, 3);
        }
    }

    /** Few deep virtual threads (G1 applies the barriers to humongous stack chunks). */
    @Test
    public void deepVirtualThreads() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "deepVirtualThreads", "-Xmx128m")) {
            run(2, 10, 4000);
        }
    }

    private static void run(int threads, int iterations, int depth) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> started = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            long base = t * 1_000_000L;
            started.add(Thread.ofVirtual().name("vt-" + t).start(() -> {
                try {
                    work(base, iterations, depth);
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            }));
        }
        /* Keep allocating on the platform thread so that the GC keeps running. */
        while (started.stream().anyMatch(Thread::isAlive) && failure.get() == null) {
            GCTestSupport.allocateGarbage(1000, 256);
            Thread.sleep(1);
        }
        for (Thread t : started) {
            t.join();
        }
        GCTestSupport.rethrow(failure.get());
    }

    private static void work(long base, int iterations, int depth) {
        Payload a = new Payload(base);
        Payload b = new Payload(base + 1);
        for (int i = 0; i < iterations; i++) {
            Payload c = new Payload(base + 2 + i);
            nested(a, b, c, base, i, depth);
            a.check(base);
            b.check(base + 1);
            c.check(base + 2 + i);
            sink = new Object[8];
        }
    }

    /** Keeps non-null and null references in many frames across a yield. */
    private static void nested(Payload a, Payload b, Payload c, long base, int i, int depth) {
        Object nullRef = alwaysNull;
        Payload local = new Payload(-base - i - depth);
        if (depth > 0) {
            nested(a, b, c, base, i, depth - 1);
        } else if ((i & 1) == 0) {
            LockSupport.parkNanos(1);
        } else {
            Thread.yield();
        }
        checkNull(nullRef, depth);
        local.check(-base - i - depth);
        a.check(base);
        b.check(base + 1);
        c.check(base + 2 + i);
    }

    @NeverInline("Keeps the reference in uncompressed form across the yield.")
    private static void checkNull(Object o, int depth) {
        Assert.assertNull("null reference in a frame at depth " + depth + " became non-null after thaw", o);
    }
}
