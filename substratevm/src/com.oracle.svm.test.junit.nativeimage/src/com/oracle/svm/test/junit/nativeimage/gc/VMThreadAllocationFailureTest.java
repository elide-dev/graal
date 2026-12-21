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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.heap.VMOperationInfo;
import com.oracle.svm.core.heap.VMOperationInfos;
import com.oracle.svm.core.thread.JavaVMOperation;
import com.oracle.svm.core.thread.VMOperation.SystemEffect;

/**
 * Allocates much more than the maximum heap size from inside VM operations (with and without a
 * safepoint) while other threads allocate as well, so that the VM operation thread runs into
 * allocation failures. With Shenandoah, the VM operation thread then waits for the control thread
 * and executes the GC operations it hands over (see
 * {@code ShenandoahController::svm_handle_alloc_failure_on_vm_thread()}). Run with a small heap,
 * e.g. {@code -Xmx64m}.
 */
public class VMThreadAllocationFailureTest {
    private static final int ROUNDS = 4;
    private static final int CHUNK = 256 * 1024;
    private static final long BYTES_PER_OPERATION = 512L * 1024 * 1024;

    private static final class AllocatingOperation extends JavaVMOperation {
        private long verifiedChunks;

        AllocatingOperation(VMOperationInfo info) {
            super(info);
        }

        /* VMOperationInfos.get() is folded at build time, so its arguments must be constants. */
        static AllocatingOperation create(boolean safepoint) {
            if (safepoint) {
                return new AllocatingOperation(VMOperationInfos.get(AllocatingOperation.class, "Allocate in a safepoint VM operation", SystemEffect.SAFEPOINT));
            }
            return new AllocatingOperation(VMOperationInfos.get(AllocatingOperation.class, "Allocate in a VM operation", SystemEffect.NONE));
        }

        @Override
        protected void operate() {
            byte[][] keep = new byte[16][];
            long verified = 0;
            for (long allocated = 0, i = 0; allocated < BYTES_PER_OPERATION; allocated += CHUNK, i++) {
                byte[] chunk = new byte[CHUNK];
                chunk[0] = (byte) i;
                chunk[CHUNK - 1] = (byte) (i >>> 8);
                int slot = (int) (i & (keep.length - 1));
                byte[] previous = keep[slot];
                if (previous != null) {
                    long expected = i - keep.length;
                    if (previous[0] != (byte) expected || previous[CHUNK - 1] != (byte) (expected >>> 8)) {
                        throw new AssertionError("Corrupt chunk " + expected);
                    }
                    verified++;
                }
                keep[slot] = chunk;
            }
            verifiedChunks = verified;
        }
    }

    /*
     * Only Shenandoah hands GC operations over to the VM operation thread. With other collectors,
     * allocating gigabytes here only grows the heap, which changes the behavior of later tests in
     * the same image (e.g. TestAllocationRequiringGCEvent with Serial GC).
     */
    @Before
    public void requireShenandoah() {
        Assume.assumeTrue("Tests Shenandoah's VM operation thread allocation failure handling", SubstrateOptions.useShenandoahGC());
    }

    @Test
    public void allocateInSafepointOperation() throws InterruptedException {
        run(true);
    }

    @Test
    public void allocateInNonSafepointOperation() throws InterruptedException {
        run(false);
    }

    static void allocateInVMOperation(boolean safepoint, int round) {
        AllocatingOperation op = AllocatingOperation.create(safepoint);
        op.enqueue();
        Assert.assertEquals("chunks verified by operation " + round, BYTES_PER_OPERATION / CHUNK - 16, op.verifiedChunks);
    }

    private static void run(boolean safepoint) throws InterruptedException {
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> allocators = new ArrayList<>();
        for (int t = 0; t < 2; t++) {
            Thread thread = new Thread(() -> {
                Object[] keep = new Object[4096];
                int i = 0;
                while (!stop.get()) {
                    keep[i++ & 4095] = new byte[64 + (i & 1023)];
                }
            });
            thread.start();
            allocators.add(thread);
        }
        try {
            for (int round = 0; round < ROUNDS; round++) {
                allocateInVMOperation(safepoint, round);
            }
        } finally {
            stop.set(true);
            for (Thread thread : allocators) {
                thread.join();
            }
        }
    }
}
