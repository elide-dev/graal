/*
 * Copyright (c) 2026, 2027, Oracle and/or its affiliates. All rights reserved.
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
package jdk.graal.compiler.truffle.test.aot;

import java.util.concurrent.atomic.AtomicInteger;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.bytecode.BytecodeAOT;
import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.BytecodeLocal;
import com.oracle.truffle.api.bytecode.BytecodeNode;
import com.oracle.truffle.api.bytecode.BytecodeRootNode;
import com.oracle.truffle.api.bytecode.BytecodeVersion;
import com.oracle.truffle.api.bytecode.ConstantOperand;
import com.oracle.truffle.api.bytecode.ContinuationRootNode;
import com.oracle.truffle.api.bytecode.GenerateBytecode;
import com.oracle.truffle.api.bytecode.LocalAccessor;
import com.oracle.truffle.api.bytecode.Operation;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.bytecode.TagTreeNode;
import com.oracle.truffle.api.bytecode.Yield;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateAOT;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.Frame;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.frame.MaterializedFrame;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.StandardTags.ReadVariableTag;
import com.oracle.truffle.api.instrumentation.StandardTags.RootTag;
import com.oracle.truffle.api.instrumentation.StandardTags.StatementTag;
import com.oracle.truffle.api.instrumentation.StandardTags.WriteVariableTag;
import com.oracle.truffle.api.interop.NodeLibrary;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;

/** Two linked Bytecode DSL roots, built without executing either root. */
final class LinkedBytecode {
    static final AtomicInteger INTERPRETED = new AtomicInteger();
    static final AtomicInteger COMPILED_ENTRIES = new AtomicInteger();
    static final AtomicInteger COMPILED_CONDITIONS = new AtomicInteger();
    private static final Link LINK = new Link();

    private LinkedBytecode() {
    }

    static RootNode entry() {
        LINK.install(sum(0).getCallTarget());
        return entryRoot(LINK);
    }

    static LinkedLoop callee() {
        return (LinkedLoop) LINK.snapshot().target().getRootNode();
    }

    static void replaceCallee() {
        LINK.install(sum(1).getCallTarget());
    }

    private static LinkedLoop sum(int offset) {
        Source source = Source.newBuilder(AOTTestLanguage.ID, "sum", "loop").build();
        return LinkedLoopGen.create(AOTTestLanguage.get(), BytecodeConfig.WITH_SOURCE, b -> {
            b.beginRoot();
            b.beginSource(source);
            b.beginSourceSection(0, 3);
            b.beginTag(RootTag.class);
            b.beginBlock();
            BytecodeLocal i = b.createLocal();
            BytecodeLocal sum = b.createLocal();
            b.beginStoreLocal(i);
            b.emitLoadConstant(0);
            b.endStoreLocal();
            b.beginStoreLocal(sum);
            b.emitLoadConstant(offset);
            b.endStoreLocal();
            b.beginWhile();
            b.beginLess();
            b.emitLoadLocal(i);
            b.emitLoadArgument(0);
            b.endLess();
            b.beginBlock();
            b.beginTag(StatementTag.class, WriteVariableTag.class);
            b.beginStoreLocal(sum);
            b.beginAdd();
            b.beginTag(ReadVariableTag.class);
            b.emitLoadLocal(sum);
            b.endTag(ReadVariableTag.class);
            b.emitLoadLocal(i);
            b.endAdd();
            b.endStoreLocal();
            b.endTag(StatementTag.class, WriteVariableTag.class);
            b.beginStoreLocal(i);
            b.beginAdd();
            b.emitLoadLocal(i);
            b.emitLoadConstant(1);
            b.endAdd();
            b.endStoreLocal();
            b.endBlock();
            b.endWhile();
            b.beginReturn();
            b.emitLoadLocal(sum);
            b.endReturn();
            b.endBlock();
            b.endTag(RootTag.class);
            b.endSourceSection();
            b.endSource();
            b.endRoot();
        }).getNode(0);
    }

