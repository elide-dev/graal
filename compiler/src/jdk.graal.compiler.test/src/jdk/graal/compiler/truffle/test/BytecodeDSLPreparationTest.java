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
package jdk.graal.compiler.truffle.test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.graalvm.polyglot.Context;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.bytecode.BytecodeAOT;
import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.BytecodeLocal;
import com.oracle.truffle.api.bytecode.BytecodeRootNode;
import com.oracle.truffle.api.bytecode.BytecodeVersion;
import com.oracle.truffle.api.bytecode.ConstantOperand;
import com.oracle.truffle.api.bytecode.GenerateBytecode;
import com.oracle.truffle.api.bytecode.Instruction;
import com.oracle.truffle.api.bytecode.Operation;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.bytecode.test.BytecodeDSLTestLanguage;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateAOT;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.compiler.TruffleCompilerListener;
import com.oracle.truffle.runtime.AbstractCompilationTask;
import com.oracle.truffle.runtime.OptimizedCallTarget;
import com.oracle.truffle.runtime.OptimizedTruffleRuntime;
import com.oracle.truffle.runtime.OptimizedTruffleRuntimeListener;

import jdk.graal.compiler.nodes.LoopBeginNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;

public class BytecodeDSLPreparationTest extends PartialEvaluationTest {

    private static final AtomicInteger INTERPRETED = new AtomicInteger();
    private static final AtomicInteger COMPILED_ENTRIES = new AtomicInteger();
    private static final AtomicInteger COMPILED_CONDITIONS = new AtomicInteger();
    private static final AtomicInteger COMPILED_ADDITIONS = new AtomicInteger();

    @Before
    public void enterTestContext() {
        setupContext(Context.newBuilder().allowExperimentalOptions(true).option("engine.BackgroundCompilation", "false"));
        getContext().initialize(BytecodeDSLTestLanguage.ID);
        preventProfileCalls = true;
    }

    @Test
    public void testPublicLinkedCompilation() {
        setupContext(Context.newBuilder().allowExperimentalOptions(true).option("engine.BackgroundCompilation", "true"));
        getContext().initialize(BytecodeDSLTestLanguage.ID);
        for (int first : new int[]{0, 5}) {
            INTERPRETED.set(0);
            COMPILED_ENTRIES.set(0);
            COMPILED_CONDITIONS.set(0);
            COMPILED_ADDITIONS.set(0);
            Link link = new Link();
            RootCallTarget caller = entryRoot(link).getCallTarget();
            RootCallTarget callee = sum(0).getCallTarget();
            link.install(callee);
            assertTrue(Truffle.getRuntime().compileAOT(caller, callee, callee));
            assertTrue(Truffle.getRuntime().compileAOT(callee, caller));
            Assert.assertEquals(0, INTERPRETED.get());
            Assert.assertEquals(0, COMPILED_ENTRIES.get());
            Assert.assertEquals(0, COMPILED_CONDITIONS.get());
            Assert.assertEquals(0, COMPILED_ADDITIONS.get());
            Assert.assertEquals(first == 0 ? 42 : 10, caller.call(first));
            Assert.assertEquals(1, COMPILED_ENTRIES.get());
            Assert.assertEquals(first == 0 ? 0 : 6, COMPILED_CONDITIONS.get());
            Assert.assertEquals(2 * first, COMPILED_ADDITIONS.get());
            Assert.assertEquals(first == 0 ? 10 : 42, caller.call(5 - first));
            Assert.assertEquals(2, COMPILED_ENTRIES.get());
            Assert.assertEquals(6, COMPILED_CONDITIONS.get());
            Assert.assertEquals(0, caller.call(1));
            Assert.assertEquals(3, COMPILED_ENTRIES.get());
            Assert.assertEquals(8, COMPILED_CONDITIONS.get());
            Assert.assertEquals(12, COMPILED_ADDITIONS.get());
            Assert.assertEquals(0, INTERPRETED.get());
            link.install(sum(1).getCallTarget());
            Assert.assertEquals(11, caller.call(5));
            Assert.assertEquals(42, caller.call(0));
        }
    }

