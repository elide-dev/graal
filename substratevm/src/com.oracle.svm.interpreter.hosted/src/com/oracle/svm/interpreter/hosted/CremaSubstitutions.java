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
package com.oracle.svm.interpreter.hosted;

import java.util.Set;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.meta.MethodRefHolder;
import com.oracle.svm.interpreter.InterpreterKnownCompiledEntryPoints;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Temporary class for registering Crema interpreter-only substitution.
 * <p>
 * Currently only used to provide an implementation for un-preservable methods, such as:
 * <ul>
 * <li>{@link ImageSingletons#contains(Class)}
 * <li>{@link ImageInfo}{@code #inImage*()}
 * </ul>
 * These are only substituted if their declared class is included, otherwise, the actual bytecode
 * is executed normally.
 * <p>
 * This should become obsolete once support for partial types land (GR-71616). With that, crema
 * will be able to simply execute the original bytecode of the methods, which is the wanted behavior.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public class CremaSubstitutions {
    private final Set<MethodKey> constantFalse = Set.of(
                    new MethodKey(ImageSingletons.class.descriptorString(), "contains", "(Ljava/lang/Class;)Z"),
                    new MethodKey(ImageInfo.class.descriptorString(), "inImageRuntimeCode", "()Z"),
                    new MethodKey(ImageInfo.class.descriptorString(), "inImageCode", "()Z"),
                    new MethodKey(ImageInfo.class.descriptorString(), "inImageBuildtimeCode", "()Z"));

    boolean returnsFalse(ResolvedJavaMethod method) {
        return constantFalse.contains(new MethodKey(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()), method.getName(), method.getSignature().toMethodDescriptor()));
    }

    MethodRefHolder entryPointStub(ResolvedJavaMethod method) {
        if (method.isAbstract()) {
            return InterpreterKnownCompiledEntryPoints.getThrowAbstractMethodErrorStub();
        }
        return returnsFalse(method) ? InterpreterKnownCompiledEntryPoints.getReturnsFalseStub() : null;
    }

    /** Symbol identities belong to one VM. Match substitutions before creating guest symbols. */
    private record MethodKey(String clazz, String methodName, String signature) {
    }
}
