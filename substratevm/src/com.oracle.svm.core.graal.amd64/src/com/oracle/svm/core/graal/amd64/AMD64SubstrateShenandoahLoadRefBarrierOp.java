/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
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

import static jdk.graal.compiler.lir.LIRInstruction.OperandFlag.COMPOSITE;
import static jdk.graal.compiler.lir.LIRInstruction.OperandFlag.HINT;
import static jdk.graal.compiler.lir.LIRInstruction.OperandFlag.REG;
import static jdk.vm.ci.code.ValueUtil.asRegister;

import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;

import jdk.graal.compiler.asm.Label;
import jdk.graal.compiler.asm.amd64.AMD64Address;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.ConditionFlag;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.core.common.Stride;
import jdk.graal.compiler.core.common.spi.ForeignCallLinkage;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.lir.LIRInstructionClass;
import jdk.graal.compiler.lir.Opcode;
import jdk.graal.compiler.lir.amd64.AMD64AddressValue;
import jdk.graal.compiler.lir.amd64.AMD64LIRInstruction;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.graal.compiler.nodes.gc.shenandoah.ShenandoahLoadRefBarrierNode.ReferenceStrength;

import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.AllocatableValue;

/**
 * SubstrateVM AMD64 implementation of the Shenandoah load-reference barrier.
 *
 * Based on the HotSpot backend op
 * {@link jdk.graal.compiler.hotspot.amd64.shenandoah.AMD64HotSpotShenandoahLoadRefBarrierOp}:
 * <ol>
 * <li>Inlined fast path: if the per-thread {@code gc_state} shows a stable heap (no forwarded
 * objects; for non-strong references additionally no weak-roots processing), the reference is
 * returned unchanged.</li>
 * <li>Out-of-line mid-path (strong references only): the collection-set fast test. Only references
 * into the collection set can be stale; the biased per-region byte map (thread-local
 * {@code csetMapAddress}, indexed by {@code address >> regionSizeShift}) filters everything else
 * without a runtime call. During a long update-refs phase most loaded references are NOT in the
 * collection set, so this test removes the dominant share of slow-path calls. Non-strong references
 * skip it: during the weak-roots window the stub must run even for non-collection-set referents (to
 * return null for unreachable ones).</li>
 * <li>Out-of-line slow path: call the (uninterruptible, register-preserving) runtime stub with the
 * reference and the address it was loaded from. The stub returns the canonical (to-space)
 * reference and self-heals the load location (CAS from the stale to the canonical value), so
 * subsequent loads of the same slot take the fast path.</li>
 * </ol>
 */
@Opcode("SHENANDOAH_LRB")
public class AMD64SubstrateShenandoahLoadRefBarrierOp extends AMD64LIRInstruction {
    public static final LIRInstructionClass<AMD64SubstrateShenandoahLoadRefBarrierOp> TYPE = LIRInstructionClass.create(AMD64SubstrateShenandoahLoadRefBarrierOp.class);

    /** The canonicalized reference (output). */
    @Def({REG, HINT}) private AllocatableValue result;

    /** The reference that was just loaded (input). */
    @Use({REG}) private AllocatableValue object;

    /** The address of the memory location the reference was loaded from. */
    @Alive({COMPOSITE}) private AMD64AddressValue loadAddress;

    @Temp({REG}) private AllocatableValue callArg0;
    @Temp({REG}) private AllocatableValue callArg1;
    @Temp({REG}) private AllocatableValue callRet;

    /** How the slow path calls the runtime stub. */
    private final AMD64SubstrateShenandoahBarrierSetLIRGenerator.StubCall stubCall;

    private final ReferenceStrength strength;

    private final boolean notNull;
    private final boolean unsignedOffset;

