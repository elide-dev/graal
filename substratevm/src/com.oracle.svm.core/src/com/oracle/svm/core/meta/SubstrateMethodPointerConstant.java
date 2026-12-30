/*
 * Copyright (c) 2021, 2021, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.meta;

import java.util.Objects;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.meta.MethodPointer;
import com.oracle.svm.shared.util.VMError;

import jdk.vm.ci.meta.ResolvedJavaMethod;

public final class SubstrateMethodPointerConstant implements SubstrateMethodRefConstant {

    /*
     * This entire class should be hosted-only, but with runtime compilation the analysis encounters
     * it in type checks in the compiler backend. We mark this field hosted-only to fail on any
     * actual runtime usage of this class.
     */
    @Platforms(Platform.HOSTED_ONLY.class) //
    private final Object target;

    @Platforms(Platform.HOSTED_ONLY.class)
    public SubstrateMethodPointerConstant(MethodPointer pointer) {
        this.target = Objects.requireNonNull(pointer);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public SubstrateMethodPointerConstant(ResolvedJavaMethod method, boolean permitsRewriteToPLT) {
        if (ImageInfo.inImageRuntimeCode()) {
            this.target = new Target(method, permitsRewriteToPLT);
        } else {
            this.target = MethodRefSupport.createMethodPointer(method, permitsRewriteToPLT);
        }
    }

    @Override
    public MethodPointer getMethodRef() {
        if (ImageInfo.inImageRuntimeCode()) {
            throw VMError.shouldNotReachHere("Cannot materialize a symbolic method pointer as a hosted word");
        }
        return (MethodPointer) target;
    }

    @Override
    public ResolvedJavaMethod getMethod() {
        return ImageInfo.inImageRuntimeCode() ? ((Target) target).method() : MethodRefSupport.getMethod(getMethodRef());
    }

    @Override
    public boolean permitsRewriteToPLT() {
        return ImageInfo.inImageRuntimeCode() ? ((Target) target).permitsRewriteToPLT() : getMethodRef().permitsRewriteToPLT();
    }

    @Override
    public SubstrateMethodPointerConstant toMethodPointerConstant() {
        return this;
    }

    @Override
    public boolean isDefaultForKind() {
        return false;
    }

    @Override
    public String toValueString() {
        return "SVMMethodPointerConstant";
    }

    @Override
    public String toString() {
        return "method: " + getMethod().format("%H.%n");
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        return obj instanceof SubstrateMethodPointerConstant other &&
                        getMethod().equals(other.getMethod()) &&
                        permitsRewriteToPLT() == other.permitsRewriteToPLT();
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getMethod());
    }
}
