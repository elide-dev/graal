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

import java.lang.constant.MethodTypeDesc;

import jdk.graal.compiler.bytecode.Bytecodes;

/**
 * Portable single-block graph for forwarding a parameter, reading or writing a field of the
 * receiver, or returning void. Inputs are JVM local slots (including wide arguments). The field
 * reference is a bytecode position, never a constant-pool index. HotSpot rewrites field operands
 * to indexes into a field cache, where even zero is valid. The builder resolves the live operand at
 * that exact position. The standalone producer never resolves the indexed types.
 */
public final class RoteAccessRecipe {
    private RoteAccessRecipe() {
    }

    static final int VOID = -1;
    static final int FIELD = -2;

    record Plan(int index, int fieldBCI, int valueSlot, int resultSlot) {
        String encode() {
            if (resultSlot == FIELD) {
                return "LoadField:0@" + fieldBCI + ";Return:field";
            }
            String result = resultSlot == VOID ? "Return:void" : "Return:" + resultSlot;
            return fieldBCI < 0 ? result : "StoreField:0@" + fieldBCI + ":" + valueSlot + ";" + result;
        }
    }

    public static String encode(byte[] code, String descriptor, boolean isStatic) {
        Plan plan = inspect(code, descriptor, isStatic);
        // The standalone producer sees class-file indexes, which cannot be zero.
        return plan == null || plan.index == 0 ? null : plan.encode();
    }

    static Plan inspect(byte[] code, String descriptor, boolean isStatic) {
        if (code == null || code.length == 0 || code.length > 9) {
            return null;
        }
        int end = code.length - 1;
        int exit = Byte.toUnsignedInt(code[end]);
        if (exit < Bytecodes.IRETURN || exit > Bytecodes.RETURN) {
            return null;
        }
        MethodTypeDesc signature;
        try {
            signature = MethodTypeDesc.ofDescriptor(descriptor);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (exit != Bytecodes.IRETURN + kind(signature.returnType().descriptorString())) {
            return null;
        }
        int index = -1;
        int fieldBCI = -1;
        int value = -1;
        int bci = 0;
        if (!isStatic && end >= 4 && Byte.toUnsignedInt(code[0]) == Bytecodes.ALOAD_0) {
            if (Byte.toUnsignedInt(code[1]) == Bytecodes.GETFIELD) {
                int field = u2(code, 2);
                return end == 4 && exit != Bytecodes.RETURN ? new Plan(field, 1, -1, FIELD) : null;
            }
            value = parameter(code, 1, signature, false, -1);
            fieldBCI = 1 + loadLength(code[1]);
            if (value < 0 || fieldBCI + 3 > end || Byte.toUnsignedInt(code[fieldBCI]) != Bytecodes.PUTFIELD) {
                return null;
            }
            index = u2(code, fieldBCI + 1);
            bci = fieldBCI + 3;
        }
        if (exit == Bytecodes.RETURN) {
            return bci == end ? new Plan(index, fieldBCI, value, VOID) : null;
        }
        if (bci >= end || bci + loadLength(code[bci]) != end) {
            return null;
        }
        int result = parameter(code, bci, signature, isStatic, exit - Bytecodes.IRETURN);
        return result < 0 ? null : new Plan(index, fieldBCI, value, result);
    }

    private static int u2(byte[] code, int bci) {
        return Byte.toUnsignedInt(code[bci]) << 8 | Byte.toUnsignedInt(code[bci + 1]);
    }

    // JVM load and return opcodes share the order int, long, float, double, reference.
    private static int kind(String type) {
        return switch (type.charAt(0)) {
            case 'J' -> 1;
            case 'F' -> 2;
            case 'D' -> 3;
            case 'L', '[' -> 4;
            case 'V' -> 5;
            default -> 0;
        };
    }

    private static int loadLength(byte opcode) {
        int op = Byte.toUnsignedInt(opcode);
        return op >= Bytecodes.ILOAD && op <= Bytecodes.ALOAD ? 2 : 1;
    }

    private static int parameter(byte[] code, int bci, MethodTypeDesc signature, boolean isStatic, int expected) {
        int op = Byte.toUnsignedInt(code[bci]);
        int load;
        int slot;
        if (op >= Bytecodes.ILOAD && op <= Bytecodes.ALOAD) {
            load = op - Bytecodes.ILOAD;
            slot = Byte.toUnsignedInt(code[bci + 1]);
        } else if (op >= Bytecodes.ILOAD_0 && op <= Bytecodes.ALOAD_3) {
            load = (op - Bytecodes.ILOAD_0) / 4;
            slot = (op - Bytecodes.ILOAD_0) % 4;
        } else {
            return -1;
        }
        if (expected >= 0 && expected != load) {
            return -1;
        }
        if (!isStatic && slot == 0) {
            return load == 4 ? slot : -1;
        }
        int current = isStatic ? 0 : 1;
        for (int i = 0; i < signature.parameterCount() && current <= slot; i++) {
            int type = kind(signature.parameterType(i).descriptorString());
            if (slot == current) {
                return type == load ? slot : -1;
            }
            current += type == 1 || type == 3 ? 2 : 1;
        }
        return -1;
    }
}
