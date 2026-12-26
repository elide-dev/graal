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
package com.oracle.graal.pointsto.flow;

import java.lang.reflect.Modifier;

import org.graalvm.collections.Equivalence;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.constraints.UnresolvedElementException;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.util.OriginalFieldProvider;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.type.StampTool;
import jdk.vm.ci.meta.JavaKind;

/** Bind a single-block field or parameter graph to the current method and parser state. */
public final class RoteAccessGraph {
    private RoteAccessGraph() {
    }

    /**
     * The host supplies the field and return emitters, including its normal field plugins, write
     * registration, subword conversion and frame states. Verification must leave the graph intact.
     */
    @FunctionalInterface
    public interface Access {
        boolean emit(FrameStateBuilder frame, AnalysisField field, int fieldBCI, int index, ValueNode value, ValueNode result, boolean verify);
    }

    static boolean restore(PointsToAnalysis analysis, AnalysisMethod method, StructuredGraph graph, FrameStateBuilder frame, String recipe, boolean verify, Access access) {
        if (method.getUniverse() != analysis.getUniverse() || !method.equals(graph.method()) || graph.start().next() != null || graph.start().stateAfter() != null ||
                        frame.stackSize() != 0 || method.isConstructor() || method.isClassInitializer() || method.isSynchronized() || method.getExceptionHandlers().length != 0 ||
                        method.getDeclaringClass().isWordType() || method.getSignature().getReturnType().isWordType()) {
            return false;
        }
        var signature = method.getSignature();
        var plan = RoteAccessRecipe.inspect(method.getCode(), signature.toMethodDescriptor(), method.isStatic());
        if (plan == null || !plan.encode().equals(recipe)) {
            return false;
        }
        for (int i = 0; i < signature.getParameterCount(false); i++) {
            if (signature.getParameterType(i).isWordType()) {
                return false;
            }
        }
        JavaKind kind = signature.getReturnKind().getStackKind();
        ValueNode result = plan.resultSlot() < 0 ? null : frame.loadLocal(plan.resultSlot(), kind);
        if (result != null && !(result instanceof ParameterNode)) {
            return false;
        }
        AnalysisField field = null;
        ValueNode value = null;
        if (plan.fieldBCI() >= 0) {
            if (!(frame.loadLocal(0, JavaKind.Object) instanceof ParameterNode receiver) || !StampTool.isPointerNonNull(receiver)) {
                return false;
            }
            boolean store = plan.valueSlot() >= 0;
            var pool = method.getConstantPool();
            int op = store ? Bytecodes.PUTFIELD : Bytecodes.GETFIELD;
            try {
                if (plan.index() >= pool.length()) {
                    return false;
                }
                pool.loadReferencedType(plan.index(), op);
                if (!(pool.lookupField(plan.index(), method, op) instanceof AnalysisField resolved) || resolved.isStatic() || resolved.getType().isWordType() ||
                                !resolved.getDeclaringClass().equals(method.getDeclaringClass()) || Modifier.isVolatile(resolved.getModifiers()) || store && Modifier.isFinal(resolved.getModifiers()) ||
                                !Equivalence.IDENTITY.equals(resolved.getWrapped(), OriginalFieldProvider.getOriginalField(resolved))) {
                    return false;
                }
                field = resolved;
            } catch (UnresolvedElementException | LinkageError e) {
                return false;
            }
            if (store) {
                value = frame.loadLocal(plan.valueSlot(), field.getJavaKind());
                if (!(value instanceof ParameterNode) || value.getStackKind() != field.getJavaKind().getStackKind()) {
                    return false;
                }
            } else if (field.getJavaKind().getStackKind() != kind) {
                return false;
            }
        }
        return access.emit(frame, field, plan.fieldBCI(), plan.index(), value, result, verify);
    }
}
