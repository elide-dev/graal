/*
 * Copyright (c) 2024, 2025, Oracle and/or its affiliates. All rights reserved.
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

import java.util.List;
import java.util.Locale;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIFieldValueTransformer;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.foreign.Utils;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

@TargetClass(className = "jdk.internal.foreign.Utils", innerClass = "BaseAndScale", onlyWith = ForeignAPIPredicates.Enabled.class)
final class Target_jdk_internal_foreign_Utils_BaseAndScale {
    @Alias //
    @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Custom, declClassName = "com.oracle.svm.core.foreign.BaseFieldRecomputer") //
    long base;
}

/** The guest JDK caches one BaseAndScale per primitive array kind. */
final class BaseFieldRecomputer implements JVMCIFieldValueTransformer {
    private static final List<JavaKind> KINDS = List.of(JavaKind.Byte, JavaKind.Char, JavaKind.Short, JavaKind.Int, JavaKind.Long, JavaKind.Float, JavaKind.Double);

    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        var holder = GuestAccess.get().lookupType(Utils.BaseAndScale.class);
        for (JavaKind kind : KINDS) {
            if (receiver.equals(JVMCIReflectionUtil.readStaticField(holder, kind.name().toUpperCase(Locale.ROOT)))) {
                return JavaConstant.forLong(ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), kind));
            }
        }
        throw VMError.shouldNotReachHere("Unexpected BaseAndScale instance: " + receiver);
    }
}
