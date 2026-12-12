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
import org.graalvm.word.Pointer;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.code.SubstrateLIRGenerator;

import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.nodeinfo.InputType;
import jdk.graal.compiler.nodeinfo.NodeCycles;
import jdk.graal.compiler.nodeinfo.NodeInfo;
import jdk.graal.compiler.nodeinfo.NodeSize;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.memory.SingleMemoryKill;
import jdk.graal.compiler.nodes.spi.LIRLowerable;
import jdk.graal.compiler.nodes.spi.NodeLIRBuilderTool;

/**
 * Switches the hardware shadow stack (CET {@code RSTORSSP; SAVEPREVSSP}) to the shadow stack with a
 * restore token at {@code token}, and returns the address of the restore token that is left on the
 * shadow stack that was current before (its shadow stack pointer - 8). Does nothing and returns 0 if
 * no shadow stack is active for the current thread.
 * <p>
 * Afterwards, the current frame must not return (or unwind) before switching back: its return
 * address is on the other shadow stack. Calls made in between push and pop on the new shadow stack.
 * Only for images built with {@link com.oracle.svm.core.SubstrateControlFlowIntegrity#useShadowStack()}.
 */
@NodeInfo(cycles = NodeCycles.CYCLES_64, size = NodeSize.SIZE_16, allowedUsageTypes = {InputType.Memory})
public final class ShadowStackSwitchNode extends FixedWithNextNode implements LIRLowerable, SingleMemoryKill {
    public static final NodeClass<ShadowStackSwitchNode> TYPE = NodeClass.create(ShadowStackSwitchNode.class);

    @Input protected ValueNode token;

    public ShadowStackSwitchNode(ValueNode token) {
        super(TYPE, SubstrateTarget.getWordStamp());
        this.token = token;
    }

    @Override
    public LocationIdentity getKilledLocationIdentity() {
        return LocationIdentity.any();
    }

    @Override
    public void generate(NodeLIRBuilderTool gen) {
        gen.setResult(this, ((SubstrateLIRGenerator) gen.getLIRGeneratorTool()).emitShadowStackSwitch(gen.operand(token)));
    }

    @NodeIntrinsic
    public static native Pointer switchTo(Pointer token);
}
