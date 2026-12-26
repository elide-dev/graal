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
package com.oracle.svm.hosted.code;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.phases.DeadStoreRemovalPhase;
import com.oracle.svm.core.graal.phases.RemoveUnwindPhase;
import com.oracle.svm.hosted.SubstrateOutlineBytecodeHandlerPhase;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.phases.priorityinline.SubstratePriorityInliningPhase;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.phases.OptimisticOptimizations;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.AbstractInliningPhase;
import jdk.graal.compiler.phases.common.HighTierLoweringPhase;
import jdk.graal.compiler.phases.tiers.HighTierContext;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaMethodProfile;

/**
 * Per-compilation state for explicit code archives. The normal hosted graph need not record
 * inlinees, and a folded call can leave no frame state. Observe every callee the Truffle host
 * and priority inliners explore, including cached and nested graphs, even if they later decline
 * to inline.
 */
public final class RoteInliningContext extends HighTierContext {
    /** A hosted inliner that reports its graph loads via {@link RoteInliningContext#recordHostCallee}. */
    public interface TrackedHostInliner {
    }

    private boolean hostCallee;
    private Suites remaining;
    private Set<HostedMethod> callees;

    RoteInliningContext(Providers providers, OptimisticOptimizations optimisticOpts, Suites suites) {
        super(providers, null, optimisticOpts);
        remaining = suites;
    }

    /**
     * Analysis discovers callees concurrently. Order equally likely synthetic targets before
     * either hosted inliner sees them, so inlining decisions and the archived graph agree.
     * Preserve the original order for ordinary builds and never reorder measured profiles.
     */
    public static Comparator<JavaMethodProfile.ProfiledMethod> syntheticMethodOrder() {
        if (!RoteCompilationCache.DEPENDENCIES || !RoteCompilationCache.supportsCodeArchives()) {
            return null;
        }
        return (a, b) -> HostedUniverse.METHOD_COMPARATOR.compare((HostedMethod) a.getMethod(), (HostedMethod) b.getMethod());
    }

    public void recordCallee(HostedMethod inlinee) {
        callees.add(inlinee);
    }

    public void recordHostCallee(HostedMethod inlinee) {
        hostCallee = true;
        recordCallee(inlinee);
    }

    boolean hasHostCallee() {
        return hostCallee;
    }

    Suites remaining() {
        return remaining;
    }

    static boolean mayInline(Suites suites) {
        if (SubstrateOptions.AOTPriorityInline.getValue()) {
            return true;
        }
        var phases = suites.getHighTier().getPhases();
        int first = !phases.isEmpty() && phases.getFirst() instanceof SubstrateOutlineBytecodeHandlerPhase ? 1 : 0;
        return first < phases.size() && phases.get(first) instanceof TrackedHostInliner;
    }

    /*
     * NativeImageGenerator places the store and unwind phases immediately after all hosted
     * inliners. Do not guess a boundary for a different compiler configuration. Suite objects
     * can be shared between workers, so neither the list nor its phases may be mutated here.
     */
    static int boundary(PhaseSuite<HighTierContext> high, boolean priority) {
        var phases = high.getPhases();
        int inliner = -1;
        for (int i = 0; i < phases.size(); i++) {
            var phase = phases.get(i);
            if (phase instanceof AbstractInliningPhase) {
                // TruffleFeature can prepend the host inliner to the hosted high tier.
                if ((i == 0 || i == 1 && phases.getFirst() instanceof SubstrateOutlineBytecodeHandlerPhase) && phase instanceof TrackedHostInliner) {
                    if (!priority) {
                        inliner = i;
                    }
                    continue;
                }
                if (!priority || inliner >= 0 || phase.getClass() != SubstratePriorityInliningPhase.class) {
                    return -1;
                }
                inliner = i;
            } else if (phase instanceof PhaseSuite<?> nested && hasInliner(nested)) {
                return -1;
            } else if (phase instanceof HighTierLoweringPhase && inliner < 0) {
                return -1;
            }
        }
        if (inliner < 0) {
            return -1;
        }
        int cleanup = inliner + 1;
        // BytecodeHandlerFeature and TruffleFeature both prepend phases. With no
        // priority inliner the handler outliner can sit between host inlining and cleanup.
        if (!priority && inliner == 0 && cleanup < phases.size() && phases.get(cleanup) instanceof SubstrateOutlineBytecodeHandlerPhase) {
            cleanup++;
        }
        if (cleanup + 1 >= phases.size() || !(phases.get(cleanup) instanceof DeadStoreRemovalPhase) || !(phases.get(cleanup + 1) instanceof RemoveUnwindPhase)) {
            return -1;
        }
        return cleanup + 2;
    }

