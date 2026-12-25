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

import com.oracle.graal.pointsto.meta.AnalysisMethod;

import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.AddNode;
import jdk.graal.compiler.nodes.calc.AndNode;
import jdk.graal.compiler.nodes.calc.ConditionalNode;
import jdk.graal.compiler.nodes.calc.IntegerEqualsNode;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode;
import jdk.graal.compiler.nodes.calc.LeftShiftNode;
import jdk.graal.compiler.nodes.calc.MulNode;
import jdk.graal.compiler.nodes.calc.NarrowNode;
import jdk.graal.compiler.nodes.calc.NegateNode;
import jdk.graal.compiler.nodes.calc.OrNode;
import jdk.graal.compiler.nodes.calc.RightShiftNode;
import jdk.graal.compiler.nodes.calc.SignExtendNode;
import jdk.graal.compiler.nodes.calc.SubNode;
import jdk.graal.compiler.nodes.calc.UnsignedRightShiftNode;
import jdk.graal.compiler.nodes.calc.XorNode;
import jdk.vm.ci.meta.ConstantPool;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

/**
 * Bind a scalar-return summary to the live bytecode. Verify every operator, operand, constant and
 * return before changing the graph. Only the builder selects node classes and source positions.
 */
final class RoteScalarGraph {
    private final String recipe;
    private final int[] positions;
    private final String descriptor;

    RoteScalarGraph(RoteMethodPack.Expression expression) {
        recipe = expression.nodes();
        positions = new int[RoteValueGraph.MAX_NODES];
        descriptor = expression.descriptor();
    }

    private int parameters() {
        return descriptor.length() - 3;
    }

    private JavaKind kind(int i) {
        return descriptor.charAt(i + 1) == 'I' ? JavaKind.Int : JavaKind.Long;
    }

    boolean matches(AnalysisMethod method) {
        if (!descriptor.equals(method.getSignature().toMethodDescriptor())) {
            return false;
        }
        String expected = RoteValueGraph.encode(method.getCode(), descriptor, index -> {
            var pool = method.getWrapped().getConstantPool();
            if (index <= 0 || index >= pool.length()) {
                return null;
            }
            var tag = pool.getTag(index);
            if (tag != ConstantPool.Tag.INTEGER && tag != ConstantPool.Tag.LONG || !(pool.lookupConstant(index, false) instanceof PrimitiveConstant constant)) {
                return null;
            }
            if (tag == ConstantPool.Tag.INTEGER) {
                return constant.asInt();
            }
            return constant.asLong();
        }, positions);
        return expected != null && recipe.equals(descriptor + expected);
    }

    @SuppressWarnings("try")
    void restore(StructuredGraph graph, FrameStateBuilder frame) {
        String[] nodes = recipe.substring(descriptor.length() + 1).split("\\t");
        var values = new ValueNode[nodes.length];
        int slot = 0;
        for (int i = 0; i < parameters(); i++) {
            values[i] = frame.loadLocal(slot, kind(i));
            slot += kind(i).getSlotCount();
        }
        graph.start().setStateAfter(frame.create(0, graph.start()));
        for (int i = parameters(); i < nodes.length; i++) {
            String[] node = nodes[i].split(":");
            try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), positions[i]))) {
                if (node[0].equals("Int") || node[0].equals("Long")) {
                    JavaKind type = node[0].equals("Int") ? JavaKind.Int : JavaKind.Long;
                    values[i] = ConstantNode.forIntegerKind(type, Long.parseLong(node[1]), graph);
                } else {
                    ValueNode x = values[Integer.parseInt(node[1])];
                    if (node[0].equals("Return")) {
                        graph.start().setNext(graph.add(new ReturnNode(x)));
                        return;
                    }
                    if (node.length == 5) {
                        ValueNode y = values[Integer.parseInt(node[2])];
                        var condition = graph.addOrUnique(node[0].equals("SelectLT") ? new IntegerLessThanNode(x, y) : new IntegerEqualsNode(x, y));
                        values[i] = graph.addOrUnique(new ConditionalNode(condition, values[Integer.parseInt(node[3])], values[Integer.parseInt(node[4])]));
                        continue;
                    }
                    ValueNode y = node.length == 3 ? values[Integer.parseInt(node[2])] : null;
                    ValueNode value = switch (node[0]) {
                        case "Add" -> new AddNode(x, y);
                        case "Sub" -> new SubNode(x, y);
                        case "Mul" -> new MulNode(x, y);
                        case "Or" -> new OrNode(x, y);
                        case "And" -> new AndNode(x, y);
                        case "Xor" -> new XorNode(x, y);
                        case "LeftShift" -> new LeftShiftNode(x, y);
                        case "RightShift" -> new RightShiftNode(x, y);
                        case "UnsignedRightShift" -> new UnsignedRightShiftNode(x, y);
                        case "Negate" -> new NegateNode(x);
                        case "SignExtend" -> new SignExtendNode(x, 64);
                        case "Narrow" -> new NarrowNode(x, 32);
                        default -> throw new IllegalStateException("Unexpected verified operation");
                    };
                    values[i] = graph.addOrUnique(value);
                }
            }
        }
    }
}
