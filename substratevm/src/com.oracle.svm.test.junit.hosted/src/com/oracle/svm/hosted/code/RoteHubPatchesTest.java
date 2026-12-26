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

public class RoteHubPatchesTest {
    @Test
    public void requiresHeapBaseAndEmptyDisplacement() {
        byte[] code = HexFormat.of().parseHex("498d8e00000000");
        Assert.assertTrue(RoteHubPatches.validHeapLoad(code, code.length, 0, 14));
        Assert.assertFalse(RoteHubPatches.validHeapLoad(code, code.length, 0, 6));
        Assert.assertFalse(RoteHubPatches.validHeapLoad(code, code.length, 1, 14));
        code[3] = 1;
        Assert.assertFalse(RoteHubPatches.validHeapLoad(code, code.length, 0, 14));
    }

    @Test
    public void requiresAnImmediateAtTheExactOperandPosition() {
        byte[] compare = HexFormat.of().parseHex("81f8addeadde");
        Assert.assertTrue(RoteHubPatches.validInstruction(true, compare, compare.length, 0, 2, 4));
        Assert.assertFalse(RoteHubPatches.validInstruction(true, compare, compare.length, 0, 1, 4));
        Assert.assertFalse(RoteHubPatches.validInstruction(true, compare, compare.length, 0, Integer.MAX_VALUE, 4));
        Assert.assertFalse(RoteHubPatches.validInstruction(true, compare, Integer.MIN_VALUE, 0, 2, 4));
        compare[1] = 0;
        Assert.assertFalse(RoteHubPatches.validInstruction(true, compare, compare.length, 0, 2, 4));
        byte[] store = HexFormat.of().parseHex("c70424addeadde");
        Assert.assertTrue(RoteHubPatches.validInstruction(true, store, store.length, 0, 3, 4));
        store[5] = 0;
        Assert.assertFalse(RoteHubPatches.validInstruction(true, store, store.length, 0, 3, 4));
        byte[] mov = HexFormat.of().parseHex("49bbaddeaddeaddeadde");
        Assert.assertTrue(RoteHubPatches.validInstruction(true, mov, mov.length, 0, 2, 8));
        Assert.assertFalse(RoteHubPatches.validInstruction(true, mov, mov.length, 0, 2, 4));
    }

    @Test
    public void requiresCompleteAArch64MovesIntoOneRegister() {
        var code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        code.putInt(0x529bd5a3).putInt(0x72bbd5a3);
        Assert.assertTrue(RoteHubPatches.validInstruction(false, code.array(), 8, 0, 0, 4));
        Assert.assertFalse(RoteHubPatches.validInstruction(false, code.array(), 7, 0, 0, 4));
        code.clear();
        code.putInt(0xd29bd5a3).putInt(0xf2bbd5a3).putInt(0xf2dbd5a3).putInt(0xf2fbd5a3);
        Assert.assertTrue(RoteHubPatches.validInstruction(false, code.array(), 16, 0, 0, 8));
        code.putInt(8, 0xf2dbd5a4);
        Assert.assertFalse(RoteHubPatches.validInstruction(false, code.array(), 16, 0, 0, 8));
    }
}