    static int deoptBoundary(PhaseSuite<HighTierContext> high) {
        // Priority inlining and its cleanup sequence are absent on deoptimization targets.
        // Stop immediately after the tracked host inliner. Reject any other inlining phase.
        var phases = high.getPhases();
        int index = !phases.isEmpty() && phases.getFirst() instanceof SubstrateOutlineBytecodeHandlerPhase ? 1 : 0;
        if (index >= phases.size() || !(phases.get(index) instanceof TrackedHostInliner)) {
            return -1;
        }
        for (int i = index + 1; i < phases.size(); i++) {
            var phase = phases.get(i);
            if (phase instanceof AbstractInliningPhase || phase instanceof PhaseSuite<?> nested && hasInliner(nested)) {
                return -1;
            }
        }
        return index + 1;
    }

    boolean hasInliner() {
        return hasInliner(remaining.getHighTier());
    }

    private static boolean hasInliner(PhaseSuite<?> suite) {
        for (var phase : suite.getPhases()) {
            if (phase instanceof AbstractInliningPhase || phase instanceof PhaseSuite<?> nested && hasInliner(nested)) {
                return true;
            }
        }
        return false;
    }

    private void collectTargets(StructuredGraph graph) {
        // Canonicalization can erase a call before exploration. Some policies also decline
        // a call without fetching its graph. Include virtual calls even when the declared
        // target is abstract, since a profiled implementation can still be inlined.
        // Truffle host inlining can inspect targets independently of useForInlining().
        for (var invoke : graph.getInvokes()) {
            if (invoke.getTargetMethod() instanceof HostedMethod target && (invoke.getInvokeKind().isIndirect() || target.canBeInlined())) {
                if (callees == null) {
                    callees = new LinkedHashSet<>();
                }
                recordCallee(target);
            }
        }
    }

    /** On a miss the queue continues with the suffix, including when the fingerprint is rejected. */
    @SuppressWarnings("try")
    List<HostedMethod> runPrefix(StructuredGraph graph) {
        boolean deopt = ((HostedMethod) graph.method()).isDeoptTarget();
        if (deopt) {
            callees = new LinkedHashSet<>();
        }
        collectTargets(graph);
        if (callees == null) {
            return null;
        }
        var high = remaining.getHighTier();
        int index = deopt ? deoptBoundary(high) : boundary(high, SubstrateOptions.AOTPriorityInline.getValue());
        if (index < 0) {
            return null;
        }
        var prefix = new PhaseSuite<HighTierContext>();
        var suffix = new PhaseSuite<HighTierContext>();
        var phases = high.getPhases();
        for (int i = 0; i < phases.size(); i++) {
            (i < index ? prefix : suffix).appendPhase(phases.get(i));
        }
        var debug = graph.getDebug();
        try (DebugContext.Scope _ = debug.scope("GraalCompiler", graph, getCodeCache());
                        DebugContext.Scope _ = debug.scope("FrontEnd")) {
            prefix.apply(graph, this);
        } catch (Throwable t) {
            throw debug.handle(t);
        } finally {
            graph.checkCancellation();
        }
        remaining = new Suites(suffix, remaining.getMidTier(), remaining.getLowTier());
        return List.copyOf(callees);
    }
}
