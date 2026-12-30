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

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.code.ImageCodeInfoProvider;
import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahBarrierSupport;
import com.oracle.svm.core.graal.code.SubstrateBackend;
import com.oracle.svm.core.graal.meta.KnownOffsets;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallLinkage;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.jvmci.shared.meta.SharedMethod;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.SubstrateUtil;

import jdk.graal.compiler.asm.Label;
import jdk.graal.compiler.asm.amd64.AMD64Address;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.AMD64MIOp;
import jdk.graal.compiler.asm.amd64.AMD64Assembler.ConditionFlag;
import jdk.graal.compiler.asm.amd64.AMD64BaseAssembler.OperandSize;
import jdk.graal.compiler.asm.amd64.AMD64MacroAssembler;
import jdk.graal.compiler.core.amd64.AMD64LIRGenerator;
import jdk.graal.compiler.core.amd64.AMD64ReadBarrierSetLIRGenerator;
import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.core.common.LIRKind;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.core.common.memory.BarrierType;
import jdk.graal.compiler.core.common.memory.MemoryExtendKind;
import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.core.common.spi.ForeignCallLinkage;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.lir.LIRFrameState;
import jdk.graal.compiler.lir.Variable;
import jdk.graal.compiler.lir.amd64.AMD64AddressValue;
import jdk.graal.compiler.lir.amd64.AMD64Call;
import jdk.graal.compiler.lir.amd64.AMD64Move.CompareAndSwapOp;
import jdk.graal.compiler.lir.asm.CompilationResultBuilder;
import jdk.graal.compiler.lir.gen.LIRGeneratorTool;
import jdk.graal.compiler.lir.gen.ShenandoahBarrierSetLIRGeneratorTool;
import jdk.graal.compiler.nodes.gc.shenandoah.ShenandoahLoadRefBarrierNode;
import jdk.vm.ci.amd64.AMD64Kind;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.code.RegisterValue;
import jdk.vm.ci.meta.AllocatableValue;
import jdk.vm.ci.meta.Value;

/**
 * AMD64 LIR generation for the Shenandoah barriers on SubstrateVM (Native Image / AOT).
 *
 * The shared {@link jdk.graal.compiler.nodes.gc.shenandoah.ShenandoahBarrierSet} inserts the
 * barrier nodes ({@link jdk.graal.compiler.nodes.gc.shenandoah.ShenandoahSATBBarrierNode},
 * {@link ShenandoahLoadRefBarrierNode}) into the graph. This class lowers them to LIR.
 *
 * Like in the HotSpot backend
 * {@link jdk.graal.compiler.hotspot.amd64.shenandoah.AMD64HotSpotShenandoahBarrierSetLIRGenerator},
 * which this class is derived from, each barrier is lowered to an inlined fast-path that tests
 * the per-thread {@code gc_state} (the SATB pre-write barrier checks the marking bit; the
 * load-reference barrier checks the has-forwarded bit, plus the weak-roots bit for non-strong
 * references) and only falls through to an (uninterruptible, leaf) foreign call into the
 * Shenandoah C++ library on the slow path. See {@link AMD64SubstrateShenandoahSATBBarrierOp} and
 * {@link AMD64SubstrateShenandoahLoadRefBarrierOp}.
 */
public class AMD64SubstrateShenandoahBarrierSetLIRGenerator implements ShenandoahBarrierSetLIRGeneratorTool, AMD64ReadBarrierSetLIRGenerator {

    /**
     * How a barrier slow path calls its runtime stub.
     * <p>
     * AOT-compiled code calls the stub directly. Runtime-compiled code (e.g., Truffle JIT code) must
     * not contain direct calls, because it is not patched when it is installed (see
     * {@code RuntimeCodeInstaller}). Other foreign calls in such code are therefore emitted as
     * indirect calls whose target is computed from the code start of the image code (see
     * {@code SubstrateAMD64LIRGenerator.emitIndirectForeignCallAddress}). The barrier slow paths do
     * the same, but only on the slow path, so that the inlined fast paths stay as cheap as in AOT
     * code: the image code info object is in the image heap, which is at a fixed displacement from
     * the heap base, so its code start can be loaded with a single heap-base-relative load.
     */
    static final class StubCall {
        private final SharedMethod target;
        private final boolean indirect;
        /** Displacement of the code start field of the stub's image code info from the heap base. */
        private final int codeStartDisplacement;
        /** Offset of the stub in the image code. */
        private final int codeOffset;

