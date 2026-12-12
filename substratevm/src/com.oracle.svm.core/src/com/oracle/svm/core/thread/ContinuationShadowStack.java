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
package com.oracle.svm.core.thread;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;

import java.util.concurrent.atomic.AtomicReference;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.graal.nodes.ReadShadowStackPointerNode;
import com.oracle.svm.core.graal.nodes.ShadowStackPushBarrierNode;
import com.oracle.svm.core.graal.nodes.ShadowStackSwitchNode;
import com.oracle.svm.core.graal.nodes.ShadowStackUnwindNode;
import com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator.Slot;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.code.UntetheredCodeInfo;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.options.Option;
import jdk.internal.ref.CleanerFactory;

/**
 * Shadow stacks of continuations (virtual threads) with CET shadow stacks ({@code -H:CFI=HW},
 * elide-dev/graal#337). Freezing a continuation copies its frames to the heap and thawing copies
 * them back, but the return addresses of those frames are also on the hardware shadow stack, which
 * no instruction available to user code can write. So each continuation runs on its own small
 * shadow stack, a <em>slot</em> from {@link ContinuationShadowStackAllocator}: its entries stay
 * there while the continuation is frozen, and are switched back in when it is thawed, on any
 * carrier thread.
 *
 * <h2>Switch points</h2> (all skipped without an active shadow stack, see {@link #isActive()})
 * <ul>
 * <li>First mount ({@code ContinuationInternals.enterSpecial1}): records the carrier's shadow stack
 * pointer ({@code carrierSsp}, whose top entry is the return into {@code enterSpecial0}) and
 * switches to the free token of the slot. The token left on the carrier is {@code carrierToken}.
 * {@code enterSpecial2} is then called on the slot.</li>
 * <li>Thaw ({@code ContinuationSupport.enter0}): after the frames are copied, switches to the token
 * that the yield left below the frozen entries; the top entry must be the return address of the
 * thawed {@code doYield1} frame, which is popped before the far return to it.</li>
 * <li>Yield ({@code ContinuationInternals.doYield1}): switches to {@code carrierToken}, which leaves a
 * token below the frozen entries, pops the carrier's entries up to and including the one at
 * {@code carrierSsp} and far-returns to {@code enterSpecial0} (an emulated return from
 * {@code enterSpecial1}).</li>
 * <li>Completion ({@code ContinuationInternals.enterSpecial2}): pops its own entry, which leaves the
 * slot empty, and switches back like a yield, which leaves the token of a free slot.</li>
 * </ul>
 * Mounts nest: a continuation mounted while another one runs on a slot uses that slot as its
 * carrier stack. The slot is allocated when the virtual thread is started; if none is available,
 * the start fails with an {@link OutOfMemoryError} (see {@link #beforeStart}).
 *
 * <h2>Depth bound and pinning</h2> A slot holds {@code slotSize} bytes. On mount, the stack
 * overflow boundary checked by every interruptible method is raised to
 * {@code sp - 2 * (ssp - slotBottom - reserve)}: every such frame uses at least 16 bytes of stack
 * and exactly 8 bytes of shadow stack. When the check fails on a slot, {@link #stackLimitSlowPath}
 * first recomputes the bound from the actual shadow stack pointer (frames are usually larger than
 * 16 bytes). If the slot is really full, it <em>chains</em> the method {@code M} that hit the bound
 * to the shadow stack of the thread: it pops its own entry, switches to the thread's shadow stack
 * (leaving a link token on the slot right below the entry of the return from {@code M}), pushes
 * the address of the barrier {@code B} there with a {@code call}, writes {@code B} into the return
 * address slot of {@code M}, and returns into {@code M}. {@code M} and its callees then run on the
 * thread's shadow stack with the real stack boundary, and the continuation is pinned. When
 * {@code M} returns, the return lands in {@code B} (it matches the pushed entry), which switches
 * back to the slot through the link token and returns to the real return address of {@code M}
 * (matching the genuine entry still on the slot). Exceptions that unwind past {@code M} do the
 * same in {@code ExceptionUnwind}. Stack walks translate {@code B} to the real return address (see
 * {@link #isChainBarrier}).
 * <p>
 * Code that is not checked (uninterruptible methods, native code without a thread state transition,
 * stubs, signal handlers) must fit into the {@code reserve} of the slot. Native calls with a
 * transition and VM operations (garbage collections) are executed off the slot, on the shadow
 * stack of the thread (see {@link #offSlotTokenTL}).
 */
