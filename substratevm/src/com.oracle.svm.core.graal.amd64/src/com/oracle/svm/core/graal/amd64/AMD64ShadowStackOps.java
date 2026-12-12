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
package com.oracle.svm.core.graal.amd64;

import static jdk.graal.compiler.lir.LIRInstruction.OperandFlag.REG;
import static jdk.vm.ci.code.ValueUtil.asRegister;

import jdk.graal.compiler.asm.Label;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.ConditionFlag;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.lir.LIRInstructionClass;
import jdk.graal.compiler.lir.Opcode;
import jdk.graal.compiler.lir.amd64.AMD64LIRInstruction;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.AllocatableValue;

/**
 * LIR operations for CET shadow stacks ({@code -H:CFI=HW}). Both are no-ops when no shadow stack
 * is active for the current thread: {@code RDSSPQ} is a NOP then and leaves the cleared register
 * at zero.
 */
public final class AMD64ShadowStackOps {

    private AMD64ShadowStackOps() {
    }

    /** INCSSPQ uses only the low 8 bits of its operand. */
    private static final int MAX_POP = 255;

    /**
     * Pops shadow stack entries until the shadow stack pointer equals the value in {@code target},
     * which must not be below the current shadow stack pointer. Does nothing if {@code target} is 0
     * (recorded without an active shadow stack) or no shadow stack is active. Only {@code target}
     * and {@code ssp} are changed (and the flags). Used by the epilogues of stubs that leave
     * deoptimization stub frames with a jump instead of returning through them: the deoptimization
     * exit stub and the interpreter deoptimization entry stub.
     */
    public static void emitPopShadowStackTo(AMD64MacroAssembler masm, Register target, Register ssp) {
        Label done = new Label();
        Label loop = new Label();
        Label last = new Label();
        masm.testqAndJcc(target, target, ConditionFlag.Zero, done, false);
        masm.xorq(ssp, ssp);
        masm.rdsspq(ssp);
        /* INCSSPQ raises #UD without an active shadow stack. */
        masm.testqAndJcc(ssp, ssp, ConditionFlag.Zero, done, false);
        Register count = target;
        masm.subq(count, ssp);
        masm.shrq(count, 3);

        masm.bind(loop);
        masm.cmpqAndJcc(count, MAX_POP, ConditionFlag.BelowEqual, last, true);
        masm.movl(ssp, MAX_POP);
        masm.incsspq(ssp);
        masm.subq(count, MAX_POP);
        masm.jmp(loop);

        masm.bind(last);
        masm.testqAndJcc(count, count, ConditionFlag.Zero, done, true);
        masm.incsspq(count);
        masm.bind(done);
    }

    /** Reads the shadow stack pointer, or 0 if no shadow stack is active. */
    @Opcode("READ_SSP")
    public static final class ReadShadowStackPointerOp extends AMD64LIRInstruction {
        public static final LIRInstructionClass<ReadShadowStackPointerOp> TYPE = LIRInstructionClass.create(ReadShadowStackPointerOp.class);

        @Def({REG}) protected AllocatableValue result;

        public ReadShadowStackPointerOp(AllocatableValue result) {
            super(TYPE);
            this.result = result;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
            Register dst = asRegister(result);
            masm.xorq(dst, dst);
            masm.rdsspq(dst);
        }
    }

    /**
     * Pops shadow stack entries until the shadow stack pointer equals {@code target}, which must
     * not be below the current shadow stack pointer. Used before a control transfer that skips
     * frames without returning through them (exception unwinding), so that the next {@code ret}
     * of the target frame finds its own entry on top.
     */
    @Opcode("SHADOW_STACK_UNWIND")
    public static final class ShadowStackUnwindOp extends AMD64LIRInstruction {
        public static final LIRInstructionClass<ShadowStackUnwindOp> TYPE = LIRInstructionClass.create(ShadowStackUnwindOp.class);

        /* Alive, not Use: target is read after the temporaries are written. */
        @Alive({REG}) protected AllocatableValue target;
        @Temp({REG}) protected AllocatableValue ssp;
        @Temp({REG}) protected AllocatableValue count;

        public ShadowStackUnwindOp(AllocatableValue target, AllocatableValue ssp, AllocatableValue count) {
            super(TYPE);
            this.target = target;
            this.ssp = ssp;
            this.count = count;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
            Register sspReg = asRegister(ssp);
            Register countReg = asRegister(count);
            Label done = new Label();
            Label loop = new Label();
            Label last = new Label();

            masm.xorq(sspReg, sspReg);
            masm.rdsspq(sspReg);
            /* INCSSPQ raises #UD without an active shadow stack. */
            masm.testqAndJcc(sspReg, sspReg, ConditionFlag.Zero, done, false);
            masm.movq(countReg, asRegister(target));
            masm.subq(countReg, sspReg);
            masm.shrq(countReg, 3);

            masm.bind(loop);
            masm.cmpqAndJcc(countReg, MAX_POP, ConditionFlag.BelowEqual, last, true);
            masm.movl(sspReg, MAX_POP);
            masm.incsspq(sspReg);
            masm.subq(countReg, MAX_POP);
            masm.jmp(loop);

            masm.bind(last);
            masm.testqAndJcc(countReg, countReg, ConditionFlag.Zero, done, true);
            masm.incsspq(countReg);
            masm.bind(done);
        }
    }
}
