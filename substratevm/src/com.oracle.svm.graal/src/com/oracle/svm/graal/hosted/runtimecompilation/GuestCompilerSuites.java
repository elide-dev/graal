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
package com.oracle.svm.graal.hosted.runtimecompilation;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.amd64.AMD64AddressLoweringAndMaskingByNodePhase;
import com.oracle.svm.core.graal.code.SubstrateRuntimeConstantBlindingPhase;
import com.oracle.svm.core.graal.phases.CollectDeoptimizationSourcePositionsPhase;
import com.oracle.svm.core.graal.phases.DeadStoreRemovalPhase;
import com.oracle.svm.core.graal.phases.OptimizeExceptionPathsPhase;
import com.oracle.svm.core.graal.phases.RemoveUnwindPhase;
import com.oracle.svm.core.graal.phases.SubstrateSafepointInsertionPhase;
import com.oracle.svm.core.graal.stackvalue.StackValueRecursionDepthPhase;
import com.oracle.svm.core.graal.stackvalue.StackValueSlotAssignmentPhase;
import com.oracle.svm.graal.meta.GuestRuntimeSuites;
import com.oracle.svm.hosted.SharedArenaSupport;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.phases.BasePhase;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.AddressLoweringByNodePhase;
import jdk.graal.compiler.phases.common.TransplantGraphsPhase;
import jdk.graal.compiler.phases.constantblinding.ConstantPreBlindingPhase;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Describe the phase order selected by the builder without exporting any phase instances. */
final class GuestCompilerSuites {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType factory = guest.lookupType(GuestRuntimeSuites.class);

    JavaConstant create(Suites suites, boolean firstTier) {
        var create = guest.lookupMethod(factory, "create", boolean.class, boolean.class, Object[].class, Object[].class, Object[].class);
        return guest.invokeStatic(create, JavaConstant.forBoolean(firstTier || SubstrateOptions.useEconomyCompilerConfig()), JavaConstant.forBoolean(firstTier),
                        plan(suites.getHighTier(), firstTier), plan(suites.getMidTier(), firstTier), plan(suites.getLowTier(), firstTier));
    }

    JavaConstant createLIR(boolean firstTier) {
        var create = guest.lookupMethod(factory, "createLIR", boolean.class, boolean.class);
        return guest.invokeStatic(create, JavaConstant.forBoolean(firstTier || SubstrateOptions.useEconomyCompilerConfig()), JavaConstant.forBoolean(SubstrateOptions.useFramePointerPhase()));
    }

    private JavaConstant plan(PhaseSuite<?> tier, boolean firstTier) {
        JavaConstant[] entries = tier.getPhases().stream().map(phase -> entry(phase, firstTier)).toArray(JavaConstant[]::new);
        return guest.asArrayConstant(guest.lookupType(Object.class), entries);
    }

    private JavaConstant entry(BasePhase<?> phase, boolean firstTier) {
        Class<?> type = phase.getClass();
        if (phase instanceof TransplantGraphsPhase transplant) {
            var ctor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(type), guest.lookupType(Suites.class));
            return guest.invoke(ctor, null, create(transplant.getSuitesForLateCallee(), firstTier));
        }
        if (phase instanceof AddressLoweringByNodePhase) {
            VMError.guarantee(type == AddressLoweringByNodePhase.class || type == AMD64AddressLoweringAndMaskingByNodePhase.class, "Unsupported address lowering phase %s", type);
            var create = guest.lookupMethod(factory, "addressLowering", boolean.class);
            return guest.invokeStatic(create, JavaConstant.forBoolean(type == AMD64AddressLoweringAndMaskingByNodePhase.class));
        }
        if (type == PhaseSuite.class && SharedArenaSupport.isAvailable()) {
            return SharedArenaSupport.singleton().createGuestSharedArenaPhase((PhaseSuite<?>) phase);
        }
        // Only known, stateless feature contributions can be rebuilt using a zero-argument constructor.
        if (type == DeadStoreRemovalPhase.class || type == RemoveUnwindPhase.class || type == SubstrateSafepointInsertionPhase.class ||
                        type == StackValueRecursionDepthPhase.class || type == StackValueSlotAssignmentPhase.class || type == CollectDeoptimizationSourcePositionsPhase.class ||
                        type == ConstantPreBlindingPhase.class || type == SubstrateRuntimeConstantBlindingPhase.class || type == OptimizeExceptionPathsPhase.class ||
                        type.getName().equals("com.oracle.svm.core.graal.snippets.InsertStackOverflowCheckPhase") ||
                        type.getName().equals("com.oracle.svm.core.graal.amd64.AMD64ImageHeapAddressOptimizationPhase")) {
            return JVMCIReflectionUtil.newInstance(guest.lookupType(type));
        }
        return guest.getProviders().getConstantReflection().asJavaClass(guest.lookupType(type));
    }
}
