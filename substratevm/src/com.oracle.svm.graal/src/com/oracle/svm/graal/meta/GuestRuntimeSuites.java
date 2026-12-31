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
package com.oracle.svm.graal.meta;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.amd64.AMD64AddressLoweringAndMaskingByNodePhase;
import com.oracle.svm.core.graal.amd64.AMD64SubstrateSuitesCreator;
import com.oracle.svm.core.graal.amd64.SubstrateAMD64AddressLowering;
import com.oracle.svm.core.heap.ReferenceAccess;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.core.phases.CommunityCompilerConfiguration;
import jdk.graal.compiler.core.phases.EconomyCompilerConfiguration;
import jdk.graal.compiler.core.phases.MidTier;
import jdk.graal.compiler.lir.phases.LIRSuites;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.BasePhase;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.AddressLoweringByNodePhase;
import jdk.graal.compiler.phases.common.CanonicalizerPhase;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.vector.phases.LoopVectorizationPhase;

/**
 * Construct compiler phases in the VM where they will run. The builder supplies the final
 * ordering, including feature contributions. Standard phases come from the guest's own compiler
 * configuration, preserving the references between phases created together.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestRuntimeSuites {
    private GuestRuntimeSuites() {
    }

    static Suites create(boolean economy, boolean firstTier, Object[] high, Object[] mid, Object[] low) {
        var creator = creator(economy);
        OptionValues options = RuntimeOptionValues.singleton().get();
        if (!firstTier) {
            options = MidTier.runtimeCompilationDefaults(options);
        }
        Suites base = creator.createSuites(new OptionValues(options, LoopVectorizationPhase.Options.VectorizeDeopts, false), SubstrateTarget.getArchitecture());
        return new Suites(order(base.getHighTier(), high, false), order(base.getMidTier(), mid, economy), order(base.getLowTier(), low, false));
    }

    private static AMD64SubstrateSuitesCreator creator(boolean economy) {
        return new AMD64SubstrateSuitesCreator(economy ? new EconomyCompilerConfiguration() : new CommunityCompilerConfiguration());
    }

    static LIRSuites createLIR(boolean economy, boolean framePointer) {
        return creator(economy).createLIRSuites(RuntimeOptionValues.singleton().get(), framePointer);
    }

    static AddressLoweringByNodePhase addressLowering(boolean masked) {
        var lowering = new SubstrateAMD64AddressLowering(ReferenceAccess.singleton().getCompressEncoding());
        return masked ? new AMD64AddressLoweringAndMaskingByNodePhase(lowering) : new AddressLoweringByNodePhase(lowering);
    }

    /** Resolve each class once per occurrence, keeping distinct instances of repeated phases. */
    @SuppressWarnings("unchecked")
    public static <C extends CoreProviders> PhaseSuite<C> order(PhaseSuite<C> base, Object[] plan, boolean appendCanonicalizer) {
        Map<Class<?>, Deque<BasePhase<? super C>>> defaults = new IdentityHashMap<>();
        for (var phase : base.getPhases()) {
            defaults.computeIfAbsent(phase.getClass(), _ -> new ArrayDeque<>()).add(phase);
        }
        PhaseSuite<C> result = new PhaseSuite<>();
        for (Object entry : plan) {
            if (entry instanceof Class<?> type) {
                var matches = defaults.get(type);
                if (appendCanonicalizer && matches != null && matches.isEmpty() && type == CanonicalizerPhase.class) {
                    // The economy runtime pipeline adds a final single-shot canonicalization.
                    result.appendPhase(CanonicalizerPhase.createSingleShot());
                    appendCanonicalizer = false;
                } else {
                    VMError.guarantee(matches != null && !matches.isEmpty(), "Missing guest compiler phase %s", type);
                    result.appendPhase(matches.removeFirst());
                }
            } else {
                result.appendPhase((BasePhase<? super C>) entry);
            }
        }
        return result;
    }
}
