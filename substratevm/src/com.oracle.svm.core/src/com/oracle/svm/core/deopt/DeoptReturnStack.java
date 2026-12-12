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
package com.oracle.svm.core.deopt;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.graal.nodes.ReadShadowStackPointerNode;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalInt;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;

/**
 * The deoptimization return stack (DRS) and the deoptimization return trampoline {@code S}, used
 * when deoptimization does not patch return addresses (see
 * {@link Deoptimizer#patchesReturnAddresses()}, implied by hardware shadow stacks).
 * <p>
 * Deoptimizing a frame with inlined callees materializes several target frames {@code T1 .. TN}
 * ({@code T1} outermost, returning into the caller {@code C} of the deoptimized frame, {@code TN}
 * innermost, resumed directly). With a shadow stack, every return must match an entry that a
 * {@code call} pushed, and no code can write shadow stack entries (WRSS is not available). So the
 * frames cannot return to each other directly. Instead:
 * <ul>
 * <li>The exit stub ({@code Deoptimizer.rewriteStackStub}) writes the address of the trampoline
 * {@code S} into the return address slot of every frame {@code T2 .. TN}, records the real return
 * address of each slot in the DRS, and pushes {@code S} onto the shadow stack {@code N-1} times
 * with real {@code call} instructions. {@code T1} still returns into {@code C} through the original
 * return address and shadow stack entry.</li>
 * <li>When {@code T(i+1)} returns, it lands in {@code S} (its return matches the shadow stack
 * entry {@code S}). The trampoline calls {@link #trampolineTarget}, which takes the real return
 * address from the DRS, checks that it is a deoptimization entry point in AOT image code, and
 * jumps there.</li>
 * </ul>
 * The trampoline is located at {@link #TRAMPOLINE_OFFSET} in the exit stub: {@code S} must be the
 * address after a {@code call} instruction (see the AMD64 backend's {@code DeoptExitStubContext}).
 * The same code runs without a shadow stack; then the pushes only touch the stack.
 * <p>
 * The DRS is per thread, a growable array of {@code (sp, returnAddress)} pairs in native memory,
 * ordered like the stack (the innermost frame last). {@code sp} is the stack pointer of the frame
 * that is returned into, which is the stack pointer that {@code S} sees after the return and also
 * the value that {@link FrameAccess#readReturnAddress} gets for that return address slot, so stack
 * walks see the real return address (see {@link #translate}). Entries become stale when an
 * exception unwinds past them: they are removed when an exception handler is entered (see
 * {@link #dropAtOrBelow}), when frames are materialized above them, and by the trampoline.
 * <p>
 * The values are code addresses in AOT image code, not references, so the GC does not need to
 * visit them. A continuation that has materialized frames with {@code S} return addresses on its
 * stack is pinned (see {@link #hasEntriesIn}): the entries are per thread and are not moved with
 * the frames.
 */
public final class DeoptReturnStack {

    /**
     * Offset of {@code S} from the start of the code of the exit stub: a 5-byte {@code jmp} over the
     * trampoline code followed by the 5-byte {@code call} that pushes {@code S}.
     */
    public static final int TRAMPOLINE_OFFSET = 10;

    /**
     * Offset of the return address of the call of {@link #trampolineTarget} in {@code S} from the
     * start of the code of the exit stub. Stack walks that start in {@link #trampolineTarget} see
     * it as the return address of that frame (see {@link #isTrampolineCallReturn}).
     */
    public static final int TRAMPOLINE_CALL_RETURN_OFFSET = TRAMPOLINE_OFFSET + 27;

    /** Bytes that {@code S} allocates on the stack below the frame returned into. */
    public static final int TRAMPOLINE_FRAME_SIZE = 16;

    private static final int ENTRY_SIZE = 2 * Long.BYTES;
    private static final int RETURN_ADDRESS_OFFSET = Long.BYTES;
    private static final int INITIAL_CAPACITY = 16;

