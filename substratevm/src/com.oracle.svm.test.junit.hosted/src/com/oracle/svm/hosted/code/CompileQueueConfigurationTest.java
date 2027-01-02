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

import java.util.List;

import org.graalvm.collections.EconomicMap;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.GraalConfiguration;
import com.oracle.svm.core.graal.HostedOptimisticAliasingAnalysis;
import com.oracle.svm.core.graal.code.SubstrateSuitesCreatorProvider;
import com.oracle.svm.core.graal.phases.DeadStoreRemovalPhase;
import com.oracle.svm.core.graal.phases.RemoveUnwindPhase;
import com.oracle.svm.hosted.SubstrateOutlineBytecodeHandlerPhase;
import com.oracle.svm.hosted.code.CompileQueue.InliningTuning;

import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.core.phases.EconomyHighTier;
import jdk.graal.compiler.core.phases.EconomyLowTier;
import jdk.graal.compiler.core.phases.EconomyMarkFixReadsPhase;
import jdk.graal.compiler.core.phases.EconomyMidTier;
import jdk.graal.compiler.core.phases.LowTier;
import jdk.graal.compiler.core.phases.MidTier;
import jdk.graal.compiler.core.phases.HighTier;
import jdk.graal.compiler.duplication.phases.PullThroughPhiPhase;
import jdk.graal.compiler.guards.optimistic.memory.OptimisticAliasingAnalysisPhase;
import jdk.graal.compiler.lir.phases.AllocationStage;
import jdk.graal.compiler.lir.phases.EconomyAllocationStage;
import jdk.graal.compiler.loop.phases.AggressivePartialUnrollPhase;
import jdk.graal.compiler.loop.phases.CountedStripMiningPhase;
import jdk.graal.compiler.loop.phases.CountedStripMiningReassociationPhase;
import jdk.graal.compiler.loop.phases.LoopInversionPhase;
import jdk.graal.compiler.loop.phases.LoopRotationPhase;
import jdk.graal.compiler.loop.phases.NonCountedStripMiningPhase;
import jdk.graal.compiler.loop.phases.SimpleLoopPartialUnrollPhase;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.AbstractInliningPhase;
import jdk.graal.compiler.phases.common.FixReadsPhase;
import jdk.graal.compiler.phases.common.priorityinline.PriorityInliningPhase;
import jdk.graal.compiler.phases.schedule.PartialRedundancySchedulePhase;
import jdk.graal.compiler.phases.tiers.HighTierContext;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.vector.phases.ConditionalMoveOptimizationPhase;
import jdk.graal.compiler.vector.phases.LoopVectorizationPhase;
import jdk.graal.compiler.vector.phases.VectorLoweringPhaseSuite;
import jdk.graal.compiler.vector.replacements.VectorIntrinsics;

/// Verifies CE compile-queue suite and code-size configuration policies.
public class CompileQueueConfigurationTest {

    private static final class TestHostInliningPhase extends AbstractInliningPhase implements RoteInliningContext.TrackedHostInliner {
        @Override
        protected void runInlining(StructuredGraph graph, HighTierContext context) {
            Assert.fail("Inspecting the suite must never run its phases");
        }
    }

    @Test
    public void deoptCheckpointStopsAfterTrackedHostInlining() {
        var high = new PhaseSuite<HighTierContext>();
        Assert.assertEquals(-1, RoteInliningContext.deoptBoundary(high));
        high.appendPhase(new TestHostInliningPhase());
        Assert.assertEquals(1, RoteInliningContext.deoptBoundary(high));
        high.prependPhase(new SubstrateOutlineBytecodeHandlerPhase(null, null));
        Assert.assertEquals(2, RoteInliningContext.deoptBoundary(high));
        var nested = new PhaseSuite<HighTierContext>();
        nested.appendPhase(new TestHostInliningPhase());
        high.appendPhase(nested);
        Assert.assertEquals(-1, RoteInliningContext.deoptBoundary(high));
    }

