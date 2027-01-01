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

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.CalleeSavedRegisters;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahBarrierSupport;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallLinkage;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.jvmci.shared.meta.SharedMethod;

import jdk.graal.compiler.asm.Label;
import jdk.graal.compiler.asm.amd64.AMD64Address;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.ConditionFlag;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.core.common.spi.ForeignCallLinkage;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.lir.LIRInstructionClass;
import jdk.graal.compiler.lir.Opcode;
import jdk.graal.compiler.lir.amd64.AMD64AddressValue;
import jdk.graal.compiler.lir.amd64.AMD64LIRInstruction;
import jdk.graal.compiler.lir.amd64.AMD64Move.UncompressPointerOp;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.graal.compiler.nodes.gc.shenandoah.ShenandoahLoadRefBarrierNode.ReferenceStrength;

import jdk.vm.ci.code.CallingConvention;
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
 * <li>Only strong references can use the collection-set filter. Share that test at the
 * stub entry, before saving any registers. Weak and phantom referents can be unreachable
 * even when their regions are outside the collection set.</li>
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
    @Def({REG}) private AllocatableValue result;

    /** The reference that was just loaded (input). */
    @Use({REG, HINT}) private AllocatableValue object;

    /** The address of the memory location the reference was loaded from. */
    @Alive({COMPOSITE}) private AMD64AddressValue loadAddress;

    @Temp({REG}) private AllocatableValue callArg0;
    @Temp({REG}) private AllocatableValue callArg1;

    /** How the slow path calls the runtime stub. */
    private final AMD64SubstrateShenandoahBarrierSetLIRGenerator.StubCall stubCall;

    private final ReferenceStrength strength;

    private final boolean notNull;
    private final boolean unsignedOffset;

    private final boolean compressedInput;

    public AMD64SubstrateShenandoahLoadRefBarrierOp(AllocatableValue result, AllocatableValue object, AMD64AddressValue loadAddress,
                    ForeignCallLinkage callTarget, AMD64SubstrateShenandoahBarrierSetLIRGenerator.StubCall stubCall, ReferenceStrength strength, boolean notNull, boolean unsignedOffset,
                    boolean compressedInput) {
        super(TYPE);
        this.result = result;
        this.object = object;
        this.loadAddress = loadAddress;
        this.callArg0 = callTarget.getOutgoingCallingConvention().getArgument(0);
        this.callArg1 = callTarget.getOutgoingCallingConvention().getArgument(1);

        GraalError.guarantee(!asRegister(result).equals(asRegister(callArg0)) && !asRegister(result).equals(asRegister(callArg1)), "Indirect target must not alias a barrier argument");
        this.stubCall = stubCall;
        this.strength = strength;
        this.notNull = notNull;
        this.unsignedOffset = unsignedOffset;
        this.compressedInput = compressedInput;
    }

    private static boolean useSharedFilter() {
        // Only use the leaf return when the stub preserves every allocatable register
        // other than the result. Keep the original caller sequence for special returns.
        return CalleeSavedRegisters.supportedByPlatform() && !SubstrateControlFlowIntegrity.useSoftwareCFI();
    }

    private static void testCollectionSet(AMD64MacroAssembler masm, Register object, Register scratch, Register thread) {
        if (!scratch.equals(object)) {
            masm.movq(scratch, object);
        }
        masm.shrq(scratch, ShenandoahConstants.logOfHeapRegionGrainBytes());
        masm.addq(scratch, new AMD64Address(thread, ShenandoahConstants.csetMapAddressOffset()));
        masm.cmpb(new AMD64Address(scratch), 0);
    }

    /**
     * Callers check the thread state. Wide callers also filter nulls. Keep the complete
     * object and slot arguments intact for the runtime. The only scratch register available
     * before the callee-save prologue is the result. A miss returns with the stack untouched.
     */
    static void emitStrongFilter(CompilationResultBuilder crb, AMD64MacroAssembler masm, SharedMethod method, CallingConvention convention) {
        if (!useSharedFilter()) {
            return;
        }
        // A native generator running Shenandoah can emit code for a different collector.
        var calls = (SubstrateForeignCallsProvider) crb.getForeignCalls();
        if (!calls.hasForeignCall(ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER)) {
            return;
        }
        boolean compressed = method.equals(((SubstrateForeignCallLinkage) crb.getForeignCalls().lookupForeignCall(ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER_NARROW)).getMethod());
        if (!compressed && !method.equals(((SubstrateForeignCallLinkage) crb.getForeignCalls().lookupForeignCall(ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER)).getMethod())) {
            return;
        }
        Register obj = asRegister(convention.getArgument(0));
        Register ret = asRegister(convention.getReturn());
        Register thread = ReservedRegisters.singleton().getThreadRegister();
        GraalError.guarantee(method.hasCalleeSavedRegisters() && !ret.equals(obj) && !ret.equals(asRegister(convention.getArgument(1))), "Unexpected load barrier ABI");

        Label inCollectionSet = new Label();
        if (compressed) {
            // A null offset must never index the biased collection-set map. Decode only into
            // the scratch register, leaving the original argument intact for both exits.
            Label unchanged = new Label();
            masm.testl(obj, obj);
            masm.jccb(ConditionFlag.Zero, unchanged);
            CompressEncoding encoding = ImageSingletons.lookup(CompressEncoding.class);
            UncompressPointerOp.emitUncompressWithBaseRegister(masm, ret, ReservedRegisters.singleton().getHeapBaseRegister(), obj, encoding.getShift(), false);
            testCollectionSet(masm, ret, ret, thread);
            masm.jccb(ConditionFlag.NotZero, inCollectionSet);
            masm.bind(unchanged);
            masm.movl(ret, obj);
        } else {
            testCollectionSet(masm, obj, ret, thread);
            masm.jccb(ConditionFlag.NotZero, inCollectionSet);
            masm.movq(ret, obj);
        }
        masm.ret(0);
        masm.bind(inCollectionSet);
    }

    @Override
    public void emitCode(CompilationResultBuilder crb, AMD64MacroAssembler masm) {
        Register thread = ReservedRegisters.singleton().getThreadRegister();
        Register objReg = asRegister(object);
        Register resReg = asRegister(result);
        AMD64Address loadAddr = loadAddress.toAddress(masm);

        Label done = new Label();
        Label slowPath = new Label();

        // A DWORD load already clears the upper half of the register. Keep it encoded
        // so consumers can fold the heap base and scale into their addressing mode.
        if (!resReg.equals(objReg)) {
            if (compressedInput) {
                masm.movl(resReg, objReg);
            } else {
                masm.movq(resReg, objReg);
            }
        }
        AMD64SubstrateShenandoahBarrierSetLIRGenerator.skipIfUnattached(crb, masm, thread, done);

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
            Register heapBase = ReservedRegisters.singleton().getHeapBaseRegister();
            Register objArg = asRegister(callArg0);
            Register slotArg = asRegister(callArg1);
            Label resume = new Label();
            if (compressedInput) {
                // The shared stub checks zero before decoding. On platforms without the
                // shared filter keep the null check here and let the native stub test the set.
                if (!notNull && !useSharedFilter()) {
                    masm.testl(resReg, resReg);
                    masm.jcc(ConditionFlag.Zero, resume);
                }
                masm.movl(objArg, resReg);
            } else {
                if (!notNull) {
                    skipNull(masm, resReg, heapBase, resume);
                }
                masm.movq(objArg, resReg);
                if (strength == ReferenceStrength.STRONG && !useSharedFilter()) {
                    testCollectionSet(masm, objArg, slotArg, thread);
                    masm.jcc(ConditionFlag.Zero, resume);
                }
            }
            masm.leaq(slotArg, loadAddr);
            stubCall.emit(crb, masm, resReg);
            masm.bind(resume);
            masm.jmp(done);
        });
    }

    private void skipNull(AMD64MacroAssembler masm, Register resReg, Register heapBase, Label resume) {
        // A decompressed null can be the heap base. A value passed directly can be zero.
        // Neither encoding may index the biased map or reach the runtime stub.
        masm.cmpq(resReg, heapBase);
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
}
