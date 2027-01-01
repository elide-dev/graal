/*
 * Copyright (c) 2016, 2023, Oracle and/or its affiliates. All rights reserved.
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

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.core.code.FrameInfoEncoder;
import com.oracle.svm.core.deopt.DeoptSourceMethods;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.debug.Assertions;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;

@AutomaticallyRegisteredImageSingleton({SubstrateCompilationDirectives.class, DeoptSourceMethods.class})
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public class SubstrateCompilationDirectives implements DeoptSourceMethods {

    public static boolean isRuntimeCompiledMethod(ResolvedJavaMethod method) {
        if (method instanceof MethodVariant methodVariant) {
            return methodVariant.getMethodVariantKey() == RUNTIME_COMPILED_METHOD;
        }
        return false;
    }

    public static final MethodVariant.MethodVariantKey RUNTIME_COMPILED_METHOD = new MethodVariant.MethodVariantKey() {
        @Override
        public String toString() {
            return "R";
        }
    };

    public static boolean isDeoptTarget(ResolvedJavaMethod method) {
        if (method instanceof MethodVariant methodVariant) {
            return methodVariant.getMethodVariantKey() == DEOPT_TARGET_METHOD;
        }
        return false;
    }

    public static final MethodVariant.MethodVariantKey DEOPT_TARGET_METHOD = new MethodVariant.MethodVariantKey() {
        @Override
        public String toString() {
            /*
             * This string shows up in many method and symbol names in the generated image, so it
             * must be short in order to not increase the image size.
             */
            return "D";
        }
    };

    /**
     * Stores the value kinds present at a deoptimization point's (deoptimization source)
     * FrameState. This information is used to validate the deoptimization point's target
     * (deoptimization entry point).
     */
    public static final class DeoptSourceFrameInfo {
        public final JavaKind[] expectedKinds;
        public final int numLocals;
        public final int numStack;
        public final int numLocks;

        public static final DeoptSourceFrameInfo INVALID_DEOPT_SOURCE_FRAME = new DeoptSourceFrameInfo(null, 0, 0, 0);

        private DeoptSourceFrameInfo(JavaKind[] expectedKinds, int numLocals, int numStack, int numLocks) {
            this.expectedKinds = expectedKinds;
            this.numLocals = numLocals;
            this.numStack = numStack;
            this.numLocks = numLocks;
        }

        public static DeoptSourceFrameInfo create(FrameState state) {
            return new DeoptSourceFrameInfo(getKinds(state), state.localsSize(), state.stackSize(), state.locksSize());
        }

        private static JavaKind[] getKinds(FrameState state) {
            JavaKind[] kinds = new JavaKind[state.locksSize() + state.stackSize() + state.localsSize()];
            int index = 0;
            for (int i = 0; i < state.localsSize(); i++) {
                kinds[index++] = getKind(state.localAt(i));
            }
            for (int i = 0; i < state.stackSize(); i++) {
                kinds[index++] = getKind(state.stackAt(i));
            }
            for (int i = 0; i < state.locksSize(); i++) {
                kinds[index++] = getKind(state.lockAt(i));
            }
            return kinds;
        }

        private static JavaKind getKind(ValueNode value) {
            if (value == null) {
                return JavaKind.Illegal;
            } else {
                return value.getStackKind();
            }
        }

        /**
         * Potentially there are multiple deoptimization points which target the same deoptimization
         * entry point. If so, the state used at the deoptimization entry point must be a subset of
         * the intersection of all potential deoptimization points.
         */
        public DeoptSourceFrameInfo mergeStateInfo(FrameState state) {
            if (this == INVALID_DEOPT_SOURCE_FRAME) {
                // nothing do to
                return this;
            }

            JavaKind[] otherKinds = getKinds(state);

            boolean matchingSizes = numLocals == state.localsSize() &&
                            numStack == state.stackSize() &&
                            numLocks == state.locksSize() &&
                            expectedKinds.length == otherKinds.length;
            if (!matchingSizes) {
                return INVALID_DEOPT_SOURCE_FRAME;
            }

            for (int i = 0; i < expectedKinds.length; i++) {
                JavaKind current = expectedKinds[i];
                JavaKind other = otherKinds[i];

                if (current != JavaKind.Illegal && current != other) {
                    /*
                     * The deopt target cannot have a value in this slot which matches all seen
                     * frame states.
                     */
                    expectedKinds[i] = JavaKind.Illegal;
                }
            }
            return this;
        }
    }

    private boolean deoptInfoSealed = false;
    private boolean forceCompilationsSealed = false;

    private final Set<AnalysisMethod> forcedCompilations = ConcurrentHashMap.newKeySet();
    private final Set<AnalysisMethod> frameInformationRequired = ConcurrentHashMap.newKeySet();
    private final Set<AnalysisMethod> frameInformationRequiredViaDeoptTarget = ConcurrentHashMap.newKeySet();

    /**
     * Contains a map for each {@link #DEOPT_TARGET_METHOD} of all encoded BCIs where a
     * deoptimization entrypoint must be present. Whenever this map is present for a method, then
     * the deopt target method must be emitted in the machine code. Note even if the map for a
     * method has no entries, the method still must be emitted in machine code, as this indicates
     * {@link #registerFrameInformationRequired(AnalysisMethod, AnalysisMethod)} has been called for
     * this method.
     *
     * Note also this map is recreated after analysis, via calling {@link #resetDeoptEntries}, to
     * ensure the deoptimization entrypoints needed is minimal.
     */
    private Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> deoptEntries = new ConcurrentHashMap<>();
    private final Set<AnalysisMethod> deoptForTestingMethods = ConcurrentHashMap.newKeySet();
    /**
     * Builder-compiled methods whose frames (including all inlined frames) must be deoptimizable.
     * Unlike {@link #deoptForTestingMethods}, a deopt source does not need a deopt target of its
     * own for correctness of inner frames, and {@link #resetDeoptEntries()} registers the deopt
     * entries of its frames again, from its graph as the analysis left it.
     */
    private final Set<AnalysisMethod> deoptSourceMethods = ConcurrentHashMap.newKeySet();
    /**
     * Deopt-target methods that received entries on behalf of a deopt source, mapped to one of the
     * deopt sources they received entries for (used for error reporting).
     */
    private final Map<AnalysisMethod, AnalysisMethod> deoptSourceTargets = new ConcurrentHashMap<>();
    /**
     * The entries (encoded bcis) registered on behalf of deopt sources, per deopt target (see
     * {@link #getDeoptSourceEntries()}).
     */
    private final Map<AnalysisMethod, Set<Long>> deoptSourceEntries = new ConcurrentHashMap<>();
    private final Set<AnalysisMethod> deoptInliningExcludes = ConcurrentHashMap.newKeySet();

    public static SubstrateCompilationDirectives singleton() {
        return ImageSingletons.lookup(SubstrateCompilationDirectives.class);
    }

    public void sealDeoptimizationInfo() {
        deoptInfoSealed = true;
    }

    public void registerForcedCompilation(ResolvedJavaMethod method) {
        assert !forceCompilationsSealed;
        forcedCompilations.add(toAnalysisMethod(method));
    }

    public boolean isForcedCompilation(ResolvedJavaMethod method) {
        if (Assertions.assertionsEnabled()) {
            forceCompilationsSealed = true;
        }
        return forcedCompilations.contains(toAnalysisMethod(method));
    }

    public void registerFrameInformationRequired(AnalysisMethod frameMethod, AnalysisMethod deoptMethod) {
        assert deoptInfoModifiable();
        frameInformationRequired.add(frameMethod);
        frameInformationRequiredViaDeoptTarget.add(frameMethod);
        /*
         * Frame information is matched using the deoptimization entry point of a method. So in
         * addition to requiring frame information, we also need to mark the method as a
         * deoptimization target. No bci needs to be registered, it is enough to have a non-null
         * value in the map.
         */
        deoptEntries.computeIfAbsent(deoptMethod, _ -> new ConcurrentHashMap<>());
    }

    /**
     * Requires full frame information in the AOT-compiled code of {@code method}, without
     * requiring a deoptimization target for it. See
     * {@link #registerFrameInformationRequired(AnalysisMethod, AnalysisMethod)} for methods whose
     * frame information is matched via their deoptimization entry point.
     */
    public void registerFrameInformationRequired(AnalysisMethod method) {
        frameInformationRequired.add(method);
    }

    public boolean isFrameInformationRequired(ResolvedJavaMethod method) {
        return frameInformationRequired.contains(toAnalysisMethod(method));
    }

    /**
     * Returns whether frame information of {@code method} is matched via its deoptimization entry
     * point, which requires a deoptimization target for the method. This is the case only for
     * methods registered via {@link #registerFrameInformationRequired(AnalysisMethod, AnalysisMethod)}.
     */
    public boolean isFrameInformationRequiredViaDeoptTarget(ResolvedJavaMethod method) {
        return frameInformationRequiredViaDeoptTarget.contains(toAnalysisMethod(method));
    }

    /**
     * @return whether this was a new frame state seen.
     */
    public boolean registerDeoptEntry(FrameState state, ResolvedJavaMethod method) {
        return registerDeoptEntry(state, method, false);
    }

    /**
     * Registers {@code state} as a deoptimization entry of {@code method}, a deopt target, on behalf
     * of a deopt source if {@code forDeoptSource} is set (see {@link #registerDeoptSource}).
     */
    public boolean registerDeoptEntry(FrameState state, ResolvedJavaMethod method, boolean forDeoptSource) {
        assert deoptInfoModifiable();
        assert state.bci >= 0;
        long encodedBci = FrameInfoEncoder.encodeBci(state.bci, state.getStackState());

        Map<Long, DeoptSourceFrameInfo> sourceFrameInfoMap = deoptEntries.computeIfAbsent(toAnalysisMethod(method), _ -> new ConcurrentHashMap<>());

        boolean newEntry = !sourceFrameInfoMap.containsKey(encodedBci);

        sourceFrameInfoMap.compute(encodedBci, (_, v) -> v == null ? DeoptSourceFrameInfo.create(state) : v.mergeStateInfo(state));

        if (forDeoptSource) {
            deoptSourceEntries.computeIfAbsent(toAnalysisMethod(method), _ -> ConcurrentHashMap.newKeySet()).add(encodedBci);
        }
        return newEntry;
    }

    /*
     * Register a method which can deopt for testing
     */
    public void registerForDeoptTesting(ResolvedJavaMethod method) {
        assert deoptInfoModifiable();
        deoptForTestingMethods.add((AnalysisMethod) method);
    }

    public boolean isRegisteredForDeoptTesting(ResolvedJavaMethod method) {
        return deoptForTestingMethods.contains(toAnalysisMethod(method));
    }

    /**
     * Registers a builder-compiled method as a deoptimization source: every frame state in its
     * graph, including the states of inlined frames, becomes a deoptimization entry of the
     * {@link #DEOPT_TARGET_METHOD} variant of the frame's method. Must be called before analysis
     * finishes, and requires runtime compilation support (the entries are registered when the
     * analysis validates the source's graph).
     * <p>
     * Precondition: registering entries does not make a {@code D} variant reachable. The
     * {@code D} variant of every frame in the source's graph must be reachable independently:
     * <ul>
     * <li>for inlined frames, e.g., because they come from {@link #RUNTIME_COMPILED_METHOD} graphs,
     * whose {@code D} variants are linked by the runtime compilation analysis;</li>
     * <li>for the source's own frame, the caller must root the source's {@code D} variant (a
     * source that is only called from other image code gets a linked {@code D} stub from its
     * callers).</li>
     * </ul>
     * The precondition is checked after analysis by {@link #resetDeoptEntries()}.
     */
    public void registerDeoptSource(AnalysisMethod method) {
        assert deoptInfoModifiable();
        deoptSourceMethods.add(method);
    }

    public boolean isRegisteredDeoptSource(ResolvedJavaMethod method) {
        return deoptSourceMethods.contains(toAnalysisMethod(method));
    }

    /**
     * Like {@link #isRegisteredDeoptSource}, but also accepts {@code null} and methods that are
     * neither analysis nor hosted methods (e.g., of graphs built outside the universe), for which it
     * returns false.
     */
    @Override
    public boolean isDeoptSource(ResolvedJavaMethod method) {
        if (method instanceof AnalysisMethod || method instanceof HostedMethod) {
            return isRegisteredDeoptSource(method);
        }
        return false;
    }

    void recordDeoptSourceTarget(ResolvedJavaMethod deoptTarget, AnalysisMethod deoptSource) {
        assert deoptInfoModifiable();
        assert isDeoptTarget(deoptTarget) : deoptTarget;
        deoptSourceTargets.putIfAbsent(toAnalysisMethod(deoptTarget), deoptSource);
    }

    /**
     * Returns whether image code of the method can deoptimize, i.e., whether the method is
     * registered for deoptimization testing or as a deoptimization source. Optimizations that rely
     * on image code never deoptimizing must be disabled for such methods.
     */
    public boolean isRegisteredAsDeoptimizable(ResolvedJavaMethod method) {
        return isRegisteredForDeoptTesting(method) || isRegisteredDeoptSource(method);
    }

    public boolean isRegisteredDeoptTarget(ResolvedJavaMethod method) {
        return deoptEntries.containsKey(toAnalysisMethod(method));
    }

    public boolean isDeoptEntry(MethodVariant method, int bci, FrameState.StackState stackState) {
        if (method instanceof HostedMethod && ((HostedMethod) method).getMethodVariant(MethodVariant.ORIGINAL_METHOD).compilationInfo.canDeoptForTesting()) {
            return true;
        }

        return isRegisteredDeoptEntry(method, bci, stackState);
    }

    public boolean isRegisteredDeoptEntry(MethodVariant method, int bci, FrameState.StackState stackState) {
        Map<Long, DeoptSourceFrameInfo> bciMap = deoptEntries.get(toAnalysisMethod((ResolvedJavaMethod) method));
        if (bciMap == null) {
            /*
             * If a map doesn't exist for this method then a registered deopt entry cannot exist.
             */
            return false;
        }

        long encodedBci = FrameInfoEncoder.encodeBci(bci, stackState);
        return bciMap.containsKey(encodedBci);
    }

    public void registerAsDeoptInlininingExclude(ResolvedJavaMethod method) {
        assert deoptInfoModifiable();
        deoptInliningExcludes.add(toAnalysisMethod(method));
    }

    public boolean isDeoptInliningExclude(ResolvedJavaMethod method) {
        return deoptInliningExcludes.contains(toAnalysisMethod(method));
    }

    public Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> getDeoptEntries() {
        return deoptEntries;
    }

    /**
     * The subset of {@link #getDeoptEntries()} registered on behalf of deopt sources: the entries
     * that the frames of deopt sources need.
     */
    public Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> getDeoptSourceEntries() {
        Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> result = new HashMap<>();
        for (var sourceEntries : deoptSourceEntries.entrySet()) {
            Map<Long, DeoptSourceFrameInfo> entries = deoptEntries.get(sourceEntries.getKey());
            Map<Long, DeoptSourceFrameInfo> selected = new HashMap<>();
            for (Long encodedBci : sourceEntries.getValue()) {
                selected.put(encodedBci, entries.get(encodedBci));
            }
            result.put(sourceEntries.getKey(), selected);
        }
        return result;
    }

    private static AnalysisMethod toAnalysisMethod(ResolvedJavaMethod method) {
        if (method instanceof AnalysisMethod) {
            return (AnalysisMethod) method;
        } else if (method instanceof HostedMethod) {
            return ((HostedMethod) method).wrapped;
        } else {
            throw VMError.shouldNotReachHereUnexpectedInput(method); // ExcludeFromJacocoGeneratedReport
        }
    }

    private boolean deoptInfoModifiable() {
        return !deoptInfoSealed;
    }

    /**
     * Checks the precondition of {@link #registerDeoptSource}: every deopt target that received
     * entries on behalf of a deopt source must have been reached and parsed by the analysis.
     * Otherwise, it would only fail later, when the compile queue finds no graph for it.
     */
    private void verifyDeoptSourceTargetsReachable() {
        deoptSourceTargets.forEach((target, source) -> VMError.guarantee(target.isImplementationInvoked() && target.getAnalyzedGraph() != null,
                        "The deoptimization target %s of a frame of %s in deoptimization source %s was not reached by the analysis. " +
                                        "The deoptimization targets of all frames of a deoptimization source must be reachable independently of the source, see %s.registerDeoptSource.",
                        target.format("%H.%n(%p)"), target.getMethodVariant(MethodVariant.ORIGINAL_METHOD).format("%H.%n(%p)"), source.format("%H.%n(%p)"),
                        SubstrateCompilationDirectives.class.getSimpleName()));
    }

    /**
     * We record the deoptimization information twice: once during analysis and then again during
     * compilation. The information recorded during compilation will be strictly a subset of the
     * information recorded during analysis.
     */
    public void resetDeoptEntries() {
        assert !deoptInfoSealed;
        verifyDeoptSourceTargetsReachable();
        // all methods which are registered for deopt testing cannot be cleared
        Map<AnalysisMethod, Map<Long, DeoptSourceFrameInfo>> newDeoptEntries = new ConcurrentHashMap<>();
        for (var deoptForTestingMethod : deoptForTestingMethods) {
            var key = deoptForTestingMethod.getMethodVariant(DEOPT_TARGET_METHOD);
            var value = deoptEntries.get(key);
            assert key != null && value != null : "Unexpected null value " + key + ", " + value;
            newDeoptEntries.put(key, value);
        }
        deoptEntries = newDeoptEntries;
        /*
         * The entries of the deopt sources are cleared too, and registered again from their graphs
         * as the analysis left them. The runtime compiled methods register theirs again when they
         * are compiled. An entry that only an analysis-time graph needed (e.g., the state after a
         * call that the analysis found never returns, or after a loop over a field that is never
         * written) has no deoptimization entry point in the deopt target either.
         */
        deoptSourceEntries.clear();
        for (AnalysisMethod source : deoptSourceMethods) {
            DeoptimizationUtils.registerDeoptEntriesForDeoptSourceAfterAnalysis(source);
        }
        // all methods whose frame information is matched via a deopt target must have one
        frameInformationRequiredViaDeoptTarget.forEach(m -> {
            assert m.isOriginalMethod();
            var deoptMethod = m.getMethodVariant(DEOPT_TARGET_METHOD);
            assert deoptMethod != null;
            deoptEntries.computeIfAbsent(deoptMethod, _ -> new ConcurrentHashMap<>());
        });
    }
}