        private StubCall(SharedMethod target, boolean indirect, int codeStartDisplacement, int codeOffset) {
            this.target = target;
            this.indirect = indirect;
            this.codeStartDisplacement = codeStartDisplacement;
            this.codeOffset = codeOffset;
        }

        static StubCall create(ForeignCallLinkage linkage) {
            SharedMethod target = (SharedMethod) ((SubstrateForeignCallLinkage) linkage).getMethod();
            if (SubstrateUtil.HOSTED || !SubstrateBackend.shouldEmitOnlyIndirectCalls()) {
                return new StubCall(target, false, 0, 0);
            }
            /* Runtime compilation: this code runs in the image, so the image heap is mapped. */
            Object imageCodeInfo = ImageCodeInfoProvider.getImageCodeInfo(target);
            long displacement = Word.objectToUntrackedPointer(imageCodeInfo).subtract(KnownIntrinsics.heapBase()).rawValue() +
                            KnownOffsets.singleton().getImageCodeInfoCodeStartOffset();
            GraalError.guarantee(NumUtil.isInt(displacement), "image code info too far from the heap base: %d", displacement);
            return new StubCall(target, true, (int) displacement, target.getImageCodeOffset());
        }

        /** Emits the call. {@code scratch} may be clobbered and must not be an argument register. */
        void emit(CompilationResultBuilder crb, AMD64MacroAssembler masm, Register scratch) {
            if (!indirect) {
                AMD64Call.directCall(crb, masm, target, null, false, null);
            } else {
                assert !scratch.equals(Register.None);
                masm.movq(scratch, new AMD64Address(ReservedRegisters.singleton().getHeapBaseRegister(), codeStartDisplacement));
                masm.addq(scratch, codeOffset);
                AMD64Call.indirectCall(crb, masm, scratch, target, null);
            }
        }
    }

    /**
     * Ordinary Java methods read the stack boundary through the thread register on entry, either
     * in the prologue or in the stack overflow check snippet. Runtime compilations (including
     * Truffle and Ristretto) use the snippet inserted by InsertStackOverflowCheckPhase. Only
     * apply this reasoning to the ordinary runtime frame, excluding specialized frame contexts
     * such as interpreter and deoptimization stubs. Retain the guard on entry points and code
     * that can run before attachment or after detachment, including uninterruptible helpers.
     */
    static void skipIfUnattached(CompilationResultBuilder crb, AMD64MacroAssembler masm, Register thread, Label done) {
        if (crb.frameContext instanceof SubstrateAMD64Backend.SubstrateAMD64FrameContext frame &&
                        (SubstrateUtil.HOSTED || frame.getClass() == SubstrateAMD64Backend.SubstrateAMD64FrameContext.class)) {
            SharedMethod method = frame.method;
            if (method.needStackOverflowCheck() && !method.isEntryPoint() && !method.isForeignCallTarget() && !method.isSnippet()) {
                return;
            }
        }
        masm.testq(thread, thread);
        masm.jcc(ConditionFlag.Zero, done);
    }

    /** Test the state byte in memory without a partial-register write or a scratch register. */
    static void testGCState(AMD64MacroAssembler masm, Register thread, int mask) {
        AMD64MIOp.TESTB.emit(masm, OperandSize.BYTE, new AMD64Address(thread, ShenandoahConstants.gcStateOffset()), mask);
    }