public final class ContinuationShadowStack {

    public static class Options {
        @Option(help = "Size in bytes of the shadow stack of a continuation (virtual thread) in images built with -H:CFI=HW. A power of two, at least 1024. " +
                        "A continuation that gets deeper is pinned to its carrier thread until it returns below that depth.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackSize = new RuntimeOptionKey<>(2048);

        @Option(help = "Bytes of the shadow stack of a continuation (see ContinuationShadowStackSize) that are reserved for code without stack overflow checks, " +
                        "such as native code, uninterruptible VM code and signal handlers.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackReserve = new RuntimeOptionKey<>(1024);

        @Option(help = "Maximum number of 2 MiB shadow stack mappings for continuations in images built with -H:CFI=HW. " +
                        "Starting a virtual thread when no slot is free and the limit is reached fails with an OutOfMemoryError.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackMaxMappings = new RuntimeOptionKey<>(16384);
    }

    /** Without an active shadow stack: no switching. */
    static final byte MODE_NONE = 0;
    /** Runs on its own slot. */
    static final byte MODE_SLOT = 1;
    /** Runs on the shadow stack it was mounted from, pinned. */
    static final byte MODE_CARRIER = 2;

    /** Number of empty chunks that are kept mapped. */
    private static final int KEEP_EMPTY_CHUNKS = 4;

    /** Top of the slot that the thread executes on, or 0 if it executes on another shadow stack. */
    public static final FastThreadLocalWord<Pointer> slotTopTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.slotTop");
    /** Stack overflow boundary derived from the slot ({@link #slotTopTL}), or 0. */
    public static final FastThreadLocalWord<UnsignedWord> slotBoundTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.slotBound");
    /** While {@link #slotBoundTL} is set: the stack overflow boundary of the stack itself. */
    public static final FastThreadLocalWord<UnsignedWord> realBoundTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.realBound");
    /** While the thread executes on a slot: the restore token on the shadow stack of the thread. */
    public static final FastThreadLocalWord<Pointer> threadTokenTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.threadToken");
    /** While the thread executes off its slot: the token left on the slot, else 0. */
    public static final FastThreadLocalWord<Pointer> offSlotTokenTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.offSlotToken");
    /** While off the slot: the shadow stack pointer right after leaving it. */
    public static final FastThreadLocalWord<Pointer> offSlotSspTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.offSlotSsp");
    /** While off the slot: the saved {@link #slotTopTL}. */
    public static final FastThreadLocalWord<Pointer> offSlotTopTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.offSlotTop");
    /** While off the slot: the saved {@link #slotBoundTL}. */
    public static final FastThreadLocalWord<UnsignedWord> offSlotBoundTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.offSlotBound");
    /** While a method is chained: the link token on the slot, else 0. */
    public static final FastThreadLocalWord<Pointer> chainLinkTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainLink");
    /** While a method is chained: the address of the barrier {@code B}, else 0. */
    public static final FastThreadLocalWord<Pointer> chainBarrierTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainBarrier");
    /** While a method is chained: the stack pointer that the chained method returns to. */
    public static final FastThreadLocalWord<Pointer> chainSpTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainSp");
    /** While a method is chained: its real return address. */
    public static final FastThreadLocalWord<Pointer> chainReturnAddressTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainReturnAddress");
    /** While a method is chained: the saved {@link #slotTopTL}. */
    public static final FastThreadLocalWord<Pointer> chainTopTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainTop");
    /** While a method is chained: the saved {@link #slotBoundTL}. */
    public static final FastThreadLocalWord<UnsignedWord> chainBoundTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainBound");

    public static final SubstrateForeignCallDescriptor STACK_LIMIT_SLOW_PATH = SnippetRuntime.findForeignCall(ContinuationShadowStack.class, "stackLimitSlowPath", NO_SIDE_EFFECT);

    private static final AtomicReference<ContinuationShadowStackAllocator> ALLOCATOR = new AtomicReference<>();
    /** Copies of the options, read by uninterruptible code. */
    private static int slotSize;
    private static int reserve;
    private static volatile boolean allocatorFailed;

    private ContinuationShadowStack() {
    }

    /** True if continuations run on their own shadow stacks when a shadow stack is active. */
    @Fold
    public static boolean enabled() {
        return SubstrateControlFlowIntegrity.useShadowStack() && ContinuationSupport.isSupported();
    }

    /** True if a shadow stack is active for the current thread. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isActive() {
        return ReadShadowStackPointerNode.readShadowStackPointer().isNonNull();
    }

    @Fold
    static boolean hasBackend() {
        return ImageSingletons.contains(ContinuationShadowStackAllocator.Backend.class);
    }

    /**
     * The allocator, or {@code null} if continuations cannot get slots. Lock free: called on a
     * carrier thread while its current thread is a virtual thread that is not running yet, so
     * that monitor contention must not try to unmount it (see {@link #prepareFirstMount}).
     */
    public static ContinuationShadowStackAllocator getAllocator() {
        ContinuationShadowStackAllocator result = ALLOCATOR.get();
        if (result == null && hasBackend() && !allocatorFailed) {
            int size = Options.ContinuationShadowStackSize.getValue();
            int reserveBytes = Options.ContinuationShadowStackReserve.getValue();
            if (Integer.bitCount(size) != 1 || size < 1024 || size > ContinuationShadowStackAllocator.CHUNK_SIZE / 2 || reserveBytes < 0 || reserveBytes > size / 2) {
                allocatorFailed = true;
                throw new IllegalArgumentException("ContinuationShadowStackSize must be a power of two of at least 1024 bytes, and ContinuationShadowStackReserve at most half of it");
            }
            slotSize = size;
            reserve = reserveBytes;
            ContinuationShadowStackAllocator created = new ContinuationShadowStackAllocator(ImageSingletons.lookup(ContinuationShadowStackAllocator.Backend.class), size,
                            Options.ContinuationShadowStackMaxMappings.getValue(), KEEP_EMPTY_CHUNKS);
            result = ALLOCATOR.compareAndSet(null, created) ? created : ALLOCATOR.get();
        }
        return result;
    }

    /**
     * Called when a virtual thread is started, on the starting thread, before the thread is
     * submitted to its scheduler: gets the slot of its continuation. If no slot is available (the
     * shadow stack mappings are exhausted, see {@link Options#ContinuationShadowStackMaxMappings}),
     * the start fails with an {@link OutOfMemoryError}, like the start of a platform thread whose
     * stack cannot be allocated.
     * <p>
     * Running such a continuation pinned on the shadow stack of its carrier instead does not
     * degrade gracefully: a pinned virtual thread that parks blocks its carrier, so a scheduler
     * with more unscheduled threads than carriers stops making progress as soon as all carriers are
     * blocked by pinned threads that wait for threads that never get to run (a hang, reproduced with
     * many parked threads and a small mapping limit).
     */
    public static void beforeStart(Target_jdk_internal_vm_Continuation c) {
        if (!enabled() || c.shstkPrepared) {
            return;
        }
        if (!prepare(c, false)) {
            ContinuationShadowStackAllocator a = getAllocator();
            throw new OutOfMemoryError(exhaustedMessage(a));
        }
    }

    private static String exhaustedMessage(ContinuationShadowStackAllocator a) {
        if (a == null) {
            return "Cannot start virtual thread: continuation shadow stacks are not available";
        }
        return "Cannot start virtual thread: continuation shadow stacks exhausted (" + a.getChunkCount() + " of at most " + a.getMaxChunks() + " shadow stack mappings of " +
                        (ContinuationShadowStackAllocator.CHUNK_SIZE >> 20) + " MiB in use by " + a.getUsedSlots() + " continuations, " + a.getMapFailures() +
                        " failed mappings; see -XX:ContinuationShadowStackMaxMappings)";
    }

    /**
     * Chooses where a continuation runs, at its first mount, if that was not done when its virtual
     * thread was started ({@link #beforeStart}). Not uninterruptible: may map a chunk and allocate.
     */
    static void prepareFirstMount(Target_jdk_internal_vm_Continuation c) {
        if (!enabled() || c.shstkPrepared) {
            return;
        }
        /*
         * The current thread is the virtual thread of c, which is mounted but has not entered c
         * yet: it must not try to yield, for example on monitor contention in the Cleaner. Pinning
         * makes it block its carrier instead.
         */
        c.pinCount++;
        try {
            /* Not expected (beforeStart got the slot): run pinned on the carrier if there is none. */
            prepare(c, true);
        } finally {
            c.pinCount--;
        }
    }

    /**
     * Chooses the mode of {@code c} and gets its slot. Returns false if a slot is needed but none is
     * available: then {@code c} is only prepared (to run pinned on its carrier) if
     * {@code carrierFallback} is set.
     */
    private static boolean prepare(Target_jdk_internal_vm_Continuation c, boolean carrierFallback) {
        assert c.shstkSlot == null;
        if (!isActive()) {
            c.shstkMode = MODE_NONE;
            c.shstkPrepared = true;
            return true;
        }
        ContinuationShadowStackAllocator a = getAllocator();
        Slot slot;
        try {
            slot = a == null ? null : a.allocate();
        } catch (RuntimeException e) {
            /*
             * The shadow stack memory of a free slot was changed, or an internal error: not
             * recoverable, and an exception would be lost in the scheduler.
             */
            throw VMError.shouldNotReachHere(e);
        }
        if (slot == null) {
            if (carrierFallback) {
                c.shstkMode = MODE_CARRIER;
                c.shstkPrepared = true;
            }
            return false;
        }
        c.shstkSlot = slot;
        c.shstkMode = MODE_SLOT;
        c.shstkPrepared = true;
        /*
         * Registered here and not at the first yield: afterUnmount must not block, because after
         * a yield the state of the virtual thread is a transition state (for example YIELDING)
         * that blocking on a monitor would overwrite, so that the scheduler would lose the thread.
         */
        CleanerFactory.cleaner().register(c, slot);
        return true;
    }

    /**
     * Called after the continuation was unmounted, by a yield or by completion (on the carrier),
     * and before the scheduler sees the virtual thread in its new state: must not block (see
     * {@link #prepareFirstMount}). Frees the slot of a completed continuation; the slot of a frozen
     * one is freed by the Cleaner when the continuation becomes unreachable.
     */
    static void afterUnmount(Target_jdk_internal_vm_Continuation c) {
        if (!enabled()) {
            return;
        }
        Slot slot = c.shstkSlot;
        if (slot != null && c.stored == null) {
            c.shstkSlot = null;
            /*
             * Not Cleanable.clean(), which locks the list of the Cleaner. The registration stays
             * until c is collected; releasing a slot a second time does nothing.
             */
            slot.run();
        }
    }

    /** The slot of {@code c}, or null. For tests. */
    public static Slot getSlot(Target_jdk_internal_vm_Continuation c) {
        return c.shstkSlot;
    }

    /** Records the token that a yield left below the frozen entries of the slot of {@code c}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void setFrozenToken(Target_jdk_internal_vm_Continuation c, Pointer token) {
        c.shstkSlot.frozenToken = token.rawValue();
    }

    /** Returns and clears the token of the frozen entries of the slot of {@code c}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static Pointer takeFrozenToken(Target_jdk_internal_vm_Continuation c) {
        Slot slot = c.shstkSlot;
        long token = slot.frozenToken;
        VMError.guarantee(token != 0 && token >= slot.getBottom() && token < slot.getTop(), "Continuation shadow stack: invalid frozen token");
        slot.frozenToken = 0;
        return Word.pointer(token);
    }

    /**
     * Whether the frames of the current continuation {@code c} can be frozen: they must all be
     * on its slot. Not when it runs on the shadow stack of its carrier, or when (a method of) it
     * is chained or in a native call (then {@link #slotTopTL} is 0).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean canYield(Target_jdk_internal_vm_Continuation c) {
        if (!enabled() || c.shstkMode == MODE_NONE) {
            return true;
        }
        return c.shstkMode == MODE_SLOT && slotTopTL.get().rawValue() == c.shstkSlot.getTop();
    }

    /** The stack overflow boundary of the stack itself (not of the slot). */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static UnsignedWord getRealBoundary() {
        UnsignedWord slotBound = slotBoundTL.get();
        return slotBound.notEqual(0) ? realBoundTL.get() : StackOverflowCheckImpl.stackBoundaryTL.get();
    }

    /**
     * Sets the real stack overflow boundary (for changes of the yellow zone): while a slot bound is
     * in effect, the effective boundary is the higher of both.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void setRealBoundary(UnsignedWord real) {
        UnsignedWord slotBound = slotBoundTL.get();
        if (slotBound.notEqual(0)) {
            realBoundTL.set(real);
            StackOverflowCheckImpl.stackBoundaryTL.set(max(real, slotBound));
        } else {
            StackOverflowCheckImpl.stackBoundaryTL.set(real);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void setSlotBound(UnsignedWord slotBound, UnsignedWord real) {
        slotBoundTL.set(slotBound);
        realBoundTL.set(real);
        StackOverflowCheckImpl.stackBoundaryTL.set(max(real, slotBound));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static UnsignedWord max(UnsignedWord a, UnsignedWord b) {
        return a.aboveThan(b) ? a : b;
    }

    /**
     * The stack overflow boundary for a thread with stack pointer {@code sp} and shadow stack
     * pointer {@code ssp} on a slot with lowest address {@code bottom}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static UnsignedWord computeBound(Pointer sp, Pointer ssp, UnsignedWord bottom) {
        long room = ssp.rawValue() - bottom.rawValue() - reserve;
        if (room <= 0) {
            return sp;
        }
        return sp.subtract(Word.unsigned(2 * room));
    }

    /**
     * Updates the thread locals after the thread switched onto the slot of {@code c} (stack pointer
     * {@code sp} and shadow stack pointer {@code ssp} after the mount). Saves the previous state in
     * {@code c}. The state of a native call or VM operation that the carrier executes off its own
     * slot is saved too (the continuation was mounted from an upcall): it is only needed after the
     * continuation is unmounted again. The chain state is not saved: it describes frames of the
     * carrier, and a continuation does not chain while another method is chained.
     */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    static void enterSlot(Target_jdk_internal_vm_Continuation c, Pointer sp, Pointer ssp) {
        Slot slot = c.shstkSlot;
        UnsignedWord real = getRealBoundary();
        Pointer previousTop = slotTopTL.get();
        c.shstkSavedSlotTop = previousTop;
        c.shstkSavedSlotBound = slotBoundTL.get();
        c.shstkSavedThreadToken = threadTokenTL.get();
        c.shstkSavedOffSlotToken = offSlotTokenTL.get();
        c.shstkSavedOffSlotSsp = offSlotSspTL.get();
        c.shstkSavedOffSlotTop = offSlotTopTL.get();
        c.shstkSavedOffSlotBound = offSlotBoundTL.get();
        offSlotTokenTL.set(Word.nullPointer());
        offSlotSspTL.set(Word.nullPointer());
        offSlotTopTL.set(Word.nullPointer());
        offSlotBoundTL.set(Word.zero());
        if (previousTop.isNull()) {
            /* Mounted from the shadow stack of the thread. */
            threadTokenTL.set(c.shstkCarrierToken);
        }
        slotTopTL.set(Word.pointer(slot.getTop()));
        setSlotBound(computeBound(sp, ssp, Word.unsigned(slot.getBottom())), real);
    }

    /** Restores the thread locals saved by {@link #enterSlot}, after switching back. */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    static void exitSlot(Target_jdk_internal_vm_Continuation c) {
        VMError.guarantee(offSlotTokenTL.get().isNull() && slotTopTL.get().rawValue() == c.shstkSlot.getTop(), "Continuation shadow stack: unmounting off the slot");
        UnsignedWord real = getRealBoundary();
        slotTopTL.set(c.shstkSavedSlotTop);
        threadTokenTL.set(c.shstkSavedThreadToken);
        offSlotTokenTL.set(c.shstkSavedOffSlotToken);
        offSlotSspTL.set(c.shstkSavedOffSlotSsp);
        offSlotTopTL.set(c.shstkSavedOffSlotTop);
        offSlotBoundTL.set(c.shstkSavedOffSlotBound);
        UnsignedWord savedBound = c.shstkSavedSlotBound;
        if (savedBound.notEqual(0)) {
            setSlotBound(savedBound, real);
        } else {
            slotBoundTL.set(Word.zero());
            StackOverflowCheckImpl.stackBoundaryTL.set(real);
        }
        c.shstkSavedSlotTop = Word.nullPointer();
        c.shstkSavedSlotBound = Word.zero();
        c.shstkSavedThreadToken = Word.nullPointer();
        c.shstkSavedOffSlotToken = Word.nullPointer();
        c.shstkSavedOffSlotSsp = Word.nullPointer();
        c.shstkSavedOffSlotTop = Word.nullPointer();
        c.shstkSavedOffSlotBound = Word.zero();
    }

    /**
     * Pops shadow stack entries so that {@code entry} is on top, after checking that it holds
     * {@code expected}. Fatal error on a mismatch: the shadow stack does not match the stack.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void checkEntry(Pointer entry, CodePointer expected) {
        if (entry.isNonNull()) {
            VMError.guarantee(((UnsignedWord) entry.readWord(0)).equal((UnsignedWord) expected), "Continuation shadow stack: the shadow stack does not match the stack");
        }
    }

    /** Any non-null object: its address is a non-zero result of {@link #stackLimitSlowPath}. */
    private static final Object CONTINUE = new Object();

    /**
     * Slow path of the stack overflow check of a method {@code M} with a shadow stack (see the class
     * comment), called from {@code M} after its frame is set up when its stack pointer is at or
     * below the boundary plus {@code deoptFrameSize}. Returns 0 if {@code M} must throw a
     * {@link StackOverflowError}, and non-zero if it can continue: the boundary of the slot was
     * lowered, or {@code M} was chained to the shadow stack of the thread (then this method returns
     * with a far return).
     */
    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = "Switches shadow stacks; runs without a stack overflow check.")
    @NeverInline("Accesses the caller stack pointer and return address.")
    private static long stackLimitSlowPath(long deoptFrameSize) {
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return 0;
        }
        Pointer top = slotTopTL.get();
        if (top.isNull()) {
            return 0;
        }
        Pointer callerSp = KnownIntrinsics.readCallerStackPointer();
        CodePointer callerIp = KnownIntrinsics.readReturnAddress();
        UnsignedWord real = realBoundTL.get();
        if (callerSp.belowOrEqual(real.add(Word.unsigned(deoptFrameSize)))) {
            /* The stack itself overflows. */
            return 0;
        }
        /* Our own entry is on top, the entry of the return from M below it. */
        Pointer ssp = ReadShadowStackPointerNode.readShadowStackPointer();
        Pointer returnEntry = ssp.add(FrameAccess.returnAddressSize());

        UnsignedWord bound = computeBound(callerSp, returnEntry, top.subtract(slotSize));
        if (bound.belowThan(slotBoundTL.get()) && callerSp.aboveThan(max(real, bound).add(Word.unsigned(deoptFrameSize)))) {
            /* Frames were larger than the minimum: there is room on the slot after all. */
            setSlotBound(bound, real);
            return 1;
        }
        if (chainBarrierTL.get().isNonNull()) {
            /* Another method is chained already (a continuation mounted below it): no nesting. */
            return 0;
        }

        /* The slot is full: chain M to the shadow stack of the thread. */
        long frameSize = lookupTotalFrameSize(callerIp);
        Pointer returnAddressSlot = callerSp.add(Word.unsigned(frameSize)).subtract(FrameAccess.returnAddressSize());
        CodePointer realReturnAddress = returnAddressSlot.readWord(0);
        if (!((UnsignedWord) returnEntry.readWord(0)).equal((UnsignedWord) realReturnAddress) || threadTokenTL.get().isNull()) {
            /* Not expected. Not chaining is safe: M throws a StackOverflowError. */
            return 0;
        }

        ShadowStackUnwindNode.unwindTo(returnEntry);
        /* The link token is left right below the entry of the return from M. */
        Pointer link = ShadowStackSwitchNode.switchTo(threadTokenTL.get());
        CodePointer barrier = ShadowStackPushBarrierNode.pushBarrier();

        chainReturnAddressTL.set((Pointer) realReturnAddress);
        chainSpTL.set(returnAddressSlot.add(FrameAccess.returnAddressSize()));
        chainTopTL.set(top);
        chainBoundTL.set(slotBoundTL.get());
        chainLinkTL.set(link);
        slotTopTL.set(Word.nullPointer());
        slotBoundTL.set(Word.zero());
        StackOverflowCheckImpl.stackBoundaryTL.set(real);
        /* Publish the barrier before writing it into the frame (stack walks translate it). */
        chainBarrierTL.set((Pointer) barrier);
        returnAddressSlot.writeWord(0, barrier);

        KnownIntrinsics.farReturn(CONTINUE, callerSp, callerIp, true);
        throw VMError.shouldNotReachHereAtRuntime();
    }

