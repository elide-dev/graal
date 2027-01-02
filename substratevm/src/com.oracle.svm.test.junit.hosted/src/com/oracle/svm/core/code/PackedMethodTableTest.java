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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.code.CodeInfoEncoder.Encoders;
import com.oracle.svm.core.code.CodeInfoEncoder.Encoders.Member;

import jdk.graal.compiler.core.common.util.FrequencyEncoder;
import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;

public class PackedMethodTableTest {
    @Test
    public void methodIdsIgnoreFrameFrequencyAndInsertionOrder() {
        FrequencyEncoder<Class<?>> classes = FrequencyEncoder.createEqualityEncoder();
        classes.addObject(null);
        classes.addObject(Object.class);
        classes.addObject(String.class);
        classes.encodeAll(new Class<?>[3], (a, b) -> a == b ? 0 : a == String.class ? -1 : 1);

        Member first = new Member(null, String.class, "z", "()V", 0);
        Member second = new Member(null, Object.class, "a", "()V", 0);
        Member overloaded = new Member(null, Object.class, "a", "(I)V", 0);
        Member last = new Member(null, Object.class, "a", "(I)V", 1);
        Member[] expected = {null, first, second, overloaded, last};
        for (boolean reverse : new boolean[]{false, true}) {
            FrequencyEncoder<Member> methods = FrequencyEncoder.createEqualityEncoder();
            for (int i = 0; i < expected.length; i++) {
                methods.addObject(expected[reverse ? expected.length - i - 1 : i]);
            }
            methods.addObject(reverse ? first : last);
            Assert.assertArrayEquals(expected, methods.encodeAll(new Member[expected.length], Encoders.methodOrder(classes)));
            for (int i = 0; i < expected.length; i++) {
                Assert.assertEquals(i, methods.getIndex(expected[i]));
            }
        }
    }

    @Test
    public void fieldsAreIndependent() {
        for (int i = 0; i < Long.SIZE; i++) {
            long entry = 1L << i;
            Assert.assertEquals(entry, PackedMethodTable.pack(PackedMethodTable.classIndex(entry), PackedMethodTable.nameIndex(entry),
                            PackedMethodTable.signatureOffset(entry), PackedMethodTable.flagsIndex(entry)));
        }
        Assert.assertEquals(-1L, PackedMethodTable.pack(0x3ffff, 0x3ffff, 0xfffff, 0xff));
    }

    @Test
    public void dictionaryAndSignatureOffsetsRoundTrip() {
        Member[] methods = methods(255);
        int[] offsets = new int[methods.length + 1];
        for (int i = 1; i < methods.length; i++) {
            offsets[i] = i * 997;
        }
        offsets[methods.length - 1] = 0xfffff;
        offsets[methods.length] = 0x100000;
        UnsafeArrayTypeWriter writer = UnsafeArrayTypeWriter.create(false);
        Assert.assertTrue(encode(writer, methods, offsets));
        byte[] bytes = writer.toArray();
        Assert.assertEquals(methods.length * Long.BYTES + 256 * Short.BYTES, bytes.length);
        ByteBuffer table = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < methods.length; i++) {
            long entry = table.getLong(i * Long.BYTES);
            Assert.assertEquals(i == 0 ? 0 : 1, PackedMethodTable.classIndex(entry));
            Assert.assertEquals(i == 0 ? 0 : 1, PackedMethodTable.nameIndex(entry));
            Assert.assertEquals(offsets[i], PackedMethodTable.signatureOffset(entry));
            int flags = Short.toUnsignedInt(table.getShort(methods.length * Long.BYTES + PackedMethodTable.flagsIndex(entry) * Short.BYTES));
            Assert.assertEquals(i == 0 ? Encoders.INVALID_METHOD_MODIFIERS : methods[i].flags(), flags);
        }
    }

    @Test
    public void fallbackLeavesWriterUntouched() {
        assertFallback(methods(2), 0xffff); // Legacy entries already fit in eight bytes.
        assertFallback(methods(2), 0x100001); // A signature offset could exceed 20 bits.
        assertFallback(methods(256), 0x10000); // Plus the reserved entry.
        assertFallback(new Member[]{null, method(1)}, 0x10000); // Dictionary consumes all savings.
    }

    private static void assertFallback(Member[] methods, int signatureBytes) {
        UnsafeArrayTypeWriter writer = UnsafeArrayTypeWriter.create(false);
        int[] offsets = new int[methods.length + 1];
        offsets[methods.length] = signatureBytes;
        Assert.assertFalse(encode(writer, methods, offsets));
        Assert.assertEquals(0, writer.getBytesWritten());
    }

    private static Member method(int flags) {
        return new Member(null, Object.class, "method", "()V", flags);
    }

    private static Member[] methods(int flagCount) {
        Member[] methods = new Member[1 + flagCount * 2];
        for (int i = 1; i < methods.length; i++) {
            methods[i] = method(0xff00 | ((i - 1) % flagCount));
        }
        return methods;
    }

    private static boolean encode(UnsafeArrayTypeWriter writer, Member[] methods, int[] offsets) {
        FrequencyEncoder<Class<?>> classes = FrequencyEncoder.createEqualityEncoder();
        classes.addObject(Encoders.INVALID_CLASS);
        classes.addObject(Object.class);
        classes.encodeAll(new Class<?>[2]);
        FrequencyEncoder<String> names = FrequencyEncoder.createEqualityEncoder();
        names.addObject(Encoders.INVALID_METHOD_NAME);
        names.addObject("method");
        names.encodeAll(new String[2]);
        return PackedMethodTable.tryEncode(writer, methods, classes, names, offsets);
    }
}
