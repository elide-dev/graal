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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.Arrays;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

import jdk.graal.compiler.bytecode.Bytecodes;

/**
 * Typed value flows for a single basic block. Every instruction retains its bytecode index for
 * replaying effects, including implicit exception edges. Loads, stores and dup are transport:
 * consuming nodes refer directly to the defining parameter, field read, allocation, call or
 * computation. A symbolic reference never identifies a resolved field or a dispatch target.
 */
public final class RoteFlowRecipe {
    public static final int MAX_BYTES = 8192;
    public static final int PARAMETER = -1;
    private static final int MAX_NODES = 255;
    private static final int MAX_INPUTS = 64;
    private static final int MAX_REFERENCE = 1024;
    private static final String KINDS = "IJFDLV";

    /**
     * Inputs are earlier node IDs in Java argument order, receiver first. Kind is the JVM stack
     * kind, with L for references and arrays, V for no result. The operand is a local slot or an
     * integer literal. Parameters precede all instructions and have BCI and opcode -1.
     */
    public record Node(int bci, int opcode, int operand, String reference, int[] inputs, char kind) {
    }

    private final Node[] nodes;

    private RoteFlowRecipe(Node[] nodes) {
        this.nodes = nodes;
    }

    public Node[] nodes() {
        return nodes;
    }

    /**
     * The class file producer reads symbols by constant pool index. Only the symbol goes into
     * the pack, since HotSpot can rewrite the operand to a different index, including zero.
     */
    public static byte[] encode(byte[] code, String descriptor, boolean isStatic, IntFunction<String> reference) throws IOException {
        if (!candidate(code)) {
            return null;
        }
        var builder = new Builder(code, null);
        if (!builder.scan(descriptor, isStatic, (bci, opcode) -> {
            int index = Byte.toUnsignedInt(code[bci + 1]) << 8 | Byte.toUnsignedInt(code[bci + 2]);
            return index == 0 ? null : reference.apply(index);
        })) {
            return null;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(builder.next);
            for (int i = 0; i < builder.next; i++) {
                Node node = builder.nodes[i];
                out.writeByte(node.bci);
                out.writeByte(node.opcode);
                out.writeByte(node.kind);
                if (hasOperand(node.opcode)) {
                    out.writeShort(node.operand);
                }
                if (hasReference(node.opcode)) {
                    out.writeUTF(node.reference);
                }
                out.writeByte(node.inputs.length);
                for (int input : node.inputs) {
                    out.writeByte(input);
                }
                if (bytes.size() > MAX_BYTES) {
                    return null;
                }
            }
        }
        return bytes.toByteArray();
    }

