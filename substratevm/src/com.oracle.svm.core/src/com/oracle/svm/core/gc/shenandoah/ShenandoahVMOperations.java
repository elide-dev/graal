/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.gc.shenandoah;

import static com.oracle.svm.core.thread.VMOperation.SystemEffect.SAFEPOINT;

import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPoint.Publish;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoEpilogue;
import com.oracle.svm.core.gc.shared.InitializeReservedRegistersForPossiblyUnattachedThread;
import com.oracle.svm.core.gc.shared.NativeGCVMOperationSupport;
import com.oracle.svm.core.gc.shared.NativeGCVMOperationSupport.NativeGCVMOperation;
import com.oracle.svm.core.gc.shared.NativeGCVMOperationSupport.NativeGCVMOperationData;
import com.oracle.svm.core.gc.shared.NativeGCVMOperationSupport.NativeGCVMOperationWrapperData;
import com.oracle.svm.core.gc.shenandoah.nativelib.ShenandoahLibrary;
import com.oracle.svm.core.heap.VMOperationInfo;
import com.oracle.svm.core.heap.VMOperationInfos;
import com.oracle.svm.guest.staging.core.locks.VMCondition;
import com.oracle.svm.guest.staging.core.locks.VMMutex;
import com.oracle.svm.core.thread.ThreadStatusTransition;
import com.oracle.svm.core.thread.VMOperationControl;

/**
 * Shenandoah-related VM operations.
 *
 * <p>
 * Only the Shenandoah control thread drives GC cycles. If the VM operation thread can't allocate,
 * it waits until the control thread handled the allocation failure, like a mutator (see
 * {@code ShenandoahController::svm_handle_alloc_failure_on_vm_thread()}). The control thread needs
 * VM operations for that (e.g., a degenerated GC). Because the VM operation thread holds the VM
 * operation mutex while it executes a VM operation, the control thread can't queue them. So, the
 * threads that queue Shenandoah VM operations never block on the VM operation mutex (see
 * {@link NativeGCVMOperationSupport#tryEnqueue}). Instead, they hand their operation over to the
 * waiting VM operation thread (see {@link #waitForHandedOverGCOperation} and
 * {@link #executeHandedOverGCOperation}).
 */
public class ShenandoahVMOperations {
    /** How long a thread that could not queue its operation waits before it retries. */
    private static final long RETRY_NANOS = 1_000_000L;

    private static final VMMutex HAND_OFF_MUTEX = new VMMutex("shenandoahVMOperationHandOff");
    private static final VMCondition HAND_OFF_CONDITION = new VMCondition(HAND_OFF_MUTEX, "shenandoahVMOperationHandOff");