    @Test
    public void testUnsupportedTargetAndRetry() {
        Link link = new Link();
        RootCallTarget callee = sum(0).getCallTarget();
        RootCallTarget caller = entryRoot(link).getCallTarget();
        Assert.assertThrows(IllegalStateException.class, () -> Truffle.getRuntime().compileAOT(callee, caller));
        assertFalse(((OptimizedCallTarget) callee).isValid());
        link.install(callee);
        assertTrue(Truffle.getRuntime().compileAOT(callee, caller));
        Assert.assertEquals(10, caller.call(5));

        RootCallTarget unsupported = RootNode.createConstantNode(42).getCallTarget();
        assertFalse(Truffle.getRuntime().compileAOT(unsupported));
        Assert.assertEquals(42, unsupported.call());
        Assert.assertThrows(IllegalStateException.class, () -> Truffle.getRuntime().compileAOT(unsupported));
    }

    @Test
    public void testLoop() {
        for (int first : new int[]{0, 5}) {
            INTERPRETED.set(0);
            PreparedLoop root = sum(0);
            OptimizedCallTarget target = (OptimizedCallTarget) root.getCallTarget();
            assertTrue(target.prepareForAOT());
            Assert.assertEquals(0, INTERPRETED.get());
            assertFalse(target.prepareForAOT());
            StructuredGraph graph = partialEval(root);
            assertTrue(graph.getNodes(ReturnNode.TYPE).isNotEmpty());
            assertTrue(graph.getNodes(LoopBeginNode.TYPE).isNotEmpty());
            target.compile(true);
            assertTrue(target.isValidLastTier());
            assertFalse(target.wasExecuted());
            Link link = new Link();
            link.install(target);
            OptimizedCallTarget caller = entry(link);
            assertTrue(caller.prepareForAOT());
            assertTrue(partialEval(caller, new Object[0]).getNodes(ReturnNode.TYPE).isNotEmpty());
            caller.compile(true);
            assertTrue(caller.isValidLastTier());
            assertFalse(caller.wasExecuted());
            Assert.assertEquals(0, INTERPRETED.get());
            assertFalse(target.wasExecuted());
            OptimizedTruffleRuntime runtime = (OptimizedTruffleRuntime) Truffle.getRuntime();
            try (DeoptInvalidateListener calleeEvents = new DeoptInvalidateListener(runtime, target);
                            DeoptInvalidateListener callerEvents = new DeoptInvalidateListener(runtime, caller)) {
                for (int n : new int[]{first, 5 - first, 1}) {
                    Assert.assertEquals(n == 0 ? 42 : n * (n - 1) / 2, caller.call(n));
                    calleeEvents.assertValid();
                    callerEvents.assertValid();
                }
                Assert.assertEquals(0, INTERPRETED.get());
                link.install(sum(1).getCallTarget());
                Assert.assertTrue(callerEvents.invalidated);
                Assert.assertEquals(11, caller.call(5));
                Assert.assertEquals(42, caller.call(0));
                Assert.assertEquals(4, caller.call(3));
            }
        }
    }

    @Test
    public void testRetryAndInvalidationBeforeFirstCall() {
        Link link = new Link();
        OptimizedCallTarget caller = entry(link);
        var initial = ((PreparedEntry) caller.getRootNode()).getBytecodeNode();
        var failure = Assert.assertThrows(IllegalStateException.class, caller::prepareForAOT);
        assertTrue(failure.getMessage(), failure.getMessage().contains("at bci"));
        Assert.assertEquals("unresolved call", failure.getCause().getMessage());
        Assert.assertSame(initial, ((PreparedEntry) caller.getRootNode()).getBytecodeNode());
        link.install(sum(0).getCallTarget());
        assertTrue(caller.prepareForAOT());
        link.install(sum(1).getCallTarget());
        caller.compile(true);
        assertFalse(caller.wasExecuted());
        Assert.assertEquals(11, caller.call(5));
    }

    @Test
    public void testReplacementAfterPublicCompilationBeforeFirstCall() {
        Link link = new Link();
        RootCallTarget caller = entryRoot(link).getCallTarget();
        RootCallTarget original = sum(0).getCallTarget();
        link.install(original);
        assertTrue(Truffle.getRuntime().compileAOT(caller, original));
        link.install(sum(1).getCallTarget());
        Assert.assertEquals(11, caller.call(5));
        Assert.assertEquals(42, caller.call(0));
    }

