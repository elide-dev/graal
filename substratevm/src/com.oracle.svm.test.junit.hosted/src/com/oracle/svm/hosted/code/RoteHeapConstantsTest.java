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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

import org.junit.Assert;
import org.junit.Test;

import jdk.vm.ci.meta.JavaConstant;

public class RoteHeapConstantsTest {
    private static byte[] encode(JavaConstant value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            Assert.assertTrue(RoteHeapConstants.writePrimitive(out, value));
        }
        return bytes.toByteArray();
    }

    @Test
    public void primitiveContentsIncludeStorageKindAndRawBits() throws IOException {
        Assert.assertFalse(Arrays.equals(encode(JavaConstant.forInt(1)), encode(JavaConstant.forLong(1))));
        Assert.assertFalse(Arrays.equals(encode(JavaConstant.forFloat(0)), encode(JavaConstant.forFloat(-0.0f))));
        Assert.assertFalse(Arrays.equals(encode(JavaConstant.forDouble(Double.longBitsToDouble(0x7ff8000000000001L))),
                        encode(JavaConstant.forDouble(Double.longBitsToDouble(0x7ff8000000000002L)))));
    }

    @Test
    public void rejectsUnreadableAndReferenceValues() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            Assert.assertFalse(RoteHeapConstants.writePrimitive(out, null));
            Assert.assertFalse(RoteHeapConstants.writePrimitive(out, JavaConstant.NULL_POINTER));
            Assert.assertFalse(RoteHeapConstants.writePrimitive(out, JavaConstant.ILLEGAL));
        }
        Assert.assertEquals(0, bytes.size());
    }
}
