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

public class RoteAccessRecipeTest {
    private static String recipe(boolean isStatic, String descriptor, int... code) {
        byte[] bytes = new byte[code.length];
        for (int i = 0; i < code.length; i++) {
            bytes[i] = (byte) code[i];
        }
        return RoteAccessRecipe.encode(bytes, descriptor, isStatic);
    }

    @Test
    public void bindsLiveParameterSlots() {
        Assert.assertEquals("Return:0", recipe(false, "()Ljava/lang/Object;", Bytecodes.ALOAD_0, Bytecodes.ARETURN));
        Assert.assertEquals("Return:4", recipe(true, "(DJ[I)[I", Bytecodes.ALOAD, 4, Bytecodes.ARETURN));
        Assert.assertEquals("Return:2", recipe(true, "(JI)I", Bytecodes.ILOAD_2, Bytecodes.IRETURN));
        Assert.assertEquals("Return:void", recipe(true, "(Ljava/lang/String;)V", Bytecodes.RETURN));
        Assert.assertNull(recipe(true, "(DJ[I)[I", Bytecodes.ALOAD, 3, Bytecodes.ARETURN));
        Assert.assertNull(recipe(true, "(I)J", Bytecodes.ILOAD_0, Bytecodes.LRETURN));
        Assert.assertNull(recipe(true, "(I)V", Bytecodes.ILOAD_0, Bytecodes.RETURN));
        Assert.assertNull(recipe(false, "()I", Bytecodes.ILOAD, Bytecodes.IRETURN));
    }

    @Test
    public void capturesDirectReceiverFieldGraphs() {
        Assert.assertEquals("LoadField:0@1;Return:field", recipe(false, "()Z", Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 255, 1, Bytecodes.IRETURN));
        Assert.assertEquals("StoreField:0@2:1;Return:void", recipe(false, "(J)V", Bytecodes.ALOAD_0, Bytecodes.LLOAD_1, Bytecodes.PUTFIELD, 0, 42, Bytecodes.RETURN));
        Assert.assertEquals("StoreField:0@2:1;Return:0", recipe(false, "([I)LHolder;", Bytecodes.ALOAD_0, Bytecodes.ALOAD_1, Bytecodes.PUTFIELD, 0, 8, Bytecodes.ALOAD_0, Bytecodes.ARETURN));
        Assert.assertEquals("StoreField:0@3:5;Return:5", recipe(false, "(JJI)I", Bytecodes.ALOAD_0, Bytecodes.ILOAD, 5, Bytecodes.PUTFIELD, 0, 8, Bytecodes.ILOAD, 5, Bytecodes.IRETURN));
    }

    @Test
    public void bindsRewrittenFieldOperandsByPosition() {
        String packaged = recipe(false, "()I", Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, 7, Bytecodes.IRETURN);
        var live = RoteAccessRecipe.inspect(new byte[]{Bytecodes.ALOAD_0, (byte) Bytecodes.GETFIELD, 0, 0, (byte) Bytecodes.IRETURN}, "()I", false);
        Assert.assertEquals(0, live.index());
        Assert.assertEquals(packaged, live.encode());
    }

    @Test
    public void rejectsNullableReceiversAndExtraEffects() {
        Assert.assertNull(recipe(true, "(LHolder;)I", Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, 8, Bytecodes.IRETURN));
        Assert.assertNull(recipe(false, "(LHolder;)I", Bytecodes.ALOAD_1, Bytecodes.GETFIELD, 0, 8, Bytecodes.IRETURN));
        Assert.assertNull(recipe(false, "()I", Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, 0, Bytecodes.IRETURN));
        Assert.assertNull(recipe(false, "()I", Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, 1, Bytecodes.GETFIELD, 0, 8, Bytecodes.IRETURN));
        Assert.assertNull(recipe(false, "()I", Bytecodes.ALOAD_0, Bytecodes.INVOKEVIRTUAL, 0, 1, Bytecodes.IRETURN));
        Assert.assertNull(recipe(false, "()V", Bytecodes.ALOAD_0, Bytecodes.ILOAD_1, Bytecodes.PUTFIELD, 0, 8, Bytecodes.RETURN));
        Assert.assertNull(recipe(false, "(I)V", Bytecodes.ALOAD_0, Bytecodes.ILOAD_1, Bytecodes.PUTFIELD, 8, Bytecodes.RETURN));
    }
}
