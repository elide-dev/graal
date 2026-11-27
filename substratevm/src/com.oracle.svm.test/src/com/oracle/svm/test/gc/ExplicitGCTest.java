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

import java.util.concurrent.atomic.AtomicBoolean;

import org.graalvm.nativeimage.PinnedObject;
import org.junit.Test;

/**
 * Regression tests for crashes and assertion failures when Java threads request GCs while other GCs
 * run: explicit GCs racing concurrent GCs, and concurrent requests from threads that pin objects.
 * Several threads request GCs in a loop in a small heap while other threads allocate.
 */
public class ExplicitGCTest {
    private static final long DURATION_MS = 1000;

    static volatile Object sink;

    /** Explicit GCs ({@code System.gc()}) while allocating threads keep concurrent GCs running. */
    @Test
    public void explicitGCDuringConcurrentGC() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "explicitGCDuringConcurrentGC", "-Xmx192m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        Thread collector = new Thread(() -> {
            while (!stop.get()) {
                System.gc();
                GCTestSupport.pause();
            }
        }, "explicit-gc");
        collector.start();
        long end = deadline(DURATION_MS);
        GCTestSupport.runThreads(4, "allocator", index -> {
            Object[] live = new Object[32];
            for (int i = 0; before(end); i++) {
                byte[] array = new byte[256 * 1024];
                array[0] = (byte) i;
                live[i & 31] = array;
                sink = live;
            }
        });
        stop.set(true);
        collector.join();
    }

    /** Threads that hold pinned objects request full GCs concurrently. */
    @Test
    public void concurrentRequestsWithPinnedObjects() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "concurrentRequestsWithPinnedObjects", "-Xmx64m")) {
            return;
        }
        GCTestSupport.runThreads(GCTestSupport.threads(4), "pinner", index -> {
            Object object = new byte[64];
            try (PinnedObject pin = PinnedObject.create(object)) {
                for (int i = 0; i < 20; i++) {
                    GCTestSupport.fullGC();
                }
                pin.addressOfArrayElement(0);
            }
            GCTestSupport.fullGC();
        });
    }
}
