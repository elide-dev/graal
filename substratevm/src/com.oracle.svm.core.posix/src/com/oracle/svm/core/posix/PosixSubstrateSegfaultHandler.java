/*
 * Copyright (c) 2017, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.posix;

import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPoint.Publish;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.type.VoidPointer;
import org.graalvm.word.PointerBase;

import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateSegfaultHandler;
import com.oracle.svm.core.posix.cosmo.NotCosmoLibCSupplier;
import com.oracle.svm.guest.staging.core.graal.stackvalue.UnsafeLateStackValue;
import com.oracle.svm.guest.staging.core.headers.LibC;
import com.oracle.svm.guest.staging.core.heap.RestrictHeapAccess;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.core.os.MemoryProtectionProvider;
import com.oracle.svm.guest.staging.core.posix.headers.Signal;
import com.oracle.svm.guest.staging.core.posix.headers.Signal.AdvancedSignalDispatcher;
import com.oracle.svm.guest.staging.core.posix.headers.Signal.siginfo_t;
import com.oracle.svm.guest.staging.core.posix.headers.Signal.ucontext_t;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.threadlocal.VMThreadLocalSupport;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoEpilogue;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoPrologue;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.SingleLayer;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.InitialLayerOnly;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

@AutomaticallyRegisteredImageSingleton(value = {SubstrateSegfaultHandler.class, PosixSubstrateSegfaultHandler.class}, onlyWith = NotCosmoLibCSupplier.class)
@SingletonTraits(access = AllAccess.class, layeredCallbacks = SingleLayer.class, layeredInstallationKind = InitialLayerOnly.class)
class PosixSubstrateSegfaultHandler extends SubstrateSegfaultHandler {
    static final CEntryPointLiteral<AdvancedSignalDispatcher> SIGNAL_HANDLER = CEntryPointLiteral.create(PosixSubstrateSegfaultHandler.class,
                    "dispatch", int.class, siginfo_t.class, ucontext_t.class);

    @CEntryPoint(include = CEntryPoint.NotIncludedAutomatically.class, publishAs = Publish.NotPublished)
    @CEntryPointOptions(prologue = NoPrologue.class, epilogue = NoEpilogue.class)
    @RestrictHeapAccess(access = RestrictHeapAccess.Access.NO_ALLOCATION, reason = "Must not allocate in segfault signal handler.")
    @Uninterruptible(reason = "Must be uninterruptible until it gets immune to safepoints")
    private static void dispatch(@SuppressWarnings("unused") int signalNumber, @SuppressWarnings("unused") siginfo_t sigInfo, ucontext_t uContext) {
        if (MemoryProtectionProvider.isAvailable()) {
            MemoryProtectionProvider.singleton().handleSegfault(sigInfo);
        }

        IsolateThread fallbackThreadMemory = UnsafeLateStackValue.get(VMThreadLocalSupport.singleton().sizeOfIsolateThread());
        if (tryEnterIsolate(uContext, fallbackThreadMemory)) {
            /* The crash report does not fit into the reserve of a continuation shadow stack. */
            ContinuationShadowStack.leaveSegmentForFatalError();
            dump(sigInfo, uContext, true);
            throw VMError.shouldNotReachHereAtRuntime();
        }

        /* Attach failed - kill the process because the segfault handler must not return. */
        LibC.abort();
    }

    @Override
    protected void printSignalInfo(Log log, PointerBase signalInfo) {
        if (MemoryProtectionProvider.isAvailable()) {
            MemoryProtectionProvider.singleton().printSignalInfo(signalInfo);
        } else {
            siginfo_t sigInfo = (siginfo_t) signalInfo;
            log.string("siginfo: si_signo: ").signed(sigInfo.si_signo()).string(", si_code: ").signed(sigInfo.si_code());
            if (sigInfo.si_errno() != 0) {
                log.string(", si_errno: ").signed(sigInfo.si_errno());
            }

            VoidPointer addr = sigInfo.si_addr();
            log.string(", si_addr: ");
            printSegfaultAddressInfo(log, addr.rawValue());
            log.newline();
        }
        if (SubstrateControlFlowIntegrity.useShadowStack()) {
            siginfo_t sigInfo = (siginfo_t) signalInfo;
            if (sigInfo.si_signo() == Signal.SignalEnum.SIGSEGV.getCValue() && sigInfo.si_code() == SEGV_CPERR) {
                log.string("Control protection fault: a return address did not match the shadow stack (-H:CFI=HW).").newline();
                log.string("The stack was corrupted or control flow was hijacked.").newline();
            }
        }
    }

    /** si_code of a control protection fault raised by a CET shadow stack (Linux). */
    private static final int SEGV_CPERR = 10;

    @Override
    @Uninterruptible(reason = "Signal handlers can be installed during early isolate startup before thread state is set up.")
    protected void install0() {
        boolean isSignalHandlingAllowed = SubstrateOptions.isSignalHandlingAllowed();
        PosixSignalHandlerSupport.installNativeSignalHandler(Signal.SignalEnum.SIGSEGV, SIGNAL_HANDLER.getFunctionPointer(), Signal.SA_NODEFER(), isSignalHandlingAllowed);
        PosixSignalHandlerSupport.installNativeSignalHandler(Signal.SignalEnum.SIGBUS, SIGNAL_HANDLER.getFunctionPointer(), Signal.SA_NODEFER(), isSignalHandlingAllowed);
    }
}