    public static RoteFlowRecipe decode(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("Invalid Rote flow size");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            Node[] nodes = new Node[in.readUnsignedByte()];
            int position = 0;
            for (int i = 0; i < nodes.length; i++) {
                int bci = in.readUnsignedByte();
                int op = in.readUnsignedByte();
                if (op == 255 && bci == 255 && position == 0) {
                    bci = -1;
                    op = PARAMETER;
                } else {
                    int length = Bytecodes.lengthOf(op);
                    if (bci != position || length <= 0 || position + length > 256) {
                        throw new IOException("Invalid Rote flow position");
                    }
                    position += length;
                }
                char kind = (char) in.readUnsignedByte();
                int operand = hasOperand(op) ? in.readShort() : impliedOperand(op);
                String ref = hasReference(op) ? in.readUTF() : "";
                int count = in.readUnsignedByte();
                if (KINDS.indexOf(kind) < 0 || ref.length() > MAX_REFERENCE || count > MAX_INPUTS) {
                    throw new IOException("Invalid Rote flow node");
                }
                int[] inputs = new int[count];
                for (int j = 0; j < count; j++) {
                    inputs[j] = in.readUnsignedByte();
                    if (inputs[j] >= i) {
                        throw new IOException("Invalid Rote flow edge");
                    }
                }
                nodes[i] = new Node(bci, op, operand, ref, inputs, kind);
            }
            if (position == 0 || in.read() != -1) {
                throw new IOException("Incomplete or trailing Rote flow data");
            }
            return new RoteFlowRecipe(nodes);
        }
    }

    /**
     * Check every node, operand, symbol and use edge before replay. The resolver looks up the
     * current bytecode operand at (BCI, opcode). It must return an internal class name for NEW
     * or owner.name:descriptor for a member. A null reference rejects the method.
     */
    public boolean matches(byte[] code, String descriptor, boolean isStatic, BiFunction<Integer, Integer, String> reference) {
        return candidate(code) && new Builder(code, nodes).scan(descriptor, isStatic, reference);
    }

    private static boolean candidate(byte[] code) {
        if (code == null || code.length == 0 || code.length > 256) {
            return false;
        }
        int last = Byte.toUnsignedInt(code[code.length - 1]);
        return last == Bytecodes.ATHROW || last >= Bytecodes.IRETURN && last <= Bytecodes.RETURN;
    }

    private static boolean hasReference(int op) {
        return op == Bytecodes.NEW || op >= Bytecodes.GETSTATIC && op <= Bytecodes.INVOKEINTERFACE;
    }

    private static boolean hasOperand(int op) {
        return op == PARAMETER || op == Bytecodes.BIPUSH || op == Bytecodes.SIPUSH ||
                        op >= Bytecodes.ILOAD && op <= Bytecodes.ALOAD || op >= Bytecodes.ISTORE && op <= Bytecodes.ASTORE;
    }

    private static int impliedOperand(int op) {
        if (op >= Bytecodes.ILOAD_0 && op <= Bytecodes.ALOAD_3) {
            return (op - Bytecodes.ILOAD_0) % 4;
        }
        if (op >= Bytecodes.ISTORE_0 && op <= Bytecodes.ASTORE_3) {
            return (op - Bytecodes.ISTORE_0) % 4;
        }
        if (op >= Bytecodes.ICONST_M1 && op <= Bytecodes.ICONST_5) {
            return op - Bytecodes.ICONST_0;
        }
        if (op == Bytecodes.LCONST_0 || op == Bytecodes.LCONST_1) {
            return op - Bytecodes.LCONST_0;
        }
        return 0;
    }

    private static char kind(ClassDesc type) {
        return switch (type.descriptorString().charAt(0)) {
            case 'J' -> 'J';
            case 'F' -> 'F';
            case 'D' -> 'D';
            case 'L', '[' -> 'L';
            case 'V' -> 'V';
            default -> 'I';
        };
    }

    private static int width(char type) {
        return type == 'J' || type == 'D' ? 2 : 1;
    }

    private static final class Builder {
        private final byte[] code;
        private final int[] locals = new int[256];
        private final int[] stack;
        private final boolean checking;
        private final Node[] nodes;
        private int depth;
        private int next;

        Builder(byte[] code, Node[] expected) {
            this.code = code;
            stack = new int[code.length];
            Arrays.fill(locals, -1);
            checking = expected != null;
            nodes = checking ? expected : new Node[MAX_NODES];
        }

        boolean scan(String descriptor, boolean isStatic, BiFunction<Integer, Integer, String> reference) {
            try {
                MethodTypeDesc signature = MethodTypeDesc.ofDescriptor(descriptor);
                int slot = 0;
                for (int i = isStatic ? 0 : -1; i < signature.parameterCount(); i++) {
                    char type = i == -1 ? 'L' : kind(signature.parameterType(i));
                    if (slot + width(type) > locals.length || !emit(-1, PARAMETER, slot, "", 0, type, false)) {
                        return false;
                    }
                    locals[slot] = stack[--depth];
                    slot += width(type);
                }
                boolean effect = false;
                for (int bci = 0; bci < code.length;) {
                    int op = Byte.toUnsignedInt(code[bci]);
                    int length = Bytecodes.lengthOf(op);
                    if (length <= 0 || bci + length > code.length) {
                        return false;
                    }
                    if (op == Bytecodes.ATHROW || op >= Bytecodes.IRETURN && op <= Bytecodes.RETURN) {
                        char type = op == Bytecodes.ATHROW ? 'L' : kind(signature.returnType());
                        return (effect || op == Bytecodes.ATHROW) && bci == code.length - 1 && (op == Bytecodes.ATHROW || op == Bytecodes.IRETURN + KINDS.indexOf(type)) &&
                                        depth == (type == 'V' ? 0 : 1) && (depth == 0 || top(0) == type) &&
                                        emit(bci, op, 0, "", depth, 'V', false) && (!checking || next == nodes.length);
                    }
                    if (hasReference(op)) {
                        effect = true;
                        if (!member(bci, op, reference.apply(bci, op))) {
                            return false;
                        }
                    } else if (!instruction(bci, op)) {
                        return false;
                    }
                    bci += length;
                }
            } catch (IllegalArgumentException e) {
                // An unsupported or invalid descriptor is a miss.
                return false;
            }
            return false;
        }

        private boolean member(int bci, int op, String symbol) {
            if (symbol == null || symbol.isEmpty() || symbol.length() > MAX_REFERENCE) {
                return false;
            }
            if (op == Bytecodes.NEW) {
                return emit(bci, op, 0, symbol, 0, 'L', false);
            }
            int separator = symbol.indexOf(':');
            if (separator <= 0) {
                return false;
            }
            String descriptor = symbol.substring(separator + 1);
            if (op <= Bytecodes.PUTFIELD) {
                char type = kind(ClassDesc.ofDescriptor(descriptor));
                boolean write = op == Bytecodes.PUTFIELD || op == Bytecodes.PUTSTATIC;
                boolean receiver = op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD;
                int args = write ? 1 : 0;
                if (type == 'V' || write && top(0) != type || receiver && top(args) != 'L') {
                    return false;
                }
                return emit(bci, op, 0, symbol, receiver ? args + 1 : args, write ? 'V' : type, false);
            }
            MethodTypeDesc signature = MethodTypeDesc.ofDescriptor(descriptor);
            int args = signature.parameterCount();
            boolean receiver = op != Bytecodes.INVOKESTATIC;
            if (receiver && top(args) != 'L') {
                return false;
            }
            int slots = receiver ? 1 : 0;
            for (int i = 0; i < args; i++) {
                char type = kind(signature.parameterType(i));
                if (top(args - 1 - i) != type) {
                    return false;
                }
                slots += width(type);
            }
            if (op == Bytecodes.INVOKEINTERFACE && (Byte.toUnsignedInt(code[bci + 3]) != slots || code[bci + 4] != 0)) {
                return false;
            }
            return emit(bci, op, 0, symbol, receiver ? args + 1 : args, kind(signature.returnType()), false);
        }

        private boolean instruction(int bci, int op) {
            if (op >= Bytecodes.ILOAD && op <= Bytecodes.ALOAD_3 || op >= Bytecodes.ISTORE && op <= Bytecodes.ASTORE_3) {
                boolean load = op < Bytecodes.ISTORE;
                int index = op - (load ? Bytecodes.ILOAD : Bytecodes.ISTORE);
                char type = KINDS.charAt(index < 5 ? index : (index - 5) / 4);
                int slot = index < 5 ? Byte.toUnsignedInt(code[bci + 1]) : impliedOperand(op);
                if (load) {
                    int value = locals[slot];
                    if (value < 0 || nodes[value].kind != type) {
                        return false;
                    }
                    stack[depth++] = value;
                } else {
                    if (top(0) != type) {
                        return false;
                    }
                    if (slot > 0 && locals[slot - 1] >= 0 && width(nodes[locals[slot - 1]].kind) == 2) {
                        locals[slot - 1] = -1;
                    }
                    locals[slot] = stack[depth - 1];
                    if (width(type) == 2 && slot + 1 < locals.length) {
                        locals[slot + 1] = -1;
                    }
                }
                return emit(bci, op, slot, "", 1, load ? type : 'V', load);
            }
            if (op == Bytecodes.DUP || op == Bytecodes.POP) {
                char type = top(0);
                if (depth == 0 || width(type) != 1) {
                    return false;
                }
                boolean dup = op == Bytecodes.DUP;
                if (dup) {
                    stack[depth] = stack[depth - 1];
                    depth++;
                }
                return emit(bci, op, 0, "", 1, dup ? type : 'V', dup);
            }
            if (op == Bytecodes.IADD || op == Bytecodes.ISUB || op == Bytecodes.IMUL || op == Bytecodes.IAND || op == Bytecodes.IOR || op == Bytecodes.IXOR) {
                return top(0) == 'I' && top(1) == 'I' && emit(bci, op, 0, "", 2, 'I', false);
            }
            if (op == Bytecodes.ACONST_NULL) {
                return emit(bci, op, 0, "", 0, 'L', false);
            }
            if (op >= Bytecodes.ICONST_M1 && op <= Bytecodes.ICONST_5) {
                return emit(bci, op, impliedOperand(op), "", 0, 'I', false);
            }
            if (op == Bytecodes.LCONST_0 || op == Bytecodes.LCONST_1) {
                return emit(bci, op, impliedOperand(op), "", 0, 'J', false);
            }
            if (op == Bytecodes.BIPUSH || op == Bytecodes.SIPUSH) {
                int value = op == Bytecodes.BIPUSH ? code[bci + 1] : code[bci + 1] << 8 | Byte.toUnsignedInt(code[bci + 2]);
                return emit(bci, op, value, "", 0, 'I', false);
            }
            return false;
        }

        private char top(int fromTop) {
            return fromTop < depth ? nodes[stack[depth - fromTop - 1]].kind : 0;
        }

        private boolean emit(int bci, int op, int operand, String reference, int count, char type, boolean alias) {
            if (next == nodes.length || depth < count || count > MAX_INPUTS) {
                return false;
            }
            int first = depth - count;
            if (checking) {
                Node node = nodes[next];
                if (node.bci != bci || node.opcode != op || node.operand != operand || node.kind != type ||
                                !node.reference.equals(reference) || !Arrays.equals(node.inputs, 0, node.inputs.length, stack, first, depth)) {
                    return false;
                }
            } else {
                nodes[next] = new Node(bci, op, operand, reference, Arrays.copyOfRange(stack, first, depth), type);
            }
            depth = first;
            if (type != 'V') {
                stack[depth++] = alias ? stack[first] : next;
            }
            next++;
            return true;
        }
    }
}