    @Test
    public void postInliningRequiresTheExpectedHostedPhases() {
        var high = new PhaseSuite<HighTierContext>();
        high.appendPhase(new TestHostInliningPhase());
        high.appendPhase(new DeadStoreRemovalPhase());
        Assert.assertEquals(-1, RoteInliningContext.boundary(high, false));
        high.appendPhase(new RemoveUnwindPhase());
        Assert.assertEquals(3, RoteInliningContext.boundary(high, false));
        // If priority inlining is enabled the host inliner alone is insufficient.
        Assert.assertEquals(-1, RoteInliningContext.boundary(high, true));

        high.insertBeforePhase(DeadStoreRemovalPhase.class, new SubstrateOutlineBytecodeHandlerPhase(null, null));
        Assert.assertEquals(4, RoteInliningContext.boundary(high, false));
        high.removePhase(SubstrateOutlineBytecodeHandlerPhase.class);
        high.prependPhase(new SubstrateOutlineBytecodeHandlerPhase(null, null));
        Assert.assertEquals(4, RoteInliningContext.boundary(high, false));

        var nested = new PhaseSuite<HighTierContext>();
        nested.appendPhase(new TestHostInliningPhase());
        high.appendPhase(nested);
        Assert.assertEquals(-1, RoteInliningContext.boundary(high, false));
        Assert.assertEquals(5, high.getPhases().size());
    }