    @Uninterruptible(reason = "Prevent the code from being freed.")
    private static long lookupTotalFrameSize(CodePointer ip) {
        UntetheredCodeInfo untetheredInfo = CodeInfoTable.lookupCodeInfo(ip);
        VMError.guarantee(untetheredInfo.isNonNull(), "Continuation shadow stack: stack limit reached in unknown code");
        Object tether = CodeInfoAccess.acquireTether(untetheredInfo);
        try {
            CodeInfo info = CodeInfoAccess.convert(untetheredInfo, tether);
            return CodeInfoAccess.lookupTotalFrameSize(info, ip);
        } finally {
            CodeInfoAccess.releaseTether(untetheredInfo, tether);
        }
    }

    /**
     * Whether the return address {@code ip}, read from the slot below the frame with stack pointer
     * {@code sp} of {@code thread}, is the chain barrier.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isChainBarrier(IsolateThread thread, CodePointer ip, Pointer sp) {
        if (!enabled() || ip.isNull()) {
            return false;
        }
        return ip.equal(chainBarrierTL.get(thread)) && sp.equal(chainSpTL.get(thread));
    }

    /** The real return address of the chained method, see {@link #isChainBarrier}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer getChainReturnAddress(IsolateThread thread) {
        return (CodePointer) chainReturnAddressTL.get(thread);
    }

    /**
     * For exception unwinding: if the frame with stack pointer {@code frameSp} is returned into
     * through the chain barrier (whose entry on the shadow stack of the thread is at
     * {@code entry}), returns the entry of the real return address on the slot, else {@code entry}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer slotEntryOfChainBarrier(Pointer entry, Pointer frameSp) {
        Pointer barrier = chainBarrierTL.get();
        if (barrier.isNull() || !frameSp.equal(chainSpTL.get()) || !((UnsignedWord) entry.readWord(0)).equal(barrier)) {
            return entry;
        }
        return chainLinkTL.get().add(FrameAccess.returnAddressSize());
    }

    /** The token to switch to when an exception unwinds past the chained method. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getChainLink() {
        return chainLinkTL.get();
    }

    /**
     * Restores the thread locals of the slot after the thread switched back to it from a chained
     * method: the same as the barrier {@code B} does on a return (see the AMD64 backend).
     */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    public static void afterUnchain() {
        UnsignedWord real = StackOverflowCheckImpl.stackBoundaryTL.get();
        slotTopTL.set(chainTopTL.get());
        setSlotBound(chainBoundTL.get(), real);
        chainLinkTL.set(Word.nullPointer());
        chainBarrierTL.set(Word.nullPointer());
        chainSpTL.set(Word.nullPointer());
        chainReturnAddressTL.set(Word.nullPointer());
    }

    /**
     * The highest address of the shadow stack that the thread executes on, if it is a slot, else
     * null. Searches on the shadow stack must not go beyond it.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getCurrentSlotTop() {
        if (!enabled()) {
            return Word.nullPointer();
        }
        return slotTopTL.get();
    }
}
