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
package com.oracle.svm.core.graal.nodes;

import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.graal.code.SubstrateLIRGenerator;

import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.nodeinfo.InputType;
import jdk.graal.compiler.nodeinfo.NodeCycles;
import jdk.graal.compiler.nodeinfo.NodeInfo;
import jdk.graal.compiler.nodeinfo.NodeSize;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.memory.SingleMemoryKill;
import jdk.graal.compiler.nodes.spi.LIRLowerable;
import jdk.graal.compiler.nodes.spi.NodeLIRBuilderTool;

/**
 * Leaves the continuation shadow stack slot that the current thread executes on for the shadow
 * stack of the thread ({@code enter}), or returns to it ({@code !enter}). Both do nothing if the
 * thread does not execute on a slot (or did not leave one). See
 * {@link com.oracle.svm.core.thread.ContinuationShadowStack#leaveSlot()}.
 */
@NodeInfo(cycles = NodeCycles.CYCLES_64, size = NodeSize.SIZE_64, allowedUsageTypes = {InputType.Memory})
public final class ShadowStackOffSlotNode extends FixedWithNextNode implements LIRLowerable, SingleMemoryKill {
    public static final NodeClass<ShadowStackOffSlotNode> TYPE = NodeClass.create(ShadowStackOffSlotNode.class);

    private final boolean enter;

    public ShadowStackOffSlotNode(boolean enter) {
        super(TYPE, StampFactory.forVoid());
        this.enter = enter;
    }

    @Override
    public LocationIdentity getKilledLocationIdentity() {
        return LocationIdentity.any();
    }

    @Override
    public void generate(NodeLIRBuilderTool gen) {
        ((SubstrateLIRGenerator) gen.getLIRGeneratorTool()).emitShadowStackOffSlot(enter);
    }

    @NodeIntrinsic
    public static native void offSlot(@ConstantNodeParameter boolean enter);
}
