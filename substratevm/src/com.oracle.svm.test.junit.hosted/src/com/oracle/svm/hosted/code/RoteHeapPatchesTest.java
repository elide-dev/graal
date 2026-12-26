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
package com.oracle.svm.hosted.code;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;

import org.junit.Assert;
import org.junit.Test;

import jdk.vm.ci.meta.JavaKind;

public class RoteHeapPatchesTest {
    @Test
    public void methodPointersRequireRelativeAddressPlaceholders() {
        var code = HexFormat.of().parseHex("4c8d1500000000");
        Assert.assertTrue(RoteMethodPointers.validInstruction(true, code, code.length, 0));
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length - 1, 0));
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length, -1));
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length, Integer.MAX_VALUE));
        code[3] = 1;
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length, 0));
        code[3] = 0;
        code[2] = 0x14;
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length, 0));
        code[2] = 0x15;
        code[1] = (byte) 0x8b;
        Assert.assertFalse(RoteMethodPointers.validInstruction(true, code, code.length, 0));
    }

    @Test
    public void aarch64MethodPointersRequireMatchingAdrpAddRegisters() {
        var code = HexFormat.of().parseHex("0200009042000091");
        Assert.assertTrue(RoteMethodPointers.validInstruction(false, code, code.length, 0));
        Assert.assertFalse(RoteMethodPointers.validInstruction(false, code, code.length + 1, 0));
        Assert.assertFalse(RoteMethodPointers.validInstruction(false, code, code.length - 1, 0));
        code[4] = 0x43;
        Assert.assertFalse(RoteMethodPointers.validInstruction(false, code, code.length, 0));
        code[4] = 0x42;
        code[5] = 4;
        Assert.assertFalse(RoteMethodPointers.validInstruction(false, code, code.length, 0));
        var sp = HexFormat.of().parseHex("1f000090ff030091");
        Assert.assertFalse(RoteMethodPointers.validInstruction(false, sp, sp.length, 0));
    }

    @Test
    public void requiresHeapBaseAndEmptyDisplacement() {
        byte[] code = HexFormat.of().parseHex("498d8e00000000");
        Assert.assertTrue(RoteHeapPatches.validHeapLoad(code, code.length, 0, 14));
        Assert.assertFalse(RoteHeapPatches.validHeapLoad(code, code.length, 0, 6));
        Assert.assertFalse(RoteHeapPatches.validHeapLoad(code, code.length, 1, 14));
        code[3] = 1;
        Assert.assertFalse(RoteHeapPatches.validHeapLoad(code, code.length, 0, 14));
    }

    @Test
    public void requiresLiveFieldOffsetAndMatchingLoad() {
        byte[] table = HexFormat.of().parseHex("418bbe0c000000");
        Assert.assertTrue(RoteHeapPatches.validFieldLoad(table, table.length, 0, 14, JavaKind.Object, 4, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 14, JavaKind.Object, 4, 16));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 14, JavaKind.Object, 8, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 14, JavaKind.Int, 4, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 6, JavaKind.Object, 4, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 15, JavaKind.Object, 4, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length - 1, 0, 14, JavaKind.Object, 4, 12));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, Integer.MAX_VALUE, 14, JavaKind.Object, 4, 12));
        table[0] = 0x4d;
        Assert.assertTrue(RoteHeapPatches.validFieldLoad(table, table.length, 0, 14, JavaKind.Object, 8, 12));
        table[2] = (byte) 0xbc;
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(table, table.length, 0, 12, JavaKind.Object, 8, 12));

        byte[] coder = HexFormat.of().parseHex("90410fbebe0d000000");
        Assert.assertTrue(RoteHeapPatches.validFieldLoad(coder, coder.length, 1, 14, JavaKind.Byte, 4, 13));
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(coder, coder.length, 1, 14, JavaKind.Byte, 4, 0));
        coder[3] = (byte) 0xb6;
        Assert.assertFalse(RoteHeapPatches.validFieldLoad(coder, coder.length, 1, 14, JavaKind.Byte, 4, 13));
    }

    @Test
    public void requiresAnImmediateAtTheExactOperandPosition() {
        byte[] compare = HexFormat.of().parseHex("81f8addeadde");
        Assert.assertTrue(RoteHeapPatches.validInstruction(true, compare, compare.length, 0, 2, 4));
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, compare, compare.length, 0, 1, 4));
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, compare, compare.length, 0, Integer.MAX_VALUE, 4));
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, compare, Integer.MIN_VALUE, 0, 2, 4));
        compare[1] = 0;
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, compare, compare.length, 0, 2, 4));
        byte[] store = HexFormat.of().parseHex("c70424addeadde");
        Assert.assertTrue(RoteHeapPatches.validInstruction(true, store, store.length, 0, 3, 4));
        store[5] = 0;
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, store, store.length, 0, 3, 4));
        byte[] mov = HexFormat.of().parseHex("49bbaddeaddeaddeadde");
        Assert.assertTrue(RoteHeapPatches.validInstruction(true, mov, mov.length, 0, 2, 8));
        Assert.assertFalse(RoteHeapPatches.validInstruction(true, mov, mov.length, 0, 2, 4));
    }

    @Test
    public void requiresCompleteAArch64MovesIntoOneRegister() {
        var code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        code.putInt(0x529bd5a3).putInt(0x72bbd5a3);
        Assert.assertTrue(RoteHeapPatches.validInstruction(false, code.array(), 8, 0, 0, 4));
        Assert.assertFalse(RoteHeapPatches.validInstruction(false, code.array(), 7, 0, 0, 4));
        code.clear();
        code.putInt(0xd29bd5a3).putInt(0xf2bbd5a3).putInt(0xf2dbd5a3).putInt(0xf2fbd5a3);
        Assert.assertTrue(RoteHeapPatches.validInstruction(false, code.array(), 16, 0, 0, 8));
        code.putInt(8, 0xf2dbd5a4);
        Assert.assertFalse(RoteHeapPatches.validInstruction(false, code.array(), 16, 0, 0, 8));
    }

    @Test
    public void foldedMonitorCompareRequiresExactFieldAndRegisters() {
        byte[] code = HexFormat.of().parseHex("4d3bbe10000000");
        Assert.assertTrue(RoteHeapPatches.validThreadCompare(code, code.length, 0, 14, 15, 16));
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, 0, 14, 15, 24));
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, 0, 14, 7, 16));
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, 0, 6, 15, 16));
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, 0, 14, 15, -1));
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, Integer.MAX_VALUE, 14, 15, 16));
        code[1] = (byte) 0x89;
        Assert.assertFalse(RoteHeapPatches.validThreadCompare(code, code.length, 0, 14, 15, 16));
    }

    @Test
    public void scaledHeapLoadChecksElementTypeAndDataOffset() {
        byte[] code = HexFormat.of().parseHex("418b84be08000000");
        Assert.assertTrue(RoteHeapPatches.validArrayLoad(code, code.length, 0, 14, JavaKind.Int, 4, 8));
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(code, code.length, 0, 14, JavaKind.Long, 8, 8));
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(code, code.length, 0, 14, JavaKind.Int, 4, 16));
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(code, code.length, 0, 14, JavaKind.Object, 4, 8));
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(code, code.length - 1, 0, 14, JavaKind.Int, 4, 8));
        code[3] = (byte) 0xa6; // no index
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(code, code.length, 0, 14, JavaKind.Int, 4, 8));
        byte[] bytes = HexFormat.of().parseHex("410fbe843e08000000");
        Assert.assertTrue(RoteHeapPatches.validArrayLoad(bytes, bytes.length, 0, 14, JavaKind.Byte, 1, 8));
        Assert.assertFalse(RoteHeapPatches.validArrayLoad(bytes, bytes.length, 0, 14, JavaKind.Boolean, 1, 8));
    }
}