    private static final FastThreadLocalWord<Pointer> entriesTL = FastThreadLocalFactory.createWord("DeoptReturnStack.entries");
    private static final FastThreadLocalInt countTL = FastThreadLocalFactory.createInt("DeoptReturnStack.count");
    private static final FastThreadLocalInt capacityTL = FastThreadLocalFactory.createInt("DeoptReturnStack.capacity");

    /**
     * Number of times the epilogue of the exit stub pushes {@code S}, written by the exit stub just
     * before its epilogue. Read by the epilogue (via its thread-local offset).
     */
    public static final FastThreadLocalWord<UnsignedWord> exitTrampolineCountTL = FastThreadLocalFactory.createWord("DeoptReturnStack.exitTrampolineCount");

    /**
     * Shadow stack pointer at which the shadow stack entry of the return into {@code C} is on top
     * (or 0 without an active shadow stack), written by the exit stub just before its epilogue. The
     * epilogue pops the shadow stack entries of the deoptimization stubs down to it.
     */
    public static final FastThreadLocalWord<Pointer> exitShadowStackPointerTL = FastThreadLocalFactory.createWord("DeoptReturnStack.exitShadowStackPointer");

    private DeoptReturnStack() {
    }

    /** True if the DRS and the trampoline are used, see {@link Deoptimizer#patchesReturnAddresses}. */
    @Fold
    public static boolean enabled() {
        return DeoptimizationSupport.enabled() && !Deoptimizer.patchesReturnAddresses();
    }

