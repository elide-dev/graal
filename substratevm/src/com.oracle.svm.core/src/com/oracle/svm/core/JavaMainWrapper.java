/*
 * Copyright (c) 2015, 2022, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.VMRuntime;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.nativeimage.c.type.CTypeConversion.CCharPointerHolder;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.jfr.events.ShutdownEvent;
import com.oracle.svm.core.jni.JNIJavaVMList;
import com.oracle.svm.core.jni.functions.JNIFunctionTables;
import com.oracle.svm.core.thread.JavaThreads;
import com.oracle.svm.core.thread.PlatformThreads;
import com.oracle.svm.core.thread.RecurringCallbackSupport;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.guest.staging.JavaMainSupport;
import com.oracle.svm.guest.staging.JavaMainWrapper.Startup;
import com.oracle.svm.guest.staging.SubstrateGuestOptions;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointCreateIsolateParameters;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointSetup;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.thread.OSThreadHandle;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.sdk.staging.layeredimage.LayeredCompilationBehavior;
import com.oracle.svm.sdk.staging.layeredimage.LayeredCompilationBehavior.Behavior;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.SubstrateUtil;

/**
 * Implements the {@link Startup} operations of the guest launcher while the underlying isolate,
 * thread and shutdown services still depend on builder-side code. The application layer calls
 * the pinned startup helpers in the initial layer and supplies the Java main entry points.
 */
@InternalVMMethod
@AutomaticallyRegisteredImageSingleton(Startup.class)
@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
public final class JavaMainWrapper implements Startup {
    /**
     * Parameters used to create the main isolate, including C runtime argument count and argument
     * vector.
     */
    public static final CGlobalData<CEntryPointCreateIsolateParameters> MAIN_ISOLATE_PARAMETERS = CGlobalDataFactory.createBytes(() -> SizeOf.get(CEntryPointCreateIsolateParameters.class));

    private static final int EXIT_SUCCESS = 0;
    private static final int EXIT_FAILURE = 1;
    private static final int RUN_APPLICATION_MAIN = 2;

    private static UnsignedWord argvLength = Word.zero();

    /**
     * For layered images, when the image has a main entry point, this method needs to be compiled
     * in the application layer. This is necessary so that the method handle can be inlined before
     * analysis. For this reason, the callers of this method cannot be pinned to the initial layer.
     * So instead only the {@link JavaMainWrapper#initRunCore0} part is pinned to the initial layer.
     * This is fine because it only contains code that does not depend on knowledge that we only
     * have in the application layer. Also, this method cannot be delayed to the application layer
     * because not all applications have a main entry point.
     */
    public static void invokeMain(String[] args) throws Throwable {
        String[] mainArgs = args;
        if (ImageSingletons.contains(PreMainSupport.class)) {
            PreMainSupport preMainSupport = ImageSingletons.lookup(PreMainSupport.class);
            mainArgs = preMainSupport.retrievePremainArgs(args);
            preMainSupport.invokePremain();
        }

        JavaMainSupport javaMainSupport = ImageSingletons.lookup(JavaMainSupport.class);
        if (javaMainSupport.mainNonstatic) {
            Object instance = javaMainSupport.javaMainClassCtorHandle.invoke();
            if (javaMainSupport.mainWithoutArgs) {
                javaMainSupport.javaMainHandle.invoke(instance);
            } else {
                javaMainSupport.javaMainHandle.invoke(instance, mainArgs);
            }
        } else {
            if (javaMainSupport.mainWithoutArgs) {
                javaMainSupport.javaMainHandle.invokeExact();
            } else {
                /* We really need to pass a String[] without any casting. */
                javaMainSupport.javaMainHandle.invokeExact(mainArgs);
            }
        }
    }

    @Override
    @Uninterruptible(reason = "The caller initialized the thread state, so the callees do not need to be uninterruptible.", calleeMustBe = false)
    public int runCore() {
        return runCore0();
    }

