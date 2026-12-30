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
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.code.CodeInfoQueryResult;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.stack.JavaFrame;
import com.oracle.svm.core.stack.JavaFrames;
import com.oracle.svm.core.stack.JavaStackWalk;
import com.oracle.svm.core.stack.JavaStackWalker;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.snippets.ExceptionUnwindRuntimeCalls;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.nodes.UnreachableNode;

public abstract class ExceptionUnwind {

    public static final SubstrateForeignCallDescriptor UNWIND_EXCEPTION_WITHOUT_CALLEE_SAVED_REGISTERS = SnippetRuntime.findForeignCall(ExceptionUnwindRuntimeCalls.class,
                    "unwindExceptionWithoutCalleeSavedRegisters", NO_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor UNWIND_EXCEPTION_WITH_CALLEE_SAVED_REGISTERS = SnippetRuntime.findForeignCall(ExceptionUnwindRuntimeCalls.class,
                    "unwindExceptionWithCalleeSavedRegisters",
                    NO_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS = new SubstrateForeignCallDescriptor[]{
                    UNWIND_EXCEPTION_WITHOUT_CALLEE_SAVED_REGISTERS,
                    UNWIND_EXCEPTION_WITH_CALLEE_SAVED_REGISTERS
    };

    @Uninterruptible(reason = "Dispatch to the platform-specific stack walker.")
    public static void unwindStack(Pointer callerSP, boolean fromMethodWithCalleeSavedRegisters, boolean skipCaller) {
        if (ImageSingletons.contains(ExceptionUnwind.class)) {
            VMError.guarantee(!skipCaller, "Skipping the caller frame is not supported with custom exception unwind");
            ImageSingletons.lookup(ExceptionUnwind.class).customUnwindException(callerSP);
        } else {
            defaultUnwindException(callerSP, fromMethodWithCalleeSavedRegisters, skipCaller);
        }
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

        while (JavaStackWalker.advance(walk, thread)) {
            JavaFrame frame = JavaStackWalker.getCurrentFrame(walk);
            VMError.guarantee(!JavaFrames.isUnknownFrame(frame), "Exception unwinding must not encounter unknown frame");

            if (!skipFrame) {
                Pointer sp = frame.getSP();
                if (DeoptimizationSupport.enabled()) {
                    DeoptimizedFrame deoptFrame = Deoptimizer.checkEagerDeoptimized(frame);
                    if (deoptFrame != null) {
                        /* Deoptimization entry points always have an exception handler. */
                        deoptFrame.takeException();
                        jumpToHandler(sp, DeoptimizationSupport.getEagerDeoptStubPointer(), hasCalleeSavedRegisters);
                        UnreachableNode.unreachable();
                        return; /* Unreachable */
                    } else if (Deoptimizer.checkLazyDeoptimized(frame)) {
                        long exceptionOffset = frame.getExceptionOffset();
                        if (exceptionOffset != CodeInfoQueryResult.NO_EXCEPTION_OFFSET) {
                            ExceptionUnwindRuntimeCalls.setLazyDeoptStubShouldReturnToExceptionHandler(true);
                            /*
                             * When handling exceptions, we always jump to the "object return" lazy
                             * deopt stub, because the Exception object is always passed as the
                             * return value.
                             */
                            jumpToHandler(sp, DeoptimizationSupport.getLazyDeoptStubObjectReturnPointer(), hasCalleeSavedRegisters);
                            UnreachableNode.unreachable();
                            return; /* Unreachable */
                        }
                    }
                }

                long exceptionOffset = frame.getExceptionOffset();
                if (exceptionOffset != CodeInfoQueryResult.NO_EXCEPTION_OFFSET) {
                    CodePointer handlerIP = (CodePointer) ((UnsignedWord) frame.getIP()).add(Word.signed(exceptionOffset));
                    jumpToHandler(sp, handlerIP, hasCalleeSavedRegisters);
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

    @Uninterruptible(reason = "Code that is fully uninterruptible may throw and catch exceptions. Therefore, the exception handling must be fully uninterruptible as well.")
    private static void jumpToHandler(Pointer sp, CodePointer handlerIP, boolean hasCalleeSavedRegisters) {
        verifyTopFrameAnchor(sp);

        Throwable exception = ExceptionUnwindRuntimeCalls.currentException.get();
        ExceptionUnwindRuntimeCalls.currentException.set(null);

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
