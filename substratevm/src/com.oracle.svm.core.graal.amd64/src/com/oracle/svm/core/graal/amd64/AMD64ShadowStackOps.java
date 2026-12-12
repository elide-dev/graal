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

import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.core.threadlocal.VMThreadLocalOffsetProvider;

import jdk.graal.compiler.asm.Label;
import jdk.graal.compiler.asm.amd64.AMD64Address;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.ConditionFlag;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.lir.LIRInstructionClass;
import jdk.graal.compiler.lir.Opcode;
import jdk.graal.compiler.lir.amd64.AMD64LIRInstruction;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.vm.ci.amd64.AMD64;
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

    private static AMD64Address tl(FastThreadLocal local) {
        return new AMD64Address(ReservedRegisters.singleton().getThreadRegister(), VMThreadLocalOffsetProvider.getOffset(local));
    }

    /**
     * Stores {@code max(realBound, slotBound)} into the stack overflow boundary, where
     * {@code slotBound} is in {@code temp} and {@code realBound} in its thread local (see
     * {@link ContinuationShadowStack}). Changes the flags.
     */
    private static void emitStoreMaxBoundary(AMD64MacroAssembler masm, Register temp) {
        Label done = new Label();
        masm.cmpqAndJcc(temp, tl(ContinuationShadowStack.realBoundTL), ConditionFlag.BelowEqual, done, true);
        masm.movq(tl(com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl.stackBoundaryTL), temp);
        masm.bind(done);
    }

    /**
     * Leaves the continuation shadow stack slot that the thread executes on, if any, for the shadow
     * stack of the thread: used before native calls and VM operations (see
     * {@link ContinuationShadowStack#offSlotTokenTL}). Changes {@code temp} and the flags.
     */
    public static void emitLeaveSlot(AMD64MacroAssembler masm, Register temp) {
        Label done = new Label();
        masm.cmpq(tl(ContinuationShadowStack.slotTopTL), 0);
        masm.jcc(ConditionFlag.Equal, done);
        masm.xorq(temp, temp);
        masm.rdsspq(temp);
        masm.subq(temp, 8);
        masm.movq(tl(ContinuationShadowStack.offSlotTokenTL), temp);
        masm.movq(temp, tl(ContinuationShadowStack.threadTokenTL));
        masm.rstorssp(new AMD64Address(temp));
        masm.saveprevssp();
        masm.rdsspq(temp);
        masm.movq(tl(ContinuationShadowStack.offSlotSspTL), temp);
        masm.movq(temp, tl(ContinuationShadowStack.slotTopTL));
        masm.movq(tl(ContinuationShadowStack.offSlotTopTL), temp);
        masm.movslq(tl(ContinuationShadowStack.slotTopTL), 0);
        masm.movq(temp, tl(ContinuationShadowStack.slotBoundTL));
        masm.movq(tl(ContinuationShadowStack.offSlotBoundTL), temp);
        masm.movslq(tl(ContinuationShadowStack.slotBoundTL), 0);
        masm.movq(temp, tl(ContinuationShadowStack.realBoundTL));
        masm.movq(tl(com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl.stackBoundaryTL), temp);
        masm.bind(done);
    }

    /**
     * Returns to the slot left by the matching {@link #emitLeaveSlot}: only if the shadow stack
     * pointer is the one right after leaving (nested native calls and VM operations in upcalls do
     * not return early). Changes {@code temp} and the flags.
     */
    public static void emitReturnToSlot(AMD64MacroAssembler masm, Register temp) {
        Label done = new Label();
        masm.cmpq(tl(ContinuationShadowStack.offSlotTokenTL), 0);
        masm.jcc(ConditionFlag.Equal, done);
        masm.xorq(temp, temp);
        masm.rdsspq(temp);
        masm.cmpqAndJcc(temp, tl(ContinuationShadowStack.offSlotSspTL), ConditionFlag.NotEqual, done, false);
        masm.movq(temp, tl(ContinuationShadowStack.offSlotTokenTL));
        masm.rstorssp(new AMD64Address(temp));
        masm.saveprevssp();
        masm.movslq(tl(ContinuationShadowStack.offSlotTokenTL), 0);
        masm.movslq(tl(ContinuationShadowStack.offSlotSspTL), 0);
        masm.movq(temp, tl(com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl.stackBoundaryTL));
        masm.movq(tl(ContinuationShadowStack.realBoundTL), temp);
        masm.movq(temp, tl(ContinuationShadowStack.offSlotTopTL));
        masm.movq(tl(ContinuationShadowStack.slotTopTL), temp);
        masm.movq(temp, tl(ContinuationShadowStack.offSlotBoundTL));
        masm.movq(tl(ContinuationShadowStack.slotBoundTL), temp);
        emitStoreMaxBoundary(masm, temp);
        masm.bind(done);
    }

    /** See {@link com.oracle.svm.core.graal.nodes.ShadowStackOffSlotNode}. */
    @Opcode("SHADOW_STACK_OFF_SLOT")
    public static final class OffSlotOp extends AMD64LIRInstruction {
        public static final LIRInstructionClass<OffSlotOp> TYPE = LIRInstructionClass.create(OffSlotOp.class);

        private final boolean enter;
        @Temp({REG}) protected AllocatableValue temp;

        public OffSlotOp(boolean enter, AllocatableValue temp) {
            super(TYPE);
            this.enter = enter;
            this.temp = temp;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
            if (enter) {
                emitLeaveSlot(masm, asRegister(temp));
            } else {
                emitReturnToSlot(masm, asRegister(temp));
            }
        }
    }

    /**
     * See {@link com.oracle.svm.core.graal.nodes.ShadowStackSwitchNode}: {@code RSTORSSP [token];
     * SAVEPREVSSP}, result = previous shadow stack pointer - 8 (the token left there), or 0 without
     * an active shadow stack (then nothing is done).
     */
    @Opcode("SHADOW_STACK_SWITCH")
    public static final class SwitchOp extends AMD64LIRInstruction {
        public static final LIRInstructionClass<SwitchOp> TYPE = LIRInstructionClass.create(SwitchOp.class);

        @Def({REG}) protected AllocatableValue result;
        /* Alive: read after the result is written. */
        @Alive({REG}) protected AllocatableValue token;

        public SwitchOp(AllocatableValue result, AllocatableValue token) {
            super(TYPE);
            this.result = result;
            this.token = token;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
            Register dst = asRegister(result);
            Label done = new Label();
            masm.xorq(dst, dst);
            masm.rdsspq(dst);
            masm.testqAndJcc(dst, dst, ConditionFlag.Zero, done, true);
            masm.subq(dst, 8);
            masm.rstorssp(new AMD64Address(asRegister(token)));
            masm.saveprevssp();
            masm.bind(done);
        }
    }

    /**
     * See {@link com.oracle.svm.core.graal.nodes.ShadowStackPushBarrierNode}. Emits
     * {@code call L; B: ...; L: pop result}. The barrier {@code B} is entered by the return of the
     * chained method (with its return value in registers) and changes only the flags: it saves r10
     * and r11, switches to the link token of the innermost chain record (not for a bound record,
     * which is on the same segment), restores the thread locals
     * of the previous segment and pops the record (like
     * {@link ContinuationShadowStack#afterUnchain}), and returns to the real return address of the
     * chained method, which the hardware checks against the genuine entry on the previous segment.
     */
    @Opcode("SHADOW_STACK_PUSH_BARRIER")
    public static final class PushBarrierOp extends AMD64LIRInstruction {
        public static final LIRInstructionClass<PushBarrierOp> TYPE = LIRInstructionClass.create(PushBarrierOp.class);

        @Def({REG}) protected AllocatableValue result;

        public PushBarrierOp(AllocatableValue result) {
            super(TYPE);
            this.result = result;
        }

        @Override
        public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
            Label after = new Label();
            Label haveReal = new Label();
            Label storeRecord = new Label();
            Label sameSegment = new Label();
            masm.call(after);
            /* B */
            Register r10 = AMD64.r10;
            Register r11 = AMD64.r11;
            /* [rsp] becomes the real return address. */
            masm.push(r11);
            masm.push(r10);
            masm.movq(r10, tl(ContinuationShadowStack.chainRecordTL));
            masm.movq(r11, new AMD64Address(r10, ContinuationShadowStack.REC_LINK));
            masm.testqAndJcc(r11, r11, ConditionFlag.Zero, sameSegment, true);
            masm.rstorssp(new AMD64Address(r11));
            masm.saveprevssp();
            masm.bind(sameSegment);
            /* The real stack boundary (getRealBoundary), also the boundary until the max below. */
            masm.movq(r11, tl(com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl.stackBoundaryTL));
            masm.cmpq(tl(ContinuationShadowStack.slotBoundTL), 0);
            masm.jcc(ConditionFlag.Equal, haveReal);
            masm.movq(r11, tl(ContinuationShadowStack.realBoundTL));
            masm.bind(haveReal);
            masm.movq(tl(ContinuationShadowStack.realBoundTL), r11);
            masm.movq(tl(com.oracle.svm.core.graal.snippets.StackOverflowCheckImpl.stackBoundaryTL), r11);
            masm.movq(r11, new AMD64Address(r10, ContinuationShadowStack.REC_PREV_TOP));
            masm.movq(tl(ContinuationShadowStack.slotTopTL), r11);
            masm.movq(r11, new AMD64Address(r10, ContinuationShadowStack.REC_PREV_BOUND));
            masm.movq(tl(ContinuationShadowStack.slotBoundTL), r11);
            emitStoreMaxBoundary(masm, r11);
            /* Pop the record: the previous one is right below it, unless this was the last. */
            masm.leaq(r11, new AMD64Address(r10, -ContinuationShadowStack.RECORD_SIZE));
            masm.decq(tl(ContinuationShadowStack.chainCountTL));
            masm.jcc(ConditionFlag.NotZero, storeRecord);
            masm.xorq(r11, r11);
            masm.bind(storeRecord);
            masm.movq(tl(ContinuationShadowStack.chainRecordTL), r11);
            masm.movq(r11, new AMD64Address(r10, ContinuationShadowStack.REC_RETURN_ADDRESS));
            masm.pop(r10);
            masm.xchgq(r11, new AMD64Address(AMD64.rsp));
            masm.ret(0);
            masm.bind(after);
            masm.pop(asRegister(result));
        }
    }
}
