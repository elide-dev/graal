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
package com.oracle.svm.core.graal.bitcode;

import static jdk.graal.compiler.lir.LIRInstruction.OperandFlag.REG;
import static jdk.graal.compiler.nodeinfo.NodeCycles.CYCLES_UNKNOWN;
import static jdk.graal.compiler.nodeinfo.NodeSize.SIZE_UNKNOWN;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.nativeimage.Platform;

import com.oracle.svm.hosted.image.LLVMToolchain;
import com.oracle.svm.hosted.image.LLVMToolchain.RunFailureException;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;
import com.oracle.svm.shared.util.LogUtils;

import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.graph.NodeInputList;
import jdk.graal.compiler.lir.LIRInstruction;
import jdk.graal.compiler.lir.LIRInstructionClass;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.graal.compiler.nodeinfo.NodeInfo;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.AddNode;
import jdk.graal.compiler.nodes.calc.AndNode;
import jdk.graal.compiler.nodes.calc.BinaryNode;
import jdk.graal.compiler.nodes.calc.FloatingNode;
import jdk.graal.compiler.nodes.calc.MulNode;
import jdk.graal.compiler.nodes.calc.OrNode;
import jdk.graal.compiler.nodes.calc.SubNode;
import jdk.graal.compiler.nodes.calc.XorNode;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.nodes.spi.LIRLowerable;
import jdk.graal.compiler.nodes.spi.NodeLIRBuilderTool;
import jdk.graal.compiler.nodes.util.GraphUtil;
import jdk.graal.compiler.phases.BasePhase;
import jdk.vm.ci.code.RegisterValue;
import jdk.vm.ci.meta.AllocatableValue;
import jdk.vm.ci.meta.JavaKind;

/**
 * The interpreter and the runtime compiler depend on the SVM calling convention, including its
 * deoptimization slot. LLVM's Graal convention does not reserve this slot. Instead of crossing
 * that boundary, ask LLVM for a straight-line calculation in registers, and emit it as one LIR
 * instruction. The normal backend still owns the entire method, including both frame transitions.
 * This phase runs after whole-program inlining and Graal optimization.
 */
final class BitcodeScalarPhase extends BasePhase<CoreProviders> {
    private final BitcodeScalarABI abi;
    private final Map<String, Optional<byte[]>> compiled = new ConcurrentHashMap<>();
    private final LongAdder selected = new LongAdder();
    private final boolean trace = Boolean.getBoolean("svm.bitcode.traceScalar");

    BitcodeScalarPhase() {
        if (Platform.includedIn(Platform.WINDOWS_AMD64.class)) {
            abi = BitcodeScalarABI.WINDOWS_AMD64;
        } else if (Platform.includedIn(Platform.LINUX_AMD64.class)) {
            abi = BitcodeScalarABI.LINUX_AMD64;
        } else if (Platform.includedIn(Platform.MACOS_AARCH64.class)) {
            abi = BitcodeScalarABI.MACOS_AARCH64;
        } else if (Platform.includedIn(Platform.LINUX_AARCH64.class)) {
            abi = BitcodeScalarABI.LINUX_AARCH64;
        } else {
            abi = null;
        }
    }

    @Override
    protected void run(StructuredGraph graph, CoreProviders providers) {
        if (abi == null || !(graph.method() instanceof HostedMethod method) || !method.isStatic() || !method.isOriginalMethod() || method.isEntryPoint() ||
                        method.getCallingConventionKind() != SubstrateCallingConventionKind.Java || method.hasCalleeSavedRegisters() || method.isDeoptTarget()) {
            return;
        }
        var signature = method.getSignature();
        JavaKind kind = signature.getReturnKind();
        int count = signature.getParameterCount(false);
        if ((kind != JavaKind.Int && kind != JavaKind.Long) || count < 1 || count > 3) {
            return;
        }
        var returns = graph.getNodes(ReturnNode.TYPE);
        if (returns.count() != 1 || !(returns.first().result() instanceof BinaryNode expression) || !expression.hasExactlyOneUsage()) {
            return;
        }
        ParameterNode[] inputs = new ParameterNode[count];
        for (int i = 0; i < count; i++) {
            inputs[i] = graph.getParameter(i);
            if (signature.getParameterKind(i) != kind || inputs[i] == null || inputs[i].getStackKind() != kind) {
                return;
            }
        }
        String ir = new Expression(kind).lower(expression, count, abi);
        if (ir == null) {
            return;
        }
        var code = compiled.computeIfAbsent(ir, source -> compile(source, count));
        if (code.isPresent()) {
            var replacement = graph.addWithoutUnique(new ScalarNode(expression, inputs, code.get(), abi));
            expression.replaceAtUsages(replacement);
            GraphUtil.killWithUnusedFloatingInputs(expression);
            selected.increment();
            if (trace) {
                LogUtils.info("LLVM scalar method " + method.format("%H.%n(%p)"));
            }
        }
    }

    void report() {
        LogUtils.info("Bitcode backend used LLVM for %d hosted scalar expressions. Graal LIR handled frames, stubs and runtime compilation.", selected.sum());
    }