    /**
     * Used by JavaMainWrapper and any user supplied main entry point (from
     * {@link org.graalvm.nativeimage.hosted.Feature.AfterRegistrationAccess}).
     */
    private static int runCore0() {
        try {
            int status = initRunCore0();
            if (status != RUN_APPLICATION_MAIN) {
                return status;
            }

            /*
             * Invoke the application's main method. Invoking the main method via a method handle
             * preserves exceptions, while invoking the main method via reflection would wrap
             * exceptions in a InvocationTargetException.
             */
            JavaMainSupport mainSupport = ImageSingletons.lookup(JavaMainSupport.class);
            invokeMain(mainSupport.mainArgs);

            return 0;
        } catch (Throwable ex) {
            return dispatchUncaughtException(ex);
        }
    }

    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static int initRunCore0() {
        if (SubstrateGuestOptions.InitializeVM.getValue()) {
            /*
             * When options are not parsed yet, it is also too early to run the startup hooks
             * because they often depend on option values. The user is expected to manually run the
             * startup hooks after setting all option values.
             */
            VMRuntime.initialize();
        }

        if (SubstrateOptions.PrintVMInfoAndExit.getValue()) {
            printVmInfo();
            return EXIT_SUCCESS;
        }

        if (SubstrateOptions.DumpHeapAndExit.getValue()) {
            return VMInspectionOptions.dumpImageHeap() ? EXIT_SUCCESS : EXIT_FAILURE;
        }

        if (SubstrateOptions.JNI.getValue()) {
            // Ensure that native code using JNI_GetCreatedJavaVMs finds this isolate.
            JNIJavaVMList.addJavaVM(JNIFunctionTables.singleton().getGlobalJavaVM());
        }
        return RUN_APPLICATION_MAIN;
    }

    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static int dispatchUncaughtException(Throwable ex) {
        JavaThreads.dispatchUncaughtException(Thread.currentThread(), ex);

        /*
         * The application terminated with exception. Note that the exit code is set to 1 even if an
         * uncaught exception handler is registered. This behavior is the same on the Java HotSpot
         * VM.
         */
        return 1;
    }

    /** Keep this shutdown logic in sync with the shutdown logic in {@code DestroyJavaVM}. */
    @Uninterruptible(reason = "The caller initialized the thread state, so the callees do not need to be uninterruptible.", calleeMustBe = false)
    private static void runShutdown() {
        /*
         * Once the shutdown is in progress, we need to prevent any unexpected exceptions as they
         * could mess with the shutdown logic. Some recurring callbacks may throw exceptions, so we
         * disable recurring callbacks for the current thread. Ideally, we would handle throwing vs.
         * non-throwing recurring callbacks differently, see GR-77073.
         */
        RecurringCallbackSupport.suspendCallbackTimer("Recurring callbacks can't be executed during shutdown.");
        runShutdown0();
    }

    private static void runShutdown0() {
        try {
            PlatformThreads.ensureCurrentThreadHasThreadObject("DestroyJavaVM", null, false);
        } catch (Throwable e) {
            Log.log().string("PlatformThreads.ensureCurrentThreadHasThreadObject() failed during shutdown: ").exception(e).newline();
            return;
        }

        /* Wait for all non-daemon threads to exit. */
        PlatformThreads.singleton().joinAllNonDaemonsInNative();
        ShutdownEvent.emit("No remaining non-daemon Java threads", false);

        try {
            /*
             * Run shutdown and teardown hooks. Note that this can start new non-daemon threads. We
             * are not responsible to wait until they have exited.
             */
            VMRuntime.shutdown();
            RuntimeSupport.executeTearDownHooks();
        } catch (Throwable e) {
            Log.log().string("Exception occurred while executing shutdown/teardown hooks: ").exception(e).newline();
        }
    }

    private static final CGlobalData<CCharPointer> START_THREAD_UNMANAGED_ERROR_MESSAGE = CGlobalDataFactory.createCString(
                    "Running main entry point in a new platform thread failed. Platform thread failed to start.");
    private static final CGlobalData<CCharPointer> JOIN_THREAD_UNMANAGED_ERROR_MESSAGE = CGlobalDataFactory.createCString("Thread that the main entry point was running on failed to join.");

    @Override
    @Uninterruptible(reason = "Preparing to detach the launcher thread.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    public long getJavaStackSize() {
        long javaStackSize = PlatformThreads.singleton().getMainThreadRunnerJavaStackSize();
        PlatformThreads.singleton().releaseMainThreadFromCurrent();
        return javaStackSize;
    }

    @Override
    @Uninterruptible(reason = "Detaching the launcher thread.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    public void detachCurrentThread() {
        VMThreads.singleton().detachCurrentThread();
    }