    @Override
    public Value emitLoadReferenceBarrier(LIRGeneratorTool tool, Value obj, Value address, ShenandoahLoadRefBarrierNode.ReferenceStrength strength, boolean narrow, boolean notNull) {
        /*
         * Select the runtime stub by reference strength: the WEAK/PHANTOM variants additionally
         * return null for an unreachable (unmarked) referent during the concurrent weak-roots phase,
         * preventing a mutator from resurrecting a dead, never-evacuated collection-set object (the
         * inline fast path already takes the slow path in that window via the WEAK_ROOTS gc_state
         * bit; see AMD64SubstrateShenandoahLoadRefBarrierOp).
         */
        // A narrow reference can also be a full-width relative pointer. Only 32-bit offsets
        // decoded against the heap base give the load barrier an unsigned lower bound.
        CompressEncoding encoding = narrow && ObjectLayout.singleton().getReferenceSize() == Integer.BYTES ? ImageSingletons.lookup(CompressEncoding.class) : null;
        boolean unsignedOffset = encoding != null && encoding.hasBase();
        // The narrow flag describes the slot. Only ordinary strong loads can also pass the
        // encoded DWORD through the barrier. Preserve its compressed reference kind in RAX.
        boolean compressedInput = obj.getPlatformKind() == AMD64Kind.DWORD;
        if (compressedInput) {
            GraalError.guarantee(unsignedOffset && strength == ShenandoahLoadRefBarrierNode.ReferenceStrength.STRONG && obj.getValueKind(LIRKind.class).isCompressedReference(0),
                            "Unexpected compressed load barrier operand");
        }
        SubstrateForeignCallDescriptor descriptor = switch (strength) {
            case STRONG -> compressedInput ? ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER_NARROW : ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER;
            case WEAK -> ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER_WEAK;
            case PHANTOM -> ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER_PHANTOM;
        };
        ForeignCallLinkage linkage = tool.getForeignCalls().lookupForeignCall(descriptor);
        // Both paths define the stub's return register. Give the move out of it to the
        // allocator so it can coalesce with subsequent uses and avoid a move after every call.
        RegisterValue result = ((RegisterValue) linkage.getOutgoingCallingConvention().getReturn()).getRegister().asValue(obj.getValueKind());
        AMD64AddressValue loadAddress = ((AMD64LIRGenerator) tool).asAddressValue(address);
        tool.getResult().getFrameMapBuilder().callsMethod(linkage.getOutgoingCallingConvention());
        tool.append(new AMD64SubstrateShenandoahLoadRefBarrierOp(result, tool.asAllocatable(obj), loadAddress, linkage, StubCall.create(linkage), strength, notNull, unsignedOffset, compressedInput));
        return tool.emitMove(result);
    }

    @Override
    public void emitPreWriteBarrier(LIRGeneratorTool tool, Value address, AllocatableValue expectedObject, boolean narrow, boolean nonNull) {
        /*
         * If a pre-value is provided (for compare-and-swap / atomic read-write that's the expected
         * value being replaced, for reference-get it is the loaded referent) we must enqueue exactly
         * that value.
         * The compiler already uncompressed it, so it is a full-width oop. We must not re-load the
         * current field value in that case: for a contended CAS the field may hold a different value
         * than the one the CAS actually replaces, so re-loading would enqueue the wrong reference and
         * miss the replaced one. Only for a plain store (no pre-value, expectedObject == ILLEGAL) do
         * we load the current (pre-write) field value inside the barrier op.
         */
        boolean valuePassed = !Value.ILLEGAL.equals(expectedObject);
        // A value-passed pre-value is already uncompressed, so it is enqueued as a wide reference.
        boolean useNarrow = narrow && !valuePassed;
        ForeignCallLinkage linkage = tool.getForeignCalls().lookupForeignCall(
                        useNarrow ? ShenandoahBarrierSupport.ForeignCalls.PRE_WRITE_BARRIER_NARROW : ShenandoahBarrierSupport.ForeignCalls.PRE_WRITE_BARRIER_WIDE);
        AMD64AddressValue addr = ((AMD64LIRGenerator) tool).asAddressValue(address);
        StubCall stubCall = StubCall.create(linkage);
        AllocatableValue preValue = valuePassed ? expectedObject : Value.ILLEGAL;
        // A wide (uncompressed) reference is always a full machine word. A narrow (compressed)
        // reference occupies 'referenceSize' bytes: 8 with isolates but without size-reducing
        // compression (Graal CE, where a narrow reference is an 8-byte heap-base-relative offset),
        // or 4 with size-reducing compressed references. Loading only 32 bits of an 8-byte narrow
        // reference would truncate the offset and corrupt the SATB pre-value for heaps > 4 GB.
        // A value-passed pre-value is always a full word.
        boolean loadWordSized = !useNarrow || ObjectLayout.singleton().getReferenceSize() == 8;
        CompressEncoding narrowEncoding = useNarrow ? ImageSingletons.lookup(CompressEncoding.class) : null;
        AllocatableValue tmp = tool.newVariable(LIRKind.value(AMD64Kind.QWORD));
        tool.getResult().getFrameMapBuilder().callsMethod(linkage.getOutgoingCallingConvention());
        tool.append(new AMD64SubstrateShenandoahSATBBarrierOp(addr, tmp, preValue, linkage, stubCall, loadWordSized, narrowEncoding, nonNull));
    }

