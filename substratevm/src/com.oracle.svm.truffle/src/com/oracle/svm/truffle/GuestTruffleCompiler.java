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
package com.oracle.svm.truffle;

import java.util.Arrays;

import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompilationFeature;
import com.oracle.svm.truffle.api.SubstrateKnownTruffleTypes;
import com.oracle.svm.truffle.api.SubstrateTruffleRuntime;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Bind the application compiler to its own runtime metadata and compiler providers. */
final class GuestTruffleCompiler {
    private GuestTruffleCompiler() {
    }

    static void install(SubstrateKnownTruffleTypes known) {
        GuestAccess guest = GuestAccess.get();
        RuntimeCompilationFeature compilation = RuntimeCompilationFeature.singleton();
        var capture = known.capture();
        var types = capture.types().stream().map(compilation::guestType).toArray(JavaConstant[]::new);
        var fields = capture.fields().stream().map(compilation::guestField).toArray(JavaConstant[]::new);
        var methods = capture.methods().stream().map(compilation::guestMethod).toArray(JavaConstant[]::new);
        var javaKind = guest.lookupType(JavaKind.class);
        javaKind.initialize();
        var frameKinds = Arrays.stream(known.FrameSlotKind_tagIndexToJavaKind).map(kind -> JVMCIReflectionUtil.readStaticField(javaKind, kind.name())).toArray(JavaConstant[]::new);
        // The image hubs do not yet contain class initialization state or static field offsets.
        var unsafeAccess = OriginalClassProvider.getOriginalType(known.UnsafeAccess);
        unsafeAccess.initialize();
        var anyLocation = JVMCIReflectionUtil.readStaticField(unsafeAccess, "ANY_LOCATION");
        var install = guest.lookupMethod(guest.lookupType(SubstrateTruffleRuntime.class), "installGuestCompiler",
                        ResolvedJavaType[].class, ResolvedJavaField[].class, ResolvedJavaMethod[].class, JavaKind[].class, ResolvedJavaField.class, Object.class);
        guest.invoke(install, TruffleBaseFeature.guestRuntime(), guest.asArrayConstant(guest.lookupType(ResolvedJavaType.class), types),
                        guest.asArrayConstant(guest.lookupType(ResolvedJavaField.class), fields), guest.asArrayConstant(guest.lookupType(ResolvedJavaMethod.class), methods),
                        guest.asArrayConstant(javaKind, frameKinds), compilation.guestField(known.Throwable_jfrTracing), anyLocation);
    }
}
