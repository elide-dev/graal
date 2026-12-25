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

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.bytecode.Bytecodes;

public class RoteValueGraphTest {
    private static byte[] bytes(int... code) {
        var data = new byte[code.length];
        for (int i = 0; i < code.length; i++) {
            data[i] = (byte) code[i];
        }
        return data;
    }

    private static String graph(String descriptor, int... code) {
        return RoteValueGraph.encode(bytes(code), descriptor, index -> null, null);
    }

    @Test
    public void conditionalReturnsAndPositions() {
        var code = bytes(Bytecodes.ILOAD_0, Bytecodes.IFLT, 0, 5, Bytecodes.ILOAD_0, Bytecodes.IRETURN, Bytecodes.ICONST_0, Bytecodes.IRETURN);
        var positions = new int[5];
        Assert.assertEquals("\tParameter:0\tInt:0\tInt:0\tSelectLT:0:1:2:0\tReturn:3", RoteValueGraph.encode(code, "(I)I", index -> null, positions));
        Assert.assertArrayEquals(new int[]{0, 1, 6, 1, 5}, positions);
        Assert.assertNull(RoteValueGraph.encode(code, "(I)I", index -> null, new int[4]));
        code[3] = 2;
        Assert.assertNull(RoteValueGraph.encode(code, "(I)I", index -> null, null));
    }

    @Test
    public void comparisonAndBooleanNarrowing() {
        String result = graph("(JJ)Z", Bytecodes.LLOAD_0, Bytecodes.LLOAD_2, Bytecodes.LCMP, Bytecodes.IFGE, 0, 5,
                        Bytecodes.ICONST_1, Bytecodes.IRETURN, Bytecodes.ICONST_0, Bytecodes.IRETURN);
        Assert.assertEquals("\tParameter:0\tParameter:1\tInt:0\tInt:1\tSelectLT:0:1:3:2\tInt:1\tAnd:4:5\tReturn:6", result);
        Assert.assertEquals("\tInt:2\tInt:1\tAnd:0:1\tReturn:2", graph("()Z", Bytecodes.ICONST_2, Bytecodes.IRETURN));
    }

    @Test
    public void rejectsTrapsAndUnsupportedInputs() {
        Assert.assertNull(graph("(II)I", Bytecodes.ILOAD_0, Bytecodes.ILOAD_1, Bytecodes.IDIV, Bytecodes.IRETURN));
        Assert.assertNull(graph("(I)I", Bytecodes.ILOAD_0, Bytecodes.IFEQ, 0, 5, Bytecodes.ILOAD_0, Bytecodes.IRETURN, Bytecodes.ACONST_NULL, Bytecodes.ATHROW));
        Assert.assertNull(graph("(I)I", Bytecodes.ILOAD_0, Bytecodes.GOTO, 255, 255));
        Assert.assertNull(graph("(J)I", Bytecodes.ILOAD_1, Bytecodes.IRETURN));
        Assert.assertNull(graph("(IIIIIIIII)I", Bytecodes.ILOAD_0, Bytecodes.IRETURN));
        Assert.assertNull(graph("()I", Bytecodes.LDC, 1, Bytecodes.IRETURN));
        Assert.assertNull(graph("()J", Bytecodes.LDC2_W, 0));
    }

    @Test
    public void boundsDiamondExpansion() {
        // Both successors continue at the next branch. Four such branches cost 15 visits.
        int[] code = new int[18];
        for (int i = 0; i < 16; i += 4) {
            code[i] = Bytecodes.ILOAD_0;
            code[i + 1] = Bytecodes.IFEQ;
            code[i + 3] = 3;
        }
        code[16] = Bytecodes.ILOAD_0;
        code[17] = Bytecodes.IRETURN;
        Assert.assertNull(graph("(I)I", code));
    }

    @Test
    public void countedLoopRequiresExactControlFlow() {
        var code = bytes(Bytecodes.ICONST_0, Bytecodes.ISTORE_1, Bytecodes.ICONST_0, Bytecodes.ISTORE_2, Bytecodes.ILOAD_2, Bytecodes.ILOAD_0,
                        Bytecodes.IF_ICMPGE, 0, 13, Bytecodes.ILOAD_1, Bytecodes.ILOAD_2, Bytecodes.IADD, Bytecodes.ISTORE_1, Bytecodes.IINC, 2, 1,
                        Bytecodes.GOTO, 255, 244, Bytecodes.ILOAD_1, Bytecodes.IRETURN);
        Assert.assertTrue(RoteLoopRecipe.encode(code, "(I)I").contains("iadd(s,i)"));
        for (int i : new int[]{8, 14, 15, 18}) {
            code[i]++;
            Assert.assertNull(RoteLoopRecipe.encode(code, "(I)I"));
            code[i]--;
        }
    }
}