    @Override
    public void emitCardBarrier(LIRGeneratorTool lirTool, Value address) {
        /*
         * Card-marking (post-write) barrier of generational mode. Only emitted when the image was
         * built with -H:ShenandoahGCMode=generational (see SubstrateShenandoahBarrierSet).
         */
        AMD64AddressValue addr = ((AMD64LIRGenerator) lirTool).asAddressValue(address);
        AllocatableValue tmp = lirTool.newVariable(LIRKind.value(AMD64Kind.QWORD));
        AllocatableValue tmp2 = lirTool.newVariable(LIRKind.value(AMD64Kind.QWORD));
        lirTool.append(new AMD64SubstrateShenandoahCardBarrierOp(addr, tmp, tmp2));
    }

    @Override
    public Value emitAtomicReadAndWrite(LIRGeneratorTool tool, LIRKind readKind, Value address, Value newValue, BarrierType barrierType) {
        /*
         * getAndSet needs no location heal: the xchg unconditionally overwrites the field with
         * newValue (a to-space reference provided by the mutator), so it cannot leave a stale
         * from-space pointer in the field, and the load-reference barrier inserted as a separate node
         * canonicalizes the returned old value. (Unlike compare-and-swap, there is no from-space
         * false-negative to avoid here - see AMD64SubstrateShenandoahCASHealOp / emitCompareAndSwapOp.)
         */
        return tool.emitAtomicReadAndWrite(readKind, address, newValue, BarrierType.NONE);
    }

    @Override
    public void emitCompareAndSwapOp(LIRGeneratorTool tool, boolean isLogic, LIRKind accessKind, AMD64Kind memKind, RegisterValue raxValue, AMD64AddressValue address, AllocatableValue newValue,
                    BarrierType barrierType) {
        /*
         * For an oop CAS, first self-heal the field location so that a concurrent evacuation cannot
         * cause a false negative: without this, a plain CAS whose field momentarily holds a from-space
         * pointer would spuriously fail and leave that stale from-space pointer in the field (later
         * crashing concurrent marking). This mirrors HotSpot's "fix up early" atomic barrier model
         * (JDK-8384080 / JDK-8383810). A primitive CAS (barrierType == NONE) needs no barrier.
         */
        if (barrierType != BarrierType.NONE) {
            /*
             * The heal op clobbers rax (its inline CAS-heal uses cmpxchg). Preserve the CAS expected
             * value (which lives in rax) across it.
             */
            Variable savedExpected = tool.newVariable(raxValue.getValueKind());
            tool.emitMove(savedExpected, raxValue);
            emitLocationHeal(tool, address);
            tool.emitMove(raxValue, savedExpected);
        }
        ((AMD64LIRGenerator) tool).append(new CompareAndSwapOp(memKind, raxValue, address, raxValue, newValue));
    }

    /**
     * Emit a self-healing load-reference barrier on the location {@code address}: if the field holds a
     * from-space pointer, heal it to its to-space value before the following plain atomic. See
     * {@link AMD64SubstrateShenandoahCASHealOp} and {@code svm_gc_load_reference_barrier_heal}.
     */
    private static void emitLocationHeal(LIRGeneratorTool tool, AMD64AddressValue address) {
        ForeignCallLinkage healLinkage = tool.getForeignCalls().lookupForeignCall(ShenandoahBarrierSupport.ForeignCalls.LOAD_REFERENCE_BARRIER_HEAL);
        CompressEncoding oopEncoding = ImageSingletons.lookup(CompressEncoding.class);
        int narrowShift = oopEncoding.getShift();
        // The inline path needs a heap-base-relative encoding (always true for SubstrateVM Shenandoah)
        // to decode the field value to an object address.
        boolean canInlineCsetCheck = oopEncoding.hasBase();
        boolean loadWordSized = ObjectLayout.singleton().getReferenceSize() == 8;
        AllocatableValue tmp = tool.newVariable(LIRKind.value(AMD64Kind.QWORD));
        AllocatableValue obj = canInlineCsetCheck ? tool.newVariable(LIRKind.value(AMD64Kind.QWORD)) : Value.ILLEGAL;
        tool.getResult().getFrameMapBuilder().callsMethod(healLinkage.getOutgoingCallingConvention());
        tool.append(new AMD64SubstrateShenandoahCASHealOp(address, tmp, obj, healLinkage, StubCall.create(healLinkage), loadWordSized, narrowShift));
    }

    @Override
    public Variable emitBarrieredLoad(LIRGeneratorTool tool, LIRKind kind, Value address, LIRFrameState state, MemoryOrderMode memoryOrder, BarrierType barrierType) {
        /* The load-reference barrier is inserted as a separate node, so emit a plain load here. */
        return tool.getArithmetic().emitLoad(kind, address, state, memoryOrder, MemoryExtendKind.DEFAULT);
    }
}
