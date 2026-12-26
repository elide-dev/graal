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

import jdk.graal.compiler.bytecode.Bytecodes;

/**
 * A loop with two integer phis, a signed exclusive upper bound and a single backedge. A constant
 * seed or the second parameter initializes the accumulator. Each iteration optionally scales it
 * by a literal, then combines it with the induction variable using a wrapping integer operation.
 * The counter can reach Integer.MAX_VALUE but cannot overflow before the exclusive exit test.
 */
public record RoteLoopRecipe(int accumulator, boolean parameterSeed, int seed, int header, int operationBci, int operation, int multiplier) {

    public static String encode(byte[] code, String descriptor) {
        var recipe = match(code, descriptor);
        return recipe == null ? null : recipe.encoding();
    }

    int index() {
        return accumulator + 1;
    }

    int exit() {
        return operationBci + 8;
    }

    boolean scaled() {
        return operationBci != header + 7;
    }

    String encoding() {
        String value = parameterSeed ? "p1" : Integer.toString(seed);
        String input = scaled() ? "Mul(s," + multiplier + ")" : "s";
        return "LoopBegin:" + header + ";Phi:" + index() + "=i(0,i+1);Phi:" + accumulator + "=s(" + value + "," + Bytecodes.nameOf(operation) + "(" + input +
                        ",i));IfLT:i,p0;LoopEnd:" + (exit() - 3) + ";LoopExit:" + exit() + ";Return:s";
    }

    private static boolean at(byte[] code, int bci, int opcode) {
        return Byte.toUnsignedInt(code[bci]) == opcode;
    }

    private static int offset(byte[] code, int bci) {
        return code[bci + 1] << 8 | Byte.toUnsignedInt(code[bci + 2]);
    }

    static RoteLoopRecipe match(byte[] code, String descriptor) {
        if (code == null || code.length < 19 || code.length > 24) {
            return null;
        }
        int header;
        int accumulator;
        boolean parameterSeed = "(II)I".equals(descriptor);
        int seed = 0;
        if (parameterSeed && at(code, 0, Bytecodes.ICONST_0)) {
            // Update the second parameter directly.
            header = 2;
            accumulator = 1;
        } else if (parameterSeed && at(code, 0, Bytecodes.ILOAD_1) && at(code, 1, Bytecodes.ISTORE_2)) {
            header = 4;
            accumulator = 2;
        } else if ("(I)I".equals(descriptor) && code[0] >= Bytecodes.ICONST_M1 && code[0] <= Bytecodes.ICONST_5 && at(code, 1, Bytecodes.ISTORE_1)) {
            header = 4;
            accumulator = 1;
            seed = code[0] - Bytecodes.ICONST_0;
        } else {
            return null;
        }
        int index = accumulator + 1;
        int exit = code.length - 2;
        if (!at(code, header - 2, Bytecodes.ICONST_0) || !at(code, header - 1, Bytecodes.ISTORE_0 + index) ||
                        !at(code, header, Bytecodes.ILOAD_0 + index) || !at(code, header + 1, Bytecodes.ILOAD_0) ||
                        !at(code, header + 2, Bytecodes.IF_ICMPGE) || header + 2 + offset(code, header + 2) != exit) {
            return null;
        }

        int body = header + 5;
        int op = exit - 8;
        int multiplier = 1;
        if (op == body + 5 && at(code, body, Bytecodes.BIPUSH) && at(code, body + 2, Bytecodes.ILOAD_0 + accumulator) && at(code, body + 3, Bytecodes.IMUL)) {
            multiplier = code[body + 1];
        } else if (op != body + 2 || !at(code, body, Bytecodes.ILOAD_0 + accumulator)) {
            return null;
        }
        if (!at(code, op - 1, Bytecodes.ILOAD_0 + index) || !at(code, op + 1, Bytecodes.ISTORE_0 + accumulator) ||
                        !at(code, op + 2, Bytecodes.IINC) || code[op + 3] != index || code[op + 4] != 1 ||
                        !at(code, op + 5, Bytecodes.GOTO) || op + 5 + offset(code, op + 5) != header ||
                        !at(code, exit, Bytecodes.ILOAD_0 + accumulator) || !at(code, exit + 1, Bytecodes.IRETURN)) {
            return null;
        }
        int operation = Byte.toUnsignedInt(code[op]);
        return switch (operation) {
            case Bytecodes.IADD, Bytecodes.ISUB, Bytecodes.IMUL, Bytecodes.IAND, Bytecodes.IOR, Bytecodes.IXOR ->
                new RoteLoopRecipe(accumulator, parameterSeed, seed, header, op, operation, multiplier);
            default -> null;
        };
    }
}
