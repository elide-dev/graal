/*
 * Copyright (c) 2012, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.graal.snippets;

import static com.oracle.svm.guest.staging.core.heap.RestrictHeapAccess.Access.NO_ALLOCATION;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CLongPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.ArgsSupport;
import com.oracle.svm.guest.staging.IsolateArgumentParser;
import com.oracle.svm.guest.staging.IsolateArguments;
import com.oracle.svm.guest.staging.JavaMainSupport;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointCreateIsolateParameters;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.c.BooleanPointer;
import com.oracle.svm.guest.staging.core.heap.RestrictHeapAccess;
import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.option.RuntimeOptionParser;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/**
 * Runtime targets for transitions from C to Java and back. The compiler snippets and foreign call
 * descriptors remain in {@code CEntryPointSnippets}. The targets own the error paths, in particular
 * the requirement to return immediately after leaving an isolate or detaching a thread.
 */
public final class CEntryPointRuntimeCalls {
    private CEntryPointRuntimeCalls() {
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static PointerBase getHeapBase(Isolate isolate) {
        return isolate;
    }

    /**
     * Operations still owned by {@code CEntryPointSnippets} while the register intrinsics,
     * {@code Isolates}, {@code VMThreads} and {@code PlatformThreads} depend on builder code.
     * Replace each operation with the corresponding direct call when its owner moves to guest
     * staging. The implementation must be stateless. Before the heap base is set and after
     * teardown, even loading a receiver from the image heap is unsafe.
     */
    public interface Support {
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        void initCodeBase();

        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        int initializeProcess();

        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        int createAndAttachIsolate(IsolateArguments arguments);

        @Uninterruptible(reason = "Return directly to the caller before it leaves the isolate on failure.", callerMustBe = true)
        int initializeIsolate(CEntryPointCreateIsolateParameters parameters);

        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        int enterAttachThread(Isolate isolate, boolean allowAttach, BooleanPointer wasAlreadyAttachedPtr);

        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        int attachNewlyStartedThread(IsolateThread thread);

        @Uninterruptible(reason = "A nested callback must not overflow the stack before checking its existing thread.")
        boolean isCurrentThreadAssigned();

        @Uninterruptible(reason = "A newly attached thread can allocate its Java thread object before returning to the caller.", callerMustBe = true, calleeMustBe = false)
        void assignJavaThread();

        @Uninterruptible(reason = "Thread state going away.", callerMustBe = true)
        void detachCurrentThread();

        @Uninterruptible(reason = "Tear-down in progress - may still execute interruptible Java code in the beginning.", callerMustBe = true)
        int tearDownIsolate();

        @Uninterruptible(reason = "Thread state not yet set up.")
        boolean verifyIsCurrentThread(IsolateThread thread);

        @Uninterruptible(reason = "Thread state not yet set up.")
        boolean isThreadAttached(IsolateThread thread);

        @Uninterruptible(reason = "Fatal exception reporting must prevent safepoints before any interruptible call.", callerMustBe = true)
        void preventSafepoints();

        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        boolean isAttached(Isolate isolate);

        @Uninterruptible(reason = "Unknown thread state.", callerMustBe = true)
        void failFatally(int code, CCharPointer message);
    }

    @AlwaysInline("Fold the support lookup even before the isolate has a heap.")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Support support() {
        return ImageSingletons.lookup(Support.class);
    }

    /**
     * Initializes the code base register, which accesses the heap using the heap base register. To
     * prevent the compiler from moving reads from this method to before the heap base register is
     * initialized in a caller, this method is a foreign call target that does not get inlined.
     */
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Thread state not yet set up.")
    private static void initCodeBase() {
        support().initCodeBase();
    }

    /**
     * After parsing the isolate arguments in {@link IsolateArgumentParser#parse} the
     * {@code providedParameters} should no longer be used. Instead {@link IsolateArguments}
     * contains the correct values.
     * <p>
     * This method is called via the {@code runtimeCall} in {@code CEntryPointSnippets.createIsolateSnippet}.
     */
    @Uninterruptible(reason = "Thread state not yet set up.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int createIsolate(CEntryPointCreateIsolateParameters providedParameters) {
        int error = support().initializeProcess();
        if (error != CEntryPointErrors.NO_ERROR) {
            return error;
        }

        /* Parse isolate arguments. */
        CEntryPointCreateIsolateParameters parameters = providedParameters;
        if (parameters.isNull() || parameters.version() < 1) {
            parameters = StackValue.get(CEntryPointCreateIsolateParameters.class);
            parameters.setReservedSpaceSize(Word.zero());
            parameters.setVersion(1);
        }

        IsolateArguments arguments = StackValue.get(IsolateArguments.class);
        UnmanagedMemoryUtil.fill((Pointer) arguments, SizeOf.unsigned(IsolateArguments.class), (byte) 0);
        CLongPointer parsedArgs = StackValue.get(IsolateArgumentParser.getParsedArgsSize());
        arguments.setParsedArgs(parsedArgs);

        IsolateArgumentParser.parse(parameters, arguments);

        error = support().createAndAttachIsolate(arguments);
        if (error != CEntryPointErrors.NO_ERROR) {
            IsolateArgumentParser.tearDown(arguments);
        }
        return error;
    }

    /// Initializes the isolate and tears it down on failure.
    @Uninterruptible(reason = "Thread state is not set up after leaveTearDownIsolate().")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int initializeIsolate(CEntryPointCreateIsolateParameters parameters) {
        int result = support().initializeIsolate(parameters);
        if (result != CEntryPointErrors.NO_ERROR) {
            CEntryPointActions.leaveTearDownIsolate();
            /* Keep the return directly after teardown for CEntryPointLeaveNode validation. */
            return result;
        }
        return result;
    }

    /** Parse runtime options once the isolate's supporting threads are running. */
    public static int parseRuntimeOptions(CEntryPointCreateIsolateParameters parameters, boolean strictRuntimeJavaOptions) {
        RuntimeOptionValues.singleton().copyBuildTimeValuesToCache();
        IsolateArgumentParser.singleton().copyToRuntimeOptions();

        if (parameters.isNonNull() && parameters.version() >= 3 && parameters.getArgv().isNonNull()) {
            boolean forJavaMainCall = false;
            boolean ignoreUnrecognized = false;
            if (parameters.version() >= 4) {
                ignoreUnrecognized = parameters.getIgnoreUnrecognizedArgs();
                forJavaMainCall = parameters.getForJavaMainCall();
            }

            String[] initialArgs = ArgsSupport.convertCToJavaArgs(parameters.getArgc(), parameters.getArgv());
            ArgsSupport.singleton().setInitialArgs(initialArgs);
            try {
                if (forJavaMainCall) {
                    if (ImageSingletons.contains(JavaMainSupport.class)) {
                        JavaMainSupport javaMainSupport = ImageSingletons.lookup(JavaMainSupport.class);
                        javaMainSupport.mainArgs = RuntimeOptionParser.parseAndConsumeJavaMainOptions(initialArgs, ignoreUnrecognized);
                    } else {
                        throw VMError.shouldNotReachHereAtRuntime();
                    }
                } else {
                    String[] remainingArgs = RuntimeOptionParser.parseAndConsumeAllOptions(initialArgs, ignoreUnrecognized);
                    if (!ignoreUnrecognized && remainingArgs.length != 0) {
                        if (strictRuntimeJavaOptions) {
                            Log.logStream().println("Error: Unrecognized option: " + remainingArgs[0]);
                            return CEntryPointErrors.ARGUMENT_PARSING_FAILED;
                        } else {
                            /*
                             * GR-73367: Failing here would be disruptive to existing/legacy code.
                             *
                             * (Note: such options are passed as args to a Java main method above)
                             */
                        }
                    }
                }
            } catch (IllegalArgumentException e) {
                Log.logStream().println("Error: " + e.getMessage());
                if (forJavaMainCall) {
                    System.exit(1);
                } else {
                    return CEntryPointErrors.ARGUMENT_PARSING_FAILED;
                }
            }
        }
        return CEntryPointErrors.NO_ERROR;
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int attachThread(Isolate isolate, BooleanPointer wasAlreadyAttachedPtr) {
        return support().enterAttachThread(isolate, true, wasAlreadyAttachedPtr);
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int attachNewlyStartedThread(IsolateThread thread) {
        if (thread.isNull()) {
            return CEntryPointErrors.NULL_ARGUMENT;
        }
        return support().attachNewlyStartedThread(thread);
    }

    @Uninterruptible(reason = "Thread is no longer attached in error case.", calleeMustBe = false)
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int ensureJavaThread(boolean wasAlreadyAttached) {
        if (support().isCurrentThreadAssigned()) {
            /*
             * A nested native callback may enter with an almost exhausted stack. Avoid calling
             * interruptible thread initialization code when the Thread object already exists:
             * even a no-op call could fail its stack overflow check and detach this thread.
             */
            return CEntryPointErrors.NO_ERROR;
        }
        VMError.guarantee(!wasAlreadyAttached, "thread was already attached but does not have a Thread object and we would assign one");

        try {
            support().assignJavaThread();
            return CEntryPointErrors.NO_ERROR;
        } catch (Throwable e) {
            int result = CEntryPointErrors.UNCAUGHT_EXCEPTION;
            if (e instanceof OutOfMemoryError) {
                result = CEntryPointErrors.ALLOCATION_FAILED;
            }
            CEntryPointActions.leaveDetachThread();
            return result;
        }
    }

    @Uninterruptible(reason = "Thread is not fully set up yet.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int protectYellowZone() {
        StackOverflowCheck.singleton().protectYellowZone();
        return CEntryPointErrors.NO_ERROR;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Thread state going away.")
    private static int detachCurrentThread() {
        try {
            support().detachCurrentThread();
        } catch (Throwable t) {
            return CEntryPointErrors.UNCAUGHT_EXCEPTION;
        }
        return CEntryPointErrors.NO_ERROR;
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Tear-down in progress - may still execute interruptible Java code in the beginning.")
    private static int tearDownIsolate() {
        try {
            return support().tearDownIsolate();
        } catch (Throwable t) {
            return CEntryPointErrors.UNCAUGHT_EXCEPTION;
        }
    }

    @Uninterruptible(reason = "Thread state not set up yet")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static int enterByIsolate(Isolate isolate) {
        return support().enterAttachThread(isolate, false, Word.nullPointer());
    }

    /**
     * Verify that the {@link IsolateThread} provided by the user is correct, i.e., the same
     * {@link IsolateThread} that would be used by a C entry point providing only the
     * {@link Isolate}. This is a slow check and therefore only done when assertions are enabled.
     */
    @Uninterruptible(reason = "Thread state not set up yet")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    public static void verifyIsolateThread(IsolateThread thread, boolean foundInThreadList) {
        VMError.guarantee(CurrentIsolate.getCurrentThread() == thread, "Threads must match for the call below");
        if (!support().verifyIsCurrentThread(thread)) {
            if (foundInThreadList) {
                /*-
                 * The IsolateThread that we found in the thread list doesn't belong to the current
                 * thread. This can for example happen in the following scenario:
                 * - thread A exits while it is still attached to isolate X
                 * - thread B starts after thread A already exited
                 * - thread B reuses the OS thread identifier of thread A
                 * - thread B attaches to isolate X
                 * - thread B finds the IsolateThread of thread A (matching OS thread identifier)
                 */
                throw VMError.shouldNotReachHere("Mismatch between the current OS thread and its cached IsolateThread. " +
                                "This error can occur if a thread terminated while it was still attached to an isolate. " +
                                "Please ensure that threads detach from all isolates before they terminate.");
            } else {
                throw VMError.shouldNotReachHere("A call from native code to Java code provided a JNI environment or IsolateThread that is either corrupt or belongs to a different OS thread. " +
                                "The JNI environment / IsolateThread is a thread-local data structure and must not be shared between threads.");
            }
        } else if (!support().isThreadAttached(thread)) {
            if (foundInThreadList) {
                throw VMError.shouldNotReachHere("Found a detached thread in the thread list.");
            } else {
                throw VMError.shouldNotReachHere("A call from native code to Java code provided a JNI environment or IsolateThread that is either corrupt or belongs to a detached thread. " +
                                "The JNI environment / IsolateThread is a thread-local data structure and must not be shared between threads.");
            }
        }
    }

    @Uninterruptible(reason = "Avoid StackOverflowError and safepoints until they are disabled permanently", calleeMustBe = false)
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @RestrictHeapAccess(access = NO_ALLOCATION, reason = "Must not allocate in fatal error handling.")
    private static int reportException(Throwable exception) {
        support().preventSafepoints();
        StackOverflowCheck.singleton().disableStackOverflowChecksForFatalError();

        reportExceptionInterruptibly(exception);
        return CEntryPointErrors.UNSPECIFIED; // unreachable
    }

    private static void reportExceptionInterruptibly(Throwable exception) {
        logException(exception);
        throw VMError.shouldNotReachHere("Unhandled exception");
    }

    @RestrictHeapAccess(access = NO_ALLOCATION, reason = "Must not allocate in fatal error handling.")
    private static void logException(Throwable exception) {
        try {
            Log.log().string("Unhandled exception: ");
            Log.log().exception(exception).newline().newline();
        } catch (Throwable ex) {
            /* Logging failed, so there is nothing we can do anymore to log. */
        }
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static boolean isAttached(Isolate isolate) {
        return support().isAttached(isolate);
    }

    @Uninterruptible(reason = "Unknown thread state.")
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    private static void failFatally(int code, CCharPointer message) {
        support().failFatally(code, message);
    }
}
