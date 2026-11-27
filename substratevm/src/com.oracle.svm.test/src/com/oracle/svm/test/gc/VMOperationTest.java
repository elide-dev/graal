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

import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.graalvm.nativeimage.PinnedObject;
import org.junit.Test;

import com.oracle.svm.core.heap.VMOperationInfos;
import com.oracle.svm.core.thread.JavaVMOperation;
import com.oracle.svm.core.thread.VMOperation.SystemEffect;

/**
 * Regression tests for deadlocks and crashes when the VM operation thread allocates or requests a GC
 * inside a VM operation (with and without a safepoint) while other threads keep the GC busy. Each
 * test runs in a small heap, so that these allocations fail and need a GC.
 */
public class VMOperationTest {
    private static final long DURATION_MS = 1000;
    private static final int MB = 1024 * 1024;

    static volatile Object sink;

    static final class AllocatingOperation extends JavaVMOperation {
        AllocatingOperation(boolean safepoint) {
            super(safepoint ? VMOperationInfos.get(AllocatingOperation.class, "Allocate in a safepoint VM operation", SystemEffect.SAFEPOINT)
                            : VMOperationInfos.get(AllocatingOperation.class, "Allocate in a VM operation", SystemEffect.NONE));
        }

        @Override
        protected void operate() {
            for (int i = 0; i < 16; i++) {
                sink = new byte[MB];
            }
        }
    }

    static final class GCOperation extends JavaVMOperation {
        private final boolean fullGC;

        GCOperation(boolean safepoint, boolean fullGC) {
            super(safepoint ? VMOperationInfos.get(GCOperation.class, "GC in a safepoint VM operation", SystemEffect.SAFEPOINT)
                            : VMOperationInfos.get(GCOperation.class, "GC in a VM operation", SystemEffect.NONE));
            this.fullGC = fullGC;
        }

        @Override
        protected void operate() {
            if (fullGC) {
                GCTestSupport.fullGC();
            } else {
                System.gc();
            }
        }
    }