    @Test
    public void testInvalidationWhileCompilingLinkedGroup() {
        setupContext(Context.newBuilder().allowExperimentalOptions(true).option("engine.BackgroundCompilation", "true"));
        getContext().initialize(BytecodeDSLTestLanguage.ID);
        OptimizedTruffleRuntime runtime = (OptimizedTruffleRuntime) Truffle.getRuntime();
        Link link = new Link();
        OptimizedCallTarget caller = entry(link);
        RootCallTarget original = sum(0).getCallTarget();
        link.install(original);
        assertTrue(runtime.compileAOT(caller, original));

        // Finish compiling a replacement while the already compiled caller is in the group.
        RootCallTarget replacement = sum(1).getCallTarget();
        OptimizedTruffleRuntimeListener listener = new OptimizedTruffleRuntimeListener() {
            @Override
            public void onCompilationSuccess(OptimizedCallTarget target, AbstractCompilationTask task,
                            TruffleCompilerListener.GraphInfo graph, TruffleCompilerListener.CompilationResultInfo result) {
                if (target == replacement) {
                    link.install(replacement);
                }
            }
        };
        runtime.addListener(listener);
        try {
            assertFalse(runtime.compileAOT(caller, replacement));
        } finally {
            runtime.removeListener(listener);
        }
        assertFalse(caller.isValid());
        Assert.assertEquals(11, caller.call(5));
    }

    @Test
    public void testInterpreterAndThrow() {
        for (boolean prepare : new boolean[]{false, true}) {
            Link link = new Link();
            RootCallTarget callee = sum(0).getCallTarget();
            link.install(callee);
            RootCallTarget caller = entryRoot(link).getCallTarget();
            INTERPRETED.set(0);
            COMPILED_ENTRIES.set(0);
            COMPILED_CONDITIONS.set(0);
            COMPILED_ADDITIONS.set(0);
            if (prepare) {
                assertTrue(Truffle.getRuntime().compileAOT(caller, callee));
            }
            Assert.assertEquals(0, INTERPRETED.get());
            Assert.assertEquals(0, COMPILED_ENTRIES.get());
            Assert.assertThrows(InvalidArgument.class, () -> caller.call(-1));
            Assert.assertEquals(prepare ? 1 : 0, COMPILED_ENTRIES.get());
            Assert.assertEquals(prepare ? 0 : 1, INTERPRETED.get());
            Assert.assertEquals(0, COMPILED_CONDITIONS.get());
            Assert.assertEquals(0, COMPILED_ADDITIONS.get());
            Assert.assertEquals(10, caller.call(5));
            Assert.assertEquals(42, caller.call(0));
            Assert.assertEquals(0, caller.call(1));
            if (!prepare) {
                Assert.assertThrows(IllegalStateException.class, () -> Truffle.getRuntime().compileAOT(caller));
            }
        }
    }

