/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2026, 2026, Elide Technologies, Inc. All rights reserved.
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
package com.oracle.svm.core.posix.cosmo;

import java.io.Console;
import java.util.Objects;

import org.graalvm.nativeimage.StackValue;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.guest.staging.core.posix.PosixUtils;
import com.oracle.svm.core.posix.cosmo.headers.Signal;
import com.oracle.svm.core.posix.cosmo.headers.Time;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.TimeUtils;

@TargetClass(value = java.lang.System.class, onlyWith = CosmoLibCSupplier.class)
final class Target_java_lang_System_Cosmo {

    @Substitute
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long nanoTime() {
        Time.timespec tp = StackValue.get(Time.timespec.class);
        int status = Time.NoTransitions.clock_gettime(Time.CLOCK_MONOTONIC(), tp);
        PosixUtils.checkStatusIs0(status, "System.nanoTime(): clock_gettime(CLOCK_MONOTONIC) failed.");
        return tp.tv_sec() * TimeUtils.nanosPerSecond + tp.tv_nsec();
    }

    @Substitute
    public static String mapLibraryName(String libname) {
        Objects.requireNonNull(libname);
        return "lib" + libname + ".so";
    }

    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset)//
    static volatile Console cons;

    @Substitute
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static long currentTimeMillis() {
        Time.timespec ts = StackValue.get(Time.timespec.class);
        int status = Time.NoTransitions.clock_gettime(Time.CLOCK_REALTIME(), ts);
        PosixUtils.checkStatusIs0(status, "System.currentTimeMillis(): clock_gettime(CLOCK_REALTIME) failed.");
        return ts.tv_sec() * TimeUtils.millisPerSecond + ts.tv_nsec() / TimeUtils.nanosPerMilli;
    }
}

@TargetClass(className = "jdk.internal.misc.Signal", onlyWith = CosmoLibCSupplier.class)
final class Target_jdk_internal_misc_Signal {
    @Substitute
    private static int findSignal0(String signalName) {
        return CosmoSignalHandlerSupport.singleton().findSignal(signalName);
    }

    @Substitute
    private static void raise0(int signalNumber) {
        Signal.raise(signalNumber);
    }
}

@TargetClass(className = "java.io.UnixFileSystem", onlyWith = CosmoLibCSupplier.class)
final class Target_java_io_UnixFileSystem_JNI {
    @Alias
    static native void initIDs();
}
