/*
 * Copyright (c) 2020, 2020, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.heap;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.nativeimage.c.struct.RawStructure;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.c.NonmovableArray;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.CodeInvalidationEpoch;
import com.oracle.svm.core.code.FrameInfoQueryResult;
import com.oracle.svm.core.code.UntetheredCodeInfoAccess;
import com.oracle.svm.core.deopt.DeoptReturnStack;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.guest.staging.core.code.UntetheredCodeInfo;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectReferenceVisitor;
import com.oracle.svm.guest.staging.core.heap.ReferenceMapIndex;
import com.oracle.svm.guest.staging.core.heap.StoredContinuation;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.graal.nodes.NewStoredContinuationNode;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.core.stack.JavaFrame;
import com.oracle.svm.core.stack.JavaFrames;
import com.oracle.svm.core.stack.JavaStackWalk;
import com.oracle.svm.core.stack.JavaStackWalker;
import com.oracle.svm.core.stack.StackFrameVisitor;
import com.oracle.svm.core.thread.ContinuationInternals;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.core.thread.Safepoint;
import com.oracle.svm.core.thread.Target_jdk_internal_vm_Continuation;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.directives.GraalDirectives;
import jdk.graal.compiler.graph.Node.NodeIntrinsic;
import jdk.graal.compiler.nodes.extended.MembarNode;
import jdk.graal.compiler.nodes.java.ArrayLengthNode;

/** Helper for allocating and accessing {@link StoredContinuation} instances. */
public final class StoredContinuationAccess {
    private StoredContinuationAccess() {
    }

    private static StoredContinuation allocate(int framesSize) {
        // Using Word[] to ensure that words are properly aligned.
        int wordSize = SubstrateTarget.getWordSize();
        int nwords = Integer.divideUnsigned(framesSize, wordSize);
        assert nwords * wordSize == framesSize;
        /*
         * There is no need to zero the array part (i.e., the stack data) of the StoredContinuation,
         * because the GC won't visit it if StoredContinuation.ip is null.
         */
        StoredContinuation s = (StoredContinuation) NewStoredContinuationNode.allocate(StoredContinuation.class, Word.class, nwords);
        assert getFramesSizeInBytes(s) == framesSize;
        return s;
    }

