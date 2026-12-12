/*
 * Copyright (c) 2012, 2019, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.snippets;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static com.oracle.svm.core.stack.JavaFrameAnchors.verifyTopFrameAnchor;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;

import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.code.CodeInfoQueryResult;
import com.oracle.svm.core.deopt.DeoptReturnStack;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.graal.nodes.ReadShadowStackPointerNode;
import com.oracle.svm.core.graal.nodes.ShadowStackSwitchNode;
import com.oracle.svm.core.graal.nodes.ShadowStackUnwindNode;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.stack.JavaFrame;
import com.oracle.svm.core.stack.JavaFrames;
import com.oracle.svm.core.stack.JavaStackWalk;
import com.oracle.svm.core.stack.JavaStackWalker;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBoolean;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.nodes.UnreachableNode;
import org.graalvm.word.impl.Word;

public abstract class ExceptionUnwind {

    public static final SubstrateForeignCallDescriptor UNWIND_EXCEPTION_WITHOUT_CALLEE_SAVED_REGISTERS = SnippetRuntime.findForeignCall(ExceptionUnwind.class,
                    "unwindExceptionWithoutCalleeSavedRegisters", NO_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor UNWIND_EXCEPTION_WITH_CALLEE_SAVED_REGISTERS = SnippetRuntime.findForeignCall(ExceptionUnwind.class, "unwindExceptionWithCalleeSavedRegisters",
                    NO_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS = new SubstrateForeignCallDescriptor[]{
                    UNWIND_EXCEPTION_WITHOUT_CALLEE_SAVED_REGISTERS,
                    UNWIND_EXCEPTION_WITH_CALLEE_SAVED_REGISTERS
    };

    public static final FastThreadLocalObject<Throwable> currentException = FastThreadLocalFactory.createObject(Throwable.class, "ExceptionUnwind.currentException");
    public static final FastThreadLocalBoolean lazyDeoptStubShouldReturnToExceptionHandler = FastThreadLocalFactory.createBoolean("ExceptionUnwind.lazyDeoptStubShouldReturnToExceptionHandler");

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void setLazyDeoptStubShouldReturnToExceptionHandler(boolean val) {
        lazyDeoptStubShouldReturnToExceptionHandler.set(val);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean getLazyDeoptStubShouldReturnToExceptionHandler() {
        return lazyDeoptStubShouldReturnToExceptionHandler.get();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static boolean exceptionsAreFatal() {
        /*
         * If an exception is thrown while the thread is not in the Java state, most likely
         * something went wrong in our state transition code. We cannot reliably unwind the stack,
         * so exiting quickly is better.
         */
        return !VMThreads.StatusSupport.isStatusJava();
    }

    /** Foreign call: {@link #UNWIND_EXCEPTION_WITHOUT_CALLEE_SAVED_REGISTERS}. */
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void unwindExceptionWithoutCalleeSavedRegisters(Throwable exception, Pointer callerSP) {
        unwindException(exception, callerSP, false, false);
    }

    /** Foreign call: {@link #UNWIND_EXCEPTION_WITH_CALLEE_SAVED_REGISTERS}. */
    @SubstrateForeignCallTarget(stubCallingConvention = true)
    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void unwindExceptionWithCalleeSavedRegisters(Throwable exception, Pointer callerSP) {
        unwindException(exception, callerSP, true, false);
    }

    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    public static void unwindExceptionSkippingCaller(Throwable exception, Pointer callerSP) {
        unwindException(exception, callerSP, true, true);
    }

    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void unwindException(Throwable exception, Pointer callerSP, boolean fromMethodWithCalleeSavedRegisters, boolean skipCaller) {
        if (currentException.get() != null) {
            reportRecursiveUnwind(exception);
            return; /* Unreachable code. */
        }
        currentException.set(exception);

        if (exceptionsAreFatal()) {
            reportFatalUnwind(exception);
            return; /* Unreachable code. */
        }

        if (ImageSingletons.contains(ExceptionUnwind.class)) {
            VMError.guarantee(!skipCaller, "Skipping the caller frame is not supported with custom exception unwind");
            ImageSingletons.lookup(ExceptionUnwind.class).customUnwindException(callerSP);
        } else {
            defaultUnwindException(callerSP, fromMethodWithCalleeSavedRegisters, skipCaller);
        }

        /*
         * The stack walker does not return if an exception handler is found, but instead performs a
         * direct jump to the handler. So when we reach this point, we can just report an unhandled
         * exception.
         */
        reportUnhandledException(exception);
        /* Unreachable code. */
    }

    /**
     * Exception unwinding cannot be called recursively. The most likely reason to end up here is an
     * exception being thrown while walking the stack to find an exception handler.
     */
    @Uninterruptible(reason = "Does not need to be uninterruptible because it throws a fatal error.", calleeMustBe = false)
    private static void reportRecursiveUnwind(Throwable exception) {
        Log.log().string("Fatal error: recursion in exception handling: ").string(exception.getClass().getName());
        Log.log().string(" thrown while unwinding ").string(currentException.get().getClass().getName()).newline().newline();
        VMError.shouldNotReachHere("Recursion in exception handling");
    }

    /**
     * Exception unwinding is interruptible. Otherwise a lot of code would need to be marked as
     * uninterruptible (like all of the code metadata lookup methods), and unwinding also loops over
     * the potentially large number of stack frames. But exceptions can be thrown from code that is
     * truly uninterruptible, because it is impossible to write Java code that is free of implicit
     * exception checks such as null pointer or array bounds checks. In such cases, exceptions are
     * treated as fatal errors.
     */
    @Uninterruptible(reason = "Does not need to be uninterruptible because it throws a fatal error.", calleeMustBe = false)
    private static void reportFatalUnwind(Throwable exception) {
        Log.log().string("Fatal error: exception unwind while thread is not in Java state: ");
        Log.log().exception(exception).newline().newline();
        VMError.shouldNotReachHere("Exception unwind while thread is not in Java state");
    }

    /**
     * This is the final line of defense if an entry point from C to Java does not have a proper
     * catch-all exception handler. For the Java main method and newly started Java threads, the
     * proper exception handling and reporting of "unhandled" user exceptions is at a higher level
     * using a normal Java catch-all exception handler.
     */
    @Uninterruptible(reason = "Does not need to be uninterruptible because it throws a fatal error.", calleeMustBe = false)
    private static void reportUnhandledException(Throwable exception) {
        Log.log().string("Fatal error: unhandled exception in isolate ").hex(CurrentIsolate.getIsolate()).string(": ");
        Log.log().exception(exception).newline().newline();
        VMError.shouldNotReachHere("Unhandled exception");
    }

    /** Hook to allow a {@link Feature} to install custom exception unwind code. */
    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    protected abstract void customUnwindException(Pointer callerSP);

    /**
     * Unwinds the stack to find an exception handler.
     *
     * @param startSP The SP from which to start the stack unwinding.
     * @param fromMethodWithCalleeSavedRegisters Whether the first frame (identified by startSP) has
     *            callee saved registers.
     * @param skipCaller Whether the first (caller) frame should be skipped. If this is true, then
     *            the value of fromMethodWithCalleeSavedRegisters will be ignored.
     */
    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void defaultUnwindException(Pointer startSP, boolean fromMethodWithCalleeSavedRegisters, boolean skipCaller) {
        IsolateThread thread = CurrentIsolate.getCurrentThread();
        boolean hasCalleeSavedRegisters = fromMethodWithCalleeSavedRegisters;
        boolean skipFrame = skipCaller;

        /*
         * startSP identifies the caller of the frame that wants to unwind an exception. So we can
         * start looking for the exception handler in that frame, optionally skipping one frame if
         * requested.
         */
        JavaStackWalk walk = StackValue.get(JavaStackWalker.sizeOfJavaStackWalk());
        JavaStackWalker.initialize(walk, thread, startSP);

        /*
         * With a hardware shadow stack, shadowEntry tracks the shadow stack entry that belongs to
         * the return address just below the SP of the current frame (the return into that frame).
         * Jumping to a handler in that frame must pop the shadow stack up to and including it.
         */
        Pointer shadowEntry = Word.nullPointer();
        /*
         * The entry of the chain barrier on the shadow stack of the thread, once the walk crossed
         * from a chained method to its caller (see ContinuationShadowStack).
         */
        Pointer barrierEntry = Word.nullPointer();
        boolean firstFrame = true;

        while (JavaStackWalker.advance(walk, thread)) {
            JavaFrame frame = JavaStackWalker.getCurrentFrame(walk);
            VMError.guarantee(!JavaFrames.isUnknownFrame(frame), "Exception unwinding must not encounter unknown frame");
            if (SubstrateControlFlowIntegrity.useShadowStack()) {
                shadowEntry = nextShadowStackEntry(shadowEntry, frame.getSP(), firstFrame);
                firstFrame = false;
                if (ContinuationShadowStack.enabled() && barrierEntry.isNull() && shadowEntry.isNonNull()) {
                    Pointer slotEntry = ContinuationShadowStack.slotEntryOfChainBarrier(shadowEntry, frame.getSP());
                    if (slotEntry.notEqual(shadowEntry)) {
                        VMError.guarantee(((UnsignedWord) slotEntry.readWord(0)).equal((UnsignedWord) ContinuationShadowStack.getChainReturnAddress(thread)), "Exception unwinding: continuation shadow stack does not match the stack");
                        barrierEntry = shadowEntry;
                        shadowEntry = slotEntry;
                    }
                }
            }

            if (!skipFrame) {
                Pointer sp = frame.getSP();
                if (DeoptimizationSupport.enabled()) {
                    DeoptimizedFrame deoptFrame = Deoptimizer.checkEagerDeoptimized(frame);
                    if (deoptFrame != null) {
                        /* Deoptimization entry points always have an exception handler. */
                        deoptFrame.takeException();
                        jumpToHandler(sp, DeoptimizationSupport.getEagerDeoptStubPointer(), hasCalleeSavedRegisters, shadowEntry, barrierEntry);
                        UnreachableNode.unreachable();
                        return; /* Unreachable */
                    } else if (Deoptimizer.checkLazyDeoptimized(frame)) {
                        long exceptionOffset = frame.getExceptionOffset();
                        if (exceptionOffset != CodeInfoQueryResult.NO_EXCEPTION_OFFSET) {
                            setLazyDeoptStubShouldReturnToExceptionHandler(true);
                            Deoptimizer.prepareLazyDeoptStubForException(sp, frame.getIP());
                            /*
                             * When handling exceptions, we always jump to the "object return" lazy
                             * deopt stub, because the Exception object is always passed as the
                             * return value.
                             */
                            jumpToHandler(sp, DeoptimizationSupport.getLazyDeoptStubObjectReturnPointer(), hasCalleeSavedRegisters, shadowEntry, barrierEntry);
                            UnreachableNode.unreachable();
                            return; /* Unreachable */
                        }
                    }
                }

                long exceptionOffset = frame.getExceptionOffset();
                if (exceptionOffset != CodeInfoQueryResult.NO_EXCEPTION_OFFSET) {
                    CodePointer handlerIP = (CodePointer) ((UnsignedWord) frame.getIP()).add(Word.signed(exceptionOffset));
                    jumpToHandler(sp, handlerIP, hasCalleeSavedRegisters, shadowEntry, barrierEntry);
                    UnreachableNode.unreachable();
                    return; /* Unreachable */
                }
            } else {
                skipFrame = false;
            }

            /* No handler found in this frame, walk to caller frame. */
            VMError.guarantee(!JavaFrames.isEntryPoint(frame), "Entry point methods must have an exception handler.");
            hasCalleeSavedRegisters = CodeInfoQueryResult.hasCalleeSavedRegisters(frame.getEncodedFrameSize());
        }
    }

    /**
     * Maximum number of shadow stack entries between the current shadow stack pointer and the entry
     * of the throwing frame. They belong to the unwinding code itself (foreign call stub,
     * {@link #unwindException}, {@link #defaultUnwindException}), so a small bound suffices.
     */
    private static final int MAX_UNWIND_MACHINERY_SHADOW_ENTRIES = 32;

    /**
     * Returns the shadow stack entry that holds the return address into the frame with stack
     * pointer {@code frameSP}, or null if no shadow stack is active.
     *
     * For the first frame (the frame that called the unwind stub), the entry is found by searching
     * upwards from the current shadow stack pointer for that return address. Every following frame
     * is the caller of the previous one, so its entry is the next older one. Each entry is checked
     * against the return address on the stack: they always match unless the stack or the shadow
     * stack was corrupted, in which case unwinding must not continue.
     */
    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static Pointer nextShadowStackEntry(Pointer previousEntry, Pointer frameSP, boolean firstFrame) {
        UnsignedWord returnAddress = frameSP.readWord(-FrameAccess.returnAddressSize());
        if (firstFrame) {
            Pointer ssp = ReadShadowStackPointerNode.readShadowStackPointer();
            if (ssp.isNull()) {
                return Word.nullPointer(); /* No shadow stack active. */
            }
            /* Do not read beyond a continuation shadow stack slot. */
            Pointer limit = ContinuationShadowStack.getCurrentSlotTop();
            for (int i = 0; i < MAX_UNWIND_MACHINERY_SHADOW_ENTRIES; i++) {
                Pointer entry = ssp.add(i * FrameAccess.returnAddressSize());
                if (limit.isNonNull() && entry.aboveOrEqual(limit)) {
                    break;
                }
                UnsignedWord value = entry.readWord(0);
                if (value.equal(returnAddress)) {
                    return entry;
                }
            }
            throw VMError.shouldNotReachHere("Exception unwinding: return address of the throwing frame not found on the shadow stack");
        }
        if (previousEntry.isNull()) {
            return Word.nullPointer();
        }
        Pointer entry = previousEntry.add(FrameAccess.returnAddressSize());
        UnsignedWord value = entry.readWord(0);
        VMError.guarantee(value.equal(returnAddress), "Exception unwinding: shadow stack does not match the stack");
        return entry;
    }

    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void jumpToHandler(Pointer sp, CodePointer handlerIP, boolean hasCalleeSavedRegisters, Pointer shadowEntry, Pointer barrierEntry) {
        verifyTopFrameAnchor(sp);

        Throwable exception = currentException.get();
        currentException.set(null);

        if (DeoptReturnStack.enabled()) {
            /* Materialized frames below the handler frame are gone, see DeoptReturnStack. */
            DeoptReturnStack.dropAtOrBelow(sp);
        }

        if (SubstrateControlFlowIntegrity.useShadowStack() && shadowEntry.isNonNull()) {
            /*
             * The handler runs in the frame with stack pointer sp. Pop all shadow stack entries of
             * the frames that are skipped, including the return into the handler frame itself, so
             * that the handler frame's own return address is on top. The far return below then
             * transfers control with a jump, never with a ret. Nothing in this frame returns after
             * this point.
             */
            if (ContinuationShadowStack.enabled() && barrierEntry.isNonNull()) {
                /*
                 * The handler frame is on a continuation shadow stack slot, and the exception
                 * passed the chained method: pop the entries of the thread including the barrier
                 * and switch back to the slot, like the barrier does.
                 */
                ShadowStackUnwindNode.unwindTo(barrierEntry.add(FrameAccess.returnAddressSize()));
                ShadowStackSwitchNode.switchTo(ContinuationShadowStack.getChainLink());
                ContinuationShadowStack.afterUnchain();
            }
            ShadowStackUnwindNode.unwindTo(shadowEntry.add(FrameAccess.returnAddressSize()));
        }

        if (hasCalleeSavedRegisters) {
            /*
             * The fromMethodWithCalleeSavedRegisters parameter of farReturn must be a compile-time
             * constant. The method is intrinsified, and the constant parameter simplifies code
             * generation for the intrinsic.
             */
            KnownIntrinsics.farReturn(exception, sp, handlerIP, true);
        } else {
            KnownIntrinsics.farReturn(exception, sp, handlerIP, false);
        }
        /* Unreachable code: the intrinsic performs a jump to the specified instruction pointer. */
    }
}
