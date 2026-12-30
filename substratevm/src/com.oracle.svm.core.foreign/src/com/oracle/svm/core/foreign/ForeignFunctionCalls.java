/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.foreign;

import java.lang.invoke.MethodType;

import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.type.CIntPointer;

import com.oracle.svm.core.ForeignSupport;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignDowncallPlan;
import com.oracle.svm.guest.staging.c.function.InvokeJavaFunctionPointer;
import com.oracle.svm.guest.staging.core.foreign.CallStateCapture;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

/**
 * Dispatches method handle calls using the stubs stored in a native entry point. The guest needs
 * this stateless service independently of the builder's ABI selection and stub registries.
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
public final class ForeignFunctionCalls implements ForeignSupport {
    /**
     * Arguments follow the same structure as described in {@link NativeEntryPointInfo}, with an
     * additional {@link Target_jdk_internal_foreign_abi_NativeEntryPoint} (NEP) as the last
     * argument, i.e.
     *
     * <pre>
     * {@code
     *      [return buffer address] <call address> [capture state address] <actual arg 1> <actual arg 2> ... <NEP>
     * }
     * </pre>
     *
     * where <actual arg i>s are the arguments which end up being passed to the C native function
     */
    @Override
    public Object linkToNative(Object... args) throws Throwable {
        Target_jdk_internal_foreign_abi_NativeEntryPoint nep = (Target_jdk_internal_foreign_abi_NativeEntryPoint) args[args.length - 1];
        if (InterpreterForeignFunctionsSupport.isAvailable()) {
            ForeignDowncallPlan plan = nep.interpreterDowncallPlan;
            if (plan != null) {
                VMError.guarantee(args.length == nep.type().parameterCount() + 1,
                                "The trailing NativeEntryPoint argument is not part of the downcall method type");
                return InterpreterForeignFunctionsSupport.singleton().linkToNative(plan, args, nep.captureMask);
            }
        }
        StubInvokerPointer invoker = (StubInvokerPointer) nep.downcallInvokerPointer;
        CFunctionPointer stub = nep.downcallStubPointer;
        /* The nep argument will be dropped in the invoked downcall stub */
        return invoker.invoke(stub, args);
    }

    @AlwaysInline("method handle interpreter performance")
    @Override
    public MethodType getMethodTypeFromNativeEntryPoint(Object nativeEntryPoint) {
        return ((Target_jdk_internal_foreign_abi_NativeEntryPoint) nativeEntryPoint).type();
    }

    @Override
    @Uninterruptible(reason = ForeignSupport.CAPTURE_CALL_STATE_REASON)
    public void captureCallStateFromInterpreter(int statesToCapture, CIntPointer captureBuffer) {
        CallStateCapture.captureCallState(statesToCapture, captureBuffer);
    }
}

/** Invoke interface for {@code com.oracle.svm.hosted.foreign.DowncallStubInvoker}. */
interface StubInvokerPointer extends CFunctionPointer {
    @InvokeJavaFunctionPointer
    Object invoke(CFunctionPointer downcallStub, Object... args);
}
