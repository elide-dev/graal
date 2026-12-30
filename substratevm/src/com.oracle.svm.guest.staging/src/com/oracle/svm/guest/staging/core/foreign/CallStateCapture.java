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
package com.oracle.svm.guest.staging.core.foreign;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.type.CIntPointer;

import com.oracle.svm.guest.staging.core.headers.LibC;
import com.oracle.svm.guest.staging.core.headers.WindowsAPIs;
import com.oracle.svm.guest.staging.core.headers.WindowsAPIsSupport;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.imagelayer.LayeredGuestFoldResolver;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.VMError;

/**
 * Captures native error state for downcall stubs and the interpreter. The compiler plugins in
 * {@code ForeignFunctionsFeature} fold the OS and JDK capture masks before execution. This keeps
 * the interruptible {@code CapturableState.maskFromName} lookup out of the native call sequence
 * and avoids a guest dependency on the JDK's internal ABI package.
 */
public final class CallStateCapture {
    private CallStateCapture() {
    }

    private static native boolean isWindows();

    private static native int getMask(String state);

    @GuestFold(resolver = LayeredGuestFoldResolver.INITIAL_LAYER)
    private static boolean isWindowsApiSupported() {
        return ImageSingletons.contains(WindowsAPIsSupport.class);
    }

    /**
     * Note that the states must be captured in the same order as in the JDK: GET_LAST_ERROR,
     * WSA_GET_LAST_ERROR, ERRNO.
     *
     * Violation of the assertions should have already been caught in
     * {@code AbiUtils.checkLibrarySupport()}, which is called in
     * {@code Target_jdk_internal_foreign_abi_NativeEntryPoint.make}.
     */
    @Uninterruptible(reason = "Interruptions might change call state.")
    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+22/src/hotspot/share/prims/downcallLinker.cpp")
    public static void captureCallState(int statesToCapture, CIntPointer captureBuffer) {
        assert statesToCapture != 0;
        assert captureBuffer.isNonNull();

        int i = 0;
        if (isWindows()) {
            VMError.guarantee(isWindowsApiSupported(), "Cannot capture call state without Windows API support");

            if ((statesToCapture & getMask("GetLastError")) != 0) {
                captureBuffer.write(i, WindowsAPIs.getLastError());
            }
            ++i;
            if ((statesToCapture & getMask("WSAGetLastError")) != 0) {
                captureBuffer.write(i, WindowsAPIs.wsaGetLastError());
            }
            ++i;
        }

        VMError.guarantee(LibC.isSupported(), "Cannot capture call state without libc support");
        if ((statesToCapture & getMask("errno")) != 0) {
            captureBuffer.write(i, LibC.errno());
        }
        ++i;
    }
}
