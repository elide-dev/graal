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

import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.config.ObjectLayout.IdentityHashMode;

public class RoteIdentityHashTest {
    private static byte[] encode(IdentityHashMode mode, int offset, int bits, int shift, int hashOffset, int encodingOffset) throws IOException {
        var layout = new ObjectLayout(4, 8, 4, 0, 8, 12, 16, offset, mode, bits, shift);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            if (!RoteIdentityHash.writeLayout(out, layout, hashOffset, encodingOffset)) {
                return null;
            }
        }
        return bytes.toByteArray();
    }

    @Test
    public void headerBindsOffsetAndBitPlacement() throws IOException {
        var header = encode(IdentityHashMode.OBJECT_HEADER, 4, 31, 6, -1, -1);
        Assert.assertNotNull(header);
        Assert.assertArrayEquals(header, encode(IdentityHashMode.OBJECT_HEADER, 4, 31, 6, 32, 40));
        Assert.assertFalse(Arrays.equals(header, encode(IdentityHashMode.OBJECT_HEADER, 8, 31, 6, -1, -1)));
        Assert.assertFalse(Arrays.equals(header, encode(IdentityHashMode.OBJECT_HEADER, 4, 32, 6, -1, -1)));
        Assert.assertFalse(Arrays.equals(header, encode(IdentityHashMode.OBJECT_HEADER, 4, 31, 0, -1, -1)));
    }

    @Test
    public void typeSpecificAndOptionalSlotsBindHubFields() throws IOException {
        var fixed = encode(IdentityHashMode.TYPE_SPECIFIC, 4, 32, 0, 32, -1);
        var optional = encode(IdentityHashMode.OPTIONAL, -1, 32, 0, 32, 40);
        Assert.assertNotNull(fixed);
        Assert.assertNotNull(optional);
        Assert.assertFalse(Arrays.equals(fixed, optional));
        Assert.assertFalse(Arrays.equals(fixed, encode(IdentityHashMode.OBJECT_HEADER, 4, 32, 0, 32, -1)));
        Assert.assertFalse(Arrays.equals(fixed, encode(IdentityHashMode.TYPE_SPECIFIC, 4, 32, 0, 36, -1)));
        Assert.assertFalse(Arrays.equals(optional, encode(IdentityHashMode.OPTIONAL, -1, 32, 0, 32, 44)));
        Assert.assertFalse(Arrays.equals(optional, encode(IdentityHashMode.OPTIONAL, -1, 32, 0, 36, 40)));
    }

    @Test
    public void rejectsUnavailableHubFields() throws IOException {
        Assert.assertNull(encode(IdentityHashMode.TYPE_SPECIFIC, 4, 32, 0, -1, 40));
        Assert.assertNull(encode(IdentityHashMode.OPTIONAL, -1, 32, 0, -1, 40));
        Assert.assertNull(encode(IdentityHashMode.OPTIONAL, -1, 32, 0, 32, -1));
    }
}
