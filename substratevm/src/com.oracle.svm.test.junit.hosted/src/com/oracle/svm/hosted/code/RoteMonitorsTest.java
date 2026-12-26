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
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.core.common.LIRKind;
import jdk.graal.compiler.nodes.java.MonitorIdNode;
import jdk.vm.ci.code.Architecture;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.StackLockValue;
import jdk.vm.ci.code.StackSlot;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaValue;
import jdk.vm.ci.meta.Value;

public class RoteMonitorsTest {
    private static final Architecture ARCH = AnalysisParsedGraph.HOST_ARCHITECTURE;

    @Test
    public void requiresOrdinaryMonitorIdentities() {
        var monitors = new RoteMonitors();
        Assert.assertTrue(monitors.accept(new MonitorIdNode(0, 1)));
        Assert.assertTrue(monitors.accept(new MonitorIdNode(1, 4)));
        Assert.assertFalse(monitors.accept(new MonitorIdNode(-1, 5)));
        Assert.assertFalse(monitors.accept(new MonitorIdNode(2, 6, true)));
        var eliminated = new MonitorIdNode(2, 7);
        eliminated.setEliminated();
        Assert.assertFalse(monitors.accept(eliminated));
        Assert.assertEquals(2, monitors.maxLocks());
    }

    private static byte[] encode(int count, int max, JavaValue... values) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            return RoteFrameValues.writeLocks(out, ARCH, values, count, max) ? buffer.toByteArray() : null;
        }
    }

    private static JavaValue[] decode(byte[] bytes, int max, JavaValue... values) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            var result = RoteFrameValues.readLocks(in, ARCH, values, max);
            Assert.assertEquals(0, in.available());
            return result;
        }
    }

    @Test
    public void roundTripsMaterializedLocksAfterOrdinarySlots() throws IOException, NoSuchMethodException {
        var compressed = LIRKind.compressedReference(ARCH.getPlatformKind(JavaKind.Int));
        var register = ARCH.getAvailableValueRegisters().stream().filter(reg -> ARCH.canStoreValue(reg.getRegisterCategory(), ARCH.getWordKind())).findFirst().orElseThrow();
        var local = JavaConstant.forInt(2);
        var first = new StackLockValue(StackSlot.get(compressed, -32, true), Value.ILLEGAL, false);
        var second = new StackLockValue(register.asValue(LIRKind.reference(ARCH.getWordKind())), Value.ILLEGAL, false);
        var encoded = encode(2, 2, local, first, second);
        Assert.assertNotNull(encoded);
        var decoded = decode(encoded, 2, local);
        Assert.assertEquals(local, decoded[0]);
        Assert.assertEquals(first.getOwner(), ((StackLockValue) decoded[1]).getOwner());
        Assert.assertEquals(second.getOwner(), ((StackLockValue) decoded[2]).getOwner());
        Assert.assertArrayEquals(encoded, encode(2, 2, decoded));
        var method = GuestAccess.get().getProviders().getMetaAccess().lookupJavaMethod(Object.class.getMethod("hashCode"));
        var frame = new BytecodeFrame(null, method, 0, false, false, decoded, new JavaKind[]{JavaKind.Int}, 1, 0, 2);
        RoteFrameValues.validateOffsets(frame, null, 32);
        Assert.assertThrows(IOException.class, () -> RoteFrameValues.validateOffsets(frame, null, 24));
        Assert.assertThrows(IOException.class, () -> decode(encoded, 1));
        Assert.assertThrows(IOException.class, () -> decode(Arrays.copyOf(encoded, encoded.length - 1), 2));
    }

    @Test
    public void nestedLocksShareOneGraphLimit() throws IOException, NoSuchMethodException {
        var method = GuestAccess.get().getProviders().getMetaAccess().lookupJavaMethod(Object.class.getMethod("hashCode"));
        var lock = new StackLockValue(StackSlot.get(LIRKind.reference(ARCH.getWordKind()), -16, true), Value.ILLEGAL, false);
        var outer = new BytecodeFrame(null, method, 0, false, false, new JavaValue[]{lock}, new JavaKind[0], 0, 0, 1);
        int budget = RoteFrameValues.remainingLocks(outer, 2);
        var nested = encode(1, budget, lock);
        Assert.assertNotNull(nested);
        var inner = new BytecodeFrame(outer, method, 0, false, false, decode(nested, budget), new JavaKind[0], 0, 0, 1);
        int exhausted = RoteFrameValues.remainingLocks(inner, 2);
        Assert.assertEquals(0, exhausted);
        Assert.assertArrayEquals(new JavaValue[0], decode(encode(0, exhausted), exhausted));
        Assert.assertNull(encode(1, exhausted, lock));
        Assert.assertThrows(IOException.class, () -> decode(nested, exhausted));
    }

    @Test
    public void rejectsUnsupportedOwnersAndBadCounts() throws IOException {
        var owner = StackSlot.get(LIRKind.reference(ARCH.getWordKind()), -8, true);
        var scalar = StackSlot.get(LIRKind.value(ARCH.getWordKind()), -8, true);
        Assert.assertNull(encode(1, 1, new StackLockValue(owner, Value.ILLEGAL, true)));
        Assert.assertNull(encode(1, 1, new StackLockValue(owner, scalar, false)));
        Assert.assertNull(encode(1, 1, new StackLockValue(JavaConstant.NULL_POINTER, Value.ILLEGAL, false)));
        Assert.assertNull(encode(1, 1, new StackLockValue(scalar, Value.ILLEGAL, false)));
        Assert.assertNull(encode(1, 1, owner));
        Assert.assertNull(encode(1, 0, new StackLockValue(owner, Value.ILLEGAL, false)));
        Assert.assertNull(encode(1, 1));
        Assert.assertThrows(IOException.class, () -> decode(new byte[]{1, (byte) JavaKind.Illegal.ordinal()}, 1));
        Assert.assertThrows(IOException.class, () -> decode(new byte[]{1}, 0));
        Assert.assertArrayEquals(new JavaValue[]{owner}, decode(encode(0, 0, owner), 0, owner));
    }
}
