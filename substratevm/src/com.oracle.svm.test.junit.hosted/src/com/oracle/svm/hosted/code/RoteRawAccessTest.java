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
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;

import org.graalvm.word.LocationIdentity;
import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.extended.RawLoadNode;
import jdk.vm.ci.meta.JavaKind;

public class RoteRawAccessTest {
    private static RawLoadNode load(JavaKind kind, long offset, LocationIdentity identity, MemoryOrderMode order) {
        var base = new ParameterNode(0, StampPair.createSingle(StampFactory.objectNonNull()));
        return new RawLoadNode(base, ConstantNode.forLong(offset), kind, identity, order);
    }

    private static byte[] array(RawLoadNode read, JavaKind component, int base, int scale) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            if (!RoteRawAccess.supported(read) || !RoteRawAccess.writeArray(out, read, component, base, scale)) {
                return null;
            }
        }
        return bytes.toByteArray();
    }

    @Test
    public void requiresHeapRelativeAddressAndHostedType() throws IOException {
        var nullable = new ParameterNode(0, StampPair.createSingle(StampFactory.object()));
        var base = new ParameterNode(0, StampPair.createSingle(StampFactory.objectNonNull()));
        var offset = ConstantNode.forLong(32);
        Assert.assertFalse(RoteRawAccess.supported(new RawLoadNode(nullable, offset, JavaKind.Int, LocationIdentity.any())));
        Assert.assertFalse(RoteRawAccess.supported(new RawLoadNode(ConstantNode.forLong(0), offset, JavaKind.Int, NamedLocationIdentity.OFF_HEAP_LOCATION)));
        Assert.assertFalse(RoteRawAccess.supported(new RawLoadNode(base, ConstantNode.forInt(32), JavaKind.Int, LocationIdentity.any())));
        Assert.assertFalse(RoteRawAccess.supported(new RawLoadNode(base, offset, JavaKind.Int, NamedLocationIdentity.ARRAY_LENGTH_LOCATION)));
        try (var out = new DataOutputStream(new ByteArrayOutputStream())) {
            Assert.assertFalse(RoteRawAccess.write(out, List.of(new RawLoadNode(base, offset, JavaKind.Int, LocationIdentity.any()))));
        }
    }

    @Test
    public void validatesLoadOrdering() {
        for (var mode : List.of(MemoryOrderMode.PLAIN, MemoryOrderMode.OPAQUE, MemoryOrderMode.ACQUIRE, MemoryOrderMode.VOLATILE)) {
            Assert.assertTrue(RoteRawAccess.supported(load(JavaKind.Int, 32, LocationIdentity.any(), mode)));
        }
        Assert.assertFalse(RoteRawAccess.supported(load(JavaKind.Int, 32, LocationIdentity.any(), MemoryOrderMode.RELEASE)));
        Assert.assertFalse(RoteRawAccess.supported(load(JavaKind.Int, 32, LocationIdentity.any(), MemoryOrderMode.RELEASE_ACQUIRE)));
    }

    @Test
    public void bindsLayoutAndAllowsWiderPrimitiveReads() throws IOException {
        var read = load(JavaKind.Long, 32, LocationIdentity.any(), MemoryOrderMode.PLAIN);
        byte[] ordinary = array(read, JavaKind.Byte, 16, 1);
        Assert.assertNotNull(ordinary);
        Assert.assertArrayEquals(ordinary, array(read, JavaKind.Byte, 16, 1));
        Assert.assertFalse(Arrays.equals(ordinary, array(read, JavaKind.Byte, 24, 1)));
        Assert.assertFalse(Arrays.equals(ordinary, array(read, JavaKind.Byte, 16, 2)));
        Assert.assertFalse(Arrays.equals(ordinary, array(read, JavaKind.Boolean, 16, 1)));
        Assert.assertNotNull(array(load(JavaKind.Int, 17, NamedLocationIdentity.BYTE_ARRAY_LOCATION, MemoryOrderMode.PLAIN), JavaKind.Byte, 16, 1));
        Assert.assertNull(array(load(JavaKind.Int, 32, NamedLocationIdentity.INT_ARRAY_LOCATION, MemoryOrderMode.PLAIN), JavaKind.Byte, 16, 1));
        Assert.assertNull(array(load(JavaKind.Int, 32, NamedLocationIdentity.OFF_HEAP_LOCATION, MemoryOrderMode.PLAIN), JavaKind.Int, 16, 4));
    }

    @Test
    public void refusesReferenceReinterpretationAndHeaderReads() throws IOException {
        var objects = load(JavaKind.Object, 20, LocationIdentity.any(), MemoryOrderMode.VOLATILE);
        Assert.assertNotNull(array(objects, JavaKind.Object, 16, 4));
        Assert.assertNull(array(objects, JavaKind.Object, 16, 8));
        Assert.assertNull(array(objects, JavaKind.Object, 24, 4));
        Assert.assertNull(array(objects, JavaKind.Int, 16, 4));
        Assert.assertNull(array(load(JavaKind.Int, 20, LocationIdentity.any(), MemoryOrderMode.PLAIN), JavaKind.Object, 16, 4));
        Assert.assertNull(array(load(JavaKind.Int, -1, LocationIdentity.any(), MemoryOrderMode.PLAIN), JavaKind.Int, 16, 4));
    }

    @Test
    public void acceptsOnlyTrufflesFinalInstanceDisplacements() {
        String owner = "com.oracle.truffle.api.dsl.InlineSupport$UnsafeField";
        Assert.assertTrue(RoteRawAccess.isTruffleOffset(owner, "offset", JavaKind.Long, Modifier.FINAL));
        Assert.assertTrue(RoteRawAccess.isTruffleOffset("com.oracle.truffle.api.nodes.NodeClassImpl$NodeFieldData", "offset", JavaKind.Long, Modifier.FINAL));
        Assert.assertFalse(RoteRawAccess.isTruffleOffset("example.UnsafeField", "offset", JavaKind.Long, Modifier.FINAL));
        Assert.assertFalse(RoteRawAccess.isTruffleOffset(owner, "address", JavaKind.Long, Modifier.FINAL));
        Assert.assertFalse(RoteRawAccess.isTruffleOffset(owner, "offset", JavaKind.Int, Modifier.FINAL));
        Assert.assertFalse(RoteRawAccess.isTruffleOffset(owner, "offset", JavaKind.Long, 0));
        Assert.assertFalse(RoteRawAccess.isTruffleOffset(owner, "offset", JavaKind.Long, Modifier.FINAL | Modifier.STATIC));
    }
}