    @Test
    public void testProxyTypes() {
        PreparedLoop root = PreparedLoopGen.create(BytecodeDSLTestLanguage.REF.get(null), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
            b.beginReturn();
            b.beginAdd();
            b.emitLoadArgument(0);
            b.emitLoadArgument(1);
            b.endAdd();
            b.endReturn();
            b.endRoot();
        }).getNode(0);
        OptimizedCallTarget add = (OptimizedCallTarget) root.getCallTarget();
        assertTrue(add.prepareForAOT());
        add.compile(true);
        assertTrue(add.isValidLastTier());
        assertFalse(add.wasExecuted());
        try (DeoptInvalidateListener events = new DeoptInvalidateListener((OptimizedTruffleRuntime) Truffle.getRuntime(), add)) {
            Assert.assertEquals(5, add.call(2, 3));
            events.assertValid();
            Assert.assertEquals(7L, add.call(3L, 4L));
            events.assertValid();
        }
    }

    @Test
    public void testRecursiveLink() {
        Link a = new Link();
        Link b = new Link();
        OptimizedCallTarget left = entry(a);
        OptimizedCallTarget right = entry(b);
        a.install(right);
        b.install(left);
        assertTrue(Truffle.getRuntime().compileAOT(left, right, left));
        assertFalse(left.wasExecuted());
        assertFalse(right.wasExecuted());
        Assert.assertEquals(42, left.call(0));
    }

    @Test
    public void testShadowIsolation() {
        Link link = new Link();
        link.install(sum(0).getCallTarget());
        PreparedEntry live = entryRoot(link);
        var node = live.getBytecodeNode();
        OptimizedCallTarget target = (OptimizedCallTarget) live.getCallTarget();
        var copy = (PreparedEntry) target.createAOTShadow().getRootNode();
        Assert.assertNotSame(node, copy.getBytecodeNode());
        Assert.assertNotSame(live.getFrameDescriptor(), copy.getFrameDescriptor());
        Assert.assertSame(node, live.getBytecodeNode());
        Assert.assertSame(live, node.getParent());
        Assert.assertSame(copy, copy.getBytecodeNode().getParent());
        Assert.assertNotEquals(node.getTier(), copy.getBytecodeNode().getTier());
        assertFalse(target.wasExecuted());
        assertTrue(target.prepareForAOT());
        Assert.assertEquals(10, target.call(5));
    }

    @GenerateAOT
    @GenerateBytecode(version = BytecodeVersion.LATEST, languageClass = BytecodeDSLTestLanguage.class, enableTailCallHandlers = true, boxingEliminationTypes = {int.class, boolean.class})
    public abstract static class TypedLoop extends RootNode implements BytecodeRootNode, BytecodeAOT.Provider {
        Consumer<BytecodeAOT> provider;

        protected TypedLoop(BytecodeDSLTestLanguage language, FrameDescriptor.Builder descriptor) {
            super(language, descriptor.build());
        }

        @Override
        public final void prepareBytecode(BytecodeAOT facts) {
            if (provider != null) {
                provider.accept(facts);
            }
        }

        @Operation
        static final class Plus {
            @Specialization
            static int add(int a, int b) {
                return Math.addExact(a, b);
            }

            @Specialization
            static long add(long a, int b) {
                return Math.addExact(a, b);
            }
        }

        @Operation
        static final class Smaller {
            @Specialization
            static boolean less(int a, int b) {
                return a < b;
            }
        }
    }

    private static TypedLoop typed(Consumer<BytecodeAOT> provider) {
        TypedLoop root = TypedLoopGen.create(BytecodeDSLTestLanguage.REF.get(null), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
            BytecodeLocal i = b.createLocal("index", null);
            BytecodeLocal sum = b.createLocal("sum", null);
            b.beginStoreLocal(i);
            b.emitLoadConstant(0);
            b.endStoreLocal();
            b.beginStoreLocal(sum);
            b.emitLoadArgument(0);
            b.endStoreLocal();
            b.beginWhile();
            b.beginSmaller();
            b.emitLoadLocal(i);
            b.emitLoadArgument(1);
            b.endSmaller();
            b.beginBlock();
            b.beginStoreLocal(sum);
            b.beginConditional();
            b.beginSmaller();
            b.emitLoadLocal(i);
            b.emitLoadConstant(2);
            b.endSmaller();
            for (int increment : new int[]{1, 2}) {
                b.beginPlus();
                b.emitLoadLocal(sum);
                b.emitLoadConstant(increment);
                b.endPlus();
            }
            b.endConditional();
            b.endStoreLocal();
            b.beginStoreLocal(i);
            b.beginPlus();
            b.emitLoadLocal(i);
            b.emitLoadConstant(1);
            b.endPlus();
            b.endStoreLocal();
            b.endBlock();
            b.endWhile();
            b.beginReturn();
            b.emitLoadLocal(sum);
            b.endReturn();
            b.endRoot();
        }).getNode(0);
        root.provider = provider;
        return root;
    }

    private static void integers(BytecodeAOT facts, Assumption... guards) {
        for (var local : facts.locals()) {
            facts.local(local, FrameSlotKind.Int, guards);
        }
        for (var instruction : facts.instructions()) {
            if (instruction.getDescriptor().getOperationClass() == TypedLoop.Plus.class) {
                facts.operand(instruction, 0, FrameSlotKind.Int, guards);
                facts.operand(instruction, 1, FrameSlotKind.Int, guards);
            }
            for (var arg : instruction.getArguments()) {
                if (arg.getKind() == Instruction.Argument.Kind.BRANCH_PROFILE) {
                    facts.probability(instruction, 0.99);
                }
            }
        }
    }

    @Test
    public void testAOTFacts() {
        TypedLoop generic = typed(null);
        TypedLoop ints = typed(BytecodeDSLPreparationTest::integers);
        TypedLoop mixed = typed(f -> f.local(f.locals().get(0), FrameSlotKind.Int));
        for (TypedLoop root : new TypedLoop[]{generic, ints, mixed}) {
            OptimizedCallTarget target = (OptimizedCallTarget) root.getCallTarget();
            assertTrue(target.prepareForAOT());
            var node = root.getBytecodeNode();
            var names = node.getInstructionsAsList().stream().map(Instruction::getName).toList();
            Assert.assertEquals(root == ints, names.contains("merge.conditional$Int$unboxed"));
            Assert.assertEquals(root == ints ? 3 : root == mixed ? 1 : 0, names.stream().filter(n -> n.startsWith("c.Plus") && n.endsWith("$unboxed")).count());
            Assert.assertEquals(root == ints ? 4 : root == mixed ? 2 : 0, names.stream().filter(n -> n.equals("store.local$Int$Int")).count());
            if (root != generic) {
                Assert.assertEquals(FrameSlotKind.Int, node.getLocals().get(0).getTypeProfile());
            }
            Assert.assertEquals(root == ints, node.getLocals().get(1).getTypeProfile() == FrameSlotKind.Int);
            assertFalse(target.wasExecuted());
            target.compile(true);
            assertTrue(target.isValidLastTier());
            Assert.assertEquals(8, target.call(0, 5));
            assertTrue(target.isValidLastTier());
            Assert.assertEquals(3, target.call(3, 0));
            Assert.assertThrows(ArithmeticException.class, () -> target.call(Integer.MAX_VALUE, 1));
            Assert.assertEquals(8L, target.call(0L, 5));
        }
    }

    private static Instruction firstBranch(BytecodeAOT facts) {
        return facts.instructions().stream().filter(i -> i.getArguments().stream().anyMatch(a -> a.getKind() == Instruction.Argument.Kind.BRANCH_PROFILE)).findFirst().orElseThrow();
    }

    @Test
    public void testAOTReachability() {
        Assumption empty = Assumption.create();
        TypedLoop root = typed(f -> f.condition(firstBranch(f), false, empty));
        OptimizedCallTarget target = (OptimizedCallTarget) root.getCallTarget();
        assertTrue(target.prepareForAOT());
        target.compile(true);
        Assert.assertEquals(7, target.call(7, 0));
        assertTrue(target.isValidLastTier());
        empty.invalidate();
        assertFalse(target.isValid());
        Assert.assertEquals(8, target.call(0, 5));

        TypedLoop invalid = typed(f -> f.probability(firstBranch(f), 1));
        var initial = invalid.getBytecodeNode();
        Assert.assertThrows(IllegalArgumentException.class, () -> ((OptimizedCallTarget) invalid.getCallTarget()).prepareForAOT());
        Assert.assertSame(initial, invalid.getBytecodeNode());
        TypedLoop badInput = typed(f -> f.operand(firstBranch(f), 99, FrameSlotKind.Int));
        Assert.assertThrows(IllegalArgumentException.class, () -> ((OptimizedCallTarget) badInput.getCallTarget()).prepareForAOT());
    }

    @Test
    public void testAOTGuardAndConflict() {
        Assumption guard = Assumption.create();
        TypedLoop root = typed(f -> integers(f, guard));
        OptimizedCallTarget target = (OptimizedCallTarget) root.getCallTarget();
        assertTrue(target.prepareForAOT());
        var old = root.getBytecodeNode();
        target.compile(true);
        assertTrue(target.isValidLastTier());
        guard.invalidate();
        assertFalse(target.isValid());

        Assert.assertEquals(8L, target.call(0L, 5));
        Assert.assertNotSame(old, root.getBytecodeNode());
        TypedLoop conflict = typed(f -> {
            f.local(f.locals().get(0), FrameSlotKind.Int);
            f.local(f.locals().get(0), FrameSlotKind.Object);
        });
        var original = conflict.getBytecodeNode();
        Assert.assertThrows(IllegalArgumentException.class, () -> ((OptimizedCallTarget) conflict.getCallTarget()).prepareForAOT());
        Assert.assertSame(original, conflict.getBytecodeNode());
        Assert.assertEquals(8, conflict.getCallTarget().call(0, 5));
    }

    private static PreparedLoop sum(int offset) {
        return PreparedLoopGen.create(BytecodeDSLTestLanguage.REF.get(null), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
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
            b.beginStoreLocal(sum);
            b.beginAdd();
            b.emitLoadLocal(sum);
            b.emitLoadLocal(i);
            b.endAdd();
            b.endStoreLocal();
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
            b.endRoot();
        }).getNode(0);
    }

    static final class InvalidArgument extends AbstractTruffleException {
        private static final long serialVersionUID = 1L;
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

    private static OptimizedCallTarget entry(Link link) {
        return (OptimizedCallTarget) entryRoot(link).getCallTarget();
    }

    private static PreparedEntry entryRoot(Link link) {
        return PreparedEntryGen.create(BytecodeDSLTestLanguage.REF.get(null), BytecodeConfig.DEFAULT, b -> {
            b.beginRoot();
            b.beginIfThen();
            b.beginNegative();
            b.beginIdentity();
            b.emitLoadArgument(0);
            b.endIdentity();
            b.endNegative();
            b.emitThrowInvalidArgument();
            b.endIfThen();
            b.beginIfThen();
            b.beginZero();
            b.emitLoadArgument(0);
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
    @GenerateBytecode(version = BytecodeVersion.LATEST, languageClass = BytecodeDSLTestLanguage.class, enableQuickening = false)
    public abstract static class PreparedEntry extends RootNode implements BytecodeRootNode {
        protected PreparedEntry(BytecodeDSLTestLanguage language, FrameDescriptor.Builder descriptor) {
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
        static final class Negative {
            @Specialization
            static boolean negative(int value) {
                if (CompilerDirectives.inInterpreter()) {
                    INTERPRETED.incrementAndGet();
                } else {
                    COMPILED_ENTRIES.incrementAndGet();
                }
                return value < 0;
            }
        }

        @Operation
        static final class ThrowInvalidArgument {
            @Specialization
            static void fail() {
                raise();
            }

            // Keep the host exception path from turning the cold guest branch into an uncommon trap.
            @CompilerDirectives.TruffleBoundary(transferToInterpreterOnException = false)
            private static void raise() {
                throw new InvalidArgument();
            }
        }

        @Operation
        static final class Zero {
            @Specialization
            static boolean zero(int value) {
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
    @GenerateBytecode(version = BytecodeVersion.LATEST, languageClass = BytecodeDSLTestLanguage.class, enableQuickening = true, enableUncachedInterpreter = true,
                    enableTailCallHandlers = true, defaultUncachedThreshold = "16", boxingEliminationTypes = {int.class, long.class, double.class, boolean.class})
    @OperationProxy(Add.class)
    public abstract static class PreparedLoop extends RootNode implements BytecodeRootNode {
        protected PreparedLoop(BytecodeDSLTestLanguage language, FrameDescriptor.Builder descriptor) {
            super(language, descriptor.build());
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

    @SuppressWarnings("truffle-inlining")
    @OperationProxy.Proxyable(allowUncached = true)
    public abstract static class Add extends Node {
        abstract Object execute(Object left, Object right);

        @Specialization
        static int add(int a, int b) {
            if (CompilerDirectives.inInterpreter()) {
                INTERPRETED.incrementAndGet();
            } else {
                COMPILED_ADDITIONS.incrementAndGet();
            }
            return a + b;
        }

        @Specialization
        static long add(long a, long b) {
            return a + b;
        }
    }
}
