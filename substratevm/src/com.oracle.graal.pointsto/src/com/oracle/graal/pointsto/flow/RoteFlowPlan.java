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

import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.nodes.AbstractMergeNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.Invoke;
import jdk.graal.compiler.nodes.InvokeWithExceptionNode;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.java.ExceptionObjectNode;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.NewInstanceNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;

/**
 * Bind a published def-use graph to the actual values surviving host plugins, inlining and
 * canonicalization. Binding has no solver side effects. Reject the entire plan before creating
 * any flows if a callee was inlined, a field folded, an allocation virtualized or control flow
 * no longer matches. A live invoke can still have a distinct exceptional exit.
 */
final class RoteFlowPlan {
    private final PlatformGraphCache.FlowBinding binding;
    private final ValueNode[] values;
    private final FixedNode[] effects;
    private int calls;
    private int allocations;
    private int fields;

    private RoteFlowPlan(PlatformGraphCache.FlowBinding binding) {
        this.binding = binding;
        int count = binding.recipe().nodes().length;
        values = new ValueNode[count];
        effects = new FixedNode[count];
    }

    static RoteFlowPlan bind(PlatformGraphCache.FlowBinding binding, StructuredGraph graph) {
        var plan = new RoteFlowPlan(binding);
        if (plan.match(graph)) {
            return plan;
        }
        binding.changed();
        return null;
    }

    RoteFlowRecipe.Node[] nodes() {
        return binding.recipe().nodes();
    }

    FixedNode effect(int id) {
        return effects[id];
    }

    ValueNode input(int id, int index) {
        return values[nodes()[id].inputs()[index]];
    }

    void replayed() {
        binding.replayed(calls, allocations, fields);
    }

    private boolean accepts(int id, ValueNode value) {
        if (value == null) {
            return false;
        }
        if (values[id] != null) {
            return values[id] == value;
        }
        // Pure values may have been folded. Bind their first use to the actual result. Never
        // reconstruct the contents of an object constant or assume a primitive value is live.
        var producer = nodes()[id];
        // JVMCI denotes an object stack value by 'A'. The portable format uses 'L' for all
        // references, including arrays, following the descriptor convention.
        char kind = value.getStackKind().isObject() ? 'L' : value.getStackKind().getTypeChar();
        if (kind != producer.kind() ||
                        producer.opcode() == RoteFlowRecipe.PARAMETER && (!(value instanceof ParameterNode param) || param.index() != id)) {
            return false;
        }
        values[id] = value;
        return true;
    }

    private static boolean fieldMatches(String name, AnalysisField field) {
        return ("L" + name.replace(".", ";.")).equals(GraphSymbols.key(field));
    }

    private boolean match(StructuredGraph graph) {
        FixedNode current = graph.start().next();
        var nodes = nodes();
        for (int i = 0; i < nodes.length; i++) {
            var n = nodes[i];
            int[] inputs = n.inputs();
            switch (n.opcode()) {
                case Bytecodes.NEW -> {
                    if (!(current instanceof NewInstanceNode alloc) || !("L" + n.reference() + ";").equals(JVMCIReflectionUtil.getTypeDescriptor(alloc.instanceClass()))) {
                        return false;
                    }
                    values[i] = alloc;
                    allocations++;
                }
                case Bytecodes.GETSTATIC, Bytecodes.GETFIELD -> {
                    if (!(current instanceof LoadFieldNode load) || !fieldMatches(n.reference(), (AnalysisField) load.field()) ||
                                    (load.object() == null) != (inputs.length == 0) || inputs.length == 1 && !accepts(inputs[0], load.object())) {
                        return false;
                    }
                    values[i] = load;
                    fields++;
                }
                case Bytecodes.PUTSTATIC, Bytecodes.PUTFIELD -> {
                    if (!(current instanceof StoreFieldNode store) || !fieldMatches(n.reference(), (AnalysisField) store.field()) ||
                                    (store.object() == null) != (inputs.length == 1) || inputs.length == 2 && !accepts(inputs[0], store.object()) ||
                                    !accepts(inputs[inputs.length - 1], store.value())) {
                        return false;
                    }
                    fields++;
                }
                case Bytecodes.INVOKESTATIC, Bytecodes.INVOKESPECIAL, Bytecodes.INVOKEVIRTUAL, Bytecodes.INVOKEINTERFACE -> {
                    if (!(current instanceof Invoke call) || !(call.callTarget() instanceof MethodCallTargetNode target) || call.bci() != n.bci() ||
                                    target.arguments().size() != inputs.length || !(target.targetMethod() instanceof AnalysisMethod callee) ||
                                    !("L" + n.reference().replace(".", ";.").replace(":", "")).equals(GraphSymbols.key(callee))) {
                        return false;
                    }
                    for (int arg = 0; arg < inputs.length; arg++) {
                        if (!accepts(inputs[arg], target.arguments().get(arg))) {
                            return false;
                        }
                    }
                    values[i] = current;
                    calls++;
                }
                case Bytecodes.IRETURN, Bytecodes.LRETURN, Bytecodes.FRETURN, Bytecodes.DRETURN, Bytecodes.ARETURN, Bytecodes.RETURN -> {
                    if (!(current instanceof ReturnNode ret) || (ret.result() == null) != (inputs.length == 0) || inputs.length == 1 && !accepts(inputs[0], ret.result())) {
                        return false;
                    }
                    effects[i] = current;
                    return i + 1 == nodes.length;
                }
                case Bytecodes.ATHROW -> {
                    if (!(current instanceof UnwindNode unwind) || !accepts(inputs[0], unwind.exception())) {
                        return false;
                    }
                    effects[i] = current;
                    return i + 1 == nodes.length;
                }
                default -> {
                    continue;
                }
            }
            effects[i] = current;
            if (current instanceof InvokeWithExceptionNode split) {
                if (!(split.exceptionEdge() instanceof ExceptionObjectNode exception) || !(exception.next() instanceof UnwindNode) ||
                                split.next() instanceof AbstractMergeNode) {
                    return false;
                }
                current = split.next().next();
            } else if (current instanceof FixedWithNextNode fixed) {
                current = fixed.next();
            } else {
                return false;
            }
        }
        return false;
    }
}
