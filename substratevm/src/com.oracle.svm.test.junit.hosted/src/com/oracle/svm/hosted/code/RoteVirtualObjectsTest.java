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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.graal.pointsto.flow.AnalysisParsedGraph;
import com.oracle.svm.hosted.meta.HostedField;

import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.GraphState;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.virtual.CommitAllocationNode;
import jdk.graal.compiler.nodes.virtual.VirtualInstanceNode;
import jdk.vm.ci.code.VirtualObject;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaValue;

public class RoteVirtualObjectsTest {
    private static byte[] digest(Object data) {
        var dictionary = new NodeClassMap();
        dictionary.getId(VirtualInstanceNode.TYPE);
        dictionary.getId(CommitAllocationNode.TYPE);
        var graph = new EncodedGraph(new byte[]{1, 2}, 1, new Object[]{data}, dictionary, null, null, false, false);
        return CompilationGraphFingerprint.digest(null, GraphState.defaultGraphState(), graph);
    }

    @Test
    public void bindsLockFreeCommitDataByKindAndCount() {
        byte[] indexes = digest(new ArrayList<>(List.of(0, 0)));
        byte[] flags = digest(new ArrayList<>(List.of(false, false)));
        byte[] fewer = digest(new ArrayList<>(List.of(false)));
        Assert.assertNotNull(indexes);
        Assert.assertNotNull(flags);
        Assert.assertNotNull(fewer);
        Assert.assertFalse(Arrays.equals(indexes, flags));
        Assert.assertFalse(Arrays.equals(flags, fewer));
        Assert.assertArrayEquals(flags, digest(new ArrayList<>(List.of(false, false))));
    }

    @Test
    public void refusesLocksAndPendingVirtualizationAssertions() {
        Assert.assertNull(digest(new ArrayList<>(List.of(0, 1))));
        Assert.assertNull(digest(new ArrayList<>(List.of(true))));
        Assert.assertNull(digest(new ArrayList<>(List.of(0, false))));
        Assert.assertNull(digest(new ArrayList<>()));
        Assert.assertNull(digest(List.of(false)));
    }

    @Test
    public void refusesUnboundFieldSlots() {
        Assert.assertNotNull(digest(HostedField.EMPTY_ARRAY));
        Assert.assertNull(digest(new HostedField[]{null}));
        Assert.assertNull(digest(new Object[0]));
    }

    @Test
    public void rebindsAliasesAndKeepsWideFieldsInOneSlot() throws IOException {
        var arch = AnalysisParsedGraph.HOST_ARCHITECTURE;
        // The slot codec takes already bound objects. Only id and identity are needed here.
        var original = VirtualObject.get(null, 0);
        var rebound = VirtualObject.get(null, 0);
        var values = new JavaValue[]{original, JavaConstant.forLong(-123), original};
        var kinds = new JavaKind[]{JavaKind.Object, JavaKind.Long, JavaKind.Object};
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            Assert.assertTrue(RoteFrameValues.writeValues(out, arch, values, kinds, new VirtualObject[]{original}, false));
        }
        var result = new JavaValue[3];
        var slots = new JavaKind[3];
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            RoteFrameValues.readValues(in, arch, result, slots, new VirtualObject[]{rebound}, false);
            Assert.assertEquals(0, in.available());
        }
        Assert.assertSame(rebound, result[0]);
        Assert.assertEquals(values[1], result[1]);
        Assert.assertSame(result[0], result[2]);
        Assert.assertArrayEquals(kinds, slots);
    }

    @Test
    public void rejectsStaleVirtualReferencesAndUnknownLayouts() throws IOException {
        var arch = AnalysisParsedGraph.HOST_ARCHITECTURE;
        var object = VirtualObject.get(null, 0);
        var bound = new VirtualObject[]{object};
        var kinds = new JavaKind[]{JavaKind.Object};
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            Assert.assertTrue(RoteFrameValues.writeValues(out, arch, bound, kinds, bound, true));
            Assert.assertFalse(RoteFrameValues.writeValues(out, arch, bound, kinds, new VirtualObject[]{VirtualObject.get(null, 0)}, true));
        }
        var stale = bytes.toByteArray();
        stale[2] = 1;
        try (var in = new DataInputStream(new ByteArrayInputStream(stale))) {
            Assert.assertThrows(IOException.class, () -> RoteFrameValues.readValues(in, arch, new JavaValue[1], new JavaKind[1], bound, true));
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(new byte[]{1, 0, 0, 0, 0}))) {
            Assert.assertThrows(IOException.class, () -> RoteVirtualObjects.read(in, List.of()));
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(new byte[]{65}))) {
            Assert.assertThrows(IOException.class, () -> RoteVirtualObjects.read(in, List.of()));
        }
    }
}
