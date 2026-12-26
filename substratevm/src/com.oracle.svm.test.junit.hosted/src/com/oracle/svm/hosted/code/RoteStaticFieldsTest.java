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

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.HexFormat;

import org.junit.Assert;
import org.junit.Test;

import jdk.vm.ci.meta.JavaKind;

public class RoteStaticFieldsTest {
    private static final int MODIFIERS = Modifier.STATIC | Modifier.VOLATILE;

    @Test
    public void rejectsUnknownStorageAndUnmaterializedFields() {
        Assert.assertTrue(RoteStaticFields.supported(JavaKind.Boolean, JavaKind.Boolean, MODIFIERS, 17));
        Assert.assertTrue(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, MODIFIERS, 20));
        Assert.assertTrue(RoteStaticFields.supported(JavaKind.Long, JavaKind.Long, MODIFIERS, 24));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Long, JavaKind.Long, MODIFIERS, 20));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, MODIFIERS, -1));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, MODIFIERS, 0));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Object, JavaKind.Object, MODIFIERS, 16));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Object, JavaKind.Long, MODIFIERS, 16));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, MODIFIERS | Modifier.FINAL, 16));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, Modifier.STATIC, 16));
        Assert.assertFalse(RoteStaticFields.supported(JavaKind.Int, JavaKind.Int, Modifier.VOLATILE, 16));
    }

    private static int displacement(String text, int operand, JavaKind kind, boolean read) {
        byte[] code = HexFormat.of().parseHex(text);
        return RoteStaticFields.displacementOffset(code, code.length, operand, 14, kind, 16, read, !read);
    }

    @Test
    public void bindsBooleanInstructionAndTrailingImmediate() {
        Assert.assertEquals(4, displacement("410fb68610000000", 4, JavaKind.Boolean, true));
        Assert.assertEquals(3, displacement("4180be1000000000", 3, JavaKind.Boolean, true));
        Assert.assertEquals(3, displacement("41888610000000", 3, JavaKind.Boolean, false));
        Assert.assertEquals(3, displacement("41c6861000000001", 3, JavaKind.Boolean, false));
        Assert.assertEquals(-1, displacement("41c6861000000001", 3, JavaKind.Boolean, true));
        Assert.assertEquals(-1, displacement("41c68610000000", 3, JavaKind.Boolean, false));
        Assert.assertEquals(-1, displacement("41c6861000000002", 3, JavaKind.Boolean, false));
        Assert.assertEquals(-1, displacement("41c68e1000000001", 3, JavaKind.Boolean, false));
        Assert.assertEquals(-1, displacement("4180be1000000000", 3, JavaKind.Boolean, false));
    }

    @Test
    public void bindsWordWidthBaseDirectionAndExactLocation() {
        Assert.assertEquals(3, displacement("418b8610000000", 3, JavaKind.Int, true));
        Assert.assertEquals(3, displacement("45898610000000", 3, JavaKind.Int, false));
        Assert.assertEquals(3, displacement("498b8610000000", 3, JavaKind.Long, true));
        Assert.assertEquals(3, displacement("4d898610000000", 3, JavaKind.Long, false));
        Assert.assertEquals(-1, displacement("418b8610000000", 3, JavaKind.Int, false));
        Assert.assertEquals(-1, displacement("41898610000000", 3, JavaKind.Int, true));
        Assert.assertEquals(-1, displacement("498b8610000000", 3, JavaKind.Int, true));
        Assert.assertEquals(-1, displacement("418b8610000000", 3, JavaKind.Long, true));
        Assert.assertEquals(-1, displacement("418b8614000000", 3, JavaKind.Int, true));
        Assert.assertEquals(-1, displacement("418b8710000000", 3, JavaKind.Int, true));
        Assert.assertEquals(-1, displacement("418b86100000", 3, JavaKind.Int, true));
        Assert.assertEquals(-1, displacement("418b8610000000", Integer.MAX_VALUE, JavaKind.Int, true));
    }

    @Test
    public void restoresOnlyTheLiveDisplacementAndClaimsTheImmediate() throws IOException {
        byte[] store = HexFormat.of().parseHex("9041c686000000000190");
        Assert.assertEquals(8, RoteStaticFields.rebind(store, store.length, 1, 3, 14, JavaKind.Boolean, 0x11223344, false, true));
        Assert.assertArrayEquals(HexFormat.of().parseHex("9041c686443322110190"), store);
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(store, store.length, 1, 3, 14, JavaKind.Boolean, 17, false, true));
        byte[] load = HexFormat.of().parseHex("410fb68600000000");
        Assert.assertEquals(8, RoteStaticFields.rebind(load, load.length, 0, 4, 14, JavaKind.Boolean, 31, true, false));
        Assert.assertArrayEquals(HexFormat.of().parseHex("410fb6861f000000"), load);
    }

    @Test
    public void rejectsMismatchesBeforeUpdatingTheCode() {
        byte[] code = HexFormat.of().parseHex("498b8600000000");
        var initial = code.clone();
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(code, code.length, 0, 3, 14, JavaKind.Long, -1, true, false));
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(code, code.length, 0, 3, 14, JavaKind.Long, 32, false, true));
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(code, code.length, 0, 3, 14, JavaKind.Int, 32, true, false));
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(code, code.length, 0, 4, 14, JavaKind.Long, 32, true, false));
        Assert.assertThrows(IOException.class, () -> RoteStaticFields.rebind(code, code.length, Integer.MAX_VALUE, 3, 14, JavaKind.Long, 32, true, false));
        Assert.assertArrayEquals(initial, code);
    }
}