    /**
     * Runs {@code operations} while other threads allocate at full speed and keep 16 MB alive, so
     * that the heap is almost always full and the VM operations need GCs.
     */
    private static void runWithAllocators(int allocators, Runnable operations) throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        Thread[] threads = new Thread[allocators];
        for (int i = 0; i < allocators; i++) {
            threads[i] = new Thread(() -> {
                Object[] live = new Object[256 / allocators];
                for (int k = 0; !stop.get(); k++) {
                    live[k % live.length] = new byte[64 * 1024];
                }
            }, "allocator-" + i);
            threads[i].start();
        }
        try {
            operations.run();
        } finally {
            stop.set(true);
            for (Thread thread : threads) {
                thread.join();
            }
        }
    }

    private static void allocateInVMOperations(boolean safepoint) throws Exception {
        long end = deadline(DURATION_MS);
        runWithAllocators(2, () -> {
            while (before(end)) {
                new AllocatingOperation(safepoint).enqueue();
            }
        });
    }

    /** The VM operation thread allocates in a VM operation without a safepoint. */
    @Test
    public void allocationInVMOperation() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "allocationInVMOperation", "-Xmx64m")) {
            allocateInVMOperations(false);
        }
    }

    /** The VM operation thread allocates in a VM operation at a safepoint. */
    @Test
    public void allocationInSafepointVMOperation() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "allocationInSafepointVMOperation", "-Xmx64m")) {
            allocateInVMOperations(true);
        }
    }

    /**
     * {@link Thread#getAllStackTraces()} allocates at a safepoint, here with deep stacks and threads
     * that attach and detach (detaching threads wait for the safepoint to end).
     */
    @Test
    public void threadStackTracesWithFullHeap() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "threadStackTracesWithFullHeap", "-Xmx64m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            threads.add(new Thread(() -> {
                Object[] live = new Object[256];
                for (int k = 0; !stop.get(); k++) {
                    live[k & 255] = new byte[64 * 1024];
                }
            }, "allocator-" + i));
            threads.add(new Thread(() -> {
                while (!stop.get()) {
                    Thread t = new Thread(() -> {
                    });
                    t.start();
                    try {
                        t.join();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "churner-" + i));
        }
        for (int i = 0; i < 16; i++) {
            threads.add(new Thread(() -> waitDeep(256, stop), "deep-" + i));
        }
        threads.forEach(Thread::start);
        try {
            long end = deadline(DURATION_MS);
            while (before(end)) {
                Thread.getAllStackTraces();
            }
        } finally {
            stop.set(true);
            for (Thread thread : threads) {
                thread.join();
            }
        }
    }

    private static void waitDeep(int depth, AtomicBoolean stop) {
        if (depth > 0) {
            waitDeep(depth - 1, stop);
            return;
        }
        while (!stop.get()) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void collectInVMOperations(boolean safepoint) throws Exception {
        long end = deadline(DURATION_MS);
        runWithAllocators(2, () -> {
            for (int i = 0; before(end); i++) {
                new GCOperation(safepoint, (i & 1) == 0).enqueue();
            }
        });
    }

    /** A VM operation without a safepoint requests GCs (explicit and full GCs). */
    @Test
    public void gcInVMOperation() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "gcInVMOperation", "-Xmx64m")) {
            collectInVMOperations(false);
        }
    }

    /** A VM operation at a safepoint requests GCs while concurrent GCs run. */
    @Test
    public void gcInSafepointVMOperation() throws Exception {
        if (GCTestSupport.runInChild(getClass(), "gcInSafepointVMOperation", "-Xmx64m")) {
            collectInVMOperations(true);
        }
    }

    /**
     * Allocating VM operations together with explicit GCs, reference processing and pinned objects,
     * which make GCs fail and degenerate. {@link OutOfMemoryError}s in Java threads are expected.
     */
    @Test
    public void vmOperationStress() throws Exception {
        if (!GCTestSupport.runInChild(getClass(), "vmOperationStress", "-Xmx192m")) {
            return;
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            threads.add(stressThread("allocator-" + i, stop, failure, VMOperationTest::allocateMediumAndHumongous));
        }
        threads.add(stressThread("collector", stop, failure, () -> {
            System.gc();
            GCTestSupport.pause();
        }));
        threads.add(stressThread("references", stop, failure, VMOperationTest::churnReferences));
        threads.add(stressThread("pinner", stop, failure, VMOperationTest::pinObjects));
        threads.add(stressThread("vm-operations", stop, failure, () -> new AllocatingOperation(false).enqueue()));
        threads.forEach(Thread::start);
        Thread.sleep(DURATION_MS);
        stop.set(true);
        for (Thread thread : threads) {
            thread.join();
        }
        GCTestSupport.rethrow(failure.get());
    }

    private static Thread stressThread(String name, AtomicBoolean stop, AtomicReference<Throwable> failure, Runnable step) {
        return new Thread(() -> {
            while (!stop.get()) {
                try {
                    step.run();
                } catch (OutOfMemoryError expected) {
                    /* The heap is deliberately tight. */
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    return;
                }
            }
        }, name);
    }

    private static void allocateMediumAndHumongous() {
        Object[] live = new Object[8];
        for (int i = 0; i < 64; i++) {
            byte[] array = new byte[(i & 15) == 0 ? MB : 16 * 1024];
            array[0] = (byte) i;
            live[i & 7] = array;
        }
        sink = live;
    }

    private static void churnReferences() {
        ReferenceQueue<byte[]> queue = new ReferenceQueue<>();
        ArrayDeque<Reference<byte[]>> pending = new ArrayDeque<>();
        for (int i = 0; i < 64; i++) {
            byte[] referent = new byte[16 * 1024];
            pending.add(new WeakReference<>(referent, queue));
            pending.add(new PhantomReference<>(referent, queue));
        }
        Reference<? extends byte[]> reference;
        while ((reference = queue.poll()) != null) {
            reference.clear();
        }
        sink = pending;
    }

    private static void pinObjects() {
        byte[] pinned = new byte[16 * 1024];
        try (PinnedObject pin = PinnedObject.create(pinned)) {
            GCTestSupport.allocateGarbage(8, 16 * 1024);
            pin.addressOfArrayElement(0);
        }
    }
}
