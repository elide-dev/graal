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
package com.oracle.graal.pointsto.flow;

import com.oracle.graal.pointsto.meta.AnalysisMethod;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.java.BytecodeParserOptions;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.BeginNode;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.EndNode;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.LoopBeginNode;
import jdk.graal.compiler.nodes.LoopEndNode;
import jdk.graal.compiler.nodes.LoopExitNode;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.ValuePhiNode;
import jdk.graal.compiler.nodes.calc.AddNode;
import jdk.graal.compiler.nodes.calc.AndNode;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode;
import jdk.graal.compiler.nodes.calc.MulNode;
import jdk.graal.compiler.nodes.calc.OrNode;
import jdk.graal.compiler.nodes.calc.SubNode;
import jdk.graal.compiler.nodes.calc.XorNode;
import jdk.vm.ci.meta.JavaKind;

/** Rebuild a checked counted loop with the live parser's parameters, states and proxy policy. */
final class RoteLoopGraph {

    private RoteLoopGraph() {
    }

    static boolean restore(AnalysisMethod method, StructuredGraph graph, FrameStateBuilder frame, String recipe, boolean verify) {
        if (!method.isStatic() || method.isSynchronized() || method.getExceptionHandlers().length != 0 || method.getMaxStackSize() < 2 ||
                        frame.stackSize() != 0 || graph.start().next() != null || graph.start().stateAfter() != null) {
            return false;
        }
        var loop = RoteLoopRecipe.match(method.getCode(), method.getSignature().toMethodDescriptor());
        if (loop == null || !loop.encoding().equals(recipe) || frame.localsSize() <= loop.index()) {
            return false;
        }
        if (!verify) {
            build(graph, frame, loop);
        }
        return true;
    }

    private static ValuePhiNode phi(StructuredGraph graph, LoopBeginNode begin, ValueNode initial) {
        var phi = graph.addWithoutUnique(new ValuePhiNode(StampFactory.forKind(JavaKind.Int), begin));
        phi.addInput(initial);
        return phi;
    }

    @SuppressWarnings("try")
    private static void build(StructuredGraph graph, FrameStateBuilder frame, RoteLoopRecipe loop) {
        ValueNode limit = frame.loadLocal(0, JavaKind.Int);
        ValueNode seed;
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), 0))) {
            graph.start().setStateAfter(frame.create(0, graph.start()));
            seed = loop.parameterSeed() ? frame.loadLocal(1, JavaKind.Int) : ConstantNode.forInt(loop.seed(), graph);
        }

        LoopBeginNode begin;
        ValuePhiNode index;
        ValuePhiNode accumulator;
        var state = frame.copy();
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.header()))) {
            var entry = graph.add(new EndNode());
            graph.start().setNext(entry);
            begin = graph.add(new LoopBeginNode());
            begin.addForwardEnd(entry);
            index = phi(graph, begin, ConstantNode.forInt(0, graph));
            accumulator = phi(graph, begin, seed);
            state.storeLocal(loop.index(), JavaKind.Int, index);
            state.storeLocal(loop.accumulator(), JavaKind.Int, accumulator);
            begin.setStateAfter(state.create(loop.header(), begin));
        }

        BeginNode body;
        LoopExitNode exit;
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.header() + 2))) {
            var test = graph.addOrUnique(new IntegerLessThanNode(index, limit));
            body = graph.add(new BeginNode());
            exit = graph.add(new LoopExitNode(begin));
            begin.setNext(graph.add(new IfNode(test, body, exit, BranchProbabilityData.unknown())));
        }

        ValueNode input = accumulator;
        if (loop.scaled()) {
            try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.operationBci() - 2))) {
                input = graph.addOrUnique(new MulNode(ConstantNode.forInt(loop.multiplier(), graph), input));
            }
        }
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.operationBci()))) {
            ValueNode update = switch (loop.operation()) {
                case Bytecodes.IADD -> new AddNode(input, index);
                case Bytecodes.ISUB -> new SubNode(input, index);
                case Bytecodes.IMUL -> new MulNode(input, index);
                case Bytecodes.IAND -> new AndNode(input, index);
                case Bytecodes.IOR -> new OrNode(input, index);
                case Bytecodes.IXOR -> new XorNode(input, index);
                default -> throw new IllegalStateException("Unverified loop operation");
            };
            accumulator.addInput(graph.addOrUnique(update));
        }
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.operationBci() + 2))) {
            index.addInput(graph.addOrUnique(new AddNode(index, ConstantNode.forInt(1, graph))));
        }
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.exit() - 3))) {
            body.setNext(graph.add(new LoopEndNode(begin)));
        }

        var after = state.copy();
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.exit()))) {
            // Otherwise BytecodeParser.buildRootMethod runs InsertProxyPhase after graph cleanup.
            if (BytecodeParserOptions.ParserCreateProxies.getValue(graph.getOptions())) {
                after.insertLoopProxies(exit, state);
            }
            exit.setStateAfter(after.create(loop.exit(), exit));
        }
        try (var scope = graph.withNodeSourcePosition(new NodeSourcePosition(null, graph.method(), loop.exit() + 1))) {
            exit.setNext(graph.add(new ReturnNode(after.loadLocal(loop.accumulator(), JavaKind.Int))));
        }
    }
}
