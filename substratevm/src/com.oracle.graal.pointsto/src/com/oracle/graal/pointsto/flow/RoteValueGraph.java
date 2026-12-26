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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.function.IntFunction;

import jdk.graal.compiler.bytecode.Bytecodes;

/**
 * The standalone class file reader and the hosted verifier use the same value numbering. Only
 * non-trapping, side-effect-free operations are admissible. On a forward branch visit the taken
 * arm first, then the fall-through arm. Propagate the stack and locals through the continuation
 * on each path and merge the results with a conditional value. The branch budget counts visits,
 * including repeated visits to a shared successor, to bound expansion of diamonds.
 */
public final class RoteValueGraph {
    public static final int MAX_NODES = 256;
    private static final int MAX_BRANCHES = 8;

    /** Tie the C symbol to the method identity, ABI and canonical graph across all targets. */
    public static String symbolPrefix(MessageDigest digest, String owner, String name, String row) {
        String key = "L" + owner + ";." + name + row;
        return "rote_" + HexFormat.of().formatHex(digest.digest(key.getBytes(StandardCharsets.UTF_8))) + "_";
    }

    private final byte[] code;
    private final IntFunction<Number> constant;
    private final int[] positions;
    private final boolean longResult;
    private final BitSet starts = new BitSet();
    private final BitSet visited = new BitSet();
    private final StringBuilder nodes = new StringBuilder();
    private final boolean[] wide = new boolean[MAX_NODES];
    private int next;
    private int branches;
    private int returnBci;

    private RoteValueGraph(byte[] code, String descriptor, IntFunction<Number> constant, int[] positions) {
        this.code = code;
        this.constant = constant;
        this.positions = positions;
        longResult = descriptor.endsWith("J");
    }

    /**
     * Encode the nodes of a static, unsynchronized method without exception handlers. The caller
     * must check those flags and provide only literal Integer or Long constant pool entries. A
     * null result indicates an unsupported body. Positions, when requested, are indexed by node.
     */
    public static String encode(byte[] code, String descriptor, IntFunction<Number> constant, int[] positions) {
        if (code == null || code.length == 0 || code.length > 256 || descriptor.length() < 3 || descriptor.length() > 11 ||
                        descriptor.charAt(0) != '(' || descriptor.charAt(descriptor.length() - 2) != ')' || "IJZ".indexOf(descriptor.charAt(descriptor.length() - 1)) < 0) {
            return null;
        }
        for (int i = 1; i < descriptor.length() - 2; i++) {
            if ("IJ".indexOf(descriptor.charAt(i)) < 0) {
                return null;
            }
        }
        return new RoteValueGraph(code, descriptor, constant, positions).build(descriptor);
    }

    private String build(String descriptor) {
        // Check instruction boundaries before following any offset, including on malformed input.
        for (int bci = 0; bci < code.length;) {
            int length = Bytecodes.lengthOf(code[bci]);
            if (length <= 0 || bci + length > code.length) {
                return null;
            }
            starts.set(bci);
            bci += length;
        }
        int[] locals = new int[256];
        Arrays.fill(locals, -1);
        int slot = 0;
        for (int i = 1; i < descriptor.length() - 2; i++) {
            boolean isLong = descriptor.charAt(i) == 'J';
            locals[slot] = emit(0, isLong, "Parameter:" + (i - 1));
            slot += isLong ? 2 : 1;
        }
        int result = path(0, locals, new int[code.length], 0);
        if (result < 0 || !visited.equals(starts)) {
            return null;
        }
        if (descriptor.endsWith("Z")) {
            // JVMS ireturn narrows a boolean result by keeping its least significant bit.
            int one = emit(returnBci, false, "Int:1");
            result = emit(returnBci, false, "And:" + result + ":" + one);
        }
        emit(returnBci, longResult, "Return:" + result);
        return next <= MAX_NODES && (positions == null || next <= positions.length) ? nodes.toString() : null;
    }

