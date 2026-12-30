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
package com.oracle.svm.core.graal.snippets;

import static com.oracle.svm.core.graal.nodes.WriteCodeBaseNode.writeCurrentVMCodeBase;
import static com.oracle.svm.core.graal.nodes.WriteCurrentVMThreadNode.writeCurrentVMThread;
import static com.oracle.svm.core.graal.nodes.WriteHeapBaseNode.writeCurrentVMHeapBase;
import static com.oracle.svm.shared.NeverInline.CALLER_CATCHES_IMPLICIT_EXCEPTIONS;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereUnexpectedInput;
import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.HAS_SIDE_EFFECT;

import java.util.Map;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.nativeimage.impl.InternalPlatform;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.AssertionsSupport;
import com.oracle.svm.core.CPUFeatureAccess;
import com.oracle.svm.core.IsolateListenerSupport;
import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.SubstrateDiagnostics;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateSegfaultHandler;
import com.oracle.svm.core.c.NonmovableArrays;
import com.oracle.svm.core.c.function.CEntryPointNativeFunctions;
import com.oracle.svm.core.c.locale.LocaleSupport;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.compress.ZstdDictionary;
import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.nodes.CEntryPointEnterNode;
import com.oracle.svm.core.graal.nodes.CEntryPointLeaveNode;
import com.oracle.svm.core.graal.nodes.CEntryPointUtilityNode;
import com.oracle.svm.core.heap.PhysicalMemory;
import com.oracle.svm.core.gc.shenandoah.nativelib.ShenandoahLibrary;
import com.oracle.svm.core.heap.ReferenceHandler;
import com.oracle.svm.core.heap.ReferenceHandlerThread;
import com.oracle.svm.core.heap.ReferenceInternals;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.imagelayer.ImageLayerRuntimeSupport;
import com.oracle.svm.core.imagelayer.ImageLayerSection;
import com.oracle.svm.core.jdk.PlatformNativeLibrarySupport;
import com.oracle.svm.core.jdk.SignalHandlerSupport;
import com.oracle.svm.core.os.CommittedMemoryProvider;
import com.oracle.svm.core.os.MemoryProtectionProvider;
import com.oracle.svm.core.os.VirtualMemoryProvider;
import com.oracle.svm.core.pltgot.PLTGOTConfiguration;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.thread.IsolateThreadCache;
import com.oracle.svm.core.thread.PlatformThreads;
import com.oracle.svm.core.thread.RecurringCallbackSupport;
import com.oracle.svm.core.thread.ThreadListenerSupport;
import com.oracle.svm.core.thread.ThreadStatusTransition;
import com.oracle.svm.core.thread.VMOperationControl;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.core.thread.VMThreads.SafepointBehavior;
import com.oracle.svm.guest.staging.IsolateArgumentParser;
import com.oracle.svm.guest.staging.IsolateArguments;
import com.oracle.svm.guest.staging.SubstrateGuestOptions;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointCreateIsolateParameters;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.core.c.BooleanPointer;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.graal.snippets.CEntryPointRuntimeCalls;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeStackValue;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.guest.staging.core.thread.OSThreadLocals;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalWord;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.UnsignedUtils;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.api.replacements.Snippet;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.Node.ConstantNodeParameter;
import jdk.graal.compiler.graph.Node.NodeIntrinsic;
import jdk.graal.compiler.nodes.PauseNode;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;
import jdk.graal.compiler.nodes.spi.LoweringTool;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.SnippetTemplate;
import jdk.graal.compiler.replacements.SnippetTemplate.Arguments;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.graal.compiler.replacements.Snippets;
import jdk.internal.misc.Unsafe;

/**
 * Snippets for calling from C to Java. See {@link CEntryPointActions} and
 * {@link CEntryPointNativeFunctions} for descriptions of the different ways of entering Java, and
 * later returning to C. This class is the inverse of {@link CFunctionSnippets}.
 *
 * This code transitions thread states, handles when a safepoint is in progress, sets the thread
 * register (if multi-threaded), and sets the heap base register.
 */
public final class CEntryPointSnippets extends SubstrateTemplates implements Snippets {

    private static final Unsafe UNSAFE = Unsafe.getUnsafe();

