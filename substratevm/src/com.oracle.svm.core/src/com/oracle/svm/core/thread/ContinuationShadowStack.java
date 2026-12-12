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

import java.util.concurrent.atomic.AtomicLongArray;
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
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator.Budget;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator.Slot;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.code.UntetheredCodeInfo;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBytes;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.guest.staging.core.thread.ThreadListener;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.options.Option;
import jdk.internal.ref.CleanerFactory;
import jdk.internal.ref.PhantomCleanable;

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
 * that the yield left below the frozen entries (of the innermost segment, see below); the top entry
 * must be the return address of the thawed {@code doYield1} frame, which is popped before the far
 * return to it.</li>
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
 * <h2>Depth bound and chained segments</h2> A slot holds {@code slotSize} bytes. On mount, the stack
 * overflow boundary checked by every interruptible method is raised to
 * {@code sp - 2 * (ssp - segmentBottom - reserve)}: every such frame uses at least 16 bytes of
 * stack and exactly 8 bytes of shadow stack. When the check fails on a segment,
 * {@link #stackLimitSlowPath} first recomputes the bound from the actual shadow stack pointer
 * (frames are usually larger than 16 bytes). The lower bound holds only for the method {@code M}
 * that hit it and its callees, so {@code M} returns through the barrier {@code B} (see below),
 * which restores the bound of its caller: a <em>bound record</em>, without a switch. If the
 * segment is really full, it <em>chains</em> the
 * method {@code M} that hit the bound to a larger segment: it pops its own entry, switches to the
 * free token of the new segment (leaving a <em>link</em> token on the old segment right below the
 * entry of the return from {@code M}), pushes the address of the barrier {@code B} there with a
 * {@code call}, records the link in a <em>chain record</em>, writes {@code B} into the return
 * address slot of {@code M}, and returns into {@code M}. When {@code M} returns, the return lands in
 * {@code B} (it matches the pushed entry), which switches back to the old segment through the link
 * token (leaving the new segment empty, with its free token) and returns to the real return address
 * of {@code M} (matching the genuine entry still on the old segment). Exceptions that unwind past
 * {@code M} do the same in {@code ExceptionUnwind}. Stack walks translate {@code B} to the real
 * return address (see {@link #translateReturnAddress}).
 * <p>
 * Segments, in chain order: the slot ({@code S}, default 2 KiB), a <em>large</em> segment
 * ({@code L}, default 64 KiB, slots of 16 MiB chunks, each its own mapping so that only the
 * pages it uses are resident), a <em>huge</em> segment ({@code XL}, half
 * the carrier's stack size, a dedicated mapping), and finally the shadow stack of the carrier
 * thread itself. {@code L} and {@code XL} belong to the continuation: they stay with its frozen
 * frames, so a continuation chained to them can still yield (its chain records are saved with the
 * frames, relative to their base, and {@code B} is replaced by the real return addresses in the
 * frozen copy). A continuation chained to the carrier's shadow stack is pinned until {@code M}
 * returns. The carrier holds one spare {@code L} and {@code XL} (taken by the slow path, which cannot
 * allocate, and refilled before the next mount); when none is available (the mapping limits are
 * reached), the chain goes to the carrier's shadow stack, pinned. Pinning is only used there: it
 * affects only threads deeper than {@code L}, and the alternative, an error thrown from an
 * arbitrary method of a running computation, loses work.
 * <p>
 * Code that is not checked (uninterruptible methods, native code without a thread state transition,
 * stubs, signal handlers) must fit into the {@code reserve} of a segment (see docs/CFI.md for the
 * audit). Native calls with a transition and VM operations (garbage collections) are executed off
 * the segment, on the shadow stack of the thread (see {@link #offSlotTokenTL}).
 */
public final class ContinuationShadowStack {

    public static class Options {
        @Option(help = "Size in bytes of the shadow stack of a continuation (virtual thread) in images built with -H:CFI=HW. A power of two, at least 1024. " +
                        "A continuation that gets deeper continues on a larger shadow stack segment (see ContinuationShadowStackLargeSize).")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackSize = new RuntimeOptionKey<>(2048);

        @Option(help = "Bytes of each shadow stack segment of a continuation (see ContinuationShadowStackSize) that are reserved for code without stack overflow checks, " +
                        "such as native code without a thread state transition, uninterruptible VM code and signal handlers.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackReserve = new RuntimeOptionKey<>(1024);

        @Option(help = "Maximum number of shadow stack mappings for continuations in images built with -H:CFI=HW: chunks of 2 MiB for their slots " +
                        "and of 16 MiB for large segments. Starting a virtual thread when no slot is free and the limit is reached fails with an OutOfMemoryError.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackMaxMappings = new RuntimeOptionKey<>(16384);

        @Option(help = "Size in bytes of the large shadow stack segment that a continuation continues on when its slot is full (-H:CFI=HW). " +
                        "A power of two between 4096 and 8 MiB.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackLargeSize = new RuntimeOptionKey<>(64 * 1024);

        @Option(help = "Size in bytes of the huge shadow stack segment (a dedicated mapping) that a continuation continues on when its large segment is full (-H:CFI=HW). " +
                        "0: half of the stack size of the carrier thread, rounded up to a power of two.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackHugeSize = new RuntimeOptionKey<>(0);

        @Option(help = "Maximum number of huge shadow stack segments of continuations (see ContinuationShadowStackHugeSize), one mapping each. " +
                        "Beyond it, a continuation whose large segment is full continues on the shadow stack of its carrier thread, pinned.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackMaxHugeMappings = new RuntimeOptionKey<>(8192);

        @Option(help = "Diagnostic: if positive, the slow paths of stack overflow checks and safepoint checks verify that code on a continuation shadow stack segment " +
                        "stays at least this many bytes above the bottom of the segment (set it to ContinuationShadowStackReserve to verify the reserve), " +
                        "and fail with a fatal error if not. 0 (the default) disables the check.")//
        public static final RuntimeOptionKey<Integer> ContinuationShadowStackCheckReserve = new RuntimeOptionKey<>(0);

        @Option(help = "Diagnostic: print statistics of continuation shadow stacks at exit (-H:CFI=HW): mappings and segments per class, chained methods, " +
                        "and the distribution of the shadow stack depth of continuations when they yield.")//
        public static final RuntimeOptionKey<Boolean> ContinuationShadowStackStatistics = new RuntimeOptionKey<>(false);
    }

    /** Without an active shadow stack: no switching. */
    static final byte MODE_NONE = 0;
    /** Runs on its own slot. */
    static final byte MODE_SLOT = 1;
    /** Runs on the shadow stack it was mounted from, pinned. */
    static final byte MODE_CARRIER = 2;

    /* Kinds of chained segments, see chain records. */
    static final long KIND_LARGE = 1;
    static final long KIND_HUGE = 2;
    static final long KIND_THREAD = 3;

    /*
     * A chain record (one per chained method, innermost last, in chainRecordsTL). Absolute
     * addresses while mounted; REC_SP and REC_PREV_BOUND are saved relative to the base of the
     * frames while frozen.
     */
    /**
     * The link token on the previous segment, or 0 for a <em>bound record</em>: the method was not
     * chained to another segment, but returns through {@code B} only to restore the stack overflow
     * boundary of its caller (see {@link #stackLimitSlowPath}).
     */
    public static final int REC_LINK = 0;
    /** The real return address of the chained method. */
    public static final int REC_RETURN_ADDRESS = 8;
    /** The stack pointer that the chained method returns to (its return address slot is below). */
    public static final int REC_SP = 16;
    /** {@link #slotTopTL} of the previous segment. */
    public static final int REC_PREV_TOP = 24;
    /** {@link #slotBoundTL} of the previous segment. */
    public static final int REC_PREV_BOUND = 32;
    /**
     * The address right above the entry of {@code B} on the chained segment (the top of the segment).
     * For a bound record, the top of the segment the method runs on.
     */
    public static final int REC_BARRIER_TOP = 40;
    /** The lowest address of the chained segment, 0 for the shadow stack of the thread. */
    public static final int REC_BOTTOM = 48;
    /** One of the KIND_* constants. */
    public static final int REC_KIND = 56;
    /**
     * The address of {@code B} that was pushed for the chained method (the code of the slow path
     * that pushes it can be duplicated by the compiler, so there can be more than one).
     */
    public static final int REC_BARRIER = 64;
    public static final int RECORD_SIZE = 72;
    private static final int RECORD_WORDS = RECORD_SIZE / 8;
    /** Chain records per thread (nested continuations share them). */
    static final int MAX_CHAIN_RECORDS = 24;
    /**
     * Records that bound records leave free for chaining to the next segments (the large and huge
     * segment and the shadow stack of the thread, of this and of a nested continuation).
     */
    private static final int CHAIN_RECORDS_KEPT_FOR_CHAINING = 8;

    /** Number of empty chunks that are kept mapped. */
    private static final int KEEP_EMPTY_CHUNKS = 4;
    private static final int KEEP_EMPTY_LARGE_CHUNKS = 1;
    private static final int KEEP_EMPTY_HUGE_MAPPINGS = 2;
    /** Size of the chunks of large segments. */
    static final long LARGE_CHUNK_SIZE = 16L * 1024 * 1024;
    /**
     * Large segments mapped at once. Each is its own mapping (adjacent ones merge), so that only
     * the pages a continuation uses become resident (minting would commit all of them).
     */
    private static final int LARGE_MAP_BATCH = 4;

    /**
     * Top of the segment that the thread executes on, or 0 if it executes on the shadow stack of
     * the thread.
     */
    public static final FastThreadLocalWord<Pointer> slotTopTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.slotTop");
    /** Stack overflow boundary derived from the segment ({@link #slotTopTL}), or 0. */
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
    /** The chain records of the thread, see {@link #REC_LINK}. */
    public static final FastThreadLocalBytes<Pointer> chainRecordsTL = FastThreadLocalFactory.createBytes(() -> MAX_CHAIN_RECORDS * RECORD_SIZE, "ContinuationShadowStack.chainRecords");
    /** Number of chain records in use. */
    public static final FastThreadLocalWord<UnsignedWord> chainCountTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainCount");
    /** The innermost chain record in use, or 0. */
    public static final FastThreadLocalWord<Pointer> chainRecordTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainRecord");
    /** Index of the first chain record of the continuation that is mounted on the thread. */
    public static final FastThreadLocalWord<UnsignedWord> chainBaseTL = FastThreadLocalFactory.createWord("ContinuationShadowStack.chainBase");
    /** The large segment of the mounted continuation, or null. */
    static final FastThreadLocalObject<Slot> activeLargeTL = FastThreadLocalFactory.createObject(Slot.class, "ContinuationShadowStack.activeLarge");
    /** The huge segment of the mounted continuation, or null. */
    static final FastThreadLocalObject<Slot> activeHugeTL = FastThreadLocalFactory.createObject(Slot.class, "ContinuationShadowStack.activeHuge");
    /** A free large segment for the next chain on this thread, or null. */
    static final FastThreadLocalObject<Slot> spareLargeTL = FastThreadLocalFactory.createObject(Slot.class, "ContinuationShadowStack.spareLarge");
    /** A free huge segment for the next chain on this thread, or null. */
    static final FastThreadLocalObject<Slot> spareHugeTL = FastThreadLocalFactory.createObject(Slot.class, "ContinuationShadowStack.spareHuge");

    public static final SubstrateForeignCallDescriptor STACK_LIMIT_SLOW_PATH = SnippetRuntime.findForeignCall(ContinuationShadowStack.class, "stackLimitSlowPath", NO_SIDE_EFFECT);

    /** The allocators of slots, large segments and huge segments. */
    private record Allocators(ContinuationShadowStackAllocator slots, ContinuationShadowStackAllocator large, ContinuationShadowStackAllocator huge) {
    }

    private static final AtomicReference<Allocators> ALLOCATORS = new AtomicReference<>();
    /** Copies of the options, read by uninterruptible code. */
    private static int slotSize;
    /** See {@link Options#ContinuationShadowStackCheckReserve}; set before the first slot exists. */
    private static int checkReserveBytes;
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
     * The slot allocator, or {@code null} if continuations cannot get slots. Lock free: called on a
     * carrier thread while its current thread is a virtual thread that is not running yet, so that
     * monitor contention must not try to unmount it (see {@link #prepareFirstMount}).
     */
    public static ContinuationShadowStackAllocator getAllocator() {
        Allocators result = getAllocators();
        return result == null ? null : result.slots();
    }

    private static Allocators getAllocators() {
        Allocators result = ALLOCATORS.get();
        if (result == null && hasBackend() && !allocatorFailed) {
            int size = Options.ContinuationShadowStackSize.getValue();
            int reserveBytes = Options.ContinuationShadowStackReserve.getValue();
            int largeSize = Options.ContinuationShadowStackLargeSize.getValue();
            int hugeSize = Options.ContinuationShadowStackHugeSize.getValue();
            if (hugeSize == 0) {
                hugeSize = defaultHugeSize(largeSize);
            }
            if (Integer.bitCount(size) != 1 || size < 1024 || size > ContinuationShadowStackAllocator.CHUNK_SIZE / 2 || reserveBytes < 0 || reserveBytes > size / 2 ||
                            Integer.bitCount(largeSize) != 1 || largeSize < 4096 || largeSize > LARGE_CHUNK_SIZE / 2 ||
                            Integer.bitCount(hugeSize) != 1 || hugeSize < 4096) {
                allocatorFailed = true;
                throw new IllegalArgumentException("ContinuationShadowStackSize must be a power of two of at least 1024 bytes, ContinuationShadowStackReserve at most half of it, " +
                                "ContinuationShadowStackLargeSize a power of two between 4096 bytes and 8 MiB, and ContinuationShadowStackHugeSize 0 or a power of two of at least 4096 bytes");
            }
            slotSize = size;
            reserve = reserveBytes;
            checkReserveBytes = Math.max(0, Options.ContinuationShadowStackCheckReserve.getValue());
            if (Options.ContinuationShadowStackStatistics.getValue()) {
                Statistics.enable(size);
            }
            ContinuationShadowStackAllocator.Backend backend = ImageSingletons.lookup(ContinuationShadowStackAllocator.Backend.class);
            /* Slots and large segments share the limit of mappings. */
            Budget budget = new Budget(Options.ContinuationShadowStackMaxMappings.getValue());
            Allocators created = new Allocators(
                            new ContinuationShadowStackAllocator(backend, ContinuationShadowStackAllocator.CHUNK_SIZE, size, ContinuationShadowStackAllocator.MINT_BATCH, budget, KEEP_EMPTY_CHUNKS),
                            new ContinuationShadowStackAllocator(backend, LARGE_CHUNK_SIZE, largeSize, LARGE_MAP_BATCH, budget, KEEP_EMPTY_LARGE_CHUNKS, true),
                            new ContinuationShadowStackAllocator(backend, hugeSize, hugeSize, 0, new Budget(Options.ContinuationShadowStackMaxHugeMappings.getValue()), KEEP_EMPTY_HUGE_MAPPINGS));
            result = ALLOCATORS.compareAndSet(null, created) ? created : ALLOCATORS.get();
        }
        return result;
    }

    /** Half of the stack of the current thread, rounded up to a power of two. */
    private static int defaultHugeSize(int largeSize) {
        long stackSize = VMThreads.StackBase.get().subtract(VMThreads.StackEnd.get()).rawValue();
        long half = Math.min(Math.max(stackSize / 2, 2L * largeSize), 1L << 30);
        return (int) Long.highestOneBit(half * 2 - 1);
    }

    /** The allocator of large segments, see {@link #getAllocator}. */
    public static ContinuationShadowStackAllocator getLargeAllocator() {
        Allocators result = getAllocators();
        return result == null ? null : result.large();
    }

    /** The allocator of huge segments, see {@link #getAllocator}. */
    public static ContinuationShadowStackAllocator getHugeAllocator() {
        Allocators result = getAllocators();
        return result == null ? null : result.huge();
    }

    /**
     * The segments that a continuation owns: its slot, and the large and huge segments that it
     * chained to. Also the registration with the {@linkplain CleanerFactory#cleaner() common
     * cleaner} that frees them when the continuation becomes unreachable: a
     * {@link PhantomCleanable} of the continuation itself rather than a separate cleanable with
     * this as its action, which saves an object per continuation (millions of virtual threads).
     * It only references the continuation phantomly.
     */
    static final class Segments extends PhantomCleanable<Object> implements Runnable {
        final Slot slot;
        Slot large;
        Slot huge;

        /** Creates the segments of {@code c} and registers them with the cleaner. */
        Segments(Target_jdk_internal_vm_Continuation c, Slot slot) {
            super(c, CleanerFactory.cleaner());
            this.slot = slot;
        }

        @Override
        protected void performCleanup() {
            run();
        }

        /** Frees the segments. Idempotent: releasing a segment a second time does nothing. */
        @Override
        public void run() {
            Slot l = large;
            Slot h = huge;
            large = null;
            huge = null;
            if (l != null) {
                l.run();
            }
            if (h != null) {
                h.run();
            }
            slot.run();
        }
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
        return "Cannot start virtual thread: continuation shadow stacks exhausted (" + a.getBudget().getUsed() + " of at most " + a.getMaxChunks() + " shadow stack mappings in use, " +
                        a.getUsedSlots() + " continuations, " + a.getMapFailures() + " failed mappings; see -XX:ContinuationShadowStackMaxMappings)";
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
        Slot slot = a == null ? null : allocateOrFail(a);
        if (slot == null) {
            if (carrierFallback) {
                c.shstkMode = MODE_CARRIER;
                c.shstkPrepared = true;
            }
            return false;
        }
        /*
         * Registered with the cleaner here and not at the first yield: afterUnmount must not
         * block, because after a yield the state of the virtual thread is a transition state (for
         * example YIELDING) that blocking on a monitor would overwrite, so that the scheduler
         * would lose the thread.
         */
        Segments segments = new Segments(c, slot);
        c.shstkSlot = slot;
        c.shstkSegments = segments;
        c.shstkMode = MODE_SLOT;
        c.shstkPrepared = true;
        return true;
    }

    private static Slot allocateOrFail(ContinuationShadowStackAllocator a) {
        try {
            return a.allocate();
        } catch (RuntimeException e) {
            /*
             * The shadow stack memory of a free slot was changed, or an internal error: not
             * recoverable, and an exception would be lost in the scheduler.
             */
            throw VMError.shouldNotReachHere(e);
        }
    }

    /**
     * Called before every mount of {@code c} (on the carrier, with the virtual thread of {@code c}
     * as the current thread): refills the spare segments of the carrier that
     * {@link #stackLimitSlowPath} takes, which cannot allocate.
     */
    static void beforeMount(Target_jdk_internal_vm_Continuation c) {
        if (!enabled() || c.shstkMode != MODE_SLOT) {
            return;
        }
        if (c.shstkSaved == null && !isCarrierStateEmpty()) {
            /* Nested mount: enterSlot must save the state of the carrier. */
            c.shstkSaved = new SavedCarrierState();
        }
        if (spareLargeTL.get() != null && spareHugeTL.get() != null) {
            return;
        }
        Allocators allocators = getAllocators();
        if (allocators == null) {
            return;
        }
        c.pinCount++;
        try {
            if (spareLargeTL.get() == null) {
                spareLargeTL.set(allocateOrFail(allocators.large()));
            }
            if (spareHugeTL.get() == null) {
                spareHugeTL.set(allocateOrFail(allocators.huge()));
            }
        } finally {
            c.pinCount--;
        }
    }

    /**
     * An empty segment that a continuation no longer uses becomes the spare of the carrier if it
     * has none, else it is freed.
     */
    private static void recycle(Slot segment, boolean large) {
        if (large && spareLargeTL.get() == null) {
            spareLargeTL.set(segment);
        } else if (!large && spareHugeTL.get() == null) {
            spareHugeTL.set(segment);
        } else {
            segment.run();
        }
    }

    /** Frees the spare segments of a thread when it exits. */
    public static final class SpareReleaser implements ThreadListener {
        @Override
        @Uninterruptible(reason = "Only uninterruptible because we need to prevent stack overflow errors.")
        public void afterThreadRun() {
            releaseSparesInterruptibly();
        }

        @Uninterruptible(reason = "Only uninterruptible because we need to prevent stack overflow errors.", calleeMustBe = false)
        private static void releaseSparesInterruptibly() {
            releaseSpares();
        }
    }

    /** Frees the spare segments of the current thread, when it exits. */
    static void releaseSpares() {
        Slot l = spareLargeTL.get();
        Slot h = spareHugeTL.get();
        spareLargeTL.set(null);
        spareHugeTL.set(null);
        if (l != null) {
            l.run();
        }
        if (h != null) {
            h.run();
        }
    }

    /**
     * Called after the continuation was unmounted, by a yield or by completion (on the carrier),
     * and before the scheduler sees the virtual thread in its new state: must not block (see
     * {@link #prepareFirstMount}). Frees the segments of a completed continuation, and those of a
     * frozen one that its frozen frames do not use; the others are freed by the Cleaner when the
     * continuation becomes unreachable.
     */
    static void afterUnmount(Target_jdk_internal_vm_Continuation c) {
        if (!enabled()) {
            return;
        }
        Segments segments = c.shstkSegments;
        if (segments == null) {
            return;
        }
        if (c.stored == null) {
            c.shstkSlot = null;
            c.shstkSegments = null;
            /* All chained methods returned: the segments are empty. */
            if (segments.large != null) {
                recycle(segments.large, true);
                segments.large = null;
            }
            if (segments.huge != null) {
                recycle(segments.huge, false);
                segments.huge = null;
            }
            /*
             * Not Cleanable.clean(), which locks the list of the Cleaner. The registration stays
             * until c is collected; releasing a slot a second time does nothing.
             */
            segments.run();
            return;
        }
        long[] chain = c.shstkChain;
        if (Statistics.enabled) {
            Statistics.recordYield(c, segments, chain);
        }
        boolean usesLarge = false;
        boolean usesHuge = false;
        for (int i = 0; chain != null && i < chain.length; i += RECORD_WORDS) {
            usesLarge |= chain[i + REC_KIND / 8] == KIND_LARGE;
            usesHuge |= chain[i + REC_KIND / 8] == KIND_HUGE;
        }
        Slot large = segments.large;
        if (!usesLarge && large != null) {
            segments.large = null;
            recycle(large, true);
        }
        Slot huge = segments.huge;
        if (!usesHuge && huge != null) {
            segments.huge = null;
            recycle(huge, false);
        }
    }

    /** The slot of {@code c}, or null. For tests. */
    public static Slot getSlot(Target_jdk_internal_vm_Continuation c) {
        return c.shstkSlot;
    }

    /** The large segment of {@code c} while it is not mounted, or null. For tests. */
    public static Slot getLargeSegment(Target_jdk_internal_vm_Continuation c) {
        Segments segments = c.shstkSegments;
        return segments == null ? null : segments.large;
    }

    /** The number of chain records of {@code c} while it is frozen. For tests. */
    public static int getFrozenChainLength(Target_jdk_internal_vm_Continuation c) {
        long[] chain = c.shstkChain;
        int n = 0;
        for (int i = 0; chain != null && i < chain.length / RECORD_WORDS; i++) {
            if (chain[i * RECORD_WORDS + REC_LINK / 8] != 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * The number of methods of the mounted continuation that are chained (0: it runs on its slot),
     * and the kind of the innermost segment, as {@code count * 16 + kind} (kind 0: the slot). For
     * tests.
     */
    @Uninterruptible(reason = "Reads the chain records of the current thread.")
    public static int getChainState() {
        int base = (int) chainBaseTL.get().rawValue();
        int count = 0;
        long kind = 0;
        for (int i = base; i < (int) chainCountTL.get().rawValue(); i++) {
            if (record(i).readLong(REC_LINK) != 0) {
                count++;
                kind = record(i).readLong(REC_KIND);
            }
        }
        return count * 16 + (int) kind;
    }

    /**
     * The bottom of the continuation shadow stack segment the current thread runs on, or 0 if it
     * runs on the shadow stack of the thread. For tests.
     */
    @Uninterruptible(reason = "Reads the chain records of the current thread.")
    public static long getCurrentSegmentBottomForTesting() {
        return currentSegmentBottom();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long currentSegmentBottom() {
        if (slotTopTL.get().isNull()) {
            return 0;
        }
        if (chainCount() > chainBase()) {
            return chainRecordTL.get().readLong(REC_BOTTOM);
        }
        return slotTopTL.get().rawValue() - slotSize;
    }

    /**
     * The debug canary (see {@link Options#ContinuationShadowStackCheckReserve}), called at the
     * start of the slow paths of stack overflow checks and safepoint checks. Costs a load and a
     * branch in these slow paths when disabled, nothing in the fast paths.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void checkReserveCanary() {
        if (checkReserveBytes > 0) {
            checkReserveCanarySlow();
        }
    }

    @NeverInline("The shadow stack pointer of the caller of the slow path is 2 entries above that of this method.")
    @Uninterruptible(reason = "Called from slow paths that must not have safepoint checks.")
    private static void checkReserveCanarySlow() {
        if (!SubstrateControlFlowIntegrity.useShadowStack() || offSlotTokenTL.get().isNonNull()) {
            return;
        }
        long bottom = currentSegmentBottom();
        Pointer ssp = ReadShadowStackPointerNode.readShadowStackPointer();
        if (bottom == 0 || ssp.isNull()) {
            return;
        }
        /* The entry of the code that called the slow path, above our entry and that of the slow path. */
        long callerEntry = ssp.rawValue() + 2L * FrameAccess.returnAddressSize();
        if (callerEntry < bottom + checkReserveBytes) {
            reserveViolated(callerEntry, bottom);
        }
    }

    @NeverInline("Switches to the shadow stack of the thread and never returns.")
    @Uninterruptible(reason = "Fatal error.", calleeMustBe = false)
    private static void reserveViolated(long callerEntry, long bottom) {
        /* The report must not go deeper on the segment. */
        leaveSegmentForFatalError();
        Log.log().string("Continuation shadow stack reserve violated: shadow stack pointer ").zhex(callerEntry).string(" is ").signed(callerEntry - bottom)
                        .string(" bytes above the bottom of its segment ").zhex(bottom).string(", expected at least ").signed(checkReserveBytes)
                        .string(" (-XX:ContinuationShadowStackCheckReserve)").newline();
        throw VMError.shouldNotReachHere("Continuation shadow stack reserve violated");
    }

    /**
     * Whether {@code address}, read from the return address slot below the frame with stack
     * pointer {@code sp}, is the barrier {@code B} of a method that was chained to another segment
     * (not of a bound record). For tests.
     */
    public static boolean isChainedForTesting(long address, long sp) {
        if (!enabled() || address == 0) {
            return false;
        }
        for (int i = chainBase(); i < chainCount(); i++) {
            Pointer record = record(i);
            if (record.readLong(REC_BARRIER) == address && record.readLong(REC_SP) == sp) {
                return record.readLong(REC_LINK) != 0;
            }
        }
        return false;
    }

    /** The shadow stack pointer of the caller (above the entry of this call). For tests. */
    @NeverInline("Reads the shadow stack pointer of the caller.")
    @Uninterruptible(reason = "Reads the shadow stack pointer.")
    public static long readShadowStackPointerForTesting() {
        Pointer ssp = ReadShadowStackPointerNode.readShadowStackPointer();
        return ssp.isNull() ? 0 : ssp.rawValue() + FrameAccess.returnAddressSize();
    }

    /**
     * The lowest address in [{@code from}, {@code to}) of shadow stack memory that holds a non-zero
     * word, or {@code to}. Shadow stack memory is zero when it is mapped, so this is the deepest
     * entry ever written to a fresh segment. For tests.
     */
    public static long lowestWrittenForTesting(long from, long to) {
        for (long a = from; a < to; a += 8) {
            if (((Pointer) Word.pointer(a)).readLong(0) != 0) {
                return a;
            }
        }
        return to;
    }

    /**
     * Called by the segfault handler, which never returns, before it prints the crash report: if
     * the thread runs on a continuation shadow stack segment, switches to the shadow stack of the
     * thread, so that the report does not overflow the reserve of the segment into the neighboring
     * slot. Does nothing if the thread token is not intact (for example, the fault happened while
     * switching shadow stacks). Must be inlined: a return after the switch would not match the
     * shadow stack.
     */
    @AlwaysInline("Switches the shadow stack of the caller, which never returns.")
    @Uninterruptible(reason = "Called from the segfault handler.", mayBeInlined = true)
    public static void leaveSegmentForFatalError() {
        if (!enabled() || !SubstrateControlFlowIntegrity.useShadowStack() || slotTopTL.get().isNull() || offSlotTokenTL.get().isNonNull()) {
            return;
        }
        Pointer token = threadTokenTL.get();
        if (token.isNull() || token.readLong(0) != ((token.rawValue() + FrameAccess.returnAddressSize()) | 1L)) {
            return;
        }
        UnsignedWord real = getRealBoundary();
        ShadowStackSwitchNode.switchTo(token);
        threadTokenTL.set(Word.nullPointer());
        slotTopTL.set(Word.nullPointer());
        slotBoundTL.set(Word.zero());
        StackOverflowCheckImpl.stackBoundaryTL.set(real);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer record(int index) {
        return chainRecordsTL.getAddress().add(index * RECORD_SIZE);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int chainCount() {
        return (int) chainCountTL.get().rawValue();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int chainBase() {
        return (int) chainBaseTL.get().rawValue();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void setChainCount(int count) {
        chainCountTL.set(Word.unsigned(count));
        chainRecordTL.set(count == 0 ? Word.nullPointer() : record(count - 1));
    }

    /** The segment of {@code c} that a chain record of the given kind refers to. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Slot segmentOfKind(long kind) {
        return kind == KIND_LARGE ? activeLargeTL.get() : activeHugeTL.get();
    }

    /**
     * Records the token that a yield left below the frozen entries of the innermost segment, and
     * the stack overflow boundary of the frozen frames relative to {@code baseSp}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void setFrozenToken(Target_jdk_internal_vm_Continuation c, Pointer token, Pointer baseSp) {
        int base = chainBase();
        int count = chainCount();
        long[] saved = c.shstkChain;
        VMError.guarantee(count - base == (saved == null ? 0 : saved.length / RECORD_WORDS), "Continuation shadow stack: the yield is chained");
        Slot segment = c.shstkSlot;
        for (int i = base; i < count; i++) {
            Pointer record = record(i);
            if (record.readLong(REC_LINK) == 0) {
                /* A bound record: the method was not chained to another segment. */
                continue;
            }
            /* The link token of a chained method is on the segment it was chained from. */
            segment.frozenToken = record.readLong(REC_LINK);
            segment = segmentOfKind(record.readLong(REC_KIND));
        }
        segment.frozenToken = token.rawValue();
        /*
         * The boundary is restored as is at the thaw: one computed from the stack pointer there
         * would be too low after the frozen frames return if they are larger than the minimum
         * (see stackLimitSlowPath).
         */
        UnsignedWord bound = slotBoundTL.get();
        c.shstkFrozenBound = bound.equal(0) ? 0 : baseSp.rawValue() - bound.rawValue();
        /* The records were saved with the frozen frames (saveChain). */
        setChainCount(base);
    }

    /** Returns and clears the token of the frozen entries of the innermost segment of {@code c}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static Pointer takeFrozenToken(Target_jdk_internal_vm_Continuation c) {
        Slot slot = c.shstkSlot;
        long[] chain = c.shstkChain;
        for (int i = chain == null ? -1 : chain.length / RECORD_WORDS - 1; i >= 0; i--) {
            if (chain[i * RECORD_WORDS + REC_LINK / 8] != 0) {
                long kind = chain[i * RECORD_WORDS + REC_KIND / 8];
                Segments segments = c.shstkSegments;
                slot = kind == KIND_LARGE ? segments.large : segments.huge;
                break;
            }
        }
        long token = slot.frozenToken;
        VMError.guarantee(token != 0 && token >= slot.getBottom() && token < slot.getTop(), "Continuation shadow stack: invalid frozen token");
        slot.frozenToken = 0;
        return Word.pointer(token);
    }

    /**
     * Whether the frames of the current continuation {@code c} can be frozen: they must all be on
     * its own segments. Not when it runs on the shadow stack of its carrier, or when (a method of)
     * it is chained to the shadow stack of the thread or in a native call.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean canYield(Target_jdk_internal_vm_Continuation c) {
        if (!enabled() || c.shstkMode == MODE_NONE) {
            return true;
        }
        if (c.shstkMode != MODE_SLOT || offSlotTokenTL.get().isNonNull()) {
            return false;
        }
        int count = chainCount();
        if (count == chainBase()) {
            return slotTopTL.get().rawValue() == c.shstkSlot.getTop();
        }
        Pointer record = record(count - 1);
        return record.readLong(REC_KIND) != KIND_THREAD && slotTopTL.get().equal(record.readWord(REC_BARRIER_TOP));
    }

    /**
     * Allocates the array for the chain records that {@link #saveChain} saves at a yield of the
     * current continuation whose frames to freeze start at {@code sp}, or returns null if none of
     * them is chained.
     */
    public static long[] allocateChainSave(Pointer sp) {
        if (!enabled()) {
            return null;
        }
        int n = frozenChainRecords(sp);
        return n > 0 ? new long[n * RECORD_WORDS] : null;
    }

    /**
     * The number of chain records of the mounted continuation whose chained methods are among the
     * frames that a yield freezes, those in {@code [sp, baseSp)}. The others belong to the yield
     * itself (a method called by {@code doYield1} that hit the bound of the segment): they are the
     * innermost ones, and are unchained when those methods return, before the switch.
     */
    @Uninterruptible(reason = "Reads the chain records of the current thread.")
    private static int frozenChainRecords(Pointer sp) {
        int base = chainBase();
        int count = chainCount();
        int n = 0;
        while (base + n < count && record(base + n).readLong(REC_SP) > sp.rawValue()) {
            n++;
        }
        for (int i = base + n; i < count; i++) {
            VMError.guarantee(record(i).readLong(REC_SP) <= sp.rawValue(), "Continuation shadow stack: chain records out of order at a yield");
        }
        return n;
    }

    /**
     * Called while the frames of the current continuation {@code c} in {@code [sp, baseSp)} are
     * frozen, right after they were copied to {@code framesStart}: saves the chain records of
     * {@code c} relative to {@code baseSp} in {@code save} (from {@link #allocateChainSave}) and
     * replaces {@code B} by the real return addresses in the copy, so that the frozen frames look
     * like any others to the code that walks them.
     */
    @Uninterruptible(reason = "Called while frames are copied.", callerMustBe = true)
    public static void saveChain(Target_jdk_internal_vm_Continuation c, Pointer baseSp, Pointer sp, Pointer framesStart, long[] save) {
        int base = chainBase();
        int n = frozenChainRecords(sp);
        VMError.guarantee(n == (save == null ? 0 : save.length / RECORD_WORDS), "Continuation shadow stack: chain changed during yield");
        for (int i = 0; i < n; i++) {
            Pointer record = record(base + i);
            for (int w = 0; w < RECORD_WORDS; w++) {
                save[i * RECORD_WORDS + w] = record.readLong(w * 8);
            }
            long recordSp = record.readLong(REC_SP);
            save[i * RECORD_WORDS + REC_SP / 8] = baseSp.rawValue() - recordSp;
            save[i * RECORD_WORDS + REC_PREV_BOUND / 8] = baseSp.rawValue() - record.readLong(REC_PREV_BOUND);
            Pointer copiedReturnAddress = framesStart.add(Word.unsigned(recordSp - FrameAccess.returnAddressSize() - sp.rawValue()));
            VMError.guarantee(copiedReturnAddress.readLong(0) == record.readLong(REC_BARRIER), "Continuation shadow stack: chained frame without barrier");
            copiedReturnAddress.writeLong(0, record.readLong(REC_RETURN_ADDRESS));
        }
        c.shstkChain = save;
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
     * pointer {@code ssp} on a segment with lowest address {@code bottom}.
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
     * Updates the thread locals after the thread switched onto the slot (or, at a thaw, the
     * innermost segment) of {@code c} (stack pointer {@code sp} and shadow stack pointer
     * {@code ssp} after the mount). Saves the previous state in {@code c}. The state of a native
     * call or VM operation that the carrier executes off its own slot is saved too (the
     * continuation was mounted from an upcall): it is only needed after the continuation is
     * unmounted again. The chain records of the carrier stay in place: those of {@code c} follow
     * them. At a thaw, the chain records of {@code c} are restored and {@code B} is written back
     * into the return address slots of its chained methods.
     */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    static void enterSlot(Target_jdk_internal_vm_Continuation c, Pointer sp, Pointer ssp) {
        Slot slot = c.shstkSlot;
        UnsignedWord real = getRealBoundary();
        Pointer previousTop = slotTopTL.get();
        SavedCarrierState saved = c.shstkSaved;
        if (saved != null) {
            saved.slotTop = previousTop;
            saved.slotBound = slotBoundTL.get();
            saved.threadToken = threadTokenTL.get();
            saved.offSlotToken = offSlotTokenTL.get();
            saved.offSlotSsp = offSlotSspTL.get();
            saved.offSlotTop = offSlotTopTL.get();
            saved.offSlotBound = offSlotBoundTL.get();
            saved.chainBase = chainBase();
            saved.activeLarge = activeLargeTL.get();
            saved.activeHuge = activeHugeTL.get();
        } else {
            VMError.guarantee(isCarrierStateEmpty(), "Continuation shadow stack: carrier state not saved");
        }
        offSlotTokenTL.set(Word.nullPointer());
        offSlotSspTL.set(Word.nullPointer());
        offSlotTopTL.set(Word.nullPointer());
        offSlotBoundTL.set(Word.zero());
        if (previousTop.isNull()) {
            /* Mounted from the shadow stack of the thread. */
            threadTokenTL.set(c.shstkCarrierToken);
        }
        Segments segments = c.shstkSegments;
        activeLargeTL.set(segments.large);
        activeHugeTL.set(segments.huge);
        int count = chainCount();
        chainBaseTL.set(Word.unsigned(count));

        long top = slot.getTop();
        long bottom = slot.getBottom();
        long[] chain = c.shstkChain;
        if (chain != null) {
            int n = chain.length / RECORD_WORDS;
            VMError.guarantee(count + n <= MAX_CHAIN_RECORDS, "Continuation shadow stack: too many chain records");
            long baseSp = c.baseSP.rawValue();
            slot.frozenToken = 0;
            if (segments.large != null) {
                segments.large.frozenToken = 0;
            }
            if (segments.huge != null) {
                segments.huge.frozenToken = 0;
            }
            for (int i = 0; i < n; i++) {
                Pointer record = record(count + i);
                for (int w = 0; w < RECORD_WORDS; w++) {
                    record.writeLong(w * 8, chain[i * RECORD_WORDS + w]);
                }
                long recordSp = baseSp - chain[i * RECORD_WORDS + REC_SP / 8];
                record.writeLong(REC_SP, recordSp);
                record.writeLong(REC_PREV_BOUND, baseSp - chain[i * RECORD_WORDS + REC_PREV_BOUND / 8]);
                Pointer returnAddressSlot = Word.pointer(recordSp - FrameAccess.returnAddressSize());
                VMError.guarantee(returnAddressSlot.readLong(0) == record.readLong(REC_RETURN_ADDRESS), "Continuation shadow stack: thawed chained frame does not match");
                returnAddressSlot.writeLong(0, record.readLong(REC_BARRIER));
                top = record.readLong(REC_BARRIER_TOP);
                bottom = record.readLong(REC_BOTTOM);
            }
            setChainCount(count + n);
            c.shstkChain = null;
        }
        slotTopTL.set(Word.pointer(top));
        long frozenBound = c.shstkFrozenBound;
        c.shstkFrozenBound = 0;
        if (frozenBound != 0) {
            /* A thaw (see setFrozenToken). */
            setSlotBound(Word.unsigned(c.baseSP.rawValue() - frozenBound), real);
        } else {
            setSlotBound(computeBound(sp, ssp, Word.unsigned(bottom)), real);
        }
    }

    /** Restores the thread locals saved by {@link #enterSlot}, after switching back. */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    static void exitSlot(Target_jdk_internal_vm_Continuation c) {
        VMError.guarantee(offSlotTokenTL.get().isNull() && chainCount() == chainBase(), "Continuation shadow stack: unmounting off the slot");
        Segments segments = c.shstkSegments;
        segments.large = activeLargeTL.get();
        segments.huge = activeHugeTL.get();
        UnsignedWord real = getRealBoundary();
        SavedCarrierState saved = c.shstkSaved;
        if (saved == null) {
            /* The carrier had no shadow stack state (see beforeMount). */
            slotTopTL.set(Word.nullPointer());
            threadTokenTL.set(Word.nullPointer());
            offSlotTokenTL.set(Word.nullPointer());
            offSlotSspTL.set(Word.nullPointer());
            offSlotTopTL.set(Word.nullPointer());
            offSlotBoundTL.set(Word.zero());
            chainBaseTL.set(Word.zero());
            activeLargeTL.set(null);
            activeHugeTL.set(null);
            slotBoundTL.set(Word.zero());
            StackOverflowCheckImpl.stackBoundaryTL.set(real);
            return;
        }
        slotTopTL.set(saved.slotTop);
        threadTokenTL.set(saved.threadToken);
        offSlotTokenTL.set(saved.offSlotToken);
        offSlotSspTL.set(saved.offSlotSsp);
        offSlotTopTL.set(saved.offSlotTop);
        offSlotBoundTL.set(saved.offSlotBound);
        chainBaseTL.set(Word.unsigned(saved.chainBase));
        activeLargeTL.set(saved.activeLarge);
        activeHugeTL.set(saved.activeHuge);
        UnsignedWord savedBound = saved.slotBound;
        if (savedBound.notEqual(0)) {
            setSlotBound(savedBound, real);
        } else {
            slotBoundTL.set(Word.zero());
            StackOverflowCheckImpl.stackBoundaryTL.set(real);
        }
        saved.clear();
    }

    /**
     * Whether the current thread has no continuation shadow stack state: it does not run on a
     * slot or segment, is not off one, and has no chained methods. Then a continuation mounted on
     * it does not need to save the state (see {@link SavedCarrierState}).
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static boolean isCarrierStateEmpty() {
        return slotTopTL.get().isNull() && slotBoundTL.get().equal(0) && threadTokenTL.get().isNull() && offSlotTokenTL.get().isNull() && offSlotSspTL.get().isNull() &&
                        offSlotTopTL.get().isNull() && offSlotBoundTL.get().equal(0) && chainBaseTL.get().equal(0) && chainCountTL.get().equal(0) && activeLargeTL.get() == null &&
                        activeHugeTL.get() == null;
    }

    /**
     * The shadow stack thread locals of a carrier that {@link #enterSlot} saves and
     * {@link #exitSlot} restores, for a continuation that is mounted while the carrier has such
     * state (nested continuations, or a continuation mounted from an upcall of a native call that
     * left a slot). Allocated by {@link #beforeMount} only then, and kept by the continuation for
     * later mounts.
     */
    static final class SavedCarrierState {
        Pointer slotTop;
        UnsignedWord slotBound;
        Pointer threadToken;
        Pointer offSlotToken;
        Pointer offSlotSsp;
        Pointer offSlotTop;
        UnsignedWord offSlotBound;
        int chainBase;
        Slot activeLarge;
        Slot activeHuge;

        SavedCarrierState() {
            clear();
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        void clear() {
            slotTop = Word.nullPointer();
            slotBound = Word.zero();
            threadToken = Word.nullPointer();
            offSlotToken = Word.nullPointer();
            offSlotSsp = Word.nullPointer();
            offSlotTop = Word.nullPointer();
            offSlotBound = Word.zero();
            chainBase = 0;
            activeLarge = null;
            activeHuge = null;
        }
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
     * {@link StackOverflowError}, and non-zero if it can continue: the boundary of the segment was
     * lowered, or {@code M} was chained to the next segment (then this method returns with a far
     * return).
     */
    @SubstrateForeignCallTarget(stubCallingConvention = true, fullyUninterruptible = true)
    @Uninterruptible(reason = "Switches shadow stacks; runs without a stack overflow check.")
    @NeverInline("Accesses the caller stack pointer and return address.")
    private static long stackLimitSlowPath(long deoptFrameSize) {
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return 0;
        }
        checkReserveCanary();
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

        int count = chainCount();
        int base = chainBase();
        long kind = 0;
        UnsignedWord bottom = top.subtract(slotSize);
        if (count > base) {
            Pointer innermost = record(count - 1);
            kind = innermost.readLong(REC_KIND);
            bottom = innermost.readWord(REC_BOTTOM);
        }
        /* With the entry of B (see below). */
        UnsignedWord bound = computeBound(callerSp, returnEntry.subtract(FrameAccess.returnAddressSize()), bottom);
        /*
         * Frames were larger than the minimum: there is room on the segment after all. The lower
         * boundary holds only for M and its callees: after M returns, its callers could call
         * methods with smaller frames, which would get below the reserve before they hit it (the
         * boundary assumes 16 bytes of stack per entry from where it is computed). So M returns
         * through B, which restores the boundary of its caller: a bound record, with B pushed on
         * the same segment right below the entry of the return from M.
         */
        boolean lower = bound.belowThan(slotBoundTL.get()) && callerSp.aboveThan(max(real, bound).add(Word.unsigned(deoptFrameSize)));
        if (lower && count >= MAX_CHAIN_RECORDS - CHAIN_RECORDS_KEPT_FOR_CHAINING) {
            /* No free record: the callees of M take this slow path, which checks exactly. */
            return 1;
        }
        if (count >= MAX_CHAIN_RECORDS) {
            return 0;
        }
        long frameSize = lookupTotalFrameSize(callerIp);
        Pointer returnAddressSlot = callerSp.add(Word.unsigned(frameSize)).subtract(FrameAccess.returnAddressSize());
        CodePointer realReturnAddress = returnAddressSlot.readWord(0);
        if (!((UnsignedWord) returnEntry.readWord(0)).equal((UnsignedWord) realReturnAddress)) {
            /*
             * Not expected. Continuing with the current boundary is safe; not chaining is safe
             * too: M throws a StackOverflowError.
             */
            return lower ? 1 : 0;
        }

        /* If the segment is full: chain M to the next one. */
        Slot segment = null;
        long newKind = kind;
        Pointer token = Word.nullPointer();
        if (!lower) {
            newKind = KIND_THREAD;
            if (kind == 0) {
                segment = takeSegment(true);
                newKind = KIND_LARGE;
            }
            if (segment == null && kind < KIND_HUGE) {
                segment = takeSegment(false);
                newKind = KIND_HUGE;
            }
            if (segment != null) {
                token = Word.pointer(segment.getFreeToken());
            } else {
                /* No segment available: the shadow stack of the thread, pinned. */
                newKind = KIND_THREAD;
                token = threadTokenTL.get();
                if (token.isNull()) {
                    return 0;
                }
            }
        }

        ShadowStackUnwindNode.unwindTo(returnEntry);
        Pointer link = Word.nullPointer();
        if (!lower) {
            /* The link token is left right below the entry of the return from M. */
            link = ShadowStackSwitchNode.switchTo(token);
        }
        CodePointer barrier = ShadowStackPushBarrierNode.pushBarrier();

        Pointer record = record(count);
        record.writeWord(REC_LINK, link);
        record.writeWord(REC_RETURN_ADDRESS, realReturnAddress);
        record.writeWord(REC_SP, returnAddressSlot.add(FrameAccess.returnAddressSize()));
        record.writeWord(REC_PREV_TOP, top);
        record.writeWord(REC_PREV_BOUND, slotBoundTL.get());
        record.writeWord(REC_BARRIER_TOP, lower ? top : token.add(FrameAccess.returnAddressSize()));
        record.writeWord(REC_BOTTOM, lower ? bottom : Word.unsigned(segment != null ? segment.getBottom() : 0));
        record.writeLong(REC_KIND, newKind);
        record.writeWord(REC_BARRIER, barrier);
        /* Publish the record before writing B into the frame (stack walks translate it). */
        setChainCount(count + 1);
        if (lower) {
            setSlotBound(bound, real);
        } else if (segment != null) {
            Pointer segmentTop = Word.pointer(segment.getTop());
            slotTopTL.set(segmentTop);
            setSlotBound(computeBound(callerSp, segmentTop.subtract(FrameAccess.returnAddressSize()), Word.unsigned(segment.getBottom())), real);
        } else {
            slotTopTL.set(Word.nullPointer());
            slotBoundTL.set(Word.zero());
            StackOverflowCheckImpl.stackBoundaryTL.set(real);
        }
        returnAddressSlot.writeWord(0, barrier);
        if (Statistics.enabled) {
            /* Not atomic (uninterruptible stub): concurrent records may be lost from the counts. */
            if (lower) {
                Statistics.boundRecords++;
            } else {
                Statistics.chains[(int) newKind]++;
            }
        }

        KnownIntrinsics.farReturn(CONTINUE, callerSp, callerIp, true);
        throw VMError.shouldNotReachHereAtRuntime();
    }

    /**
     * The large or huge segment of the mounted continuation, or else the spare of the thread,
     * which then belongs to the continuation. Its token is at its top - 8.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Slot takeSegment(boolean large) {
        Slot segment = large ? activeLargeTL.get() : activeHugeTL.get();
        if (segment == null) {
            segment = large ? spareLargeTL.get() : spareHugeTL.get();
            if (segment != null) {
                if (large) {
                    spareLargeTL.set(null);
                    activeLargeTL.set(segment);
                } else {
                    spareHugeTL.set(null);
                    activeHugeTL.set(segment);
                }
            }
        }
        return segment;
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
     * If {@code ip}, read from the return address slot below the frame with stack pointer
     * {@code sp} of {@code thread}, is the barrier {@code B} of a chain record of {@code thread}
     * for that frame, returns the real return address of the chained method. Else returns
     * {@code ip}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static CodePointer translateReturnAddress(IsolateThread thread, CodePointer ip, Pointer sp) {
        if (!enabled() || ip.isNull()) {
            return ip;
        }
        Pointer records = chainRecordsTL.getAddress(thread);
        int count = (int) chainCountTL.get(thread).rawValue();
        for (int i = count - 1; i >= 0; i--) {
            Pointer record = records.add(i * RECORD_SIZE);
            if (record.readLong(REC_SP) == sp.rawValue() && record.readLong(REC_BARRIER) == ip.rawValue()) {
                return record.readWord(REC_RETURN_ADDRESS);
            }
        }
        return ip;
    }

    /**
     * For exception unwinding on the current thread, after {@code crossed} chained methods were
     * passed: if the frame with stack pointer {@code frameSp} is returned into through {@code B}
     * (whose entry is at {@code entry}), returns the entry of the real return address on the
     * previous segment, else {@code entry}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer translateUnwindEntry(Pointer entry, Pointer frameSp, int crossed) {
        int index = chainCount() - 1 - crossed;
        if (index < 0) {
            return entry;
        }
        Pointer record = record(index);
        if (record.readLong(REC_SP) != frameSp.rawValue() || entry.readLong(0) != record.readLong(REC_BARRIER)) {
            return entry;
        }
        Pointer link = record.readWord(REC_LINK);
        /* A bound record: the entry of the return from M is right above B on the same segment. */
        Pointer previous = link.isNull() ? entry.add(FrameAccess.returnAddressSize()) : link.add(FrameAccess.returnAddressSize());
        VMError.guarantee(previous.readLong(0) == record.readLong(REC_RETURN_ADDRESS), "Exception unwinding: continuation shadow stack does not match the stack");
        return previous;
    }

    /** For exception unwinding: the address above the entry of {@code B} of the innermost record. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getInnermostBarrierTop() {
        return chainRecordTL.get().readWord(REC_BARRIER_TOP);
    }

    /** For exception unwinding: whether the innermost record is a bound record (no switch). */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isInnermostBoundRecord() {
        return chainRecordTL.get().readLong(REC_LINK) == 0;
    }

    /** For exception unwinding: the link token of the innermost record. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getInnermostLink() {
        return chainRecordTL.get().readWord(REC_LINK);
    }

    /**
     * Pops the innermost chain record and restores the thread locals of the previous segment,
     * after the thread switched back to it: the same as the barrier {@code B} does on a return (see
     * the AMD64 backend).
     */
    @Uninterruptible(reason = "Thread locals and the stack overflow boundary must be consistent.")
    public static void afterUnchain() {
        Pointer record = chainRecordTL.get();
        UnsignedWord real = getRealBoundary();
        slotTopTL.set(record.readWord(REC_PREV_TOP));
        setSlotBound(record.readWord(REC_PREV_BOUND), real);
        setChainCount(chainCount() - 1);
    }

    /**
     * The highest address of the shadow stack segment that the thread executes on, if it is a
     * segment of a continuation, else null. Searches on the shadow stack must not go beyond it.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer getCurrentSlotTop() {
        if (!enabled()) {
            return Word.nullPointer();
        }
        return slotTopTL.get();
    }

    /** See {@link Options#ContinuationShadowStackStatistics}. */
    static final class Statistics {
        static volatile boolean enabled;
        /** Chain events by kind of the new segment (approximate: counted without atomics). */
        static final long[] chains = new long[(int) KIND_THREAD + 1];
        /** Bound records, see {@link ContinuationShadowStack#stackLimitSlowPath}. */
        static long boundRecords;
        /** Yields by the number of entries on the slot (unchained continuations only). */
        static AtomicLongArray parkDepth;
        /** Yields by the deepest entry ever written to the slot (lowest non-zero word). */
        static AtomicLongArray parkWatermark;
        /** Yields of chained continuations, by the kind of the innermost segment. */
        static final AtomicLongArray chainedYields = new AtomicLongArray((int) KIND_THREAD + 1);

        static synchronized void enable(int slotBytes) {
            if (enabled) {
                return;
            }
            parkDepth = new AtomicLongArray(slotBytes / 8 + 1);
            parkWatermark = new AtomicLongArray(slotBytes / 8 + 1);
            enabled = true;
            Runtime.getRuntime().addShutdownHook(new Thread(Statistics::print, "ContinuationShadowStackStatistics"));
        }

        static void recordYield(Target_jdk_internal_vm_Continuation c, Segments segments, long[] chain) {
            Slot slot = segments.slot;
            if (chain != null) {
                chainedYields.incrementAndGet((int) chain[chain.length - RECORD_WORDS + REC_KIND / 8]);
                return;
            }
            long token = slot.getFrozenToken();
            if (token == 0) {
                return;
            }
            parkDepth.incrementAndGet((int) ((slot.getTop() - token - 8) / 8));
            long lowest = lowestWrittenForTesting(slot.getBottom(), slot.getTop());
            parkWatermark.incrementAndGet((int) ((slot.getTop() - lowest) / 8));
        }

        static String percentiles(AtomicLongArray h) {
            long total = 0;
            for (int i = 0; i < h.length(); i++) {
                total += h.get(i);
            }
            double[] ps = {0.5, 0.9, 0.99, 0.999, 1.0};
            StringBuilder sb = new StringBuilder("n=").append(total);
            long seen = 0;
            int p = 0;
            for (int i = 0; i < h.length() && p < ps.length; i++) {
                seen += h.get(i);
                while (p < ps.length && total > 0 && seen >= (long) Math.ceil(ps[p] * total)) {
                    sb.append(p == ps.length - 1 ? " max=" : " p" + (ps[p] * 100) + "=").append(i);
                    p++;
                }
            }
            return sb.toString();
        }

        static void print() {
            Allocators a = ALLOCATORS.get();
            StringBuilder sb = new StringBuilder("ContinuationShadowStackStatistics:");
            if (a != null) {
                for (ContinuationShadowStackAllocator x : new ContinuationShadowStackAllocator[]{a.slots(), a.large(), a.huge()}) {
                    sb.append(" [class ").append(x.getSlotSize()).append(" chunks=").append(x.getChunkCount()).append(" peakChunks=").append(x.getPeakChunks())
                                    .append(" used=").append(x.getUsedSlots()).append(" peakUsed=").append(x.getPeakUsedSlots()).append(" minted=").append(x.getMintedTokens())
                                    .append(" mintCalls=").append(x.getMintCalls()).append(" mapFailures=").append(x.getMapFailures()).append(']');
                }
            }
            sb.append(" chains(L,XL,THREAD)=").append(chains[(int) KIND_LARGE]).append(',').append(chains[(int) KIND_HUGE]).append(',').append(chains[(int) KIND_THREAD]);
            sb.append(" boundRecords=").append(boundRecords);
            sb.append(" chainedYields(L,XL)=").append(chainedYields.get((int) KIND_LARGE)).append(',').append(chainedYields.get((int) KIND_HUGE));
            sb.append("\n  parkDepthEntries ").append(percentiles(parkDepth));
            sb.append("\n  parkWatermarkEntries ").append(percentiles(parkWatermark));
            System.out.println(sb);
        }
    }
}