    @Test
    public void methodOptionsSeparateInterpreterSizeAndInliningPolicies() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        var cache = new CompileQueue.MethodOptionCache(defaults);
        for (InliningTuning tuning : InliningTuning.values()) {
            for (boolean interpreter : List.of(false, true)) {
                for (boolean size : List.of(false, true)) {
                    OptionValues options = cache.get(defaults, interpreter, size, tuning);
                    Assert.assertSame(options, cache.get(defaults, interpreter, size, tuning));
                    Assert.assertEquals(!interpreter, GraalOptions.OptFloatingReads.getValue(options));
                    Assert.assertEquals(size, GraalOptions.ReduceCodeSize.getValue(options));
                    Assert.assertEquals(tuning != InliningTuning.OMIT, PriorityInliningPhase.Options.TypicalGraphSize.hasBeenSet(options));
                    Assert.assertEquals(tuning == InliningTuning.REDUCED, PriorityInliningPhase.Options.TuneInlinerExploration.hasBeenSet(options));
                }
            }
        }
        Assert.assertTrue(defaults.getMap().isEmpty());
    }

    @Test
    public void methodOptionsPreserveOverridesAndIsolateDebugContexts() {
        OptionValues base = new OptionValues(OptionValues.asMap(PriorityInliningPhase.Options.TypicalGraphSize, 1200));
        var cache = new CompileQueue.MethodOptionCache(base);
        OptionValues ordinary = cache.get(base, false, false, InliningTuning.DEFAULT);
        Assert.assertEquals(1200, PriorityInliningPhase.Options.TypicalGraphSize.getValue(ordinary).intValue());
        OptionValues debug = base.derive(PriorityInliningPhase.Options.TypicalGraphSize, 2000);
        OptionValues overridden = cache.get(debug, false, false, InliningTuning.DEFAULT);
        Assert.assertEquals(2000, PriorityInliningPhase.Options.TypicalGraphSize.getValue(overridden).intValue());
        Assert.assertNotSame(overridden, cache.get(debug, false, false, InliningTuning.DEFAULT));
        Assert.assertSame(ordinary, cache.get(base, false, false, InliningTuning.DEFAULT));
        Assert.assertNotSame(ordinary, new CompileQueue.MethodOptionCache(base).get(base, false, false, InliningTuning.DEFAULT));
    }

    @Test
    public void hostedSuitesUseNonDeoptimizingAliasingGuards() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        Suites hostedSuites = createRegularTestSuites(defaults);
        long aliasAnalysisCount = exactPhaseCount(hostedSuites.getMidTier(), OptimisticAliasingAnalysisPhase.class);
        Assert.assertTrue(aliasAnalysisCount > 0);
        TestGraalConfiguration.configureOptimisticAliasing(true, hostedSuites);
        Assert.assertEquals(0, exactPhaseCount(hostedSuites.getMidTier(), OptimisticAliasingAnalysisPhase.class));
        Assert.assertEquals(aliasAnalysisCount, exactPhaseCount(hostedSuites.getMidTier(), HostedOptimisticAliasingAnalysis.class));

        Suites runtimeSuites = createRegularTestSuites(defaults);
        TestGraalConfiguration.configureOptimisticAliasing(false, runtimeSuites);
        Assert.assertEquals(aliasAnalysisCount, exactPhaseCount(runtimeSuites.getMidTier(), OptimisticAliasingAnalysisPhase.class));
        Assert.assertEquals(0, exactPhaseCount(runtimeSuites.getMidTier(), HostedOptimisticAliasingAnalysis.class));
    }

    @Test
    public void regularSuitesHonorOptimizationLevelAndExplicitOverrides() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        Suites original = createRegularTestSuites(defaults);
        Suites tuned = CompileQueue.applyRegularSuiteTuning(original, defaults);

        Assert.assertNotSame(original, tuned);
        Assert.assertNull(tuned.getHighTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNull(tuned.getMidTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNull(tuned.getMidTier().findPhase(SimpleLoopPartialUnrollPhase.class));
        Assert.assertNull(tuned.getMidTier().findPhase(NonCountedStripMiningPhase.class));
        Assert.assertEquals(-1, phaseIndex(tuned.getMidTier(), LoopRotationPhase.class));
        Assert.assertNotNull(tuned.getMidTier().findPhase(CountedStripMiningPhase.class));
        Assert.assertNotNull(original.getHighTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNotNull(original.getMidTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNotNull(original.getMidTier().findPhase(SimpleLoopPartialUnrollPhase.class));
        Assert.assertNotNull(original.getMidTier().findPhase(NonCountedStripMiningPhase.class));
        Assert.assertTrue(phaseIndex(original.getMidTier(), LoopRotationPhase.class) >= 0);
        Assert.assertNotNull(original.getMidTier().findPhase(CountedStripMiningPhase.class));

        EconomicMap<OptionKey<?>, Object> optionsMap = OptionValues.newOptionMap();
        optionsMap.put(GraalOptions.PartialUnroll, true);
        optionsMap.put(LoopRotationPhase.Options.LoopRotation, true);
        OptionValues explicit = new OptionValues(optionsMap);
        Suites explicitSuites = CompileQueue.applyRegularSuiteTuning(createRegularTestSuites(explicit), explicit);
        Assert.assertNotNull(explicitSuites.getHighTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNotNull(explicitSuites.getMidTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNotNull(explicitSuites.getMidTier().findPhase(SimpleLoopPartialUnrollPhase.class));
        Assert.assertTrue(phaseIndex(explicitSuites.getMidTier(), LoopRotationPhase.class) >= 0);

        EconomicMap<OptionKey<?>, Object> aggressiveOptionsMap = OptionValues.newOptionMap();
        aggressiveOptionsMap.put(AggressivePartialUnrollPhase.Options.AggressivePartialUnroll, false);
        OptionValues aggressiveDisabled = new OptionValues(aggressiveOptionsMap);
        Suites aggressiveDisabledSuites = CompileQueue.applyRegularSuiteTuning(createRegularTestSuites(aggressiveDisabled), aggressiveDisabled);
        Assert.assertNull(aggressiveDisabledSuites.getHighTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNull(aggressiveDisabledSuites.getMidTier().findPhase(AggressivePartialUnrollPhase.class));
        Assert.assertNull(aggressiveDisabledSuites.getMidTier().findPhase(SimpleLoopPartialUnrollPhase.class));

        EconomicMap<OptionKey<?>, Object> aggressiveEnabledOptionsMap = OptionValues.newOptionMap();
        aggressiveEnabledOptionsMap.put(AggressivePartialUnrollPhase.Options.AggressivePartialUnroll, true);
        OptionValues aggressiveEnabled = new OptionValues(aggressiveEnabledOptionsMap);
        Suites aggressiveEnabledSuites = CompileQueue.applyRegularSuiteTuning(createRegularTestSuites(aggressiveEnabled), aggressiveEnabled);
        Assert.assertNotNull(aggressiveEnabledSuites.getMidTier().findPhase(SimpleLoopPartialUnrollPhase.class));

        Suites maximumSuites = createRegularTestSuites(defaults);
        Assert.assertSame(maximumSuites, CompileQueue.applyRegularSuiteTuning(maximumSuites, defaults.derive(SubstrateOptions.Optimize, "3")));
    }

    @Test
    public void regularTiersFollowTheApplicationOptimizationLevel() {
        for (String level : List.of("3", "b", "2")) {
            var options = new OptionValues(OptionValues.asMap(SubstrateOptions.Optimize, level));
            TestSuitesCreator.checkTiers(options, level.equals("b"));
        }
    }

    private static final class TestSuitesCreator extends SubstrateSuitesCreatorProvider {
        static void checkTiers(OptionValues options, boolean economy) {
            var config = getHostedCompilerConfiguration(options);
            Assert.assertEquals(economy ? EconomyHighTier.class : HighTier.class, config.createHighTier(options).getClass());
            Assert.assertEquals(economy ? EconomyMidTier.class : MidTier.class, config.createMidTier(options).getClass());
            Assert.assertEquals(economy ? EconomyLowTier.class : LowTier.class, config.createLowTier(options, null).getClass());
            Assert.assertEquals(economy ? EconomyAllocationStage.class : AllocationStage.class, config.createAllocationStage(options).getClass());
            Assert.assertEquals(EconomyHighTier.class, getFallbackCompilerConfiguration().createHighTier(options).getClass());
        }
    }

    @Test
    public void sizePolicyConfiguresCommunityOptions() {
        EconomicMap<OptionKey<?>, Object> map = OptionValues.newOptionMap();
        SubstrateOptions.configureOptimizeForCodeSize(map, true, true, true);
        OptionValues options = new OptionValues(map);

        Assert.assertFalse(VectorIntrinsics.Options.Vectorization.getValue(options));
        Assert.assertFalse(LoopVectorizationPhase.Options.VectorizeLoops.getValue(options));
        Assert.assertFalse(MidTier.Options.OptimisticAliasingAnalysis.getValue(options));
        Assert.assertFalse(LoopRotationPhase.Options.LoopRotation.getValue(options));
        Assert.assertFalse(MidTier.Options.OptExactArithmetic.getValue(options));
        Assert.assertTrue(ConditionalMoveOptimizationPhase.Options.CMoveALot.getValue(options));
        Assert.assertFalse(GraalOptions.OptDuplication.getValue(options));
        Assert.assertFalse(PullThroughPhiPhase.Options.OptPullThroughPhi.getValue(options));
        Assert.assertFalse(PartialRedundancySchedulePhase.Options.PartialRedundancyScheduling.getValue(options));
        Assert.assertFalse(GraalOptions.EarlyExpandCheckCast.getValue(options));
        Assert.assertFalse(LowTier.Options.BreakChainedPhis.getValue(options));

        map = OptionValues.newOptionMap();
        SubstrateOptions.configureOptimizeForCodeSize(map, false, true, true);
        options = new OptionValues(map);
        Assert.assertTrue(VectorIntrinsics.Options.Vectorization.getValue(options));
        Assert.assertFalse(LoopVectorizationPhase.Options.VectorizeLoops.getValue(options));
        Assert.assertFalse(MidTier.Options.OptimisticAliasingAnalysis.getValue(options));
        Assert.assertFalse(MidTier.Options.StripMineCountedLoops.getValue(options));
        Assert.assertFalse(MidTier.Options.StripMineNonCountedLoops.getValue(options));
        Assert.assertFalse(MidTier.Options.StripMiningPreparationPhases.getValue(options));
        Assert.assertFalse(LoopInversionPhase.Options.LoopInversion.getValue(options));
        Assert.assertFalse(LoopRotationPhase.Options.LoopRotation.getValue(options));
        Assert.assertFalse(CountedStripMiningReassociationPhase.Options.StripMiningReassociation.getValue(options));
        Assert.assertFalse(MidTier.Options.OptExactArithmetic.getValue(options));
        Assert.assertTrue(ConditionalMoveOptimizationPhase.Options.CMoveALot.getValue(options));
        Assert.assertFalse(GraalOptions.OptDuplication.getValue(options));
        Assert.assertFalse(PullThroughPhiPhase.Options.OptPullThroughPhi.getValue(options));
        Assert.assertFalse(PartialRedundancySchedulePhase.Options.PartialRedundancyScheduling.getValue(options));
        Assert.assertFalse(GraalOptions.EarlyExpandCheckCast.getValue(options));
        Assert.assertFalse(LowTier.Options.BreakChainedPhis.getValue(options));

        map = OptionValues.newOptionMap();
        SubstrateOptions.configureOptimizeForCodeSize(map, false, false, false);
        options = new OptionValues(map);
        Assert.assertTrue(VectorIntrinsics.Options.Vectorization.getValue(options));
        Assert.assertTrue(LoopVectorizationPhase.Options.VectorizeLoops.getValue(options));
        Assert.assertTrue(MidTier.Options.OptimisticAliasingAnalysis.getValue(options));
        Assert.assertTrue(LoopRotationPhase.Options.LoopRotation.getValue(options));
        Assert.assertFalse(MidTier.Options.OptExactArithmetic.getValue(options));
        Assert.assertTrue(ConditionalMoveOptimizationPhase.Options.CMoveALot.getValue(options));
        Assert.assertFalse(GraalOptions.OptDuplication.getValue(options));
        Assert.assertFalse(PullThroughPhiPhase.Options.OptPullThroughPhi.getValue(options));
        Assert.assertFalse(PartialRedundancySchedulePhase.Options.PartialRedundancyScheduling.getValue(options));
        Assert.assertFalse(GraalOptions.EarlyExpandCheckCast.getValue(options));
        Assert.assertFalse(LowTier.Options.BreakChainedPhis.getValue(options));
    }

    @Test
    public void fallbackSuitesAddVectorLoweringAndFixReads() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        Suites original = createFallbackTestSuites(defaults);
        Suites tuned = CompileQueue.applyFallbackSuiteTuning(original, defaults);

        Assert.assertNotSame(original, tuned);
        Assert.assertNull(tuned.getHighTier().findPhase(EconomyMarkFixReadsPhase.class));
        Assert.assertNotNull(tuned.getLowTier().findPhase(VectorLoweringPhaseSuite.class));
        Assert.assertNotNull(tuned.getLowTier().findPhase(FixReadsPhase.class));
        Assert.assertTrue(phaseIndex(tuned.getLowTier(), VectorLoweringPhaseSuite.class) < phaseIndex(tuned.getLowTier(), FixReadsPhase.class));
        Assert.assertNotNull(original.getHighTier().findPhase(EconomyMarkFixReadsPhase.class));
    }

    @Test
    public void fallbackSuitesStayUnchangedWhenVectorizationIsDisabled() {
        EconomicMap<OptionKey<?>, Object> disabledMap = OptionValues.newOptionMap();
        disabledMap.put(VectorIntrinsics.Options.Vectorization, false);
        OptionValues disabled = new OptionValues(disabledMap);
        Suites disabledSuites = createFallbackTestSuites(disabled);
        Assert.assertSame(disabledSuites, CompileQueue.applyFallbackSuiteTuning(disabledSuites, disabled));
        Assert.assertNotNull(disabledSuites.getHighTier().findPhase(EconomyMarkFixReadsPhase.class));
        Assert.assertNull(disabledSuites.getLowTier().findPhase(VectorLoweringPhaseSuite.class));
    }

    private static Suites createRegularTestSuites(OptionValues options) {
        return new Suites(new HighTier(options), new MidTier(options), new PhaseSuite<>());
    }

    private static Suites createFallbackTestSuites(OptionValues options) {
        return new Suites(new EconomyHighTier(options), new EconomyMidTier(), new EconomyLowTier(options));
    }

    private static int phaseIndex(PhaseSuite<?> suite, Class<?> phaseClass) {
        List<?> phases = suite.getPhases();
        for (int i = 0; i < phases.size(); i++) {
            if (phaseClass.isInstance(phases.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static long exactPhaseCount(PhaseSuite<?> suite, Class<?> phaseClass) {
        return suite.getPhases().stream().filter(phase -> phase.getClass() == phaseClass).count();
    }

    /// Exposes protected suite configuration for focused tests.
    private static final class TestGraalConfiguration extends GraalConfiguration {
        static void configureOptimisticAliasing(boolean hosted, Suites suites) {
            maybeUseHostedOptimisticAliasingAnalysis(hosted, suites);
        }
    }

}