    @NodeIntrinsic(ArrayLengthNode.class)
    private static native int arrayLength(StoredContinuation s);

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static int getSizeInBytes(StoredContinuation s) {
        return arrayLength(s) * SubstrateTarget.getWordSize();
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int getFramesSizeInBytes(StoredContinuation s) {
        return getSizeInBytes(s);
    }

    @Uninterruptible(reason = "Prevent GC during accesses via object address.", callerMustBe = true)
    public static Pointer getFramesStart(StoredContinuation s) {
        int layout = KnownIntrinsics.readHub(s).getLayoutEncoding();
        UnsignedWord baseOffset = LayoutEncoding.getArrayBaseOffset(layout);
        return Word.objectToUntrackedPointer(s).add(baseOffset);
    }

    @Uninterruptible(reason = "Prevent GC during accesses via object address.", callerMustBe = true)
    public static Pointer getFramesEnd(StoredContinuation s) {
        return getFramesStart(s).add(getFramesSizeInBytes(s));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static CodePointer getIP(StoredContinuation s) {
        return s.ip;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getOriginalCarrierSP(StoredContinuation s) {
        return s.originalCarrierSP;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void setOriginalCarrierSP(StoredContinuation s, Pointer sp) {
        assert sp.isNonNull();
        s.originalCarrierSP = sp;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isInitialized(StoredContinuation s) {
        return s.ip.isNonNull();
    }

    public static int allocateToYield(Target_jdk_internal_vm_Continuation c, Pointer baseSp, Pointer sp, CodePointer ip) {
        assert baseSp.isNonNull() && sp.isNonNull() && ip.isNonNull();

        UnsignedWord stackSize = baseSp.subtract(sp);
        if (stackSize.aboveThan(Integer.MAX_VALUE)) {
            // Stack walking and resume expect the size in bytes to fit in a signed int.
            throw new OutOfMemoryError("Continuation stack size exceeds implementation limit");
        }
        int framesSize = (int) stackSize.rawValue();
        if (!ContinuationShadowStack.canYield(c)) {
            /*
             * The continuation runs on the shadow stack of its carrier, or part of it runs off its
             * own shadow stack (see ContinuationShadowStack): pin until that has returned.
             */
            return ContinuationSupport.FREEZE_PINNED_NATIVE;
        }

        if (DeoptReturnStack.enabled() && DeoptReturnStack.hasEntriesIn(sp, baseSp)) {
            /*
             * Materialized deoptimization target frames return through the trampoline, with the
             * real return addresses in the current thread's deoptimization return stack, which
             * does not move with the frames. Pin until they have returned.
             */
            return ContinuationSupport.FREEZE_PINNED_NATIVE;
        }

        Object[] tethers = null;
        if (DeoptimizationSupport.enabled()) {
            int runtimeFrames = scanFramesForYield(baseSp, sp, ip, null);
            if (runtimeFrames < 0) {
                /* A DeoptimizedFrame holds absolute stack addresses and the carrier's IsolateThread. */
                return ContinuationSupport.FREEZE_PINNED_NATIVE;
            }
            if (runtimeFrames > 0) {
                tethers = new Object[runtimeFrames];
                int filled = scanFramesForYield(baseSp, sp, ip, tethers);
                if (filled != runtimeFrames) {
                    /*
                     * The frames changed during the allocation (not expected: only this thread can
                     * eagerly deoptimize its frames). Not yielding is always safe.
                     */
                    return ContinuationSupport.FREEZE_PINNED_NATIVE;
                }
            }
        }

        /* Chain records of methods on larger shadow stack segments, see ContinuationShadowStack. */
        long[] chain = ContinuationShadowStack.allocateChainSave(sp);
        StoredContinuation instance = allocate(framesSize);
        long epoch = fillUninterruptibly(c, instance, ip, baseSp, sp, framesSize, tethers, chain);
        ContinuationInternals.setStoredContinuation(c, instance);
        ContinuationInternals.setFrozenCodeInvalidationEpoch(c, epoch);
        return ContinuationSupport.FREEZE_OK;
    }

    /**
     * Walks the frames of the current thread in {@code [sp, baseSp)} that are about to be frozen.
     * Returns the number of runtime-compiled frames, or -1 if an eagerly deoptimized frame is
     * present (such a stack must not be frozen). If {@code tethersOrNull} is non-null, stores
     * the tether of each runtime-compiled frame's code into it, so that the yielded continuation
     * keeps that code alive (frames in the heap are not seen by GCImpl.walkStack).
     */
    @Uninterruptible(reason = "Walks the current thread's stack and reads CodeInfo tethers.")
    static int scanFramesForYield(Pointer baseSp, Pointer sp, CodePointer ip, Object[] tethersOrNull) {
        IsolateThread thread = CurrentIsolate.getCurrentThread();
        JavaStackWalk walk = StackValue.get(JavaStackWalker.sizeOfJavaStackWalk());
        JavaStackWalker.initialize(walk, thread, sp, baseSp, ip, Word.nullPointer());
        int count = 0;
        while (JavaStackWalker.advance(walk, thread)) {
            JavaFrame frame = JavaStackWalker.getCurrentFrame(walk);
            if (Deoptimizer.checkEagerDeoptimized(frame) != null) {
                return -1;
            }
            UntetheredCodeInfo untethered = frame.getIPCodeInfo();
            if (untethered.isNonNull() && !UntetheredCodeInfoAccess.isAOTImageCode(untethered)) {
                if (tethersOrNull != null) {
                    Object tether = CodeInfoAccess.acquireTether(untethered);
                    tethersOrNull[count] = tether;
                    /*
                     * The frames move from the thread stack, a GC root, into a new
                     * StoredContinuation. A concurrent-marking GC (Shenandoah) treats objects
                     * allocated during marking as live without scanning them, so the tethers array
                     * does not mark the tether. Keep it alive like a referent read (SATB), or the
                     * code could be freed while the continuation is yielded (elide-dev/graal#6).
                     */
                    Heap.getHeap().keepReferentAlive(tether);
                    CodeInfoAccess.releaseTether(untethered, tether);
                }
                count++;
            }
        }
        return count;
    }

    @Uninterruptible(reason = "Prevent modifications to the stack while initializing instance and copying frames.")
    private static long fillUninterruptibly(Target_jdk_internal_vm_Continuation c, StoredContinuation stored, CodePointer ip, Pointer baseSp, Pointer sp, int size, Object[] tethers,
                    long[] chain) {
        UnmanagedMemoryUtil.copyWordsForward(sp, getFramesStart(stored), Word.unsigned(size));
        if (ContinuationShadowStack.enabled()) {
            ContinuationShadowStack.saveChain(c, baseSp, sp, getFramesStart(stored), chain);
        }
        /*
         * The tethers belong to the StoredContinuation, not to its Continuation: the GC can walk a
         * garbage StoredContinuation in the old generation (via a dirty card) after a young
         * collection freed its Continuation, so the code must live exactly as long as this object.
         * Store them before the ip: a concurrent native GC visits the object as soon as the ip is
         * set (setIP orders the earlier stores before it), and the native GCs do not zero the
         * object at allocation.
         */
        setCodeTethers(stored, tethers);
        setIP(stored, ip);
        setOriginalCarrierSP(stored, sp);
        afterFill(stored);
        /* Read inside the uninterruptible copy: no invalidation can happen in between. */
        return CodeInvalidationEpoch.get();
    }

    @Uninterruptible(reason = "Prevent modifications to the stack while initializing instance.")
    private static void afterFill(StoredContinuation stored) {
        /*
         * Since its allocation, our StoredContinuation could have already been promoted to the old
         * generation and some references we just copied might point to the young generation and
         * need to be added to the remembered set.
         */
        // Drop type info to not trigger compiler assertions about StoredContinuation in barriers
        Object opaque = GraalDirectives.opaque(stored);
        Heap.getHeap().dirtyAllReferencesOf(opaque);
    }

    public static StoredContinuation clone(StoredContinuation cont) {
        StoredContinuation clone = allocate(getFramesSizeInBytes(cont));
        Object preparedData = ImageSingletons.lookup(ContinuationSupport.class).prepareCopy(cont);
        return fillCloneUninterruptibly(cont, clone, preparedData);
    }

    @Uninterruptible(reason = "Prevent garbage collection while initializing instance and copying frames.")
    private static StoredContinuation fillCloneUninterruptibly(StoredContinuation cont, StoredContinuation clone, Object preparedData) {
        CodePointer ip = ImageSingletons.lookup(ContinuationSupport.class).copyFrames(cont, clone, preparedData);
        /* Before the ip, see fillUninterruptibly. */
        setCodeTethers(clone, cont.codeTethers);
        setIP(clone, ip);
        setOriginalCarrierSP(clone, StoredContinuationAccess.getOriginalCarrierSP(cont));
        afterFill(clone);
        return clone;
    }

    /**
     * StoredContinuations are written without GC barriers (they must be effectively immutable for
     * compiled code). Callers that store a non-null value must call {@link #afterFill} afterwards.
     */
    @Uninterruptible(reason = "Prevent that the GC sees a partially initialized StoredContinuation.", callerMustBe = true)
    private static void setCodeTethers(StoredContinuation s, Object[] tethers) {
        Pointer field = Word.objectToUntrackedPointer(s).add(Word.unsigned(ContinuationSupport.singleton().getCodeTethersOffset()));
        ReferenceAccess.singleton().writeObjectAt(field, tethers, true);
    }

    @Uninterruptible(reason = "Prevent that the GC sees a partially initialized StoredContinuation.", callerMustBe = true)
    private static void setIP(StoredContinuation cont, CodePointer ip) {
        /*
         * Once the ip is initialized, the GC may visit the object at any time (i.e., even while we
         * are still executing uninterruptible code). Therefore, we must ensure that the store to
         * the ip is only visible after all the stores that fill in the stack data. To guarantee
         * that, we issue a STORE_STORE memory barrier before setting the ip.
         */
        MembarNode.memoryBarrier(MembarNode.FenceKind.ALLOCATION_INIT, LocationIdentity.INIT_LOCATION);
        cont.ip = ip;
    }

    /**
     * The tethers of the code of the runtime-compiled frames in {@code s}, or {@code null}. A
     * concurrent stack walker must read this before checking {@link #isInitialized}, see
     * {@link #markThawed}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Object[] getCodeTethers(StoredContinuation s) {
        return s.codeTethers;
    }

    /**
     * Called once the frames of {@code s} have been copied back onto a thread stack. From then on
     * {@code s} is garbage, but the GC can still visit it (e.g., via a dirty card in the old
     * generation). With runtime compilation, the code of its frames may be freed and its addresses
     * reused, so the stale frames must never be walked again.
     * <p>
     * {@link StoredContinuation#ip} is cleared before {@link StoredContinuation#codeTethers}. So a concurrent walker
     * (e.g., a {@link StackWalker} of the continuation) that reads the tethers, and then finds that
     * {@link StoredContinuation#ip} is still set, holds the tethers of all frames it can walk.
     */
    @Uninterruptible(reason = "Writes the StoredContinuation without GC barriers.")
    public static void markThawed(StoredContinuation s) {
        if (DeoptimizationSupport.enabled() && !Heap.getHeap().isInImageHeap(s)) {
            s.ip = Word.nullPointer();
            MembarNode.memoryBarrier(MembarNode.FenceKind.STORE_STORE);
            /* The frames are back on a thread stack, where GCImpl.walkStack keeps their code alive. */
            setCodeTethers(s, null);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean shouldWalkContinuation(StoredContinuation s) {
        /*
         * StoredContinuations in the image heap are read-only and should not be visited. They may
         * contain unresolved uncompressed references which are patched only on a platform thread's
         * stack before resuming the continuation. We should typically not see such objects during
         * GC, but they might be visited due to card marking when they are near an object which has
         * been modified at runtime.
         */
        return !Heap.getHeap().isInImageHeap(s);
    }

    @AlwaysInline("De-virtualize calls to ObjectReferenceVisitor")
    @Uninterruptible(reason = "StoredContinuation must not move.", callerMustBe = true)
    public static void walkReferences(StoredContinuation s, ObjectReferenceVisitor visitor) {
        if (!shouldWalkContinuation(s)) {
            return;
        }

        JavaStackWalk walk = StackValue.get(JavaStackWalker.sizeOfJavaStackWalk());
        JavaStackWalker.initializeForContinuation(walk, s);

        while (JavaStackWalker.advanceForContinuation(walk, s)) {
            JavaFrame frame = JavaStackWalker.getCurrentFrame(walk);
            VMError.guarantee(!JavaFrames.isEntryPoint(frame), "Entry point frames are not supported");
            VMError.guarantee(!JavaFrames.isUnknownFrame(frame), "Stack walk must not encounter unknown frame");
            /*
             * Frames pending lazy deoptimization are position independent (the original return address
             * is in the frame's own reserved slot), so they can be frozen and thawed. Eagerly
             * deoptimized frames cannot: freezing pins instead (see scanFramesForYield).
             */
            VMError.guarantee(Deoptimizer.checkEagerDeoptimized(frame) == null, "Eagerly deoptimized frames are not supported in continuations");

            UntetheredCodeInfo untetheredCodeInfo = frame.getIPCodeInfo();
            Object tether = CodeInfoAccess.acquireTether(untetheredCodeInfo);
            try {
                CodeInfo codeInfo = CodeInfoAccess.convert(untetheredCodeInfo, tether);
                walkFrameReferences(frame, codeInfo, visitor, s);
            } finally {
                CodeInfoAccess.releaseTether(untetheredCodeInfo, tether);
            }
        }
    }

    @AlwaysInline("De-virtualize calls to visitor.")
    @Uninterruptible(reason = "StoredContinuation must not move.", callerMustBe = true)
    public static void walkFrames(StoredContinuation s, ContinuationStackFrameVisitor visitor, ContinuationStackFrameVisitorData data) {
        if (!shouldWalkContinuation(s)) {
            return;
        }

        JavaStackWalk walk = StackValue.get(JavaStackWalker.sizeOfJavaStackWalk());
        JavaStackWalker.initializeForContinuation(walk, s);

        while (JavaStackWalker.advanceForContinuation(walk, s)) {
            JavaFrame frame = JavaStackWalker.getCurrentFrame(walk);
            VMError.guarantee(!JavaFrames.isEntryPoint(frame), "Entry point frames are not supported");
            VMError.guarantee(!JavaFrames.isUnknownFrame(frame), "Stack walk must not encounter unknown frame");
            /*
             * Frames pending lazy deoptimization are position independent (the original return address
             * is in the frame's own reserved slot), so they can be frozen and thawed. Eagerly
             * deoptimized frames cannot: freezing pins instead (see scanFramesForYield).
             */
            VMError.guarantee(Deoptimizer.checkEagerDeoptimized(frame) == null, "Eagerly deoptimized frames are not supported in continuations");

            UntetheredCodeInfo untetheredCodeInfo = frame.getIPCodeInfo();
            Object tether = CodeInfoAccess.acquireTether(untetheredCodeInfo);
            try {
                CodeInfo codeInfo = CodeInfoAccess.convert(untetheredCodeInfo, tether);
                NonmovableArray<Byte> referenceMapEncoding = CodeInfoAccess.getStackReferenceMapEncoding(codeInfo);
                long referenceMapIndex = frame.getReferenceMapIndex();
                if (referenceMapIndex != ReferenceMapIndex.NO_REFERENCE_MAP) {
                    visitor.visitFrame(data, frame.getSP(), referenceMapEncoding, referenceMapIndex, visitor);
                }
            } finally {
                CodeInfoAccess.releaseTether(untetheredCodeInfo, tether);
            }
        }
    }

    @Uninterruptible(reason = "StoredContinuation must not move.", callerMustBe = true)
    public static void walkFrameReferences(JavaFrame frame, CodeInfo codeInfo, ObjectReferenceVisitor visitor, Object holderObject) {
        NonmovableArray<Byte> referenceMapEncoding = CodeInfoAccess.getStackReferenceMapEncoding(codeInfo);
        long referenceMapIndex = frame.getReferenceMapIndex();
        if (referenceMapIndex != ReferenceMapIndex.NO_REFERENCE_MAP) {
            CodeReferenceMapDecoder.walkOffsetsFromPointer(frame.getSP(), referenceMapEncoding, referenceMapIndex, visitor, holderObject);
        }
    }

    public abstract static class ContinuationStackFrameVisitor {
        @Uninterruptible(reason = "StoredContinuation must not move.", callerMustBe = true)
        public abstract void visitFrame(ContinuationStackFrameVisitorData data, Pointer sp, NonmovableArray<Byte> referenceMapEncoding, long referenceMapIndex, ContinuationStackFrameVisitor visitor);
    }

    @RawStructure
    public interface ContinuationStackFrameVisitorData extends PointerBase {
    }

    @SuppressWarnings("unused")
    private static final class PreemptVisitor extends StackFrameVisitor {
        private final Pointer endSP;
        private boolean startFromNextFrame = false;

        Pointer leafSP;
        CodePointer leafIP;
        int preemptStatus = ContinuationSupport.FREEZE_OK;

        PreemptVisitor(Pointer endSP) {
            this.endSP = endSP;
        }

        @Override
        protected boolean visitRegularFrame(Pointer sp, CodePointer ip, CodeInfo codeInfo) {
            if (sp.aboveOrEqual(endSP)) {
                return false;
            }

            FrameInfoQueryResult frameInfo = CodeInfoTable.lookupCodeInfoQueryResult(codeInfo, ip).getFrameInfo();
            if (frameInfo.getSourceClass().equals(StoredContinuationAccess.class) && frameInfo.getSourceMethodName().equals("allocateToYield")) {
                // Continuation is already in the process of yielding, cancel preemption.
                preemptStatus = ContinuationSupport.FREEZE_YIELDING;
                return false;
            }

            if (leafSP.isNull()) {
                // Should start from the method calling `enterSlowPathSafepointCheck`.
                if (startFromNextFrame) {
                    leafSP = sp;
                    leafIP = ip;
                } else {
                    if (frameInfo.getSourceClass().equals(Safepoint.class) && frameInfo.getSourceMethodName().equals("enterSlowPathSafepointCheck")) {
                        startFromNextFrame = true;
                    }
                    return true;
                }
            }

            VMError.guarantee(CodeInfoAccess.isAOTImageCode(codeInfo));

            return true;
        }

        @Override
        protected boolean visitDeoptimizedFrame(Pointer originalSP, CodePointer deoptStubIP, DeoptimizedFrame deoptimizedFrame) {
            throw VMError.shouldNotReachHere("Continuations can't contain JIT compiled code.");
        }
    }
}
