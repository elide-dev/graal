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
package com.oracle.svm.core.code;

import java.util.List;

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;

public class MethodDescriptorsTest {
    @Test
    public void splitDescriptor() {
        Assert.assertEquals(List.of("V"), MethodDescriptors.Builder.splitDescriptor("()V"));
        Assert.assertEquals(List.of("Z", "B", "C", "S", "I", "J", "F", "D", "I"), MethodDescriptors.Builder.splitDescriptor("(ZBCSIJFD)I"));
        Assert.assertEquals(List.of("[I", "[[Ljava/lang/Object;", "Ljava/lang/String;", "[[Ljava/lang/String;"),
                        MethodDescriptors.Builder.splitDescriptor("([I[[Ljava/lang/Object;Ljava/lang/String;)[[Ljava/lang/String;"));
        Assert.assertEquals(List.of("Lp/Outer$Inner;", "Lp/\u00DCn\u00EFc\u00F6d\u00E9;", "V"), MethodDescriptors.Builder.splitDescriptor("(Lp/Outer$Inner;Lp/\u00DCn\u00EFc\u00F6d\u00E9;)V"));
    }

    @Test
    public void recordsAreSharedAndRenderTheDescriptor() {
        UnsafeArrayTypeWriter records = UnsafeArrayTypeWriter.create(true);
        MethodDescriptors.Builder builder = new MethodDescriptors.Builder(records);
        String[] descriptors = {"()V", "(Ljava/lang/String;I)V", "([Ljava/lang/String;)V", "(Ljava/lang/String;I)V", "(JJ)Ljava/lang/String;"};
        int[] offsets = new int[descriptors.length];
        for (int i = 0; i < descriptors.length; i++) {
            offsets[i] = builder.add(descriptors[i]);
        }
        Assert.assertEquals(offsets[1], offsets[3]);
        /* V, Ljava/lang/String;, I, [Ljava/lang/String;, J */
        Assert.assertEquals(5, builder.getPool().size());

        byte[] bytes = records.toArray();
        List<String> symbols = List.of("V", "Ljava/lang/String;", "I", "[Ljava/lang/String;", "J");
        for (int i = 0; i < descriptors.length; i++) {
            int[] pos = {offsets[i]};
            int parameterCount = readUnsigned(bytes, pos);
            String returnType = symbols.get(readUnsigned(bytes, pos));
            StringBuilder sb = new StringBuilder("(");
            for (int p = 0; p < parameterCount; p++) {
                sb.append(symbols.get(readUnsigned(bytes, pos)));
            }
            sb.append(')').append(returnType);
            Assert.assertEquals(descriptors[i], sb.toString());
        }
    }

    private static int readUnsigned(byte[] bytes, int[] pos) {
        int result = 0;
        int shift = 0;
        int b;
        do {
            b = bytes[pos[0]++] & 0xff;
            result |= (b & 0x7f) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return result;
    }
}