    /** True while the VM operation thread waits for a handed-over operation. */
    private static boolean vmThreadWaiting;
    /** The handed-over operation that the VM operation thread has to execute next, or null. */
    private static NativeGCVMOperationWrapperData handedOverOperation;
    private static final ShenandoahVMOperation OP_COLLECT_FOR_ALLOCATION = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Collect for allocation", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_COLLECT_FULL = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Collect full", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_COLLECT_DEGENERATED = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Degenerated full", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_INIT_MARK = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Init mark", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_FINAL_MARK = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Final mark", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_INIT_UPDATE_REFS = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Init update refs", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_FINAL_UPDATE_REFS = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Final update refs", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_FINAL_ROOTS = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Final roots", SAFEPOINT), true);
    private static final ShenandoahVMOperation OP_HANDSHAKE_FALLBACK = new ShenandoahVMOperation(VMOperationInfos.get(ShenandoahVMOperation.class, "Handshake fallback", SAFEPOINT), true);

    public final CEntryPointLiteral<CFunctionPointer> funcCollectForAllocation;
    public final CEntryPointLiteral<CFunctionPointer> funcCollectFull;
    public final CEntryPointLiteral<CFunctionPointer> funcCollectDegenerated;
    public final CEntryPointLiteral<CFunctionPointer> funcInitMark;
    public final CEntryPointLiteral<CFunctionPointer> funcFinalMark;
    public final CEntryPointLiteral<CFunctionPointer> funcInitUpdateRefs;
    public final CEntryPointLiteral<CFunctionPointer> funcFinalUpdateRefs;
    public final CEntryPointLiteral<CFunctionPointer> funcFinalRoots;
    public final CEntryPointLiteral<CFunctionPointer> funcHandshakeFallback;
    public final CEntryPointLiteral<CFunctionPointer> funcWaitForHandedOverGCOperation;
    public final CEntryPointLiteral<CFunctionPointer> funcExecuteHandedOverGCOperation;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ShenandoahVMOperations() {
        funcCollectForAllocation = CEntryPointLiteral.create(ShenandoahVMOperations.class, "collectForAllocation",
                        Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcCollectFull = CEntryPointLiteral.create(ShenandoahVMOperations.class, "collectFull",
                        Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcCollectDegenerated = CEntryPointLiteral.create(ShenandoahVMOperations.class, "collectDegenerated",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcInitMark = CEntryPointLiteral.create(ShenandoahVMOperations.class, "initMark",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcFinalMark = CEntryPointLiteral.create(ShenandoahVMOperations.class, "finalMark",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcInitUpdateRefs = CEntryPointLiteral.create(ShenandoahVMOperations.class, "initUpdateRefs",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcFinalUpdateRefs = CEntryPointLiteral.create(ShenandoahVMOperations.class, "finalUpdateRefs",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcFinalRoots = CEntryPointLiteral.create(ShenandoahVMOperations.class, "finalRoots",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcHandshakeFallback = CEntryPointLiteral.create(ShenandoahVMOperations.class, "handshakeFallback",
                Isolate.class, IsolateThread.class, NativeGCVMOperationData.class, NativeGCVMOperationWrapperData.class);
        funcWaitForHandedOverGCOperation = CEntryPointLiteral.create(ShenandoahVMOperations.class, "waitForHandedOverGCOperation",
                        Isolate.class, IsolateThread.class, long.class);
        funcExecuteHandedOverGCOperation = CEntryPointLiteral.create(ShenandoahVMOperations.class, "executeHandedOverGCOperation",
                        Isolate.class, IsolateThread.class);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    private static void enqueue(NativeGCVMOperation op, NativeGCVMOperationData data, NativeGCVMOperationWrapperData wrapperData) {
        if (VMOperationControl.isDedicatedVMOperationThread()) {
            NativeGCVMOperationSupport.enqueue(op, data, wrapperData);
            return;
        }
        while (!NativeGCVMOperationSupport.tryEnqueue(op, data, wrapperData)) {
            if (tryHandOver(wrapperData)) {
                return;
            }
        }
    }

    /**
     * Hands the operation over if the VM operation thread waits for one. Otherwise, waits until
     * the VM operation thread starts to wait, or until it is time to retry queuing the operation.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    private static boolean tryHandOver(NativeGCVMOperationWrapperData wrapperData) {
        HAND_OFF_MUTEX.lockNoTransitionUnspecifiedOwner();
        try {
            if (vmThreadWaiting && handedOverOperation.isNull()) {
                handedOverOperation = wrapperData;
                HAND_OFF_CONDITION.broadcast();
                return true;
            }
            HAND_OFF_CONDITION.blockNoTransitionUnspecifiedOwner(RETRY_NANOS);
            return false;
        } finally {
            HAND_OFF_MUTEX.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Called by the VM operation thread while it waits for the control thread (see
     * {@code ShenandoahController::svm_handle_alloc_failure_on_vm_thread()}). Waits at most
     * {@code waitNanos} for another thread to hand over an operation.
     *
     * @return {@code true} if an operation was handed over. The caller must then execute it with
     *         {@link #executeHandedOverGCOperation}.
     */
    @Uninterruptible(reason = "Called from C++ code.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static boolean waitForHandedOverGCOperation(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, long waitNanos) {
        assert VMOperationControl.isDedicatedVMOperationThread();
        HAND_OFF_MUTEX.lockNoTransitionUnspecifiedOwner();
        try {
            if (handedOverOperation.isNull()) {
                vmThreadWaiting = true;
                HAND_OFF_CONDITION.broadcast();
                HAND_OFF_CONDITION.blockNoTransitionUnspecifiedOwner(waitNanos);
                vmThreadWaiting = false;
            }
            return handedOverOperation.isNonNull();
        } finally {
            HAND_OFF_MUTEX.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /** Executes the operation that {@link #waitForHandedOverGCOperation} reported. */
    @Uninterruptible(reason = "Called from C++ code.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void executeHandedOverGCOperation(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread) {
        assert VMOperationControl.isDedicatedVMOperationThread();
        NativeGCVMOperationWrapperData wrapperData;
        HAND_OFF_MUTEX.lockNoTransitionUnspecifiedOwner();
        try {
            wrapperData = handedOverOperation;
            handedOverOperation = Word.nullPointer();
        } finally {
            HAND_OFF_MUTEX.unlockNoTransitionUnspecifiedOwner();
        }
        assert wrapperData.isNonNull();
        ThreadStatusTransition.fromVMToJava(false);
        NativeGCVMOperationSupport.executeHandedOver(wrapperData);
        ThreadStatusTransition.fromJavaToVM();
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void collectForAllocation(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_COLLECT_FOR_ALLOCATION, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void collectFull(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_COLLECT_FULL, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void collectDegenerated(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                                   NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_COLLECT_DEGENERATED, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void initMark(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_INIT_MARK, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void finalMark(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_FINAL_MARK, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void initUpdateRefs(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_INIT_UPDATE_REFS, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void finalUpdateRefs(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_FINAL_UPDATE_REFS, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void finalRoots(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_FINAL_ROOTS, data, wrapperData);
    }

    @Uninterruptible(reason = "Can be called from an unattached thread.")
    @CEntryPoint(include = UseShenandoahGC.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = InitializeReservedRegistersForPossiblyUnattachedThread.class, epilogue = NoEpilogue.class)
    public static void handshakeFallback(@SuppressWarnings("unused") Isolate isolate, @SuppressWarnings("unused") IsolateThread isolateThread, NativeGCVMOperationData data,
                    NativeGCVMOperationWrapperData wrapperData) {
        enqueue(OP_HANDSHAKE_FALLBACK, data, wrapperData);
    }

    private static class ShenandoahVMOperation extends NativeGCVMOperation {
        protected ShenandoahVMOperation(VMOperationInfo info, boolean isGC) {
            super(info, isGC);
        }

        @Override
        public boolean executePrologue(NativeGCVMOperationData data) {
            return ShenandoahLibrary.executeVMOperationPrologue(data);
        }

        @Override
        protected void operate0(NativeGCVMOperationData data) {
            ShenandoahLibrary.executeVMOperationMain(data);
        }

        @Override
        public void executeEpilogue(NativeGCVMOperationData data) {
            ShenandoahLibrary.executeVMOperationEpilogue(data);
        }
    }
}