    /** The address of the trampoline {@code S}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer getTrampolineAddress() {
        return Word.pointer(DeoptimizationSupport.getRewriteStackStubPointer().rawValue() + TRAMPOLINE_OFFSET);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isTrampoline(CodePointer ip) {
        return enabled() && ip.equal(getTrampolineAddress());
    }

    /**
     * Returns true if {@code ip} is the return address of the call of {@link #trampolineTarget} in
     * {@code S}. {@code S} has no frame information: a stack walk continues with the frame that was
     * returned into, at {@link #TRAMPOLINE_FRAME_SIZE} bytes above the stack pointer of {@code S},
     * whose instruction pointer is the deoptimization return stack entry (see
     * {@code JavaStackWalker}).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isTrampolineCallReturn(CodePointer ip) {
        return enabled() && ip.rawValue() == DeoptimizationSupport.getRewriteStackStubPointer().rawValue() + TRAMPOLINE_CALL_RETURN_OFFSET;
    }

    /**
     * Reads the shadow stack pointer in a deoptimization entry stub, where the entry of the return
     * into the caller of the deoptimized frame is on top. Returns 0 without an active shadow stack.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static Pointer readEntryShadowStackPointer() {
        if (enabled() && SubstrateControlFlowIntegrity.useShadowStack()) {
            return ReadShadowStackPointerNode.readShadowStackPointer();
        }
        return Word.nullPointer();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer entryAt(Pointer entries, int index) {
        return entries.add(index * ENTRY_SIZE);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer keyAt(Pointer entries, int index) {
        return entryAt(entries, index).readWord(0);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static CodePointer returnAddressAt(Pointer entries, int index) {
        return entryAt(entries, index).readWord(RETURN_ADDRESS_OFFSET);
    }

    /**
     * Called by the exit stub before it copies the target frames to the stack: records the real
     * return addresses of the frames that return through {@code S} and tells the epilogue what to
     * do. {@code bottomSp} is the address where the target content is copied to, {@code callerSp}
     * the stack pointer of the caller of the deoptimized frame.
     */
    @Uninterruptible(reason = "Called from the deoptimization exit stub.")
    static void pushFrames(DeoptimizedBaselineCompiledFrame frame, Pointer bottomSp, Pointer callerSp, Pointer entryShadowStackPointer) {
        /* Entries at or below the caller belong to frames that are gone (see dropAtOrBelow). */
        dropAtOrBelow(callerSp);

        int n = 0;
        for (VirtualFrame cur = frame.getTopFrame().getCaller(); cur != null; cur = cur.getCaller()) {
            n++;
        }
        if (n > 0) {
            int count = countTL.get();
            Pointer entries = ensureCapacity(count + n);
            /* Fill from the innermost frame (highest index) to the outermost one. */
            int index = count + n - 1;
            for (VirtualFrame cur = frame.getTopFrame().getCaller(); cur != null; cur = cur.getCaller()) {
                DeoptimizedFrame.ReturnAddress returnAddress = cur.getReturnAddress();
                Pointer key = bottomSp.add(returnAddress.offset + FrameAccess.returnAddressSize());
                Pointer entry = entryAt(entries, index);
                entry.writeWord(0, key);
                entry.writeLong(RETURN_ADDRESS_OFFSET, returnAddress.getReturnAddress());
                index--;
            }
            /* Publish the entries before the count, for stack walks in signal handlers. */
            countTL.setVolatile(count + n);
        }
        exitTrampolineCountTL.set(Word.unsigned(n));
        exitShadowStackPointerTL.set(entryShadowStackPointer);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer ensureCapacity(int required) {
        Pointer entries = entriesTL.get();
        int capacity = capacityTL.get();
        if (required <= capacity) {
            return entries;
        }
        int newCapacity = capacity < INITIAL_CAPACITY ? INITIAL_CAPACITY : capacity;
        while (newCapacity < required) {
            newCapacity *= 2;
        }
        Pointer newEntries = UntrackedNullableNativeMemory.realloc(entries, Word.unsigned(newCapacity).multiply(ENTRY_SIZE));
        if (newEntries.isNull()) {
            throw VMError.shouldNotReachHere("Deoptimization: could not allocate the deoptimization return stack.");
        }
        entriesTL.set(newEntries);
        capacityTL.set(newCapacity);
        return newEntries;
    }

    /**
     * Called by the trampoline {@code S} after a materialized frame returned into the frame with
     * stack pointer {@code sp}. Returns the real return address, which is checked first: it must be
     * a deoptimization entry point in AOT image code. Anything else is a fatal error, never a jump.
     */
    @NeverInline("Called from the hand-written trampoline code.")
    @Uninterruptible(reason = "Called from the deoptimization return trampoline, which has no frame.")
    static CodePointer trampolineTarget(Pointer sp) {
        Pointer entries = entriesTL.get();
        int count = countTL.get();
        /* Entries below sp are stale: their frames were unwound by an exception. */
        while (count > 0 && keyAt(entries, count - 1).belowThan(sp)) {
            count--;
        }
        if (count == 0 || keyAt(entries, count - 1).notEqual(sp)) {
            logTrampolineError(sp, entries, count);
            throw VMError.shouldNotReachHere("Deoptimization return trampoline: no deoptimization return stack entry for the frame that is returned into.");
        }
        CodePointer target = returnAddressAt(entries, count - 1);
        if (!isValidTarget(target)) {
            logTrampolineError(sp, entries, count);
            throw VMError.shouldNotReachHere("Deoptimization return trampoline: the return address is not a deoptimization entry point.");
        }
        countTL.setVolatile(count - 1);
        return target;
    }

    @Uninterruptible(reason = "Not really uninterruptible, but we are about to fatally fail.", calleeMustBe = false)
    private static void logTrampolineError(Pointer sp, Pointer entries, int count) {
        Log log = Log.log().string("Deoptimization return trampoline: frame returned into at sp=").zhex(sp);
        if (count > 0) {
            log.string(", innermost deoptimization return stack entry: sp=").zhex(keyAt(entries, count - 1)).string(" ip=").zhex(returnAddressAt(entries, count - 1));
        } else {
            log.string(", the deoptimization return stack is empty");
        }
        log.newline().string("The stack trace below ends at the trampoline: the return address of the frame returned into is unknown.").newline();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean isValidTarget(CodePointer target) {
        CodeInfo info = CodeInfoTable.lookupImageCodeInfo(target);
        return info.isNonNull() && CodeInfoAccess.isDeoptEntryPoint(info, target);
    }

    /**
     * Returns the real return address for a return address slot that holds {@code S}, where
     * {@code sp} is the stack pointer of the frame that is returned into (the argument of
     * {@link FrameAccess#readReturnAddress}). A slot holding {@code S} without an entry is a fatal
     * error.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer translate(IsolateThread thread, Pointer sp) {
        CodePointer result = lookup(thread, sp);
        if (result.isNull()) {
            throw VMError.shouldNotReachHere("Deoptimization return trampoline address on the stack without a deoptimization return stack entry.");
        }
        return result;
    }

    /** Like {@link #translate}, but returns null if there is no entry (for the async sampler). */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer lookup(IsolateThread thread, Pointer sp) {
        Pointer entries = entriesTL.get(thread);
        for (int i = countTL.getVolatile(thread) - 1; i >= 0; i--) {
            if (keyAt(entries, i).equal(sp)) {
                return returnAddressAt(entries, i);
            }
        }
        return Word.nullPointer();
    }

    /**
     * Like {@link #lookup}, but also returns null if the trampoline would reject the return address
     * (see {@link #trampolineTarget}).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer lookupValidTarget(IsolateThread thread, Pointer sp) {
        CodePointer result = lookup(thread, sp);
        return result.isNonNull() && isValidTarget(result) ? result : Word.nullPointer();
    }

    /**
     * Removes the entries of frames at or below {@code sp} of the current thread, which are dead
     * when execution continues in the frame with stack pointer {@code sp} (an exception handler,
     * or the caller of a deoptimized frame).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void dropAtOrBelow(Pointer sp) {
        int count = countTL.get();
        if (count == 0) {
            return;
        }
        Pointer entries = entriesTL.get();
        int newCount = count;
        while (newCount > 0 && keyAt(entries, newCount - 1).belowOrEqual(sp)) {
            newCount--;
        }
        if (newCount != count) {
            countTL.setVolatile(newCount);
        }
    }

    /**
     * Returns true if the current thread has entries for frames with a stack pointer in
     * {@code [low, high)}: such frames return through {@code S} and must not be copied to another
     * stack.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean hasEntriesIn(Pointer low, Pointer high) {
        Pointer entries = entriesTL.get();
        for (int i = countTL.get() - 1; i >= 0; i--) {
            Pointer key = keyAt(entries, i);
            if (key.aboveOrEqual(low) && key.belowThan(high)) {
                return true;
            }
        }
        return false;
    }

    /** Frees the DRS of a thread whose {@link IsolateThread} is freed. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void freeForThread(IsolateThread thread) {
        Pointer entries = entriesTL.get(thread);
        if (entries.isNonNull()) {
            entriesTL.set(thread, Word.nullPointer());
            countTL.set(thread, 0);
            capacityTL.set(thread, 0);
            UntrackedNullableNativeMemory.free(entries);
        }
    }

    /** Number of entries of the current thread, for tests. */
    public static int sizeForTesting() {
        return countTL.get();
    }

    /**
     * Test hook: replaces the return address ({@code returnAddress != 0}) or else the key of the
     * innermost entry of the current thread, to check that the trampoline rejects it.
     */
    @Uninterruptible(reason = "Modifies the deoptimization return stack.")
    public static void corruptInnermostEntryForTesting(long returnAddress, long key) {
        int count = countTL.get();
        VMError.guarantee(count > 0, "no deoptimization return stack entry");
        Pointer entry = entryAt(entriesTL.get(), count - 1);
        if (returnAddress != 0) {
            entry.writeLong(RETURN_ADDRESS_OFFSET, returnAddress);
        } else {
            entry.writeLong(0, key);
        }
    }

    /** Returns the current thread's DRS entry key for testing. */
    public static long innermostKeyForTesting() {
        int count = countTL.get();
        return count == 0 ? 0 : keyAt(entriesTL.get(), count - 1).rawValue();
    }

    /** For tests: true if the word at {@code sp - 8} is {@code S}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean returnsThroughTrampoline(Pointer sp) {
        return isTrampoline(FrameAccess.singleton().unsafeReadReturnAddress(sp));
    }
}
