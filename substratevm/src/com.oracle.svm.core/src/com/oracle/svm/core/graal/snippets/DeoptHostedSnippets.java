/*
 * Copyright (c) 2012, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.snippets;

import static com.oracle.svm.core.graal.snippets.SubstrateIntrinsics.runtimeCall;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHere;

import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.deopt.DeoptSourceMethods;
import com.oracle.svm.core.deopt.DeoptimizationRuntime;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.heap.RestrictHeapAccessCallees;
import com.oracle.svm.core.snippets.ImplicitExceptions;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.api.replacements.Snippet;
import jdk.graal.compiler.api.replacements.Snippet.ConstantParameter;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.DeoptimizeNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnreachableNode;
import jdk.graal.compiler.nodes.spi.LoweringTool;
import jdk.graal.compiler.nodes.spi.LoweringTool.LoweringStage;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.SnippetTemplate;
import jdk.graal.compiler.replacements.SnippetTemplate.Arguments;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.graal.compiler.replacements.Snippets;
import jdk.vm.ci.meta.DeoptimizationAction;
import jdk.vm.ci.meta.DeoptimizationReason;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.SpeculationLog;

public final class DeoptHostedSnippets extends SubstrateTemplates implements Snippets {

    @Snippet
    private static void throwExceptionSnippet(@ConstantParameter ForeignCallDescriptor descriptor) {
        runtimeCall(descriptor);
        throw UnreachableNode.unreachable();
    }

    @Fold
    static ForeignCallDescriptor unsupportedFeatureDescriptor() {
        return SnippetRuntime.UNSUPPORTED_FEATURE;
    }

    @Snippet
    private static void unsupportedFeatureSnippet(String message) {
        runtimeCall(unsupportedFeatureDescriptor(), message);
        throw UnreachableNode.unreachable();
    }

    @Snippet
    private static void transferToInterpreterSnippet(@ConstantParameter ForeignCallDescriptor descriptor, @ConstantParameter long actionAndReason) {
        runtimeCall(descriptor, actionAndReason, null);
        throw UnreachableNode.unreachable();
    }

    /**
     * Deoptimization in a {@linkplain DeoptSourceMethods deoptimization source}: such a method
     * resumes in deoptimization targets, so the action and reason chosen by the compiler are kept.
     * Speculations are never used by builder-compiled deoptimization sources.
     */
    @Snippet(allowMissingProbabilities = true)
    protected static void deoptSourceSnippet(@ConstantParameter long actionAndReason) {
        runtimeCall(DeoptimizationRuntime.DEOPTIMIZE, actionAndReason, null);
        throw UnreachableNode.unreachable();
    }

    @SuppressWarnings("unused")
    public static void registerLowerings(OptionValues options, Providers providers, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        new DeoptHostedSnippets(options, providers, lowerings);
    }

    private final SnippetInfo throwException;
    private final SnippetInfo unsupportedFeature;
    private final SnippetInfo transferToInterpreter;

    private DeoptHostedSnippets(OptionValues options, Providers providers, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        super(options, providers);

        this.throwException = snippet(providers, DeoptHostedSnippets.class, "throwExceptionSnippet");
        this.unsupportedFeature = snippet(providers, DeoptHostedSnippets.class, "unsupportedFeatureSnippet");
        this.transferToInterpreter = snippet(providers, DeoptHostedSnippets.class, "transferToInterpreterSnippet");

        lowerings.put(DeoptimizeNode.class, new DeoptimizeLowering());
    }

    private static boolean isDeoptSource(ResolvedJavaMethod method) {
        return ImageSingletons.contains(DeoptSourceMethods.class) && ImageSingletons.lookup(DeoptSourceMethods.class).isDeoptSource(method);
    }

    private static boolean mustNotAllocate(ResolvedJavaMethod method) {
        return ImageSingletons.lookup(RestrictHeapAccessCallees.class).mustNotAllocate(method);
    }

    public static final class AnalysisSpeculationReason implements SpeculationLog.SpeculationReason {
        private final String message;

        public AnalysisSpeculationReason(String message) {
            this.message = message;
        }

        public String getMessage() {
            return message;
        }
    }

    public static final class AnalysisSpeculation extends SpeculationLog.Speculation {
        public AnalysisSpeculation(AnalysisSpeculationReason reason) {
            super(reason);
        }
    }

    protected class DeoptimizeLowering implements NodeLoweringProvider<DeoptimizeNode> {
        @Override
        public void lower(DeoptimizeNode node, LoweringTool tool) {
            LoweringStage loweringStage = tool.getLoweringStage();
            if (loweringStage != LoweringTool.StandardLoweringStage.LOW_TIER) {
                return;
            }

            StructuredGraph graph = node.graph();
            if (isDeoptSource(graph.method())) {
                /* Deopt sources resume in deopt targets: keep the compiler's action and reason. */
                VMError.guarantee(DeoptimizationSupport.enabled(), "Deoptimization sources require the DeoptimizationFeature");
                long actionAndReason = Deoptimizer.encodeDeoptActionAndReasonToLong(node.getAction(), node.getReason(), 0);
                Arguments args = new Arguments(deoptSource, graph, loweringStage);
                args.add("actionAndReason", actionAndReason);
                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
                return;
            }

            String speculationMessage = null;
            SpeculationLog.Speculation speculation = node.getSpeculation();
            if (speculation instanceof AnalysisSpeculation) {
                AnalysisSpeculationReason reason = (AnalysisSpeculationReason) speculation.getReason();
                speculationMessage = reason.getMessage();
            }

            StructuredGraph graph = node.graph();
            Arguments args;
            switch (node.getReason()) {
                case NullCheckException, BoundsCheckException, ClassCastException, ArrayStoreException, ArithmeticException -> {
                    /*
                     * GR-30089: proper checks with bytecode exceptions should already be emitted
                     * early in BytecodeParser or in intrinsics. In some cases, they are not emitted
                     * because stamps indicate that they are unnecessary, but later cycles with loop
                     * phis are introduced (through inlining, for example) which make the stamps
                     * lose precision and cause guards to be inserted later. These guards and their
                     * deopts typically never trigger and should disappear once the issue is fixed.
                     */
                    args = new Arguments(throwException, graph, loweringStage);
                    args.add("descriptor", exceptionDescriptor(node.getReason(), mustNotAllocate(graph.method())));
                }
                case TransferToInterpreter -> {
                    if (!DeoptimizationSupport.enabled()) {
                        throw VMError.shouldNotReachHere("TransferToInterpreter is only intended for deoptimization testing when the DeoptimizationFeature is enabled");
                    }
                    args = new Arguments(transferToInterpreter, graph, loweringStage);
                    args.add("descriptor", DeoptimizationRuntime.DEOPTIMIZE);
                    args.add("actionAndReason", Deoptimizer.encodeDeoptActionAndReasonToLong(DeoptimizationAction.None, DeoptimizationReason.TransferToInterpreter, 0));
                }
                default -> {
                    args = new Arguments(unsupportedFeature, graph, loweringStage);
                    args.add("message", unsupportedFeatureMessage(node, speculationMessage));
                }
            }
            template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
        }
    }

    /* Select the runtime call during lowering. Its descriptor is compiler metadata. */
    private static ForeignCallDescriptor exceptionDescriptor(DeoptimizationReason reason, boolean cached) {
        return switch (reason) {
            case NullCheckException -> cached ? ImplicitExceptions.THROW_CACHED_NULL_POINTER_EXCEPTION : ImplicitExceptions.THROW_NEW_NULL_POINTER_EXCEPTION;
            case BoundsCheckException -> cached ? ImplicitExceptions.THROW_CACHED_OUT_OF_BOUNDS_EXCEPTION : ImplicitExceptions.THROW_NEW_INTRINSIC_OUT_OF_BOUNDS_EXCEPTION;
            case ClassCastException -> cached ? ImplicitExceptions.THROW_CACHED_CLASS_CAST_EXCEPTION : ImplicitExceptions.THROW_NEW_CLASS_CAST_EXCEPTION;
            case ArrayStoreException -> cached ? ImplicitExceptions.THROW_CACHED_ARRAY_STORE_EXCEPTION : ImplicitExceptions.THROW_NEW_ARRAY_STORE_EXCEPTION;
            case ArithmeticException -> cached ? ImplicitExceptions.THROW_CACHED_ARITHMETIC_EXCEPTION : ImplicitExceptions.THROW_NEW_ARITHMETIC_EXCEPTION;
            default -> throw shouldNotReachHere("Unexpected exception reason: " + reason);
        };
    }

    private static String unsupportedFeatureMessage(DeoptimizeNode node, String speculationMessage) {
        return switch (node.getReason()) {
            case UnreachedCode, TypeCheckedInliningViolated, NotCompiledExceptionHandler -> {
                String message = "Code that was considered unreachable by closed-world analysis was reached.";
                yield speculationMessage == null ? message : message + ' ' + speculationMessage;
            }
            case Unresolved -> "Unresolved element found " + (node.getNodeSourcePosition() != null ? node.getNodeSourcePosition().toString() : "");
            case JavaSubroutineMismatch -> "A JSR/RET structure that could not be simplified by the compiler was reached. " +
                            "The JSR bytecode is unused and deprecated since Java 6. Please recompile your application with a newer Java compiler.";
            default -> throw shouldNotReachHere("Unexpected reason: " + node.getReason());
        };
    }
}