    /**
     * Starts and joins the runner while the current launcher thread is detached from the isolate.
     */
    @Override
    @AlwaysInline("The launcher thread has no heap base for a service receiver.")
    @Uninterruptible(reason = "Thread state detached.", callerMustBe = true)
    public int startAndJoinMainRunner(Isolate isolate, long javaStackSize, WordPointer threadExitStatus, CFunctionPointer runMainRoutine) {
        return startAndJoinMainRunner0(isolate, javaStackSize, threadExitStatus, runMainRoutine);
    }

    @Uninterruptible(reason = "Thread state detached.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static int startAndJoinMainRunner0(Isolate isolate, long javaStackSize, WordPointer threadExitStatus, CFunctionPointer runMainRoutine) {
        OSThreadHandle osThreadHandle = PlatformThreads.singleton().startThreadUnmanaged(runMainRoutine, isolate, javaStackSize, true);
        if (osThreadHandle.isNull()) {
            CEntryPointActions.failFatally(1, START_THREAD_UNMANAGED_ERROR_MESSAGE.get());
            return 1;
        }

        try {
            boolean joined = PlatformThreads.singleton().joinThreadUnmanaged(osThreadHandle, threadExitStatus);
            if (!joined) {
                CEntryPointActions.failFatally(1, JOIN_THREAD_UNMANAGED_ERROR_MESSAGE.get());
                return 1;
            }
            return (int) threadExitStatus.read().rawValue();
        } finally {
            PlatformThreads.singleton().closeOSThreadHandle(osThreadHandle);
        }
    }

    @Override
    @AlwaysInline("The launcher thread has no heap base for a service receiver.")
    @Uninterruptible(reason = "Thread state not set up yet.", callerMustBe = true)
    public Isolate createMainIsolate(int argc, CCharPointerPointer argv) {
        return createMainIsolate0(argc, argv);
    }

    @Uninterruptible(reason = "Thread state not set up yet.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static Isolate createMainIsolate0(int argc, CCharPointerPointer argv) {
        CPUFeatureAccess cpuFeatureAccess = ImageSingletons.lookup(CPUFeatureAccess.class);
        cpuFeatureAccess.verifyHostSupportsArchitectureEarlyOrExit();

        // Create the isolate and attach the current C thread as the initial Java thread.
        EnterCreateIsolateWithCArgumentsPrologue.enter(argc, argv);
        assert !VMThreads.wasStartedByCurrentIsolate(CurrentIsolate.getCurrentThread()) : "re-attach would cause issues otherwise";
        return CurrentIsolate.getIsolate();
    }

    @Override
    @AlwaysInline("The launcher thread has no heap base for a service receiver.")
    @Uninterruptible(reason = "Thread state detached.", callerMustBe = true)
    public void runShutdownOnInitialThread(Isolate isolate) {
        runShutdownOnInitialThread0(isolate);
    }

    @Uninterruptible(reason = "Thread state detached.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static void runShutdownOnInitialThread0(Isolate isolate) {
        // Re-attach the initial C thread as another Java thread for isolate shutdown.
        EnterAttachThreadForShutdown.enter(isolate);
        runShutdown();
        CEntryPointSetup.LeaveDetachThreadEpilogue.leave();
    }

    @Override
    @Uninterruptible(reason = "Setting up the main thread object.")
    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    public void reassignMainThreadObject() {
        PlatformThreads.singleton().reassignMainThreadObject();
    }

    private static boolean isArgumentBlockSupported() {
        if (!Platform.includedIn(Platform.LINUX.class) && !Platform.includedIn(Platform.DARWIN.class)) {
            return false;
        }
        CEntryPointCreateIsolateParameters args = MAIN_ISOLATE_PARAMETERS.get();
        if (args.getArgv().isNull() || args.getArgc() <= 0) {
            return false;
        }
        return true;
    }

