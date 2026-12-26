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

import java.util.Arrays;
import java.util.List;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.meta.SubstrateMethodRefStamp;

import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.GraphState;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StartNode;
import jdk.vm.ci.meta.Assumptions;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

public class CompilationGraphFingerprintTest {
    private static NodeClassMap dictionary() {
        var classes = new NodeClassMap();
        classes.getId(StartNode.TYPE);
        classes.getId(ReturnNode.TYPE);
        return classes;
    }

    private static EncodedGraph graph(Object... objects) {
        return new EncodedGraph(new byte[]{1, 2}, 1, objects, dictionary(), null, null, false, false);
    }

    private static byte[] digest(EncodedGraph graph) {
        return CompilationGraphFingerprint.digest(null, GraphState.defaultGraphState(), graph);
    }

    private static void different(EncodedGraph before, EncodedGraph after) {
        byte[] left = digest(before);
        byte[] right = digest(after);
        Assert.assertNotNull(left);
        Assert.assertNotNull(right);
        Assert.assertFalse(Arrays.equals(left, right));
    }

    @Test
    public void methodReferenceStampsBindNullabilityAndRepresentation() {
        different(graph(SubstrateMethodRefStamp.pointerNonNull()), graph(SubstrateMethodRefStamp.pointerAlwaysNull()));
        different(graph(SubstrateMethodRefStamp.pointerNonNull()), graph(SubstrateMethodRefStamp.offsetNonNull()));
    }

    @Test
    public void deterministicAcrossDistinctDictionaries() {
        var first = graph(JavaConstant.forInt(42), IntegerStamp.create(32, 1, 7), BranchProbabilityData.injected(0.25));
        var second = graph(JavaConstant.forInt(42), IntegerStamp.create(32, 1, 7), BranchProbabilityData.injected(0.25));
        Assert.assertEquals(32, digest(first).length);
        Assert.assertArrayEquals(digest(first), digest(second));
    }

    @Test
    public void bindsGraphBytesAndMetadata() {
        var original = graph();
        var reverse = new NodeClassMap();
        reverse.getId(ReturnNode.TYPE);
        reverse.getId(StartNode.TYPE);
        different(original, new EncodedGraph(new byte[]{1, 2}, 1, new Object[0], reverse, null, null, false, false));
        different(original, new EncodedGraph(new byte[]{2, 1}, 1, new Object[0], dictionary(), null, null, false, false));
        different(original, new EncodedGraph(new byte[]{1, 2}, 0, new Object[0], dictionary(), null, null, false, false));
        different(original, new EncodedGraph(new byte[]{1, 2}, 1, new Object[0], dictionary(), null, null, false, true));
        different(original, new EncodedGraph(new byte[]{1, 2}, 1, new Object[0], dictionary(), null, List.of(), false, false));
    }

    @Test
    public void bindsEveryTableSlotAndRawPrimitiveBitPattern() {
        different(graph(null, JavaKind.Int), graph(JavaKind.Int, null));
        different(graph(JavaConstant.forInt(1)), graph(JavaConstant.forLong(1)));
        different(graph(JavaConstant.forDouble(-0.0)), graph(JavaConstant.forDouble(0.0)));
        different(graph(StampPair.createSingle(IntegerStamp.create(32, 1, 7))), graph(StampPair.createSingle(IntegerStamp.create(32, 1, 8))));
        different(graph(BranchProbabilityData.injected(0.5)), graph(BranchProbabilityData.profiled(0.5)));
        different(graph(NamedLocationIdentity.INT_ARRAY_LOCATION), graph(NamedLocationIdentity.LONG_ARRAY_LOCATION));
        different(graph(new int[]{1, 2}), graph(new int[]{2, 1}));
    }

    @Test
    public void unsupportedBindingsAndSpeculativeGraphsAreMisses() {
        Assert.assertNull(digest(graph(new Object())));
        Assert.assertNull(digest(graph(JavaConstant.forInt(1), new Object())));
        Assert.assertNull(digest(new EncodedGraph(new byte[]{1, 2}, 1, new Object[0], dictionary(), new Assumptions(), null, false, false)));
        Assert.assertNull(digest(new EncodedGraph(new byte[]{1, 2}, 1, new Object[0], dictionary(), null, null, true, false)));
    }
}
