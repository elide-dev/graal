/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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

package headers;

import java.util.List;

import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.CHeader;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeSystemProperties;

import com.oracle.svm.core.jdk.JNIPlatformNativeLibrarySupport;

/** The C client supplies a hidden JNI symbol, so a dynamic lookup cannot satisfy the call. */
public final class GuestBuiltin {
    public static final class Registration implements Feature {
        @Override
        public void duringSetup(DuringSetupAccess access) {
            RuntimeSystemProperties.register("probe.library.function", "increment");
        }

        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            JNIPlatformNativeLibrarySupport.singleton().addBuiltinNatives(List.of("Java_headers_GuestBuiltin_increment"));
        }
    }

    private static native int increment(int value);

    @CHeader(GuestExports.Functions.class)
    @CEntryPoint(name = "guest_increment")
    public static int callIncrement(IsolateThread thread, int value) {
        return "increment".equals(System.getProperty("probe.library.function")) ? increment(value) : -1;
    }
}