    /**
     * Argv is an array of C strings (i.e. array of pointers to characters). Each entry points to a
     * different C string corresponding to a program argument. The program argument strings
     * themselves are located in a contiguous block of memory followed by the environment variables
     * key-value strings:
     *
     * <pre>
     * &lt;argument_0&gt;\n&lt;argument_1&gt;\n...&lt;argument_n&gt;\n
     * &lt;env_key_value_1&gt;\n&lt;env_key_value_2&gt;\n...&lt;env_key_value_n&gt;\n
     * </pre>
     *
     * @return maximum length of C chars that can be stored in the program argument part of the
     *         contiguous memory block without writing into the environment variables part.
     */
    public static int getCRuntimeArgumentBlockLength() {
        if (!isArgumentBlockSupported()) {
            return -1;
        }

        CEntryPointCreateIsolateParameters args = MAIN_ISOLATE_PARAMETERS.get();
        CCharPointer firstArgPos = args.getArgv().read(0);
        if (argvLength.equal(Word.zero())) {
            // Get char* to last program argument
            CCharPointer lastArgPos = args.getArgv().read(args.getArgc() - 1);
            // Determine the length of the last program argument
            UnsignedWord lastArgLength = SubstrateUtil.strlen(lastArgPos);
            // Determine maximum C string length that can be stored in the program argument part
            argvLength = Word.unsigned(lastArgPos.rawValue()).add(lastArgLength).subtract(Word.unsigned(firstArgPos.rawValue()));
        }
        return Math.toIntExact(argvLength.rawValue());
    }

    public static boolean setCRuntimeArgument0(String arg0) {
        if (!isArgumentBlockSupported()) {
            throw new UnsupportedOperationException("Argument vector support not available");
        }
        boolean arg0truncation = false;

        try (CCharPointerHolder arg0Pin = CTypeConversion.toCString(arg0)) {
            CCharPointer arg0Pointer = arg0Pin.get();
            UnsignedWord arg0Length = SubstrateUtil.strlen(arg0Pointer);

            UnsignedWord origLength = Word.unsigned(getCRuntimeArgumentBlockLength());
            UnsignedWord newArgLength = origLength;
            if (arg0Length.add(1).belowThan(origLength)) {
                newArgLength = arg0Length.add(1);
            }
            arg0truncation = arg0Length.aboveThan(origLength);

            CCharPointer firstArgPos = MAIN_ISOLATE_PARAMETERS.get().getArgv().read(0);
            // Copy the new arg0 to the original argv[0] position
            UnmanagedMemoryUtil.copy((Pointer) arg0Pointer, (Pointer) firstArgPos, newArgLength);
            // Zero-out the remaining space
            UnmanagedMemoryUtil.fill(((Pointer) firstArgPos).add(newArgLength), origLength.subtract(newArgLength), (byte) 0);
        }

        // Let caller know if truncation happened
        return arg0truncation;
    }

    public static String getCRuntimeArgument0() {
        if (!isArgumentBlockSupported()) {
            throw new UnsupportedOperationException("Argument vector support not available");
        }
        return CTypeConversion.toJavaString(MAIN_ISOLATE_PARAMETERS.get().getArgv().read(0));
    }

    @LayeredCompilationBehavior(Behavior.PINNED_TO_INITIAL_LAYER)
    private static void printVmInfo() {
        VM vm = ImageSingletons.lookup(VM.class);
        System.out.println(vm.formattedVmVersion);
        System.out.println(vm.formattedJdkVersion);
    }

    private static final class EnterCreateIsolateWithCArgumentsPrologue implements CEntryPointOptions.Prologue {
        private static final CGlobalData<CCharPointer> errorMessage = CGlobalDataFactory.createCString(
                        "Failed to create the main Isolate.");

        @SuppressWarnings("unused")
        @Uninterruptible(reason = "prologue")
        public static void enter(int paramArgc, CCharPointerPointer paramArgv) {
            CEntryPointCreateIsolateParameters args = MAIN_ISOLATE_PARAMETERS.get();
            args.setVersion(4);
            args.setArgc(paramArgc);
            args.setArgv(paramArgv);
            args.setIgnoreUnrecognizedArgs(false);
            args.setForJavaMainCall(true);

            int code = CEntryPointActions.enterCreateIsolate(args);
            if (code != CEntryPointErrors.NO_ERROR) {
                CEntryPointActions.failFatally(code, errorMessage.get());
            }
        }
    }

    public static class EnterAttachThreadForShutdown implements CEntryPointOptions.Prologue {
        private static final CGlobalData<CCharPointer> errorMessage = CGlobalDataFactory.createCString(
                        "Failed to re-attach the main thread for shutting down the main isolate.");

        @Uninterruptible(reason = "prologue")
        static void enter(Isolate isolate) {
            int code = CEntryPointActions.enterAttachThread(isolate, false);
            if (code != CEntryPointErrors.NO_ERROR) {
                CEntryPointActions.failFatally(code, errorMessage.get());
            }
        }
    }

}
