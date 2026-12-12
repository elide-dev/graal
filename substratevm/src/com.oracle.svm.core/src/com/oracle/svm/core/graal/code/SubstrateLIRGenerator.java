/*
 * Copyright (c) 2013, 2019, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.code;

import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.lir.gen.LIRGeneratorTool;
import jdk.vm.ci.code.CallingConvention;
import jdk.vm.ci.meta.AllocatableValue;
import jdk.vm.ci.meta.Value;

public interface SubstrateLIRGenerator extends LIRGeneratorTool {

    @Override
    default AllocatableValue getAdditionalReturnLocation(CallingConvention callingConvention, int index) {
        return ((SubstrateCallingConvention) callingConvention).getAdditionalReturnLocation(index);
    }

    void emitFarReturn(AllocatableValue result, Value sp, Value ip, boolean fromMethodWithCalleeSavedRegisters);

    void emitRawCopy(boolean disjoint, int elementByteSize, Value source, Value target, Value length, Enum<?> runtimeCheckedCPUFeature);

    void emitDeadEnd();

    void emitVerificationMarker(Object marker);

    void emitInstructionSynchronizationBarrier();

    void emitExitMethodAddressResolution(Value ip);

    /**
     * Reads the hardware shadow stack pointer, or 0 if no shadow stack is active. Only supported
     * when {@link com.oracle.svm.core.SubstrateControlFlowIntegrity#useShadowStack()} is true.
     */
    default Value emitReadShadowStackPointer() {
        throw VMError.shouldNotReachHere("Shadow stacks are not supported on this architecture");
    }

    /**
     * Pops hardware shadow stack entries until the shadow stack pointer equals {@code target}; a
     * no-op if no shadow stack is active. See {@link #emitReadShadowStackPointer()}.
     */
    default void emitShadowStackUnwind(Value target) {
        throw VMError.shouldNotReachHere("Shadow stacks are not supported on this architecture");
    }

    /** See {@link com.oracle.svm.core.graal.nodes.ShadowStackSwitchNode}. */
    default Value emitShadowStackSwitch(Value token) {
        throw VMError.shouldNotReachHere("Shadow stacks are not supported on this architecture");
    }

    /** See {@link com.oracle.svm.core.graal.nodes.ShadowStackPushBarrierNode}. */
    default Value emitShadowStackPushBarrier() {
        throw VMError.shouldNotReachHere("Shadow stacks are not supported on this architecture");
    }

    /** See {@link com.oracle.svm.core.graal.nodes.ShadowStackOffSlotNode}. */
    default void emitShadowStackOffSlot(boolean enter) {
        throw VMError.shouldNotReachHere("Shadow stacks are not supported on this architecture");
    }
}