    static LinkedLoop suspending() {
        return LinkedLoopGen.create(AOTTestLanguage.get(), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
            BytecodeLocal local = b.createLocal();
            b.beginStoreLocal(local);
            b.emitLoadConstant(7);
            b.endStoreLocal();
            b.beginStoreLocal(local);
            b.beginPause(local);
            b.emitLoadLocal(local);
            b.endPause();
            b.endStoreLocal();
            b.beginReturn();
            b.beginFinish();
            b.beginPause(local);
            b.emitLoadLocal(local);
            b.endPause();
            b.endFinish();
            b.endReturn();
            b.endRoot();
        }).getNode(0);
    }

    record Suspension(ContinuationRootNode root, MaterializedFrame frame, Object local) {
        Object resume(Object value) {
            return root.getCallTarget().call(frame, value);
        }
    }

    record Binding(Assumption valid, RootCallTarget target) {
    }

    static final class Link {
        private volatile Binding binding;

        Binding snapshot() {
            Binding current = binding;
            if (current == null) {
                throw new IllegalStateException("unresolved call");
            }
            return current;
        }

        synchronized void install(RootCallTarget target) {
            Binding old = binding;
            binding = new Binding(Assumption.create(), target);
            if (old != null) {
                old.valid.invalidate();
            }
        }
    }

    private static LinkedEntry entryRoot(Link link) {
        return LinkedEntryGen.create(AOTTestLanguage.get(), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
            b.beginIfThen();
            b.beginZero();
            b.beginIdentity();
            b.emitLoadArgument(0);
            b.endIdentity();
            b.endZero();
            b.beginReturn();
            b.emitLoadConstant(42);
            b.endReturn();
            b.endIfThen();
            b.beginReturn();
            b.beginInvoke(link);
            b.emitLoadArgument(0);
            b.endInvoke();
            b.endReturn();
            b.endRoot();
        }).getNode(0);
    }

    @GenerateAOT
    @GenerateBytecode(version = BytecodeVersion.LATEST, languageClass = AOTTestLanguage.class, enableQuickening = false)
    public abstract static class LinkedEntry extends RootNode implements BytecodeRootNode {
        @Override
        public String getName() {
            return "linked";
        }

        protected LinkedEntry(AOTTestLanguage language, FrameDescriptor.Builder descriptor) {
            super(language, descriptor.build());
        }

        @Operation
        static final class Identity {
            @Specialization(guards = "value == cached", limit = "1")
            static int cached(int value, @Cached("value") int cached) {
                return value;
            }

            @Specialization(replaces = "cached")
            static int generic(int value) {
                return value;
            }
        }

        @Operation
        static final class Zero {
            @Specialization
            static boolean zero(int value) {
                if (CompilerDirectives.inInterpreter()) {
                    INTERPRETED.incrementAndGet();
                } else {
                    COMPILED_ENTRIES.incrementAndGet();
                }
                if (value < 0) {
                    throw new AOTTestLanguage.AOTTestException("negative input", null);
                }
                return value == 0;
            }
        }

        @Operation
        @ConstantOperand(type = Link.class)
        static final class Invoke {
            @Specialization(assumptions = "binding.valid()")
            static Object invoke(@SuppressWarnings("unused") Link link, int value,
                            @Cached(value = "link.snapshot()", neverDefault = true) Binding binding,
                            @Cached("create(binding.target())") DirectCallNode call) {
                return call.call(value);
            }
        }
    }

    @GenerateAOT
    @GenerateBytecode(version = BytecodeVersion.V2, languageClass = AOTTestLanguage.class, enableQuickening = true, enableUncachedInterpreter = true,
                    inlinePrimitiveConstants = true, enableSpecializationIntrospection = true,
                    enableTagInstrumentation = true, enableRootTagging = false, enableRootBodyTagging = false, tagTreeNodeLibrary = TestScopes.class,
                    enableTailCallHandlers = true, defaultUncachedThreshold = "16", boxingEliminationTypes = {int.class, long.class, double.class, boolean.class})
    @OperationProxy(Add.class)
    public abstract static class LinkedLoop extends RootNode implements BytecodeRootNode, BytecodeAOT.Provider {
        final Assumption types = Assumption.create();
        Runnable onPlan;

        @Override
        public final void prepareBytecode(BytecodeAOT facts) {
            if (onPlan != null) {
                onPlan.run();
            }
            for (var local : facts.locals()) {
                facts.local(local, FrameSlotKind.Int, types);
            }
        }

        @Override
        public String getName() {
            return "linkedLoop";
        }

        protected LinkedLoop(AOTTestLanguage language, FrameDescriptor.Builder descriptor) {
            super(language, descriptor.build());
        }

        @Yield
        @ConstantOperand(type = LocalAccessor.class)
        static final class Pause {
            @Specialization
            static Object pause(VirtualFrame frame, LocalAccessor local, @SuppressWarnings("unused") Object value,
                            @Bind BytecodeNode node, @Bind ContinuationRootNode root, @Bind MaterializedFrame materialized) {
                return new Suspension(root, materialized, local.getObject(node, frame));
            }
        }

        @Operation
        static final class Finish {
            @Specialization
            static Object finish(Object value) {
                if (value instanceof RuntimeException failure) {
                    throw failure;
                }
                return value;
            }
        }

        @Operation
        static final class Less {
            @Specialization
            static boolean less(int a, int b) {
                if (CompilerDirectives.inInterpreter()) {
                    INTERPRETED.incrementAndGet();
                } else {
                    COMPILED_CONDITIONS.incrementAndGet();
                }
                return a < b;
            }
        }

    }

    @ExportLibrary(value = NodeLibrary.class, receiverType = TagTreeNode.class)
    static final class TestScopes {
        @ExportMessage
        static boolean hasScope(@SuppressWarnings("unused") TagTreeNode node, @SuppressWarnings("unused") Frame frame) {
            return true;
        }

        @ExportMessage
        static Object getScope(TagTreeNode node, Frame frame, boolean nodeEnter) {
            return node.createDefaultScope(frame, nodeEnter);
        }
    }

    @SuppressWarnings("truffle-inlining")
    @OperationProxy.Proxyable(allowUncached = true)
    public abstract static class Add extends Node {
        abstract Object execute(Object left, Object right);

        @Specialization
        static int add(int a, int b) {
            if (a == Integer.MIN_VALUE) {
                throw new AOTTestLanguage.AOTTestException("invalid sum", null);
            }
            return a + b;
        }

        @Specialization
        static long add(long a, long b) {
            return a + b;
        }
    }
}
