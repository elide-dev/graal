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

import java.util.Arrays;

import com.oracle.graal.pointsto.meta.AnalysisMethod;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.AddNode;
import jdk.graal.compiler.nodes.calc.AndNode;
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
    private final String[] nodes;
    private final int[] positions;
    private final String descriptor;

    RoteScalarGraph(RoteMethodPack.Expression expression) {
        nodes = expression.nodes().substring(expression.descriptor().length() + 1).split("\t", -1);
        positions = new int[nodes.length];
        descriptor = expression.descriptor();
    }

    private int parameters() {
        return descriptor.length() - 3;
    }

    private JavaKind kind(int i) {
        return descriptor.charAt(i + 1) == 'I' ? JavaKind.Int : JavaKind.Long;
    }

    private static String operation(int op) {
        return switch (op) {
            case Bytecodes.IADD, Bytecodes.LADD -> "Add";
            case Bytecodes.ISUB, Bytecodes.LSUB -> "Sub";
            case Bytecodes.IMUL, Bytecodes.LMUL -> "Mul";
            case Bytecodes.IAND, Bytecodes.LAND -> "And";
            case Bytecodes.IOR, Bytecodes.LOR -> "Or";
            case Bytecodes.IXOR, Bytecodes.LXOR -> "Xor";
            case Bytecodes.ISHL, Bytecodes.LSHL -> "LeftShift";
            case Bytecodes.ISHR, Bytecodes.LSHR -> "RightShift";
            case Bytecodes.IUSHR, Bytecodes.LUSHR -> "UnsignedRightShift";
            case Bytecodes.INEG, Bytecodes.LNEG -> "Negate";
            case Bytecodes.I2L -> "SignExtend";
            case Bytecodes.L2I -> "Narrow";
            default -> null;
        };
    }

    boolean matches(AnalysisMethod method) {
        byte[] code = method.getCode();
        if (code == null || code.length == 0 || code.length > 256 || nodes.length <= parameters() || nodes.length > parameters() + code.length ||
                        !descriptor.equals(method.getSignature().toMethodDescriptor())) {
            return false;
        }
        // No WIDE, control transfers, reference operands, heap accesses or implicit exceptions.
        int[] locals = new int[256];
        Arrays.fill(locals, -1);
        int[] stack = new int[code.length];
        int depth = 0;
        int slot = 0;
        for (int i = 0; i < parameters(); i++) {
            if (!nodes[i].equals("Parameter:" + i)) {
                return false;
            }
            locals[slot] = i;
            slot += kind(i).getSlotCount();
        }
        int next = parameters();
        for (int bci = 0; bci < code.length;) {
            int op = Byte.toUnsignedInt(code[bci]);
            int length = Bytecodes.lengthOf(op);
            if (length <= 0 || bci + length > code.length || next >= nodes.length) {
                return false;
            }
            int operand = length == 2 ? Byte.toUnsignedInt(code[bci + 1]) : 0;
            if (op == Bytecodes.ILOAD || op == Bytecodes.LLOAD || op >= Bytecodes.ILOAD_0 && op <= Bytecodes.LLOAD_3) {
                int value = locals[length == 2 ? operand : (op - Bytecodes.ILOAD_0) % 4];
                if (value < 0) {
                    return false;
                }
                stack[depth++] = value;
            } else if (op == Bytecodes.ISTORE || op == Bytecodes.LSTORE || op >= Bytecodes.ISTORE_0 && op <= Bytecodes.LSTORE_3) {
                if (depth == 0) {
                    return false;
                }
                locals[length == 2 ? operand : (op - Bytecodes.ISTORE_0) % 4] = stack[--depth];
            } else {
                positions[next] = bci;
                if (op == Bytecodes.IRETURN || op == Bytecodes.LRETURN) {
                    return depth == 1 && bci + 1 == code.length && next + 1 == nodes.length && nodes[next].equals("Return:" + stack[0]) &&
                                    (op == Bytecodes.IRETURN) == descriptor.endsWith("I");
                }
                String expected;
                if (op >= Bytecodes.ICONST_M1 && op <= Bytecodes.ICONST_5) {
                    expected = "Int:" + (op - Bytecodes.ICONST_0);
                } else if (op == Bytecodes.LCONST_0 || op == Bytecodes.LCONST_1) {
                    expected = "Long:" + (op - Bytecodes.LCONST_0);
                } else if (op == Bytecodes.BIPUSH) {
                    expected = "Int:" + code[bci + 1];
                } else if (op == Bytecodes.SIPUSH) {
                    expected = "Int:" + (code[bci + 1] << 8 | Byte.toUnsignedInt(code[bci + 2]));
                } else if (op == Bytecodes.LDC || op == Bytecodes.LDC_W || op == Bytecodes.LDC2_W) {
                    int index = length == 2 ? operand : Byte.toUnsignedInt(code[bci + 1]) << 8 | Byte.toUnsignedInt(code[bci + 2]);
                    var pool = method.getWrapped().getConstantPool();
                    ConstantPool.Tag expectedTag = op == Bytecodes.LDC2_W ? ConstantPool.Tag.LONG : ConstantPool.Tag.INTEGER;
                    if (index == 0 || index >= pool.length() || pool.getTag(index) != expectedTag || !(pool.lookupConstant(index, false) instanceof PrimitiveConstant constant)) {
                        return false;
                    }
                    expected = constant.getJavaKind().name() + ":" + constant.asLong();
                } else {
                    String name = operation(op);
                    boolean unary = op == Bytecodes.INEG || op == Bytecodes.LNEG || op == Bytecodes.I2L || op == Bytecodes.L2I;
                    if (name == null || depth < (unary ? 1 : 2)) {
                        return false;
                    }
                    int last = stack[--depth];
                    expected = unary ? name + ":" + last : name + ":" + stack[--depth] + ":" + last;
                }
                if (!nodes[next].equals(expected)) {
                    return false;
                }
                stack[depth++] = next++;
            }
            bci += length;
        }
        return false;
    }

    @SuppressWarnings("try")
    void restore(StructuredGraph graph, FrameStateBuilder frame) {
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