    private int emit(int bci, boolean isLong, String value) {
        int id = next++;
        if (id >= MAX_NODES) {
            // Discard the entire graph on overflow. No subsequent path may consume this value.
            return -1;
        }
        if (positions != null && id < positions.length) {
            positions[id] = bci;
        }
        wide[id] = isLong;
        nodes.append('\t').append(value);
        return id;
    }

    private int shortOperand(int bci) {
        return code[bci + 1] << 8 | Byte.toUnsignedInt(code[bci + 2]);
    }

    private int path(int start, int[] locals, int[] stack, int depth) {
        // No supported instruction pushes more than one value. Each path strictly increases the
        // bytecode index, so code.length bounds both stack depth and work between branches.
        for (int bci = start; bci < code.length && next <= MAX_NODES;) {
            visited.set(bci);
            int op = Byte.toUnsignedInt(code[bci]);
            int length = Bytecodes.lengthOf(op);
            int operand = length >= 2 ? Byte.toUnsignedInt(code[bci + 1]) : 0;
            if (op == Bytecodes.ILOAD || op == Bytecodes.LLOAD || op >= Bytecodes.ILOAD_0 && op <= Bytecodes.LLOAD_3) {
                int value = locals[length == 2 ? operand : (op - Bytecodes.ILOAD_0) % 4];
                if (value < 0 || wide[value] != (op == Bytecodes.LLOAD || op >= Bytecodes.LLOAD_0)) {
                    return -1;
                }
                stack[depth++] = value;
            } else if (op == Bytecodes.ISTORE || op == Bytecodes.LSTORE || op >= Bytecodes.ISTORE_0 && op <= Bytecodes.LSTORE_3) {
                int slot = length == 2 ? operand : (op - Bytecodes.ISTORE_0) % 4;
                if (depth == 0 || wide[stack[depth - 1]] != (op == Bytecodes.LSTORE || op >= Bytecodes.LSTORE_0)) {
                    return -1;
                }
                if (slot > 0 && locals[slot - 1] >= 0 && wide[locals[slot - 1]]) {
                    locals[slot - 1] = -1;
                }
                int value = stack[--depth];
                locals[slot] = value;
                if (wide[value] && slot + 1 < locals.length) {
                    locals[slot + 1] = -1;
                }
            } else if (op == Bytecodes.IINC) {
                int value = locals[operand];
                if (value < 0 || wide[value]) {
                    return -1;
                }
                int delta = emit(bci, false, "Int:" + code[bci + 2]);
                locals[operand] = emit(bci, false, "Add:" + value + ":" + delta);
            } else if (op >= Bytecodes.ICONST_M1 && op <= Bytecodes.ICONST_5) {
                stack[depth++] = emit(bci, false, "Int:" + (op - Bytecodes.ICONST_0));
            } else if (op == Bytecodes.LCONST_0 || op == Bytecodes.LCONST_1) {
                stack[depth++] = emit(bci, true, "Long:" + (op - Bytecodes.LCONST_0));
            } else if (op == Bytecodes.BIPUSH || op == Bytecodes.SIPUSH) {
                stack[depth++] = emit(bci, false, "Int:" + (length == 2 ? code[bci + 1] : shortOperand(bci)));
            } else if (op == Bytecodes.LDC || op == Bytecodes.LDC_W || op == Bytecodes.LDC2_W) {
                int index = length == 2 ? operand : Short.toUnsignedInt((short) shortOperand(bci));
                Number literal = constant.apply(index);
                boolean isLong = op == Bytecodes.LDC2_W;
                if (isLong ? !(literal instanceof Long) : !(literal instanceof Integer)) {
                    return -1;
                }
                stack[depth++] = emit(bci, isLong, (isLong ? "Long:" : "Int:") + literal);
            } else if (op == Bytecodes.GOTO) {
                int target = bci + shortOperand(bci);
                if (target <= bci || !starts.get(target)) {
                    return -1;
                }
                bci = target;
                continue;
            } else if (op == Bytecodes.LCMP || op >= Bytecodes.IFEQ && op <= Bytecodes.IF_ICMPLE) {
                return branch(bci, op, locals, stack, depth);
            } else if (op == Bytecodes.IRETURN || op == Bytecodes.LRETURN) {
                returnBci = bci;
                return depth == 1 && longResult == (op == Bytecodes.LRETURN) && wide[stack[0]] == longResult ? stack[0] : -1;
            } else {
                String operation = operation(op);
                boolean unary = op == Bytecodes.INEG || op == Bytecodes.LNEG || op == Bytecodes.I2L || op == Bytecodes.L2I;
                if (operation == null || depth < (unary ? 1 : 2)) {
                    return -1;
                }
                int y = stack[--depth];
                int x = unary ? y : stack[--depth];
                boolean isLong = longOperand(op);
                boolean shift = op >= Bytecodes.ISHL && op <= Bytecodes.LUSHR;
                if (wide[x] != isLong || wide[y] != (isLong && !shift)) {
                    return -1;
                }
                stack[depth++] = emit(bci, op == Bytecodes.I2L || isLong && op != Bytecodes.L2I, operation + ":" + x + (unary ? "" : ":" + y));
            }
            bci += length;
        }
        return -1;
    }