    public AMD64SubstrateShenandoahLoadRefBarrierOp(AllocatableValue result, AllocatableValue object, AMD64AddressValue loadAddress,
                    ForeignCallLinkage callTarget, AMD64SubstrateShenandoahBarrierSetLIRGenerator.StubCall stubCall, ReferenceStrength strength, boolean notNull, boolean unsignedOffset) {
        super(TYPE);
        this.result = result;
        this.object = object;
        this.loadAddress = loadAddress;
        this.callArg0 = callTarget.getOutgoingCallingConvention().getArgument(0);
        this.callArg1 = callTarget.getOutgoingCallingConvention().getArgument(1);
        this.callRet = callTarget.getOutgoingCallingConvention().getReturn();
        GraalError.guarantee(!asRegister(callRet).equals(asRegister(callArg0)) && !asRegister(callRet).equals(asRegister(callArg1)), "Indirect target must not alias a barrier argument");
        this.stubCall = stubCall;
        this.strength = strength;
        this.notNull = notNull;
        this.unsignedOffset = unsignedOffset;
    }

    @Override
    public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
        Register thread = ReservedRegisters.singleton().getThreadRegister();
        Register objReg = asRegister(object);
        Register resReg = asRegister(result);
        AMD64Address loadAddr = loadAddress.toAddress(masm);

        Label done = new Label();
        Label slowPath = new Label();

        // Consume the input here. The result can reuse its register when the input dies.
        if (!resReg.equals(objReg)) {
            masm.movq(resReg, objReg);
        }
        // Early isolate creation may load references before installing the thread register.
        masm.testq(thread, thread);
        masm.jccb(ConditionFlag.Zero, done); // Skips only the state test and one branch.

        // Read only the state byte. Non-strong barriers must also run during weak processing,
        // even in cycles without evacuation.
        int mask = ShenandoahConstants.GC_STATE_HAS_FORWARDED;
        if (strength != ReferenceStrength.STRONG) {
            mask |= ShenandoahConstants.GC_STATE_WEAK_ROOTS;
        }
        AMD64SubstrateShenandoahBarrierSetLIRGenerator.testGCState(masm, thread, mask);
        masm.jcc(ConditionFlag.NotZero, slowPath);
        masm.bind(done);

        crb.getLIR().addSlowPath(this, () -> {
            masm.bind(slowPath);
            Label resume = new Label();
            if (!notNull) {
                // A decompressed null can be the heap base. A value passed directly can be zero.
                // Neither encoding may index the biased map or reach the runtime stub.
                masm.cmpq(resReg, ReservedRegisters.singleton().getHeapBaseRegister());
                if (unsignedOffset) {
                    // heapBase + (zeroExtend(offset32) << shift) is strictly above heapBase for
                    // every non-null object. One unsigned comparison excludes both nulls.
                    masm.jcc(ConditionFlag.BelowEqual, resume);
                } else {
                    masm.jcc(ConditionFlag.Equal, resume);
                    masm.testq(resReg, resReg);
                    masm.jcc(ConditionFlag.Zero, resume);
                }
            }

            // The argument registers are already reserved. Use them as scratch until the call.
            Register arg0 = asRegister(callArg0);
            Register arg1 = asRegister(callArg1);
            Register ret = asRegister(callRet);
            if (strength == ReferenceStrength.STRONG) {
                masm.movq(arg0, resReg);
                masm.shrq(arg0, ShenandoahConstants.logOfHeapRegionGrainBytes());
                masm.movq(arg1, new AMD64Address(thread, ShenandoahConstants.csetMapAddressOffset()));
                masm.cmpb(new AMD64Address(arg1, arg0, Stride.S1), 0);
                masm.jcc(ConditionFlag.Zero, resume);
            }

            // Keep the load address alive for self-healing. The return register is distinct
            // from the argument registers and can hold the indirect call target until the call.
            masm.leaq(arg1, loadAddr);
            masm.movq(arg0, resReg);
            stubCall.emit(crb, masm, ret);
            masm.movq(resReg, ret);
            masm.bind(resume);
            masm.jmp(done);
        });
    }
}
