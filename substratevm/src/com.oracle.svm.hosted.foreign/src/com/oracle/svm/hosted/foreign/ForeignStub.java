/*
 * Copyright (c) 2023, 2024, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.foreign;

import java.lang.invoke.MethodType;

import com.oracle.svm.core.foreign.JavaEntryPointInfo;
import com.oracle.svm.core.foreign.NativeEntryPointInfo;
import com.oracle.svm.hosted.code.NonBytecodeMethod;

import jdk.graal.compiler.util.Digest;
import jdk.internal.foreign.abi.VMStorage;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.Signature;

/**
 * Synthesizes static methods in the guest's empty stub holders. The ABI descriptors and stub
 * naming logic belong to the builder. Each holder has a single private constructor that supplies
 * the constant pool.
 */
abstract class ForeignStub extends NonBytecodeMethod {
    ForeignStub(String name, ResolvedJavaType holder, Signature signature) {
        super(name, true, holder, signature, holder.getDeclaredConstructors()[0].getConstantPool());
    }

    static String stubName(NativeEntryPointInfo entryPoint) {
        StringBuilder name = new StringBuilder("downcall_");
        appendSignature(name, entryPoint.methodType());
        if (entryPoint.needsReturnBuffer()) {
            name.append("_r");
        }
        if (entryPoint.capturesCallState()) {
            name.append("_c");
        }
        if (entryPoint.skipsTransition()) {
            name.append("_t");
        }
        return appendAssignments(name, entryPoint.parametersAssignment(), entryPoint.returnsAssignment());
    }

    static String stubName(JavaEntryPointInfo entryPoint, boolean highLevel, boolean direct, boolean injectReceiver) {
        StringBuilder name = new StringBuilder();
        if (direct) {
            name.append("direct_");
        }
        name.append(highLevel ? "upcallHigh_" : "upcallLow_");
        if (injectReceiver) {
            assert direct;
            name.append("injrecv_");
        }
        appendSignature(name, entryPoint.handleType());
        if (entryPoint.buffersReturn()) {
            name.append("_r");
        }
        return appendAssignments(name, entryPoint.parametersAssignment(), entryPoint.returnAssignment());
    }

    private static void appendSignature(StringBuilder name, MethodType type) {
        for (var parameter : type.parameterArray()) {
            name.append(JavaKind.fromJavaClass(parameter).getTypeChar());
        }
        name.append('_').append(JavaKind.fromJavaClass(type.returnType()).getTypeChar());
    }

    private static String appendAssignments(StringBuilder name, VMStorage[] parameters, VMStorage[] returns) {
        StringBuilder assignments = new StringBuilder();
        for (var assignment : parameters) {
            assignments.append(assignment);
        }
        if (returns != null) {
            assignments.append('_');
            for (var assignment : returns) {
                assignments.append(assignment);
            }
        }
        return name.append('_').append(Digest.digest(assignments.toString())).toString();
    }
}
