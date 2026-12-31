/*
 * Copyright (c) 2013, 2021, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.phases;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.Node.NodeIntrinsic;
import jdk.graal.compiler.java.BytecodeParser;
import jdk.graal.compiler.java.GraphBuilderPhase;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.InlineInvokePlugin.InlineInfo;
import jdk.graal.compiler.nodes.graphbuilderconf.IntrinsicContext;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.phases.OptimisticOptimizations;
import jdk.graal.compiler.replacements.SnippetCounterNode;
import jdk.graal.compiler.replacements.Snippets;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;

public class SubstrateGraphBuilderPhase extends SharedGraphBuilderPhase {

    public SubstrateGraphBuilderPhase(CoreProviders providers,
                    GraphBuilderConfiguration graphBuilderConfig, OptimisticOptimizations optimisticOpts, IntrinsicContext initialIntrinsicContext) {
        super(providers, graphBuilderConfig, optimisticOpts, initialIntrinsicContext);
    }

    @Override
    protected BytecodeParser createBytecodeParser(StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI, IntrinsicContext intrinsicContext) {
        return new SubstrateBytecodeParser(this, graph, parent, method, entryBCI, intrinsicContext, false);
    }

    public static class SubstrateBytecodeParser extends SharedBytecodeParser {
        public SubstrateBytecodeParser(GraphBuilderPhase.Instance graphBuilderInstance, StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI,
                        IntrinsicContext intrinsicContext, boolean explicitExceptionEdges) {
            super(graphBuilderInstance, graph, parent, method, entryBCI, intrinsicContext, explicitExceptionEdges);
        }

        @Override
        protected void genGetStatic(int cpi, int opcode) {
            /*
             * Word plugins read these locations before delayed folds run. Preserve the identity
             * of the compiler's locations across the guest bytecodes and the builder's lowering,
             * including when the application also has a runtime compiler.
             */
            if (parsingIntrinsic() && method instanceof AnalysisMethod && GuestAccess.get().isFullyIsolated() && constantPool.lookupField(cpi, method, opcode) instanceof ResolvedJavaField field) {
                if (field.getName().equals("SNIPPET_COUNTER_LOCATION") && field.getDeclaringClass().equals(getMetaAccess().lookupJavaType(SnippetCounterNode.class))) {
                    addPush(JavaKind.Object, ConstantNode.forConstant(getSnippetReflection().forObject(SnippetCounterNode.SNIPPET_COUNTER_LOCATION), getMetaAccess()));
                    return;
                }
                if (field.getName().equals("FINAL_LOCATION") && field.getDeclaringClass().equals(getMetaAccess().lookupJavaType(NamedLocationIdentity.class))) {
                    addPush(JavaKind.Object, ConstantNode.forConstant(getSnippetReflection().forObject(NamedLocationIdentity.FINAL_LOCATION), getMetaAccess()));
                    return;
                }
            }
            super.genGetStatic(cpi, opcode);
        }

        private boolean parsingBuilderSnippet() {
            return parsingIntrinsic() && method instanceof AnalysisMethod && GuestAccess.get().isFullyIsolated() && !RuntimeCompilation.isEnabled();
        }

        @Override
        protected boolean needsStaticInvokeInitialization(ResolvedJavaMethod target) {
            /*
             * These methods are implemented by invocation plugins in the builder. Initializing
             * their holders would start the compiler in the guest while parsing a snippet.
             * SubstrateReplacements verifies that only delayed plugins survive snippet parsing.
             */
            if (parsingBuilderSnippet()) {
                // Static helpers on nodes and snippet templates inline into the intrinsic itself.
                var holder = target.getDeclaringClass();
                if (isIntrinsic(target) || getMetaAccess().lookupJavaType(Node.class).isAssignableFrom(holder) || getMetaAccess().lookupJavaType(Snippets.class).isAssignableFrom(holder)) {
                    return false;
                }
            }
            return super.needsStaticInvokeInitialization(target);
        }

        private static boolean isIntrinsic(ResolvedJavaMethod target) {
            return GuestAnnotationAccess.isAnnotationPresent(target, NodeIntrinsic.class) || GuestAnnotationAccess.isAnnotationPresent(target, Fold.class);
        }

        @Override
        protected InlineInfo tryInline(ValueNode[] args, ResolvedJavaMethod targetMethod) {
            InlineInfo inlineInfo = super.tryInline(args, targetMethod);
            if (inlineInfo == InlineInfo.DO_NOT_INLINE_WITH_EXCEPTION && targetMethod instanceof AnalysisMethod && !(parsingBuilderSnippet() && isIntrinsic(targetMethod))) {
                /*
                 * With runtime compilation, the target methods of intrinsified calls are present
                 * in the image. A builder-only plugin key needs hosted metadata but does not make
                 * the compiler reachable in the application. The methods are used as keys in the
                 * InvocationPlugins.resolvedRegistrations map reachable from
                 * SubstrateReplacements.snippetInvocationPlugins.
                 */
                AnalysisMethod aTargetMethod = (AnalysisMethod) targetMethod;
                aTargetMethod.getDeclaringClass().registerAsReachable("declared method " + aTargetMethod.getQualifiedName() + " is inlined");
            }
            return inlineInfo;
        }
    }
}
