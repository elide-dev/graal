/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging;

import static com.oracle.svm.guest.staging.JavaRunMainRoutinePointerHolder.RUN_MAIN_ROUTINE;

import java.util.function.BooleanSupplier;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoEpilogue;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoPrologue;
import com.oracle.svm.guest.staging.c.function.CEntryPointSetup;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

/**
 * The Java launcher entry point shared by all Java main images. The launcher thread owns isolate
 * creation and shutdown, even when the application runs on a separate thread.
 */
@InternalVMMethod
public final class JavaMainWrapper {
    private static final CGlobalData<CCharPointer> ATTACH_MAIN_THREAD_ERROR_MESSAGE = CGlobalDataFactory.createCString("Thread that the main entry point is running on failed to attach.");

    private JavaMainWrapper() {
    }

    /**
     * The builder selects the launcher thread after the target libc is known. Both the entry point
     * inclusion predicate and the guest launcher must use the same build-time decision.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    public record Configuration(boolean runMainInNewThread) {
    }

    @GuestFold
    private static boolean runMainInNewThread() {
        return ImageSingletons.lookup(Configuration.class).runMainInNewThread();
    }

    /**
     * Runtime operations of {@code com.oracle.svm.core.JavaMainWrapper} that still depend on
     * builder-side VM threads, platform threads and isolate management. Move these operations into
     * the guest launcher as their dependencies become available in guest staging (GR-72850).
     * <p>
     * The implementation must be stateless. Calls before isolate creation and after detach cannot
     * access the Java heap. The methods that invoke application code must stay in the application
     * layer so that the main method handle can be inlined.
     */
    public interface Startup {
        @Uninterruptible(reason = "Thread state not set up yet.", callerMustBe = true)
        Isolate createMainIsolate(int argc, CCharPointerPointer argv);

        @Uninterruptible(reason = "The caller initialized the thread state.", calleeMustBe = false)
        int runCore();

        @Uninterruptible(reason = "Preparing to detach the launcher thread.")
        long getJavaStackSize();

        @Uninterruptible(reason = "Detaching the launcher thread.")
        void detachCurrentThread();

        @Uninterruptible(reason = "Thread state detached.", callerMustBe = true)
        int startAndJoinMainRunner(Isolate isolate, long javaStackSize, WordPointer threadExitStatus, CFunctionPointer runMainRoutine);

        @Uninterruptible(reason = "Setting up the main thread object.")
        void reassignMainThreadObject();

        @Uninterruptible(reason = "Thread state detached.", callerMustBe = true)
        void runShutdownOnInitialThread(Isolate isolate);
    }

    @AlwaysInline("Fold the startup service lookup even when the launcher thread is detached.")
    @Uninterruptible(reason = "The launcher thread may be detached.", callerMustBe = true)
    private static Startup startup() {
        return ImageSingletons.lookup(Startup.class);
    }

    /** The entry point of the image needs to be in the application layer. */
    @Uninterruptible(reason = "Thread state not set up yet.")
    @CEntryPoint(include = CEntryPoint.NotIncludedAutomatically.class)
    @CEntryPointOptions(prologue = NoPrologue.class, epilogue = NoEpilogue.class)
    public static int run(int argc, CCharPointerPointer argv) {
        if (runMainInNewThread()) {
            return doRunInNewThread(argc, argv);
        } else {
            return doRun(argc, argv);
        }
    }

    @Uninterruptible(reason = "Thread state not set up yet.")
    private static int doRun(int argc, CCharPointerPointer argv) {
        try {
            Isolate isolate = startup().createMainIsolate(argc, argv);
            int exitCode = startup().runCore();
            CEntryPointSetup.LeaveDetachThreadEpilogue.leave();

            startup().runShutdownOnInitialThread(isolate);
            return exitCode;
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    /// Runs the application main routine on a new platform thread while the launcher thread remains
    /// responsible for isolate creation, joining the main thread, and shutdown.
    @Uninterruptible(reason = "Thread state not set up yet.")
    private static int doRunInNewThread(int argc, CCharPointerPointer argv) {
        try {
            Isolate isolate = startup().createMainIsolate(argc, argv);
            long javaStackSize = startup().getJavaStackSize();
            WordPointer threadExitStatus = StackValue.get(WordPointer.class);
            /*
             * The launcher blocks in a no-transition OS join, so detach it before the runner can
             * request VM operations.
             */
            startup().detachCurrentThread();
            CFunctionPointer runMainRoutine = RUN_MAIN_ROUTINE.getFunctionPointer();
            int exitCode = startup().startAndJoinMainRunner(isolate, javaStackSize, threadExitStatus, runMainRoutine);

            startup().runShutdownOnInitialThread(isolate);
            return exitCode;
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    private static final class RunMainInNewThreadBooleanSupplier implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return ImageSingletons.contains(JavaMainSupport.class) && runMainInNewThread();
        }
    }

    /*
     * The unmanaged thread starter needs a code pointer that can survive layered image snapshots.
     * Using a CEntryPointLiteral lets the layer writer patch the pointer to the layer that emits the
     * entry point instead of leaving an unresolved C symbol in an earlier shared layer.
     */
    @SuppressWarnings("unused")
    @Uninterruptible(reason = "Thread state not set up yet.")
    @CEntryPoint(name = "__svm_JavaMainWrapper_runMainRoutine", include = RunMainInNewThreadBooleanSupplier.class)
    @CEntryPointOptions(prologue = NoPrologue.class, epilogue = NoEpilogue.class)
    static WordBase runMainRoutine(PointerBase data) {
        /*
         * The launcher-created thread is joined explicitly by the initial thread, so attach it as
         * an external thread to keep it out of the isolate-started thread cleanup path.
         */
        int code = CEntryPointActions.enterAttachThread((Isolate) data, false);
        if (code != CEntryPointErrors.NO_ERROR) {
            CEntryPointActions.failFatally(code, ATTACH_MAIN_THREAD_ERROR_MESSAGE.get());
            return Word.signed(1);
        }
        try {
            startup().reassignMainThreadObject();
            int exitStatus = startup().runCore();
            CEntryPointSetup.LeaveDetachThreadEpilogue.leave();
            return Word.signed(exitStatus);
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }
}

/**
 * Keep the literal separate so reaching the launcher in a shared layer does not initialize the
 * pointer and make the main routine reachable there. The application layer needs to inline the
 * Java main method handle.
 */
class JavaRunMainRoutinePointerHolder {
    static final CEntryPointLiteral<CFunctionPointer> RUN_MAIN_ROUTINE = CEntryPointLiteral.create(JavaMainWrapper.class, "runMainRoutine", PointerBase.class);
}
