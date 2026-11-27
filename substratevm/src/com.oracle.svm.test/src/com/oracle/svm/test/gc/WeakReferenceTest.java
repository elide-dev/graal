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

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.CyclicBarrier;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for weak references: references to image heap objects that were cleared while
 * many threads requested GCs, run-time referents that were never cleared, and get() of cleared
 * references during concurrent marking. The tests check the referents after explicit GCs.
 */
public class WeakReferenceTest {
    private static final long DURATION_MS = 1000;
    private static final int IMAGE_HEAP_REFERENTS = 64;

    static final class Referent {
        final int value;

        Referent(int value) {
            this.value = value;
        }
    }

    /** Initialized at image build time, so that the referents are in the image heap. */
    static final class ImageHeapReferents {
        static final Referent[] REFERENTS = new Referent[IMAGE_HEAP_REFERENTS];

        static {
            for (int i = 0; i < REFERENTS.length; i++) {
                REFERENTS[i] = new Referent(i);
            }
        }
    }

    /** Weak references to run-time objects are cleared once the objects are unreachable. */
    @Test
    public void runtimeReferentsAreCleared() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "runtimeReferentsAreCleared", "-Xmx64m")) {
            return;
        }
        @SuppressWarnings({"unchecked", "rawtypes"})
        WeakReference<byte[]>[] refs = new WeakReference[2000];
        for (int i = 0; i < refs.length; i++) {
            refs[i] = new WeakReference<>(new byte[1024]);
        }
        long end = deadline(30_000);
        int cleared = 0;
        while (cleared < refs.length && before(end)) {
            System.gc();
            cleared = 0;
            for (WeakReference<byte[]> ref : refs) {
                if (ref.get() == null) {
                    cleared++;
                }
            }
        }
        Assert.assertEquals("run-time weak references were not cleared", refs.length, cleared);
    }

    /** Weak references to image heap objects are never cleared, also not by concurrent GC requests. */
    @Test
    public void imageHeapReferentsAreNotCleared() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "imageHeapReferentsAreNotCleared", "-Xmx64m")) {
            return;
        }
        int threads = GCTestSupport.threads(8);
        CyclicBarrier start = new CyclicBarrier(threads);
        CyclicBarrier finish = new CyclicBarrier(threads);
        @SuppressWarnings({"unchecked", "rawtypes"})
        WeakReference<Referent>[] refs = new WeakReference[IMAGE_HEAP_REFERENTS];
        GCTestSupport.runThreads(threads, "gc-requester", index -> {
            for (int round = 0; round < IMAGE_HEAP_REFERENTS; round++) {
                if (index == 0) {
                    refs[round] = new WeakReference<>(ImageHeapReferents.REFERENTS[round], new ReferenceQueue<>());
                    ImageHeapReferents.REFERENTS[round] = null;
                }
                start.await();
                System.gc();
                finish.await();
                Referent referent = refs[round].get();
                Assert.assertNotNull("weak reference to an image heap object was cleared in round " + round, referent);
                Assert.assertEquals(round, referent.value);
            }
        });
    }

    /** get() of weak references that were cleared during concurrent marking. */
    @Test
    public void getOfClearedReferences() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "getOfClearedReferences", "-Xmx64m")) {
            return;
        }
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(GCTestSupport.threads(8), "getter", index -> {
            WeakReference<Object> weak = new WeakReference<>(new Referent(index));
            for (int i = 0; before(end); i++) {
                Object referent = weak.get();
                if (referent != null) {
                    Assert.assertEquals(index, ((Referent) referent).value);
                }
                if ((i & 255) == 0) {
                    weak = new WeakReference<>(new Referent(index));
                }
                GCTestSupport.allocateGarbage(1, 64 + (i & 511));
            }
        });
    }
}
