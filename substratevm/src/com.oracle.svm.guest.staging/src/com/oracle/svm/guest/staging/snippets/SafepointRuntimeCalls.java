/*
 * Copyright (c) 2015, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.snippets;

import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.guest.staging.GuestStagingDependencyBridge;
import com.oracle.svm.shared.Uninterruptible;

/** Runtime entry points for the safepoint and thread-transition calling conventions. */
public final class SafepointRuntimeCalls {
    private SafepointRuntimeCalls() {
    }

    /**
     * Runs any pending transition actions.
     * <p>
     * This method cannot use the stub calling convention with callee saved registers: the
     * reference map of the C call and this slow-path call must be the same. This is only guaranteed
     * when both the C call and the call to this slow path do not use callee saved registers.
     * Otherwise, the reference map validation will fail at build-time.
     */
    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Must not contain safepoint checks.")
    private static void enterSlowPathRunPendingActions() {
        GuestStagingDependencyBridge.singleton().runPendingTransitionActions();
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true)
    @Uninterruptible(reason = "Must not contain safepoint checks")
    @NeverInline("Reads the frame of its caller, the compiled code that polled.")
    private static void enterSlowPathSafepointCheckCalleeSavedCCONV() throws Throwable {
        GuestStagingDependencyBridge.singleton().slowPathSafepointCheck(KnownIntrinsics.readCallerStackPointer(), KnownIntrinsics.readReturnAddress());
    }

    @SubstrateForeignCallTarget(stubCallingConvention = true, forwardReturnValue = true)
    @Uninterruptible(reason = "Must not contain safepoint checks")
    @NeverInline("Reads the frame of its caller, the compiled code that polled.")
    private static Object enterSlowPathSafepointCheckObject(Object result) throws Throwable {
        GuestStagingDependencyBridge.singleton().slowPathSafepointCheck(KnownIntrinsics.readCallerStackPointer(), KnownIntrinsics.readReturnAddress());
        return result;
    }

    /**
     * See {@link #enterSlowPathRunPendingActions} for more details on why this can't use the stub
     * calling convention.
     */
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Must not contain safepoint checks")
    @NeverInline("Reads the frame of its caller, the compiled code that polled.")
    private static void enterSlowPathSafepointCheckRegularCCONV() throws Throwable {
        GuestStagingDependencyBridge.singleton().slowPathSafepointCheck(KnownIntrinsics.readCallerStackPointer(), KnownIntrinsics.readReturnAddress());
    }

    /**
     * See {@link #enterSlowPathRunPendingActions} for more details on why this can't use the stub
     * calling convention.
     */
    @SubstrateForeignCallTarget(stubCallingConvention = false)
    @Uninterruptible(reason = "Must not contain safepoint checks")
    @NeverInline("Reads the frame of its caller, the compiled code that polled.")
    private static void enterSlowPathTransitionFromNativeToNewStatus(int newStatus, boolean popFrameAnchor) throws Throwable {
        GuestStagingDependencyBridge.singleton().transitionFromNative(newStatus, popFrameAnchor);
    }
}