    /** Only modular operations on Java ints and longs. Never assume an operation cannot wrap. */
    private static final class Expression {
        // Exact classes only. The subclasses for checked arithmetic must preserve their traps.
        private static final Map<Class<?>, String> OPERATIONS = Map.of(AddNode.class, "add", SubNode.class, "sub", MulNode.class, "mul",
                        AndNode.class, "and", OrNode.class, "or", XorNode.class, "xor");

        private final JavaKind kind;
        private final String type;
        private final StringBuilder ir = new StringBuilder();
        private int operations;

        Expression(JavaKind kind) {
            this.kind = kind;
            this.type = kind == JavaKind.Int ? "i32" : "i64";
        }

        String lower(ValueNode value, int parameters, BitcodeScalarABI target) {
            ir.append(target.header(type, parameters));
            String result = operand(value);
            return result == null ? null : ir.append("ret ").append(type).append(' ').append(result).append("\n}\n").toString();
        }

        private String operand(ValueNode value) {
            if (value.getStackKind() != kind) {
                return null;
            }
            if (value instanceof ParameterNode parameter) {
                return "%p" + parameter.index();
            }
            if (value.isJavaConstant()) {
                return kind == JavaKind.Int ? Integer.toString(value.asJavaConstant().asInt()) : Long.toString(value.asJavaConstant().asLong());
            }
            if (!(value instanceof BinaryNode binary) || ++operations > 8 || !value.hasExactlyOneUsage()) {
                return null;
            }
            String opcode = OPERATIONS.get(binary.getClass());
            if (opcode == null) {
                return null;
            }
            String result = "%v" + operations;
            String left = operand(binary.getX());
            String right = operand(binary.getY());
            if (left == null || right == null) {
                return null;
            }
            ir.append(result).append(" = ").append(opcode).append(' ').append(type).append(' ').append(left).append(", ").append(right).append('\n');
            return result;
        }
    }

    private Optional<byte[]> compile(String ir, int parameters) {
        String tool = abi == BitcodeScalarABI.WINDOWS_AMD64 ? "llc.exe" : "llc";
        try {
            Path input = Files.createTempFile("svm-scalar-", ".ll");
            try {
                Files.writeString(input, ir);
                String assembly = LLVMToolchain.runLLVMCommand(tool, null, "-O2", "-mtriple=" + abi.triple, "-show-mc-encoding", input.toString(), "-o", "-");
                return abi.extract(assembly, parameters);
            } finally {
                Files.deleteIfExists(input);
            }
        } catch (IOException | RunFailureException ex) {
            return Optional.empty();
        }
    }

    @NodeInfo(cycles = CYCLES_UNKNOWN, cyclesRationale = "Depends on the arithmetic operations selected by LLVM.", //
                    size = SIZE_UNKNOWN, sizeRationale = "Depends on the target instruction encoding.")
    static final class ScalarNode extends FloatingNode implements LIRLowerable {
        public static final NodeClass<ScalarNode> TYPE = NodeClass.create(ScalarNode.class);
        @Input private NodeInputList<ParameterNode> arguments;
        private final byte[] code;
        private final BitcodeScalarABI target;

        protected ScalarNode(ValueNode expression, ParameterNode[] arguments, byte[] code, BitcodeScalarABI target) {
            super(TYPE, expression.stamp(NodeView.DEFAULT));
            this.target = target;
            this.arguments = new NodeInputList<>(this, arguments);
            this.code = code;
        }

        @Override
        public void generate(NodeLIRBuilderTool builder) {
            var gen = builder.getLIRGeneratorTool();
            var cc = gen.getResult().getCallingConvention();
            AllocatableValue[] values = new AllocatableValue[arguments.size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = cc.getArgument(i);
                GraalError.guarantee(values[i] instanceof RegisterValue register && register.getRegister().name.equals(target.registers.get(i)), "Unexpected scalar argument %s", values[i]);
                gen.emitMove(values[i], builder.operand(arguments.get(i)));
            }
            var output = cc.getReturn();
            GraalError.guarantee(output instanceof RegisterValue register && register.getRegister().name.equals(target.result), "Unexpected scalar return %s", output);
            gen.append(new ScalarOp(values, output, code));
            builder.setResult(this, gen.emitMove(output));
        }
    }

    static final class ScalarOp extends LIRInstruction {
        public static final LIRInstructionClass<ScalarOp> TYPE = LIRInstructionClass.create(ScalarOp.class);
        // BitcodeScalarABI rejects all memory accesses and register writes outside the result.
        @Use(REG) private AllocatableValue[] arguments;
        @Def(REG) private AllocatableValue result;
        private final byte[] code;

        ScalarOp(AllocatableValue[] arguments, AllocatableValue result, byte[] code) {
            super(TYPE);
            this.arguments = arguments;
            this.result = result;
            this.code = code;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb) {
            for (byte value : code) {
                crb.asm.emitByte(Byte.toUnsignedInt(value));
            }
        }
    }
}
