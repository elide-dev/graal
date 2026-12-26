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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.graal.pointsto.flow.AnalysisParsedGraph;
import com.oracle.svm.core.meta.CompressedNullConstant;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.core.common.LIRKind;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.code.StackSlot;
import jdk.vm.ci.code.VirtualObject;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaValue;
import jdk.vm.ci.meta.Value;

public class RoteFrameValuesTest {
    private static final Architecture ARCH = AnalysisParsedGraph.HOST_ARCHITECTURE;

    private static Register register(JavaKind kind) {
        return ARCH.getAvailableValueRegisters().stream().filter(reg -> ARCH.canStoreValue(reg.getRegisterCategory(), ARCH.getPlatformKind(kind))).findFirst().orElseThrow();
    }

    private static byte[] encode(JavaKind[] kinds, JavaValue... values) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            return RoteFrameValues.writeValues(out, ARCH, values, kinds) ? bytes.toByteArray() : null;
        }
    }

    private static void decode(byte[] encoded, JavaKind[] kinds, JavaValue[] values) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            RoteFrameValues.readValues(in, ARCH, values, kinds);
            Assert.assertEquals(0, in.available());
        }
    }

    private static void check(JavaKind[] kinds, JavaValue... values) throws IOException {
        byte[] encoded = encode(kinds, values);
        Assert.assertNotNull(encoded);
        JavaValue[] decoded = new JavaValue[values.length];
        JavaKind[] decodedKinds = new JavaKind[kinds.length];
        decode(encoded, decodedKinds, decoded);
        Assert.assertArrayEquals(kinds, decodedKinds);
        Assert.assertArrayEquals(values, decoded);
        Assert.assertArrayEquals(encoded, encode(decodedKinds, decoded));
    }

    @Test
    public void roundTripStackAndRegisterRepresentations() throws IOException {
        var word = ARCH.getWordKind();
        var single = ARCH.getPlatformKind(JavaKind.Float);
        var compressed = LIRKind.compressedReference(ARCH.getPlatformKind(JavaKind.Int));
        var cpu = register(JavaKind.Long);
        check(new JavaKind[]{JavaKind.Object, JavaKind.Object, JavaKind.Object, JavaKind.Long, JavaKind.Illegal, JavaKind.Float},
                        StackSlot.get(LIRKind.reference(word), -16, true), StackSlot.get(compressed, 8, false), cpu.asValue(compressed),
                        cpu.asValue(LIRKind.value(word)), Value.ILLEGAL, register(JavaKind.Float).asValue(LIRKind.value(single)));
    }

    @Test
    public void roundTripConstantsAndDeadSlots() throws IOException {
        check(new JavaKind[]{JavaKind.Illegal, JavaKind.Long, JavaKind.Illegal, JavaKind.Object, JavaKind.Object, JavaKind.Double, JavaKind.Illegal, JavaKind.Int},
                        Value.ILLEGAL, JavaConstant.forLong(Long.MIN_VALUE), Value.ILLEGAL, JavaConstant.NULL_POINTER, CompressedNullConstant.COMPRESSED_NULL,
                        JavaConstant.forDouble(-0.0), Value.ILLEGAL, JavaConstant.forInt(-111));
    }

    @Test
    public void checksRelativeOffsetsInCallersAndVirtualValues() throws IOException, NoSuchMethodException {
        var method = GuestAccess.get().getProviders().getMetaAccess().lookupJavaMethod(Object.class.getMethod("hashCode"));
        var kind = LIRKind.value(ARCH.getPlatformKind(JavaKind.Int));
        var kinds = new JavaKind[]{JavaKind.Int};
        var caller = new BytecodeFrame(null, method, 0, false, false, new JavaValue[]{StackSlot.get(kind, -32, true)}, kinds, 1, 0, 0);
        var frame = new BytecodeFrame(caller, method, 0, false, false, new JavaValue[]{StackSlot.get(kind, 8, true)}, kinds, 1, 0, 0);
        RoteFrameValues.validateOffsets(frame, null, 32);
        Assert.assertThrows(IOException.class, () -> RoteFrameValues.validateOffsets(frame, null, 16));

        var object = VirtualObject.get(null, 0);
        var objects = new VirtualObject[]{object};
        object.setValues(new JavaValue[]{StackSlot.get(kind, -48, true)}, kinds);
        Assert.assertThrows(IOException.class, () -> RoteFrameValues.validateOffsets(frame, objects, 32));
        RoteFrameValues.validateOffsets(frame, objects, 48);
        object.setValues(new JavaValue[]{StackSlot.get(kind, 8, true)}, kinds);
        Assert.assertThrows(IOException.class, () -> RoteFrameValues.validateOffsets(null, objects, 0));
        object.setValues(new JavaValue[]{StackSlot.get(kind, 8, false)}, kinds);
        RoteFrameValues.validateOffsets(null, objects, 0);
    }

    @Test
    public void rejectsUnsafeValuesAndBrokenWideSlots() throws IOException {
        var word = ARCH.getWordKind();
        var base = register(JavaKind.Long).asValue(LIRKind.reference(word));
        JavaKind[] kinds = {JavaKind.Object};
        Assert.assertNull(encode(kinds, StackSlot.get(LIRKind.derivedReference(word, base, false), 8, false)));
        Assert.assertNull(encode(kinds, StackSlot.get(LIRKind.unknownReference(word), 8, false)));
        Assert.assertNull(encode(kinds, StackSlot.get(LIRKind.value(word), 8, false)));
        Assert.assertNull(encode(kinds, JavaConstant.forInt(0)));
        Assert.assertNull(encode(new JavaKind[]{JavaKind.Long}, JavaConstant.forLong(0)));
        Assert.assertNull(encode(new JavaKind[]{JavaKind.Long, JavaKind.Int}, JavaConstant.forLong(0), JavaConstant.forInt(0)));
    }

    @Test
    public void rejectsMismatchedSlotsAndNoncanonicalScalars() throws IOException {
        Assert.assertNull(encode(new JavaKind[0], Value.ILLEGAL));
        var slot = StackSlot.get(LIRKind.value(ARCH.getPlatformKind(JavaKind.Int)), 8, false);
        var bytes = encode(new JavaKind[]{JavaKind.Int}, slot);
        Assert.assertNotNull(bytes);
        Assert.assertThrows(IOException.class, () -> decode(bytes, new JavaKind[0], new JavaValue[1]));
        // The scalar tag for an integer stack location must be a canonical platform width.
        bytes[2] = (byte) JavaKind.Char.ordinal();
        Assert.assertThrows(IOException.class, () -> decode(bytes, new JavaKind[1], new JavaValue[1]));
    }

    @Test
    public void rejectsSymbolicReferenceWithoutLiveBindings() {
        // An object tag with slot zero is invalid without a dictionary, even on an object slot.
        byte[] encoded = {(byte) JavaKind.Object.ordinal(), 7, 0};
        Assert.assertThrows(IOException.class, () -> decode(encoded, new JavaKind[1], new JavaValue[1]));
        encoded[0] = (byte) JavaKind.Int.ordinal();
        Assert.assertThrows(IOException.class, () -> decode(encoded, new JavaKind[1], new JavaValue[1]));
    }

    @Test
    public void rejectsTruncationAndRegisterMismatch() throws IOException {
        var cpu = register(JavaKind.Long);
        var bytes = encode(new JavaKind[]{JavaKind.Object}, cpu.asValue(LIRKind.reference(ARCH.getWordKind())));
        Assert.assertNotNull(bytes);
        var shortInput = Arrays.copyOf(bytes, bytes.length - 1);
        Assert.assertThrows(IOException.class, () -> decode(shortInput, new JavaKind[1], new JavaValue[1]));
        bytes[bytes.length - 1] ^= 1;
        Assert.assertThrows(IOException.class, () -> decode(bytes, new JavaKind[1], new JavaValue[1]));
    }
}
