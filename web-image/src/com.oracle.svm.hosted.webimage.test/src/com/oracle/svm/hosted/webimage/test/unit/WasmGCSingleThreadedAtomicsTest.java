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

package com.oracle.svm.hosted.webimage.test.unit;

import org.graalvm.word.LocationIdentity;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.hosted.webimage.wasmgc.phases.WasmGCSingleThreadedAtomicsPhase;

import jdk.graal.compiler.core.common.memory.BarrierType;
import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.core.test.GraalCompilerTest;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.StructuredGraph.AllowAssumptions;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.IntegerEqualsNode;
import jdk.graal.compiler.nodes.calc.ReinterpretNode;
import jdk.graal.compiler.nodes.java.AbstractCompareAndSwapNode;
import jdk.graal.compiler.nodes.java.LogicCompareAndSwapNode;
import jdk.graal.compiler.nodes.java.ValueCompareAndSwapNode;
import jdk.graal.compiler.nodes.memory.ReadNode;
import jdk.graal.compiler.nodes.memory.WriteNode;
import jdk.graal.compiler.nodes.memory.address.OffsetAddressNode;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.test.AddExports;
import jdk.vm.ci.meta.JavaKind;

/**
 * Tests that {@link WasmGCSingleThreadedAtomicsPhase} lowers a CAS on a {@code float} or
 * {@code double} location to a compare of the raw bits.
 */
@AddExports("org.graalvm.nativeimage/org.graalvm.nativeimage.impl")
public class WasmGCSingleThreadedAtomicsTest extends GraalCompilerTest {

    private static final class TestPhase extends WasmGCSingleThreadedAtomicsPhase {
        void lower(CoreProviders providers, AbstractCompareAndSwapNode cas) {
            processCAS(providers, cas);
        }
    }

    private void checkFloatCAS(JavaKind kind, boolean logic) {
        JavaKind bitsKind = kind == JavaKind.Float ? JavaKind.Int : JavaKind.Long;
        StructuredGraph graph = new StructuredGraph.Builder(getInitialOptions(), getDebugContext(), AllowAssumptions.NO).build();
        OffsetAddressNode address = graph.unique(new OffsetAddressNode(ConstantNode.forLong(0, graph), ConstantNode.forLong(0, graph)));
        ConstantNode expected = ConstantNode.forFloatingKind(kind, 1.0, graph);
        ConstantNode replacement = ConstantNode.forFloatingKind(kind, 2.0, graph);
        AbstractCompareAndSwapNode cas = graph.add(logic
                        ? new LogicCompareAndSwapNode(address, expected, replacement, LocationIdentity.any(), BarrierType.NONE, MemoryOrderMode.VOLATILE)
                        : new ValueCompareAndSwapNode(address, expected, replacement, LocationIdentity.any(), BarrierType.NONE, MemoryOrderMode.VOLATILE));
        ReturnNode ret = graph.add(new ReturnNode(cas));
        graph.start().setNext(cas);
        cas.setNext(ret);
        Assert.assertTrue(graph.verify());

        new TestPhase().lower(getProviders(), cas);

        Assert.assertEquals(0, graph.getNodes().filter(AbstractCompareAndSwapNode.class).count());
        ReadNode read = graph.getNodes().filter(ReadNode.class).first();
        Assert.assertEquals(kind, read.getStackKind());
        WriteNode write = graph.getNodes().filter(WriteNode.class).first();
        Assert.assertSame(replacement, write.value());

        // The swap condition compares the raw bits, not the float values.
        IfNode ifNode = graph.getNodes().filter(IfNode.class).first();
        IntegerEqualsNode condition = (IntegerEqualsNode) ifNode.condition();
        ValueNode readBits = condition.getX() instanceof ReinterpretNode ? condition.getX() : condition.getY();
        ValueNode expectedBits = readBits == condition.getX() ? condition.getY() : condition.getX();
        Assert.assertEquals(bitsKind, readBits.getStackKind());
        Assert.assertSame(read, ((ReinterpretNode) readBits).getValue());
        long expectedRaw = kind == JavaKind.Float ? Float.floatToRawIntBits(1.0f) : Double.doubleToRawLongBits(1.0);
        Assert.assertEquals(expectedRaw, expectedBits.asJavaConstant().asLong());

        if (!logic) {
            // The value variant returns the old value as read.
            Assert.assertSame(read, ret.result());
            Assert.assertEquals(kind, ret.result().stamp(NodeView.DEFAULT).getStackKind());
        }
    }

    @Test
    public void logicalFloatCAS() {
        checkFloatCAS(JavaKind.Float, true);
    }

    @Test
    public void logicalDoubleCAS() {
        checkFloatCAS(JavaKind.Double, true);
    }

    @Test
    public void valueFloatCAS() {
        checkFloatCAS(JavaKind.Float, false);
    }

    @Test
    public void valueDoubleCAS() {
        checkFloatCAS(JavaKind.Double, false);
    }
}
