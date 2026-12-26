/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.api.bytecode.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import java.util.List;

import org.junit.Test;

import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.BytecodeNode;
import com.oracle.truffle.api.bytecode.BytecodeRootNode;
import com.oracle.truffle.api.bytecode.BytecodeVersion;
import com.oracle.truffle.api.bytecode.ConstantOperand;
import com.oracle.truffle.api.bytecode.GenerateBytecode;
import com.oracle.truffle.api.bytecode.Instruction;
import com.oracle.truffle.api.bytecode.Instrumentation;
import com.oracle.truffle.api.bytecode.Operation;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.ControlFlowException;
import com.oracle.truffle.api.nodes.RootNode;

public class InstrumentationJumpTest {

    private static InstrumentationJumpRoot parse(boolean cached) {
        BytecodeConfig config = InstrumentationJumpRootGen.newConfigBuilder().addInstrumentation(InstrumentationJumpRoot.Line.class).build();
        InstrumentationJumpRoot root = InstrumentationJumpRootGen.create(null, config, b -> {
            b.beginRoot();
            b.emitBefore();
            b.emitLine(1);
            b.beginAdd();
            b.emitLoadConstant(10);
            b.beginBlock();
            b.emitLine(2);
            b.emitLoadConstant(20);
            b.endBlock();
            b.endAdd();
            b.emitLine(3);
            b.beginReturn();
            b.emitLoadConstant(42);
            b.endReturn();
            b.endRoot();
        }).getNode(0);
        if (cached) {
            root.getBytecodeNode().setUncachedThreshold(0);
        }
        return root;
    }

    private static Instruction line(InstrumentationJumpRoot root, int line) {
        List<Instruction> lines = root.getBytecodeNode().getInstructionsAsList().stream().filter(i -> i.getDescriptor().getOperationClass() == InstrumentationJumpRoot.Line.class).toList();
        return lines.get(line - 1);
    }

    private static int height(Instruction instruction) {
        return instruction.getArguments().stream().filter(a -> a.getName().equals("stack_height")).findFirst().orElseThrow().asInteger();
    }

    @Test
    public void testForwardAndBackward() {
        for (boolean cached : new boolean[]{false, true}) {
            InstrumentationJumpRoot root = parse(cached);
            root.jumpFrom = 1;
            root.jumpBci = line(root, 3).getBytecodeIndex();
            assertEquals(42, root.getCallTarget().call());
            assertEquals(13, root.visited);
            assertEquals(0, root.sum);

            root.visited = 0;
            root.jumpFrom = 3;
            root.jumpBci = line(root, 1).getBytecodeIndex();
            assertEquals(42, root.getCallTarget().call());
            assertEquals(123123, root.visited);
            assertEquals(60, root.sum);
        }
    }

    @Test
    public void testDiscardOperand() {
        for (boolean cached : new boolean[]{false, true}) {
            InstrumentationJumpRoot root = parse(cached);
            assertEquals(1, height(line(root, 2)));
            assertEquals(0, height(line(root, 3)));
            root.jumpFrom = 2;
            root.jumpBci = line(root, 3).getBytecodeIndex();
            assertEquals(42, root.getCallTarget().call());
            assertEquals(123, root.visited);
            assertEquals(0, root.sum);
        }
    }

    @Test
    public void testInvalidDestinations() {
        for (boolean cached : new boolean[]{false, true}) {
            InstrumentationJumpRoot root = parse(cached);
            Instruction first = line(root, 1);
            // Reject stack growth, ordinary instructions, misaligned indices, and out-of-range indices.
            for (int invalid : new int[]{line(root, 2).getBytecodeIndex(), first.getNextBytecodeIndex(), first.getBytecodeIndex() + 1, -2, Integer.MAX_VALUE}) {
                root.jumpFrom = 1;
                root.jumpBci = invalid;
                assertThrows(IllegalArgumentException.class, () -> root.getCallTarget().call());
            }
        }
    }

    @Test
    public void testOrdinaryControlFlow() {
        InstrumentationJumpRoot root = parse(false);
        root.jumpFrom = 1;
        root.jumpBci = -1;
        assertSame(root.exception, root.getCallTarget().call());
        assertEquals(1, root.visited);
    }

    @Test
    public void testReparseDuringJump() {
        for (boolean cached : new boolean[]{false, true}) {
            InstrumentationJumpRoot root = parse(cached);
            root.jumpFrom = 1;
            root.jumpBci = line(root, 3).getBytecodeIndex();
            root.reparse = true;
            assertEquals(42, root.getCallTarget().call());
            assertEquals(13, root.visited);
            assertEquals(0, root.sum);
        }
    }
}

@GenerateBytecode(version = BytecodeVersion.LATEST, languageClass = BytecodeDSLTestLanguage.class, //
                enableUncachedInterpreter = true, enableYield = true, enableBlockScoping = false)
abstract class InstrumentationJumpRoot extends RootNode implements BytecodeRootNode {

    final ControlFlowException exception = new ControlFlowException();
    int jumpFrom;
    int jumpBci;
    int visited;
    int sum;
    boolean reparse;

    protected InstrumentationJumpRoot(BytecodeDSLTestLanguage language, FrameDescriptor frameDescriptor) {
        super(language, frameDescriptor);
    }

    @Override
    public int interceptJump(ControlFlowException ex, VirtualFrame frame, BytecodeNode bytecodeNode, int bytecodeIndex) {
        assertSame(exception, ex);
        assertSame(Line.class, bytecodeNode.getInstruction(bytecodeIndex).getDescriptor().getOperationClass());
        if (reparse) {
            getRootNodes().update(BytecodeConfig.COMPLETE);
        }
        return jumpBci;
    }

    @Override
    public Object interceptControlFlowException(ControlFlowException ex, VirtualFrame frame, BytecodeNode bytecodeNode, int bytecodeIndex) {
        return ex;
    }

    @Instrumentation
    static final class Before {
        @Specialization
        static void perform() {
        }
    }

    @Instrumentation(isJumpTarget = true)
    @ConstantOperand(type = int.class)
    static final class Line {
        @Specialization
        static void perform(int line, @Bind InstrumentationJumpRoot root) {
            root.visited = root.visited * 10 + line;
            if (root.jumpFrom == line) {
                root.jumpFrom = 0;
                throw root.exception;
            }
        }
    }

    @Operation
    static final class Add {
        @Specialization
        static void perform(int left, int right, @Bind InstrumentationJumpRoot root) {
            root.sum += left + right;
        }
    }
}