    private int branch(int bci, int opcode, int[] locals, int[] stack, int depth) {
        if (++branches > MAX_BRANCHES) {
            return -1;
        }
        int op = opcode;
        boolean compareLongs = op == Bytecodes.LCMP;
        if (compareLongs) {
            // A signed comparison followed directly by a zero test is a single predicate.
            bci++;
            if (bci == code.length) {
                return -1;
            }
            op = Byte.toUnsignedInt(code[bci]);
            if (op < Bytecodes.IFEQ || op > Bytecodes.IFLE) {
                return -1;
            }
            visited.set(bci);
        }
        int target = bci + shortOperand(bci);
        boolean againstZero = !compareLongs && op <= Bytecodes.IFLE;
        if (target <= bci || !starts.get(target) || depth < (againstZero ? 1 : 2)) {
            return -1;
        }
        int y = againstZero ? emit(bci, false, "Int:0") : stack[--depth];
        int x = stack[--depth];
        if (y < 0 || wide[x] != compareLongs || wide[y] != compareLongs) {
            return -1;
        }
        int taken = path(target, locals.clone(), stack.clone(), depth);
        if (taken < 0) {
            return -1;
        }
        int other = path(bci + 3, locals, stack, depth);
        if (other < 0) {
            return -1;
        }
        // Canonical comparison nodes are IntegerEquals and IntegerLessThan. Express all other
        // predicates by reversing operands or exchanging the selected values.
        return switch (op) {
            case Bytecodes.IFEQ, Bytecodes.IF_ICMPEQ -> select(bci, "EQ", x, y, taken, other);
            case Bytecodes.IFNE, Bytecodes.IF_ICMPNE -> select(bci, "EQ", x, y, other, taken);
            case Bytecodes.IFLT, Bytecodes.IF_ICMPLT -> select(bci, "LT", x, y, taken, other);
            case Bytecodes.IFGE, Bytecodes.IF_ICMPGE -> select(bci, "LT", x, y, other, taken);
            case Bytecodes.IFGT, Bytecodes.IF_ICMPGT -> select(bci, "LT", y, x, taken, other);
            case Bytecodes.IFLE, Bytecodes.IF_ICMPLE -> select(bci, "LT", y, x, other, taken);
            default -> throw new IllegalStateException("Unexpected conditional branch");
        };
    }

    private int select(int bci, String predicate, int x, int y, int t, int f) {
        return emit(bci, longResult, "Select" + predicate + ":" + x + ":" + y + ":" + t + ":" + f);
    }

    private static boolean longOperand(int op) {
        return switch (op) {
            case Bytecodes.LADD, Bytecodes.LSUB, Bytecodes.LMUL, Bytecodes.LAND, Bytecodes.LOR, Bytecodes.LXOR,
                            Bytecodes.LSHL, Bytecodes.LSHR, Bytecodes.LUSHR, Bytecodes.LNEG, Bytecodes.L2I -> true;
            default -> false;
        };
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
}