    public static final SubstrateForeignCallDescriptor CREATE_ISOLATE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "createIsolate",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor INITIALIZE_ISOLATE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "initializeIsolate",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor ATTACH_THREAD = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "attachThread",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor ATTACH_NEWLY_STARTED_THREAD = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "attachNewlyStartedThread",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor ENSURE_JAVA_THREAD = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "ensureJavaThread",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor PROTECT_YELLOW_ZONE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "protectYellowZone",
                    HAS_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor ENTER_BY_ISOLATE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "enterByIsolate",
                    HAS_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor DETACH_CURRENT_THREAD = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "detachCurrentThread",
                    HAS_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor REPORT_EXCEPTION = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "reportException",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor TEAR_DOWN_ISOLATE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "tearDownIsolate",
                    HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor IS_ATTACHED = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "isAttached", HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor FAIL_FATALLY = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "failFatally", HAS_SIDE_EFFECT, LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor VERIFY_ISOLATE_THREAD = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "verifyIsolateThread", HAS_SIDE_EFFECT,
                    LocationIdentity.any());
    public static final SubstrateForeignCallDescriptor INIT_CODE_BASE = SnippetRuntime.findForeignCall(CEntryPointRuntimeCalls.class, "initCodeBase", HAS_SIDE_EFFECT, LocationIdentity.any());

    public static final SubstrateForeignCallDescriptor[] FOREIGN_CALLS = {CREATE_ISOLATE, INITIALIZE_ISOLATE, ATTACH_THREAD, ATTACH_NEWLY_STARTED_THREAD, ENSURE_JAVA_THREAD, PROTECT_YELLOW_ZONE,
                    ENTER_BY_ISOLATE, DETACH_CURRENT_THREAD, REPORT_EXCEPTION, TEAR_DOWN_ISOLATE, IS_ATTACHED, FAIL_FATALLY, VERIFY_ISOLATE_THREAD, INIT_CODE_BASE};

    @Fold
    static ForeignCallDescriptor createIsolateDescriptor() {
        return CREATE_ISOLATE;
    }

    @Fold
    static ForeignCallDescriptor initializeIsolateDescriptor() {
        return INITIALIZE_ISOLATE;
    }

    @Fold
    static ForeignCallDescriptor attachThreadDescriptor() {
        return ATTACH_THREAD;
    }

    @Fold
    static ForeignCallDescriptor attachNewlyStartedThreadDescriptor() {
        return ATTACH_NEWLY_STARTED_THREAD;
    }

    @Fold
    static ForeignCallDescriptor ensureJavaThreadDescriptor() {
        return ENSURE_JAVA_THREAD;
    }

    @Fold
    static ForeignCallDescriptor protectYellowZoneDescriptor() {
        return PROTECT_YELLOW_ZONE;
    }

    @Fold
    static ForeignCallDescriptor enterByIsolateDescriptor() {
        return ENTER_BY_ISOLATE;
    }

    @Fold
    static ForeignCallDescriptor detachCurrentThreadDescriptor() {
        return DETACH_CURRENT_THREAD;
    }

    @Fold
    static ForeignCallDescriptor reportExceptionDescriptor() {
        return REPORT_EXCEPTION;
    }

    @Fold
    static ForeignCallDescriptor tearDownIsolateDescriptor() {
        return TEAR_DOWN_ISOLATE;
    }

    @Fold
    static ForeignCallDescriptor isAttachedDescriptor() {
        return IS_ATTACHED;
    }

    @Fold
    static ForeignCallDescriptor failFatallyDescriptor() {
        return FAIL_FATALLY;
    }

    @Fold
    static ForeignCallDescriptor verifyIsolateThreadDescriptor() {
        return VERIFY_ISOLATE_THREAD;
    }

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, CEntryPointCreateIsolateParameters parameters);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, Isolate isolate, BooleanPointer wasAlreadyAttachedPtr);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, IsolateThread thread);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, Isolate isolate);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, boolean wasAlreadyAttached);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCall(@ConstantNodeParameter ForeignCallDescriptor descriptor, Throwable exception);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native int runtimeCallInitializeIsolate(@ConstantNodeParameter ForeignCallDescriptor descriptor, CEntryPointCreateIsolateParameters parameters);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native boolean runtimeCallIsAttached(@ConstantNodeParameter ForeignCallDescriptor descriptor, Isolate isolate);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native void runtimeCallVerifyThread(@ConstantNodeParameter ForeignCallDescriptor descriptor, IsolateThread thread, boolean foundInThreadList);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native void runtimeCallFailFatally(@ConstantNodeParameter ForeignCallDescriptor descriptor, int code, CCharPointer message);

    @NodeIntrinsic(value = ForeignCallNode.class)
    public static native void runtimeCallInitCodeBase(@ConstantNodeParameter ForeignCallDescriptor descriptor);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void setHeapBase(PointerBase heapBase) {
        writeCurrentVMHeapBase(heapBase);
        if (MemoryProtectionProvider.isAvailable()) {
            MemoryProtectionProvider.singleton().unlockCurrentIsolate();
        }
    }

    /**
     * Use {@link #initBaseRegisters} instead. Calling this method is not necessary unless
     * heap-relative addressing is needed before the heap is fully set up.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void earlyInitHeapBase(PointerBase heapBase) {
        setHeapBase(heapBase);
    }

    /**
     * Sets the heap base register to the provided value. If the code base register is in use,
     * initializes it to contain the code base address.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void initBaseRegisters(PointerBase heapBase) {
        setHeapBase(heapBase);
        if (SubstrateOptions.useRelativeCodePointers()) {
            runtimeCallInitCodeBase(INIT_CODE_BASE);
        }
    }

    @Fold
    static FastThreadLocalWord<Isolate> isolateThreadLocal() {
        return VMThreads.IsolateTL;
    }

    @Fold
    static FastThreadLocalWord<Pointer> codeBaseThreadLocal() {
        return VMThreads.CodeBaseTL;
    }

    @Fold
    static boolean useRelativeCodePointers() {
        return SubstrateOptions.useRelativeCodePointers();
    }

    /** Initializes the reserved registers from an initialized isolate thread without a foreign call. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void initReservedRegisters(IsolateThread thread) {
        writeCurrentVMThread(thread);
        setHeapBase(CEntryPointRuntimeCalls.getHeapBase(isolateThreadLocal().get(thread)));
        if (useRelativeCodePointers()) {
            writeCurrentVMCodeBase(codeBaseThreadLocal().get(thread));
        }
    }

    /** Sets the heap base register, and if in use, the code base register, to the given values. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void initBaseRegisters(PointerBase heapBase, PointerBase codeBase) {
        setHeapBase(heapBase);
        if (SubstrateOptions.useRelativeCodePointers()) {
            writeCurrentVMCodeBase(codeBase);
        }
    }

    @Snippet(allowMissingProbabilities = true)
    public static int createIsolateSnippet(CEntryPointCreateIsolateParameters parameters) {
        writeCurrentVMThread(Word.nullPointer());

        int result = runtimeCall(createIsolateDescriptor(), parameters);
        if (result != CEntryPointErrors.NO_ERROR) {
            return result;
        }

        ThreadStatusTransition.fromNativeToJava(false);
        return runtimeCallInitializeIsolate(initializeIsolateDescriptor(), parameters);
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    @NeverInline("Base registers are set in caller, prevent reads from floating before that.")
    private static int createIsolate0(Isolate isolate, IsolateArguments arguments) {
        assert Heap.getHeap().verifyImageHeapMapping();
        IsolateArgumentParser.singleton().persistOptions(arguments);
        IsolateListenerSupport.singleton().afterCreateIsolate(isolate);

        /* Try to install important signal handlers as early as possible. */
        if (SubstrateGuestOptions.installSignalHandlersEarly()) {
            SubstrateSegfaultHandler.singleton().tryInstall();
            SignalHandlerSupport.singleton().tryInstallHandlersForIgnoredSignals();
        }

        CodeInfoTable.prepareImageCodeInfo();
        if (PLTGOTConfiguration.isEnabled()) {
            int error = PLTGOTConfiguration.singleton().getMethodAddressResolver().initialize();
            if (error != CEntryPointErrors.NO_ERROR) {
                return error;
            }
        }
        if (!VMThreads.initialize()) {
            return CEntryPointErrors.THREADING_INITIALIZATION_FAILED;
        }

        int error = enterAttachThread0(isolate, true, false, Word.nullPointer());
        if (error != CEntryPointErrors.NO_ERROR) {
            return error;
        }

        PlatformThreads.singleton().assignMainThreadObject();
        StackOverflowCheck.singleton().protectYellowZone();
        return CEntryPointErrors.NO_ERROR;
    }

    /** States for {@link #FIRST_ISOLATE_INIT_STATE}. */
    private static final class FirstIsolateInitStates {
        static final int UNINITIALIZED = 0;
        static final int IN_PROGRESS = 1;
        static final int SUCCESSFUL = 2;

        static final int FAILED = -1;
    }

    /// Certain initialization tasks must be done exactly once per process, by the isolate that
    /// claims process initialization. This variable coordinates that claim and its completion.
    private static final CGlobalData<PointerBase> FIRST_ISOLATE_INIT_STATE = CGlobalDataFactory.createWord();

    private static boolean isolateInitialized;

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean isIsolateInitialized() {
        return isolateInitialized;
    }

    @Uninterruptible(reason = "Used as a transition between uninterruptible and interruptible code", calleeMustBe = false)
    private static int initializeIsolateInterruptibly(CEntryPointCreateIsolateParameters parameters) {
        return initializeIsolateInterruptibly0(parameters);
    }

    private static int initializeIsolateInterruptibly0(CEntryPointCreateIsolateParameters parameters) {
        try {
            return initializeIsolateInterruptibly1(parameters);
        } catch (Throwable t) {
            Log.log().string("Uncaught exception while initializing isolate: ").exception(t).newline();
            return CEntryPointErrors.ISOLATE_INITIALIZATION_FAILED;
        }
    }

    @NeverInline(CALLER_CATCHES_IMPLICIT_EXCEPTIONS)
    private static int initializeIsolateInterruptibly1(CEntryPointCreateIsolateParameters parameters) {
        /* Initialize the isolate id (the id is needed for isolate teardown). */
        long initStateAddr = FIRST_ISOLATE_INIT_STATE.get().rawValue();
        boolean firstIsolate = UNSAFE.compareAndSetInt(null, initStateAddr, FirstIsolateInitStates.UNINITIALIZED, FirstIsolateInitStates.IN_PROGRESS);
        Isolates.assignIsolateId(firstIsolate);

        /*
         * Initialize the physical memory size. This must be done as early as possible because we
         * must not trigger a GC before PhysicalMemory is initialized.
         */
        PhysicalMemory.initialize();

        /*
         * The VM operation thread must be started early as no VM operations can be scheduled before
         * this thread is fully started. The isolate teardown may also use VM operations.
         */
        if (VMOperationControl.deferServiceThreads()) {
            // The allocation stub must be able to retry before a GC can wait for the VM thread.
            ReferenceInternals.initializeLocking();
            ShenandoahLibrary.deferVMThread(true);
        } else if (VMOperationControl.useDedicatedVMOperationThread()) {
            VMOperationControl.startVMOperationThread();
        }

        /*
         * Before this point, only limited error handling is possible because the isolate is not
         * sufficiently initialized (i.e., we can't tear it down properly).
         */
        Isolates.assignStartTime();
        LocaleSupport.checkForError();

        if (!firstIsolate) {
            /*
             * Always do a volatile read so that memory barriers are emitted. Together with volatile
             * publication by the owner, this guarantees that subsequently created isolates see
             * consistent values for the process-global state initialized by the first isolate.
             */
            int state;
            while (true) {
                state = UNSAFE.getIntVolatile(null, initStateAddr);
                if (state == FirstIsolateInitStates.SUCCESSFUL || state == FirstIsolateInitStates.FAILED) {
                    break;
                }
                PauseNode.pause();
            }
            if (state == FirstIsolateInitStates.FAILED) {
                return CEntryPointErrors.ISOLATE_INITIALIZATION_FAILED;
            }
        }

        /*
         * The reference handler thread must also be started early. Otherwise, it could happen that
         * the GC publishes pending references but there is no thread to process them. This could
         * result in deadlocks if ReferenceInternals.waitForReferenceProcessing() is called.
         */
        if (ReferenceHandler.useDedicatedThread() && !VMOperationControl.deferServiceThreads()) {
            ReferenceInternals.initializeLocking();
            ReferenceHandlerThread.start();
        }

        /*
         * After starting all the necessary threads, we can finally execute complex JDK code or code
         * that allocates a significant amount of memory.
         */
        int result = CEntryPointRuntimeCalls.parseRuntimeOptions(parameters, SubstrateOptions.StrictRuntimeJavaOptions.getValue());
        if (result != CEntryPointErrors.NO_ERROR) {
            return result;
        }

        if (!PlatformNativeLibrarySupport.singleton().initializeLibrariesDuringIsolateInit()) {
            return CEntryPointErrors.ISOLATE_INITIALIZATION_FAILED;
        }

        if (firstIsolate) { // let other isolates (if any) initialize now
            /* Do a volatile write to ensure that other threads see a consistent state. */
            UNSAFE.putIntVolatile(null, initStateAddr, FirstIsolateInitStates.SUCCESSFUL);
        }

        /* Adjust stack overflow boundary of main thread. */
        StackOverflowCheck.singleton().updateMainThreadStackOverflowBoundary();

        assert !isolateInitialized;
        isolateInitialized = true;

        /* Run isolate initialization hooks. */
        try {
            RuntimeSupport.executeInitializationHooks();
        } catch (Throwable t) {
            // Checkstyle: allow System.err (run time code expected to print to stderr)
            System.err.println("Uncaught exception while running isolate initialization hooks:");
            t.printStackTrace(System.err);
            // Checkstyle: disallow System.err
            return CEntryPointErrors.ISOLATE_INITIALIZATION_FAILED;
        }

        /* The isolate is now initialized, so we can finally finish initializing the main thread. */
        try {
            ThreadListenerSupport.get().beforeThreadRun();
        } catch (Throwable t) {
            // Checkstyle: allow System.err (run time code expected to print to stderr)
            System.err.println("Uncaught exception in beforeThreadRun():");
            t.printStackTrace(System.err);
            // Checkstyle: disallow System.err
            return CEntryPointErrors.ISOLATE_INITIALIZATION_FAILED;
        }

        return CEntryPointErrors.NO_ERROR;
    }

    @Snippet(allowMissingProbabilities = true)
    public static int attachThreadSnippet(Isolate isolate, boolean ensureJavaThread) {
        writeCurrentVMThread(Word.nullPointer());

        BooleanPointer wasAlreadyAttachedPtr = UnsafeStackValue.getShared(SizeOf.get(BooleanPointer.class));
        int error = runtimeCall(attachThreadDescriptor(), isolate, wasAlreadyAttachedPtr);
        if (error != CEntryPointErrors.NO_ERROR) {
            return error;
        }

        ThreadStatusTransition.fromNativeToJava(false);

        boolean wasAlreadyAttached = wasAlreadyAttachedPtr.read();
        if (ensureJavaThread) {
            error = runtimeCall(ensureJavaThreadDescriptor(), wasAlreadyAttached);
            if (error != CEntryPointErrors.NO_ERROR) {
                /* Error handling already detached and freed the IsolateThread. */
                return error;
            }
        }

        if (!wasAlreadyAttached) {
            /*
             * When the thread got attached, its yellow zone was made available to prevent stack
             * overflow checks and recurring callback execution. Now that the thread is fully set up,
             * protect the yellow zone again.
             */
            runtimeCall(protectYellowZoneDescriptor());
        }
        return CEntryPointErrors.NO_ERROR;
    }

    @Snippet(allowMissingProbabilities = true)
    public static int attachNewlyStartedThreadSnippet(IsolateThread thread) {
        writeCurrentVMThread(Word.nullPointer());

        int error = runtimeCall(attachNewlyStartedThreadDescriptor(), thread);
        if (error != CEntryPointErrors.NO_ERROR) {
            return error;
        }

        ThreadStatusTransition.fromNativeToJava(false);
        return CEntryPointErrors.NO_ERROR;
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    private static int enterAttachThread0(Isolate isolate, boolean allowAttach, boolean inCrashHandler, BooleanPointer wasAlreadyAttachedPtr) {
        int error = Isolates.checkIsolate(isolate);
        if (error != CEntryPointErrors.NO_ERROR) {
            return error;
        }

        initBaseRegisters(CEntryPointRuntimeCalls.getHeapBase(isolate));
        return enterAttachThread1(isolate, allowAttach, inCrashHandler, wasAlreadyAttachedPtr);
    }

    @Uninterruptible(reason = "Thread state not set up yet.")
    @NeverInline("Base registers are set in caller, prevent reads from floating before that.")
    private static int enterAttachThread1(Isolate isolate, boolean allowAttach, boolean inCrashHandler, BooleanPointer wasAlreadyAttachedPtr) {
        if (!VMThreads.isInitialized()) {
            return CEntryPointErrors.UNINITIALIZED_ISOLATE;
        }

        IsolateThread thread = VMThreads.singleton().findIsolateThreadToEnterCurrentOSThread(inCrashHandler);
        if (wasAlreadyAttachedPtr.isNonNull()) {
            wasAlreadyAttachedPtr.write(thread.isNonNull());
        }

        if (thread.isNull()) { // not attached
            if (!allowAttach) {
                return CEntryPointErrors.UNATTACHED_THREAD;
            }
            assert !inCrashHandler;
            return attachUnattachedThread(isolate);
        } else {
            writeCurrentVMThread(thread);
            if (verifyThreadAtEntry()) {
                CEntryPointRuntimeCalls.verifyIsolateThread(thread, true);
            }
        }
        return CEntryPointErrors.NO_ERROR;
    }

    @Uninterruptible(reason = "Thread state not set up yet.")
    @NeverInline("Base registers are set in caller, prevent reads from floating before that.")
    private static int enterAttachNewlyStartedThread1() {
        if (!VMThreads.isInitialized()) {
            return CEntryPointErrors.UNINITIALIZED_ISOLATE;
        }
        assert VMThreads.singleton().findIsolateThreadToEnterCurrentOSThread(false).isNull();
        return VMThreads.singleton().attachCurrentThread(true);
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    private static int attachUnattachedThread(Isolate isolate) {
        IsolateThread thread = VMThreads.singleton().allocateIsolateThread();
        if (thread.isNull()) {
            return CEntryPointErrors.ALLOCATION_FAILED;
        }

        writeCurrentVMThread(thread);

        int error = VMThreads.singleton().attachCurrentThread(false);
        if (error != CEntryPointErrors.NO_ERROR) {
            VMThreads.singleton().freeCurrentIsolateThread();
            return error;
        }

        VMThreads.IsolateTL.set(thread, isolate);
        return CEntryPointErrors.NO_ERROR;
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    public static int enterFromCrashHandler(Isolate isolate) {
        return enterAttachThread0(isolate, false, true, Word.nullPointer());
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    public static void initializeIsolateThreadForCrashHandler(Isolate isolate, IsolateThread thread) {
        initBaseRegisters(CEntryPointRuntimeCalls.getHeapBase(isolate));
        writeCurrentVMThread(thread);
        initializeIsolateThreadForCrashHandler0(isolate, thread);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE)
    @NeverInline("Base registers are set in caller, prevent reads from floating before that.")
    private static void initializeIsolateThreadForCrashHandler0(Isolate isolate, IsolateThread thread) {
        VMThreads.StatusSupport.setStatusNative();
        VMThreads.IsolateTL.set(thread, isolate);
        if (SubstrateOptions.useRelativeCodePointers()) {
            VMThreads.CodeBaseTL.set(thread, KnownIntrinsics.codeBase());
        }
        SubstrateDiagnostics.setOnlyAttachedForCrashHandler(thread);
        StackOverflowCheck.singleton().disableStackOverflowChecksForFatalError();
    }

    @Snippet(allowMissingProbabilities = true)
    public static int detachCurrentThreadSnippet() {
        return runtimeCall(detachCurrentThreadDescriptor());
    }

    @Snippet(allowMissingProbabilities = true)
    public static int tearDownIsolateSnippet() {
        return runtimeCall(tearDownIsolateDescriptor());
    }

    @Uninterruptible(reason = "Tear-down in progress - still safe to execute interruptible Java code.", callerMustBe = true, calleeMustBe = false)
    private static void initiateTearDownIsolateInterruptibly() {
        RuntimeSupport.executeTearDownHooks();
        if (ReferenceHandler.useDedicatedThread() && !VMOperationControl.deferServiceThreads()) {
            /* It is started without waiting for it, see ReferenceHandlerThread.start(). */
            ReferenceHandlerThread.waitUntilAttached();
        }
        PlatformThreads.tearDownOtherThreads();
        /*
         * At this point, only the current thread, the VM operation thread, and the reference
         * handler thread are still running.
         */
        if (ReferenceHandler.useDedicatedThread() && (!VMOperationControl.deferServiceThreads() || VMOperationControl.serviceThreadsStarted())) {
            // The last mutator to detach may have been the first to request a GC.
            ReferenceHandlerThread.waitUntilAttached();
            ReferenceHandlerThread.initiateStop();
        }

        VMThreads.singleton().threadExit();
        /* After threadExit(), only uninterruptible code may be executed. */
    }

    @Snippet(allowMissingProbabilities = true)
    public static int enterByIsolateSnippet(Isolate isolate) {
        writeCurrentVMThread(Word.nullPointer());

        int result = runtimeCall(enterByIsolateDescriptor(), isolate);
        if (result == CEntryPointErrors.NO_ERROR && ThreadStatusTransition.isStatusNativeOrSafepoint()) {
            ThreadStatusTransition.fromNativeToJava(false);
        }
        return result;
    }

    @Snippet(allowMissingProbabilities = true)
    public static int enterSnippet(IsolateThread thread) {
        if (thread.isNull()) {
            return CEntryPointErrors.NULL_ARGUMENT;
        }

        initReservedRegisters(thread);

        if (verifyThreadAtEntry()) {
            /*
             * Verification must happen before the thread state transition. It acquires the
             * ThreadsLock, so the thread must still be invisible to the safepoint master.
             */
            runtimeCallVerifyThread(verifyIsolateThreadDescriptor(), thread, false);
        }
        ThreadStatusTransition.fromNativeToJava(false);
        return CEntryPointErrors.NO_ERROR;
    }

    @Fold
    static boolean verifyThreadAtEntry() {
        return AssertionsSupport.singleton().desiredAssertionStatus(CEntryPointSnippets.class) || SubstrateOptions.CheckIsolateThreadAtEntry.getValue();
    }

    @Snippet(allowMissingProbabilities = true)
    public static int reportExceptionSnippet(Throwable exception) {
        return runtimeCall(reportExceptionDescriptor(), exception);
    }

    @Snippet(allowMissingProbabilities = true)
    public static int returnFromJavaToCSnippet() {
        ThreadStatusTransition.fromJavaToNative();
        return CEntryPointErrors.NO_ERROR;
    }

    @Snippet(allowMissingProbabilities = true)
    public static boolean isAttachedSnippet(Isolate isolate) {
        return runtimeCallIsAttached(isAttachedDescriptor(), isolate);
    }

    @Uninterruptible(reason = "Thread state not yet set up.")
    @NeverInline("Base registers are set in caller, prevent reads from floating before that.")
    private static boolean isAttached0() {
        return VMThreads.isInitialized() && VMThreads.singleton().findIsolateThreadToEnterCurrentOSThread(false).isNonNull();
    }

    @Snippet(allowMissingProbabilities = true)
    public static void failFatallySnippet(int code, CCharPointer message) {
        runtimeCallFailFatally(failFatallyDescriptor(), code, message);
    }

    /**
     * Supplies the runtime dependencies of {@link CEntryPointRuntimeCalls} until the isolate and
     * threading implementations can move to guest staging. The pre-isolate adapters are inlined
     * into their foreign call targets so they need no heap access. Calls that depend on the new
     * base registers remain behind the existing {@link NeverInline} boundaries.
     */
    @Platforms(InternalPlatform.NATIVE_ONLY.class)
    @AutomaticallyRegisteredImageSingleton(CEntryPointRuntimeCalls.Support.class)
    @SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
    public static final class RuntimeSupportImpl implements CEntryPointRuntimeCalls.Support {
        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public void initCodeBase() {
            CodePointer codeBase;
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                /* Layered ImageSingleton handling is not ready yet at this point. */
                Pointer initialLayerSection = ImageLayerSection.getInitialLayerSection().get();
                int codeStartEntry = ImageLayerSection.getEntryOffset(ImageLayerSection.SectionEntries.CODE_START);
                codeBase = initialLayerSection.readWord(codeStartEntry);
            } else {
                ImageCodeInfo imageCodeInfo = MultiLayeredImageSingleton.getForLayer(ImageCodeInfo.class, MultiLayeredImageSingleton.INITIAL_LAYER_NUMBER);
                codeBase = imageCodeInfo.getCodeStart();
            }
            writeCurrentVMCodeBase(codeBase);
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public int initializeProcess() {
            /*
             * Check if the CPU provides all features that were used during the image build. This must
             * be checked before any other code is executed.
             */
            if (CPUFeatureAccess.singleton().verifyHostSupportsArchitectureEarly() != 0) {
                return CEntryPointErrors.CPU_FEATURE_CHECK_FAILED;
            }

            /* Check if the run-time page size is compatible with the build-time page size. */
            UnsignedWord runtimePageSize = VirtualMemoryProvider.get().getGranularity();
            UnsignedWord imagePageSize = Word.unsigned(SubstrateOptions.getPageSize());
            UnsignedWord minimumPageSize = Word.unsigned(SubstrateOptions.MINIMUM_PAGE_SIZE);
            boolean validPageSize = UnsignedUtils.isAMultiple(imagePageSize, runtimePageSize) && UnsignedUtils.isAMultiple(runtimePageSize, minimumPageSize);
            if (!validPageSize) {
                return CEntryPointErrors.PAGE_SIZE_CHECK_FAILED;
            }

            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                /*
                 * Prepare early runtime state needed by image layers. Layer-forward CGlobalData must
                 * not be read before this point because the preparation may patch its symbol
                 * references.
                 */
                ImageLayerRuntimeSupport.singleton().patchForwardSymbolReferences();
            }

            /* Initialize process-wide state such as the locale support. */
            EarlyProcessWideState.initialize();
            return CEntryPointErrors.NO_ERROR;
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public int createAndAttachIsolate(IsolateArguments arguments) {
            /* Create the isolate and map the image heap. */
            WordPointer isolatePtr = StackValue.get(WordPointer.class);
            int error = Isolates.create(isolatePtr, arguments);
            if (error != CEntryPointErrors.NO_ERROR) {
                return error;
            }

            /* Initialize all base registers. */
            Isolate isolate = isolatePtr.read();
            initBaseRegisters(CEntryPointRuntimeCalls.getHeapBase(isolate));

            /* Finish isolate creation and attach the current thread. */
            return createIsolate0(isolate, arguments);
        }

        @Override
        @AlwaysInline("Keep initialization failure handling in the caller before teardown.")
        @Uninterruptible(reason = "Return directly to the caller before it leaves the isolate on failure.", callerMustBe = true)
        public int initializeIsolate(CEntryPointCreateIsolateParameters parameters) {
            int result = initializeIsolateInterruptibly(parameters);
            if (result != CEntryPointErrors.NO_ERROR && Isolates.isCurrentFirst()) {
                /*
                 * Publish an unfinished initialization's failure before teardown discards the image
                 * heap. Failures after successful process initialization must preserve SUCCESSFUL.
                 */
                UNSAFE.compareAndSetInt(null, FIRST_ISOLATE_INIT_STATE.get().rawValue(), FirstIsolateInitStates.IN_PROGRESS, FirstIsolateInitStates.FAILED);
            }
            return result;
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public int enterAttachThread(Isolate isolate, boolean allowAttach, BooleanPointer wasAlreadyAttachedPtr) {
            return enterAttachThread0(isolate, allowAttach, false, wasAlreadyAttachedPtr);
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public int attachNewlyStartedThread(IsolateThread thread) {
            Isolate isolate = VMThreads.IsolateTL.get(thread);
            int error = Isolates.checkIsolate(isolate);
            if (error != CEntryPointErrors.NO_ERROR) {
                return error;
            }

            initReservedRegisters(thread);
            return enterAttachNewlyStartedThread1();
        }

        @Override
        @Uninterruptible(reason = "A nested callback must not overflow the stack before checking its existing thread.")
        public boolean isCurrentThreadAssigned() {
            return PlatformThreads.isCurrentAssigned();
        }

        @Override
        @AlwaysInline("Preserve the stack check at thread assignment.")
        @Uninterruptible(reason = "A newly attached thread can allocate its Java thread object before returning to the caller.", callerMustBe = true, calleeMustBe = false)
        public void assignJavaThread() {
            PlatformThreads.ensureCurrentThreadHasThreadObject(null, null, true);
        }

        @Override
        @AlwaysInline("Return directly to native code after detaching.")
        @Uninterruptible(reason = "Thread state going away.", callerMustBe = true)
        public void detachCurrentThread() {
            VMThreads.singleton().detachCurrentThread();
        }

        @Override
        @AlwaysInline("The image heap is unmapped before the foreign call returns.")
        @Uninterruptible(reason = "Tear-down in progress - may still execute interruptible Java code in the beginning.", callerMustBe = true)
        public int tearDownIsolate() {
            /* Execute interruptible code. */
            initiateTearDownIsolateInterruptibly();

            /* After threadExit(), only uninterruptible code may be executed. */
            RecurringCallbackSupport.suspendCallbackTimer("Execution of arbitrary code is prohibited during the last teardown steps.");

            /* Wait until the reference handler thread detaches (it was already stopped earlier). */
            if (ReferenceHandler.useDedicatedThread() && (!VMOperationControl.deferServiceThreads() || VMOperationControl.serviceThreadsStarted())) {
                ReferenceHandlerThread.waitInNativeUntilDetached();
            }

            /* Shut down VM operation thread last. */
            if (VMOperationControl.useDedicatedVMOperationThread()) {
                VMOperationControl.shutdownAndDetachVMOperationThread();
            }

            /* Wait until all other threads exited on the OS-level. */
            VMThreads.singleton().waitUntilDetachedThreadsExitedOnOSLevel();

            IsolateThread currentThread = CurrentIsolate.getCurrentThread();
            VMError.guarantee(VMThreads.firstThreadUnsafe().equal(currentThread));
            VMError.guarantee(VMThreads.nextThread(VMThreads.firstThreadUnsafe()).isNull());

            /* Now that we are truly single-threaded, notify listeners about isolate teardown. */
            IsolateListenerSupport.singleton().onIsolateTeardown();

            /* Free the native resources of the last thread. */
            IsolateThreadCache.clear();
            PlatformThreads.detach(currentThread);
            PlatformThreads.singleton().closeOSThreadHandle(OSThreadLocals.getOSThreadHandle(currentThread));

            /* Free VM-internal native memory and tear down the Java heap. */
            CodeInfoTable.tearDown();
            ZstdDictionary.tearDown();
            NonmovableArrays.tearDown();
            Heap.getHeap().tearDown();
            VMThreads.singleton().destroy();
            IsolateArgumentParser.singleton().tearDown();

            /* Tear down the heap address space, including the image heap. */
            int code = CommittedMemoryProvider.get().tearDown();
            if (code != CEntryPointErrors.NO_ERROR) {
                return code;
            }

            /* Free the last thread. */
            VMThreads.singleton().freeCurrentIsolateThread();
            return CEntryPointErrors.NO_ERROR;
        }

        @Override
        @Uninterruptible(reason = "Thread state not yet set up.")
        public boolean verifyIsCurrentThread(IsolateThread thread) {
            return VMThreads.singleton().verifyIsCurrentThread(thread);
        }

        @Override
        @Uninterruptible(reason = "Thread state not yet set up.")
        public boolean isThreadAttached(IsolateThread thread) {
            return VMThreads.isAttached(thread);
        }

        @Override
        @Uninterruptible(reason = "Fatal exception reporting must prevent safepoints before any interruptible call.", callerMustBe = true)
        public void preventSafepoints() {
            SafepointBehavior.preventSafepoints();
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Thread state not yet set up.", callerMustBe = true)
        public boolean isAttached(Isolate isolate) {
            if (Isolates.checkIsolate(isolate) != CEntryPointErrors.NO_ERROR) {
                return false;
            }

            initBaseRegisters(CEntryPointRuntimeCalls.getHeapBase(isolate));
            return isAttached0();
        }

        @Override
        @AlwaysInline("The caller may have no heap base for a service receiver.")
        @Uninterruptible(reason = "Unknown thread state.", callerMustBe = true)
        public void failFatally(int code, CCharPointer message) {
            VMThreads.singleton().failFatally(code, message);
        }
    }

    public static void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(FOREIGN_CALLS);
    }

    @SuppressWarnings("unused")
    public static void registerLowerings(OptionValues options, Providers providers, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        new CEntryPointSnippets(options, providers, lowerings);
    }

    private final SnippetInfo createIsolate;
    private final SnippetInfo attachThread;
    private final SnippetInfo attachNewlyStartedThread;
    private final SnippetInfo enter;
    private final SnippetInfo enterByIsolate;

    private final SnippetInfo returnFromJavaToC;
    private final SnippetInfo detachCurrentThread;
    private final SnippetInfo reportException;
    private final SnippetInfo tearDownIsolate;

    private final SnippetInfo isAttached;
    private final SnippetInfo failFatally;

    private CEntryPointSnippets(OptionValues options, Providers providers, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        super(options, providers);

        this.createIsolate = snippet(providers, CEntryPointSnippets.class, "createIsolateSnippet");
        this.attachThread = snippet(providers, CEntryPointSnippets.class, "attachThreadSnippet");
        this.attachNewlyStartedThread = snippet(providers, CEntryPointSnippets.class, "attachNewlyStartedThreadSnippet");
        this.enter = snippet(providers, CEntryPointSnippets.class, "enterSnippet");
        this.enterByIsolate = snippet(providers, CEntryPointSnippets.class, "enterByIsolateSnippet");

        this.returnFromJavaToC = snippet(providers, CEntryPointSnippets.class, "returnFromJavaToCSnippet");
        this.detachCurrentThread = snippet(providers, CEntryPointSnippets.class, "detachCurrentThreadSnippet");
        this.reportException = snippet(providers, CEntryPointSnippets.class, "reportExceptionSnippet");
        this.tearDownIsolate = snippet(providers, CEntryPointSnippets.class, "tearDownIsolateSnippet");

        this.isAttached = snippet(providers, CEntryPointSnippets.class, "isAttachedSnippet");
        this.failFatally = snippet(providers, CEntryPointSnippets.class, "failFatallySnippet");

        lowerings.put(CEntryPointEnterNode.class, new EnterLowering());
        lowerings.put(CEntryPointLeaveNode.class, new LeaveLowering());
        lowerings.put(CEntryPointUtilityNode.class, new UtilityLowering());
    }

    protected class EnterLowering implements NodeLoweringProvider<CEntryPointEnterNode> {
        @Override
        public void lower(CEntryPointEnterNode node, LoweringTool tool) {
            if (tool.getLoweringStage() != LoweringTool.StandardLoweringStage.LOW_TIER) {
                return;
            }
            Arguments args;
            switch (node.getEnterAction()) {
                case CreateIsolate:
                    args = new Arguments(createIsolate, node.graph(), tool.getLoweringStage());
                    args.add("parameters", node.getParameter());
                    break;
                case AttachThread:
                    args = new Arguments(attachThread, node.graph(), tool.getLoweringStage());
                    args.add("isolate", node.getParameter());
                    args.add("ensureJavaThread", node.getEnsureJavaThread());
                    break;
                case AttachNewlyStartedThread:
                    args = new Arguments(attachNewlyStartedThread, node.graph(), tool.getLoweringStage());
                    args.add("thread", node.getParameter());
                    break;
                case EnterByIsolate:
                    args = new Arguments(enterByIsolate, node.graph(), tool.getLoweringStage());
                    args.add("isolate", node.getParameter());
                    break;
                case Enter:
                    args = new Arguments(enter, node.graph(), tool.getLoweringStage());
                    assert node.getParameter() != null;
                    args.add("thread", node.getParameter());
                    break;
                default:
                    throw shouldNotReachHereUnexpectedInput(node.getEnterAction()); // ExcludeFromJacocoGeneratedReport
            }
            SnippetTemplate template = template(tool, node, args);
            template.setMayRemoveLocation(true);
            template.instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
        }
    }

    protected class LeaveLowering implements NodeLoweringProvider<CEntryPointLeaveNode> {
        @Override
        public void lower(CEntryPointLeaveNode node, LoweringTool tool) {
            if (tool.getLoweringStage() != LoweringTool.StandardLoweringStage.LOW_TIER) {
                return;
            }
            Arguments args;
            switch (node.getLeaveAction()) {
                case Leave:
                    args = new Arguments(returnFromJavaToC, node.graph(), tool.getLoweringStage());
                    break;
                case DetachThread:
                    args = new Arguments(detachCurrentThread, node.graph(), tool.getLoweringStage());
                    break;
                case TearDownIsolate:
                    args = new Arguments(tearDownIsolate, node.graph(), tool.getLoweringStage());
                    break;
                case ExceptionAbort:
                    args = new Arguments(reportException, node.graph(), tool.getLoweringStage());
                    args.add("exception", node.getException());
                    break;
                default:
                    throw shouldNotReachHereUnexpectedInput(node.getLeaveAction()); // ExcludeFromJacocoGeneratedReport
            }
            SnippetTemplate template = template(tool, node, args);
            /*
             * Leaving Java changes the thread status, and assertions checking the transition's
             * precondition may first read the current status. Allow these reads even though the
             * replacee has no memory input for the status location.
             */
            template.setMayRemoveLocation(true);
            template.instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
        }

    }

    protected class UtilityLowering implements NodeLoweringProvider<CEntryPointUtilityNode> {
        @Override
        public void lower(CEntryPointUtilityNode node, LoweringTool tool) {
            if (tool.getLoweringStage() != LoweringTool.StandardLoweringStage.LOW_TIER) {
                return;
            }
            Arguments args;
            switch (node.getUtilityAction()) {
                case IsAttached:
                    args = new Arguments(isAttached, node.graph(), tool.getLoweringStage());
                    args.add("isolate", node.getParameter0());
                    break;
                case FailFatally:
                    args = new Arguments(failFatally, node.graph(), tool.getLoweringStage());
                    args.add("code", node.getParameter0());
                    args.add("message", node.getParameter1());
                    break;
                default:
                    throw shouldNotReachHereUnexpectedInput(node.getUtilityAction()); // ExcludeFromJacocoGeneratedReport
            }
            template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
        }
    }
}
