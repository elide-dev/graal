/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.WrongMethodTypeException;
import java.util.List;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.flow.PlatformGraphCache;
import com.oracle.graal.pointsto.flow.RoteFlowRecipe;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.annotate.Delete;
import com.oracle.svm.core.annotate.InjectAccessors;
import com.oracle.svm.core.graal.word.SubstrateWordOperationPlugins;
import com.oracle.svm.core.nodes.SubstrateMethodCallTargetNode;
import com.oracle.svm.hosted.BytecodeHandlerInvokePlugin;
import com.oracle.svm.hosted.ForeignHostedSupport;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.bootstrap.BootstrapMethodConfiguration;
import com.oracle.svm.hosted.code.RoteBitcode;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives;
import com.oracle.svm.hosted.dynamicaccessinference.ConstantExpressionRegistry;
import com.oracle.svm.hosted.lambda.LambdaParser;
import com.oracle.svm.hosted.substitute.DeletedFieldsPlugin;
import com.oracle.svm.hosted.substitute.DynamicHubPlugin;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecode;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.TypeReference;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.java.BciBlockMapping;
import jdk.graal.compiler.java.BytecodeParser;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.java.GraphBuilderPhase;
import jdk.graal.compiler.nodes.AbstractBeginNode;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.EndNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.InvokeWithExceptionNode;
import jdk.graal.compiler.nodes.LogicNode;
import jdk.graal.compiler.nodes.MergeNode;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.IsNullNode;
import jdk.graal.compiler.nodes.calc.ObjectEqualsNode;
import jdk.graal.compiler.nodes.extended.BoxNode;
import jdk.graal.compiler.nodes.extended.BranchProbabilityNode;
import jdk.graal.compiler.nodes.extended.BytecodeExceptionNode.BytecodeExceptionKind;
import jdk.graal.compiler.nodes.extended.UnboxNode;
import jdk.graal.compiler.nodes.graphbuilderconf.ClassInitializationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.IntrinsicContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.NodePlugin;
import jdk.graal.compiler.nodes.java.InstanceOfNode;
import jdk.graal.compiler.nodes.java.NewArrayNode;
import jdk.graal.compiler.nodes.java.StoreIndexedNode;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.phases.OptimisticOptimizations;
import jdk.graal.compiler.phases.util.BytecodeInterpreterAnnotations;
import jdk.vm.ci.meta.ConstantPool.BootstrapMethodInvocation;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaMethod;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.UnresolvedJavaType;
import jdk.vm.ci.runtime.JVMCI;

public class AnalysisGraphBuilderPhase extends SharedGraphBuilderPhase implements PlatformGraphCache.FinalGraphSupport {
    private static final String DIRECT_METHOD_HANDLE_STATIC_ACCESSOR_NAME = "java.lang.invoke.DirectMethodHandle$StaticAccessor";

    protected final SVMHost hostVM;
    private final boolean ordinaryParse;

    public AnalysisGraphBuilderPhase(CoreProviders providers,
                    GraphBuilderConfiguration graphBuilderConfig, OptimisticOptimizations optimisticOpts, IntrinsicContext initialIntrinsicContext, SVMHost hostVM) {
        super(providers, graphBuilderConfig, optimisticOpts, initialIntrinsicContext);
        this.hostVM = hostVM;
        ordinaryParse = initialIntrinsicContext == null && optimisticOpts == OptimisticOptimizations.NONE;
    }

    @Override
    protected void run(StructuredGraph graph) {
        if (ordinaryParse && getClass() == AnalysisGraphBuilderPhase.class && graph.method() instanceof AnalysisMethod method &&
                        method.getUniverse().getBigbang() instanceof PointsToAnalysis analysis && !hostVM.buildingImageLayer()) {
            var cache = analysis.getPlatformGraphCache(graphBuilderConfig.retainLocalVariables());
            if (cache != null && !cache.isFinalGraphCache()) {
                cache.parse(analysis, method, graph, graphBuilderConfig, () -> super.run(graph), () -> inferExpressions(method));
                return;
            }
        }
        super.run(graph);
    }

    @Override
    public void registerBitcode(AnalysisMethod method, PlatformGraphCache.Bitcode module, String symbol) {
        RoteBitcode.register(method, module, symbol);
    }

    private void inferExpressions(AnalysisMethod method) {
        var registry = hostVM.getConstantExpressionRegistry();
        if (registry != null) {
            registry.inferConstantExpressions(new ResolvedJavaMethodBytecode(method));
        }
    }

    @Override
    public String configuration(PointsToAnalysis analysis, AnalysisMethod method) {
        if (!ordinaryParse || getClass() != AnalysisGraphBuilderPhase.class || BytecodeInterpreterAnnotations.hasBytecodeInterpreterHandlerConfig(method)) {
            return null;
        }
        return hostVM.encodedGraphConfiguration(analysis, method);
    }

    @Override
    public boolean isInactiveNodePlugin(NodePlugin plugin) {
        // Truffle and Crema install this plugin. Both handler dispatch and switch extensions
        // require a handler config on the enclosing method. Such methods are excluded above,
        // so handleInvoke registers neither stubs nor graph-local exception dispatch metadata.
        // The foreign invoke wrapper only runs on non-original variants, also excluded.
        return plugin instanceof BytecodeHandlerInvokePlugin || plugin instanceof ForeignHostedSupport.RuntimeInvokePlugin;
    }

    @Override
    public NodeClass<?> callTargetClass() {
        return SubstrateMethodCallTargetNode.TYPE;
    }

    @Override
    public boolean canReplay(StructuredGraph graph) {
        return SVMHost.canReplayGraph(graph);
    }

    @Override
    public boolean isTrivial(AnalysisMethod method) {
        return hostVM.isAnalysisTrivialMethod(method);
    }

    @Override
    public void replay(AnalysisMethod method, boolean trivial) {
        inferExpressions(method);
        hostVM.replayEncodedGraph(method, trivial);
    }

    @Override
    protected BytecodeParser createBytecodeParser(StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI, IntrinsicContext intrinsicContext) {
        return new AnalysisBytecodeParser(this, graph, parent, method, entryBCI, intrinsicContext, hostVM, true);
    }

    public static class AnalysisBytecodeParser extends SharedBytecodeParser {

        private final SVMHost hostVM;
        private RoteFlowRecipe.Node[] flow;
        private int nextFlowNode;

        @SuppressWarnings("this-escape")
        protected AnalysisBytecodeParser(GraphBuilderPhase.Instance graphBuilderInstance, StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI,
                        IntrinsicContext intrinsicContext, SVMHost hostVM, boolean explicitExceptionEdges) {
            super(graphBuilderInstance, graph, parent, method, entryBCI, intrinsicContext, explicitExceptionEdges);
            this.hostVM = hostVM;
        }

        @Override
        protected void build(FixedWithNextNode startInstruction, FrameStateBuilder startFrameState) {
            ConstantExpressionRegistry constantExpressionRegistry = hostVM.getConstantExpressionRegistry();
            if (strictDynamicAccessInferenceIsApplicable() && constantExpressionRegistry != null) {
                constantExpressionRegistry.inferConstantExpressions(getCode());
            }
            super.build(startInstruction, startFrameState);
        }

        @Override
        protected boolean restoreAnalysisGraph(FrameStateBuilder startFrameState) {
            if (getParent() == null && !parsingIntrinsic() && !graph.isOSR() && method instanceof AnalysisMethod original && original.equals(graph.method()) &&
                            getGraphBuilderInstance() instanceof AnalysisGraphBuilderPhase phase && original.getUniverse().getBigbang() instanceof PointsToAnalysis analysis &&
                            analysis.getGraphProbe() == null && !hostVM.buildingImageLayer()) {
                var cache = analysis.getPlatformGraphCache(graphBuilderConfig.retainLocalVariables());
                if (cache != null) {
                    if (cache.restoreMethodGraph(analysis, original, graph, graphBuilderConfig, phase, startFrameState, this::restoreAccess)) {
                        return true;
                    }
                    var bound = cache.boundFlow(original);
                    if (bound != null) {
                        flow = bound.nodes();
                        nextFlowNode = original.getSignature().getParameterCount(!original.isStatic());
                    }
                }
            }
            return false;
        }

        private static JavaKind stackKind(char kind) {
            return kind == 'L' ? JavaKind.Object : JavaKind.fromPrimitiveOrVoidTypeChar(kind);
        }

        /*
         * Replay the checked straight-line definition order. Keep the host block map so invokes
         * can split at exceptional exits, and use the live parser for all plugin-sensitive nodes.
         * In particular, a symbolic target is never treated as proof of a unique dispatch target.
         */
        @Override
        @SuppressWarnings("try")
        protected void iterateBytecodesForBlock(BciBlockMapping.BciBlock block) {
            if (flow == null || nextFlowNode >= flow.length || flow[nextFlowNode].bci() != block.getStartBci() || isMethodDeoptTarget()) {
                super.iterateBytecodesForBlock(block);
                return;
            }
            while (nextFlowNode < flow.length) {
                var node = flow[nextFlowNode++];
                stream.setBCI(node.bci());
                try (var context = graph.trackNodeSourcePosition() ? graph.withNodeSourcePosition(createBytecodePosition()) : null) {
                    int op = node.opcode();
                    if (op >= Bytecodes.ILOAD && op <= Bytecodes.ALOAD_3) {
                        loadLocal(node.operand(), stackKind(node.kind()));
                    } else if (op >= Bytecodes.ISTORE && op <= Bytecodes.ASTORE_3) {
                        var input = flow[node.inputs()[0]];
                        storeLocal(stackKind(input.kind()), node.operand());
                    } else {
                        switch (op) {
                            case Bytecodes.NEW -> genNewInstance(stream.readCPI());
                            case Bytecodes.GETSTATIC -> genGetStatic(stream.readCPI(), op);
                            case Bytecodes.PUTSTATIC -> genPutStatic(stream.readCPI(), op);
                            case Bytecodes.GETFIELD -> genGetField(stream.readCPI(), op);
                            case Bytecodes.PUTFIELD -> genPutField(stream.readCPI(), op);
                            case Bytecodes.INVOKEVIRTUAL -> genInvokeVirtual(stream.readCPI(), op);
                            case Bytecodes.INVOKESPECIAL -> genInvokeSpecial(stream.readCPI(), op);
                            case Bytecodes.INVOKESTATIC -> genInvokeStatic(stream.readCPI(), op);
                            case Bytecodes.INVOKEINTERFACE -> genInvokeInterface(stream.readCPI(), op);
                            default -> processBytecode(node.bci(), op);
                        }
                    }
                }
                if (lastInstr == null || lastInstr.next() != null) {
                    return;
                }
                assert checkLastInstruction();
                if (node.bci() == block.getEndBci() && nextFlowNode < flow.length) {
                    stream.next();
                    appendGoto(block.getSuccessor(0));
                    return;
                }
            }
        }

        /*
         * A replacement invocation or a throwing plugin needs the full parser's block map.
         * Only use field handlers known to preserve this single block for an unmodified field
         * on the non-null receiver. Still invoke those handlers through genGetField/genPutField.
         */
        private static final ClassValue<Boolean> ACCESS_PLUGINS = new ClassValue<>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                if (type == ConstantFoldLoadFieldPlugin.class || type == SubstrateWordOperationPlugins.class || type == DeletedFieldsPlugin.class ||
                                type == InjectedAccessorsPlugin.class || type == DynamicHubPlugin.class) {
                    return true;
                }
                if (SubstrateUtil.NATIVE_BUILDER) {
                    // Unknown plugins require normal parsing when host JVMCI is unavailable.
                    return false;
                }
                try {
                    // Plugins live in the builder JVM. Resolve the two default methods there,
                    // without introducing their implementation classes into the guest universe.
                    var meta = JVMCI.getRuntime().getHostJVMCIBackend().getMetaAccess();
                    var plugin = meta.lookupJavaType(type);
                    var defaults = meta.lookupJavaType(NodePlugin.class);
                    for (var member : defaults.getDeclaredMethods()) {
                        if ((member.getName().equals("handleLoadField") || member.getName().equals("handleStoreField")) &&
                                        !member.equals(plugin.resolveConcreteMethod(member, defaults))) {
                            return false;
                        }
                    }
                    return true;
                } catch (LinkageError | SecurityException unavailable) {
                    return false;
                }
            }
        };

        @SuppressWarnings("try")
        private boolean restoreAccess(FrameStateBuilder startFrame, AnalysisField field, int fieldBCI, int index, ValueNode value, ValueNode result, boolean verify) {
            if (field != null) {
                if (GuestAnnotationAccess.isAnnotationPresent(field, Delete.class) || GuestAnnotationAccess.isAnnotationPresent(field, InjectAccessors.class)) {
                    return false;
                }
                for (var plugin : graphBuilderConfig.getPlugins().getNodePlugins()) {
                    if (!ACCESS_PLUGINS.get(plugin.getClass())) {
                        return false;
                    }
                }
            }
            if (verify) {
                return true;
            }

            frameState = startFrame;
            lastInstr = graph.start();
            stream.setBCI(0);
            graph.start().setStateAfter(frameState.create(0, graph.start()));
            if (field != null) {
                stream.setBCI(fieldBCI);
                try (var scope = graph.withNodeSourcePosition(createBytecodePosition())) {
                    frameState.push(JavaKind.Object, frameState.loadLocal(0, JavaKind.Object));
                    if (value == null) {
                        genGetField(index, Bytecodes.GETFIELD);
                        result = frameState.pop(field.getJavaKind());
                    } else {
                        frameState.push(field.getJavaKind(), value);
                        genPutField(index, Bytecodes.PUTFIELD);
                    }
                }
            }
            stream.setBCI(method.getCodeSize() - 1);
            try (var scope = graph.withNodeSourcePosition(createBytecodePosition())) {
                genReturn(result, method.getSignature().getReturnKind().getStackKind());
            }
            return true;
        }

        @Override
        protected boolean tryInvocationPlugin(InvokeKind invokeKind, ValueNode[] args, ResolvedJavaMethod targetMethod, JavaKind resultType) {
            if (hostVM.deferApplicationCompilerQuery(getMethod(), targetMethod)) {
                return false;
            }
            boolean result = super.tryInvocationPlugin(invokeKind, args, targetMethod, resultType);
            if (result) {
                ((AnalysisMethod) targetMethod).registerAsIntrinsicMethod(nonNullReason(graph.currentNodeSourcePosition()));
            }
            return result;
        }

        private static Object nonNullReason(Object reason) {
            return reason == null ? "Unknown invocation location." : reason;
        }

        @Override
        protected boolean applyInvocationPlugin(InvokeKind invokeKind, ValueNode[] args, ResolvedJavaMethod targetMethod, JavaKind resultType, InvocationPlugin plugin) {
            Class<? extends InvocationPlugin> accessingClass = plugin.getClass();
            /*
             * The annotation-processor creates InvocationPlugins in classes in modules that e.g.
             * use the @Fold annotation. This way InvocationPlugins can be in various classes in
             * various modules. For these InvocationPlugins to do their work they need access to
             * bits of graal. Thus the modules that contain such plugins need to be allowed such
             * access.
             */
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.OPEN, accessingClass, false, "jdk.internal.vm.ci", "jdk.vm.ci.meta");
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.OPEN, accessingClass, false, "jdk.graal.compiler", "jdk.graal.compiler.nodes");
            return super.applyInvocationPlugin(invokeKind, args, targetMethod, resultType, plugin);
        }

        private boolean tryNodePluginForDynamicInvocation(BootstrapMethodInvocation bootstrap) {
            for (NodePlugin plugin : graphBuilderConfig.getPlugins().getNodePlugins()) {
                var result = plugin.convertInvokeDynamic(this, bootstrap);
                if (result != null) {
                    appendInvoke(InvokeKind.Static, result.getLeft(), result.getRight(), null);
                    return true;
                }
            }
            return false;
        }

        @Override
        protected void genInvokeDynamic(int cpi, int opcode) {
            BootstrapMethodInvocation bootstrap;
            try {
                bootstrap = constantPool.lookupBootstrapMethodInvocation(cpi, opcode);
            } catch (Throwable ex) {
                bootstrapMethodHandler.handleBootstrapException(ex, "invoke dynamic");
                return;
            }
            ResolvedJavaMethod bootstrapMethod = bootstrap == null ? null : bootstrap.getMethod();
            if (bootstrapMethod != null && tryNodePluginForDynamicInvocation(bootstrap)) {
                return;
            }
            JavaMethod calleeMethod = lookupMethodInPool(cpi, opcode);
            /* Let normal linkage report invalid handles, including signature-polymorphic targets. */
            if (bootstrapMethod == null || calleeMethod instanceof ResolvedJavaMethod || BootstrapMethodConfiguration.singleton().isIndyAllowedAtBuildTime(bootstrapMethod)) {
                super.genInvokeDynamic(cpi, opcode);
                return;
            }

            List<JavaConstant> staticArgumentsList = bootstrap.getStaticArguments();
            int bci = bci();
            UnresolvedJavaType missing = bootstrapMethodHandler.unresolvedArgument(staticArgumentsList);
            if (missing != null) {
                handleUnresolvedType(missing);
                return;
            }

            GuestAccess guest = GuestAccess.get();
            JavaConstant methodType = GuestFoldInvocationPlugin.asGuestConstant(getConstantReflection(), bootstrap.getType());
            ResolvedJavaType methodTypeClass = guest.lookupType(MethodType.class);
            String methodTypeName = guest.asHostString(guest.invoke(guest.lookupMethod(methodTypeClass, "toString"), methodType));
            ResolvedJavaType[] parameters = bootstrapMethodHandler.bootstrapParameters(bootstrapMethod, staticArgumentsList, null);
            if (parameters == null) {
                WrongMethodTypeException cause = new WrongMethodTypeException("Cannot convert " + methodTypeName + " to correct MethodType");
                replaceWithThrowingAtRuntime(this, new BootstrapMethodError("Bootstrap method initialization exception", cause));
                return;
            }

            /*
             * Steps 1-4: Fetch the linked call site and execute the bootstrap method if needed (see
             * resolveLinkedObject for details).
             */

            Object initializedCallSite = bootstrapMethodHandler.resolveLinkedObject(bci, cpi, opcode, bootstrap, parameters, staticArgumentsList, false);
            if (initializedCallSite instanceof UnresolvedJavaType unresolvedJavaType) {
                handleUnresolvedType(unresolvedJavaType);
                return;
            }
            if (initializedCallSite instanceof Throwable) {
                return;
            }
            ValueNode initializedCallSiteNode = (ValueNode) initializedCallSite;

            /*
             * Check if the CallSite returned is null and throw a BootstrapMethodError if it is.
             */

            LogicNode isInitializedCallSiteNodeNull = graph.unique(IsNullNode.create(initializedCallSiteNode));
            createBytecodeExceptionCheck(bci, isInitializedCallSiteNodeNull, BytecodeExceptionKind.NULL_POINTER, false);

            /*
             * Cast the object stored in the BootstrapMethodInfo to ensure it is a CallSite. Doing
             * so allows to correctly throw a ClassCastException as hotspot does.
             */
            ResolvedJavaType callSiteType = getMetaAccess().lookupJavaType(CallSite.class);
            LogicNode isInstanceOfCallSite = graph.unique(InstanceOfNode.create(TypeReference.create(getAssumptions(), callSiteType), initializedCallSiteNode));
            ValueNode callSiteClass = ConstantNode.forConstant(StampFactory.forKind(JavaKind.Object), getConstantReflection().asJavaClass(callSiteType), getMetaAccess(), getGraph());
            createBytecodeExceptionCheck(bci, isInstanceOfCallSite, BytecodeExceptionKind.CLASS_CAST, true, initializedCallSiteNode, callSiteClass);

            bootstrapMethodHandler.invokeMethodAndAppend(bci, CallSite.class, MethodHandle.class, "dynamicInvoker", InvokeKind.Virtual, new ValueNode[]{initializedCallSiteNode});
            ValueNode methodHandleNode = frameState.pop(JavaKind.Object);

            bootstrapMethodHandler.invokeMethodAndAppend(bci, MethodHandle.class, MethodType.class, "type", InvokeKind.Virtual, new ValueNode[]{methodHandleNode});
            ValueNode callSiteMethodTypeNode = frameState.pop(JavaKind.Object);

            LogicNode checkMethodTypeEqual = graph.unique(
                            ObjectEqualsNode.create(callSiteMethodTypeNode, ConstantNode.forConstant(bootstrap.getType(), getMetaAccess(), getGraph()), getConstantReflection(), NodeView.DEFAULT));

            EndNode checkMethodTypeEqualTrueEnd = graph.add(new EndNode());
            EndNode checkMethodTypeEqualFalseEnd = graph.add(new EndNode());

            var wrongTypeConstructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(WrongMethodTypeException.class), guest.elements.java_lang_String);
            JavaConstant exception = guest.invoke(wrongTypeConstructor, null, guest.asGuestString("CallSite MethodType should be of type " + methodTypeName));
            var universe = ((AnalysisMetaAccess) getMetaAccess()).getUniverse();
            JavaConstant wrongMethodTypeException = universe.lookup(exception);
            ConstantNode wrongMethodTypeExceptionNode = ConstantNode.forConstant(StampFactory.forKind(JavaKind.Object), wrongMethodTypeException, getMetaAccess(), getGraph());
            InvokeWithExceptionNode throwWrongMethodTypeNode = bootstrapMethodHandler.throwBootstrapMethodError(bci, wrongMethodTypeExceptionNode);
            throwWrongMethodTypeNode.setNext(checkMethodTypeEqualFalseEnd);

            append(new IfNode(checkMethodTypeEqual, checkMethodTypeEqualTrueEnd, throwWrongMethodTypeNode, BranchProbabilityNode.NOT_LIKELY_PROFILE));

            MergeNode checkMethodTypeEqualMergeNode = append(new MergeNode());
            checkMethodTypeEqualMergeNode.setStateAfter(createFrameState(stream.nextBCI(), checkMethodTypeEqualMergeNode));
            checkMethodTypeEqualMergeNode.addForwardEnd(checkMethodTypeEqualTrueEnd);
            checkMethodTypeEqualMergeNode.addForwardEnd(checkMethodTypeEqualFalseEnd);

            /* Step 5.1: Prepare the arguments for invoking the MethodHandle. */

            int paramLength = calleeMethod.getSignature().getParameterCount(false);
            ValueNode[] invokeExactArguments = popArguments(paramLength);
            NewArrayNode newArrayNode = append(new NewArrayNode(getMetaAccess().lookupJavaType(Object.class), ConstantNode.forInt(paramLength, getGraph()), true));
            for (int i = 0; i < paramLength; ++i) {
                JavaKind stackKind = invokeExactArguments[i].getStackKind();
                if (stackKind.isPrimitive()) {
                    /*
                     * Primitive parameter have to be boxed because invokeExact takes a list of
                     * Objects as argument.
                     */
                    invokeExactArguments[i] = append(BoxNode.create(invokeExactArguments[i], getMetaAccess().lookupJavaType(stackKind.toBoxedJavaClass()), stackKind));
                }
                var storeIndexed = add(new StoreIndexedNode(newArrayNode, ConstantNode.forInt(i, getGraph()), null, null, JavaKind.Object, invokeExactArguments[i]));
                storeIndexed.stateAfter().invalidateForDeoptimization();
            }
            ValueNode[] invokeArguments = new ValueNode[]{methodHandleNode, newArrayNode};

            /* Step 5.2: Invoke the MethodHandle. */

            var returnType = JVMCIReflectionUtil.getDeclaredMethod(methodTypeClass, "returnType", guest.elements.java_lang_Class);
            JavaConstant returnClass = guest.invoke(returnType, methodType);
            ResolvedJavaType resultType = guest.getProviders().getConstantReflection().asJavaType(returnClass);
            JavaKind returnKind = getMetaAccessExtensionProvider().getStorageKind(universe.lookup(resultType));
            bootstrapMethodHandler.invokeMethodAndAppend(bci, MethodHandle.class, Object.class, "invokeExact", InvokeKind.Virtual, invokeArguments, Object.class.arrayType());
            if (returnKind.equals(JavaKind.Void)) {
                frameState.pop(JavaKind.Object);
            } else if (returnKind.isPrimitive()) {
                /* If the return type is a primitive, unbox the result of invokeExact. */
                frameState.push(returnKind, append(UnboxNode.create(getMetaAccess(), getConstantReflection(), frameState.pop(JavaKind.Object), returnKind)));
            }
        }

        @Override
        protected void handleDynamicInvokeAppendix(JavaConstant appendix) {
            maybeEmitStaticAccessorClassInitialization(appendix);
        }

        /**
         * Emits the class-initialization check that would be present for a bytecode
         * {@code getstatic} of the static field behind a linked method-handle accessor.
         *
         * A linked {@code invokedynamic} can carry a {@code DirectMethodHandle$StaticAccessor}
         * appendix. The JDK lambda form for that accessor reads the static field through
         * {@code staticBase}/{@code staticOffset} and an {@code Unsafe.get*} access. Graal lowers
         * that unsafe access to a raw memory load, possibly canonicalizing it back to a field load
         * later. That lowering path does not pass through bytecode {@code getstatic} parsing, where
         * the {@link ClassInitializationPlugin} would normally emit the required
         * class-initialization check.
         *
         * If the accessor's declaring class still needs runtime initialization, emit the same
         * class-initialization plugin action before the linked {@code invokedynamic} is lowered.
         */
        private void maybeEmitStaticAccessorClassInitialization(JavaConstant appendix) {
            if (!isDirectMethodHandleStaticAccessor(appendix)) {
                return;
            }
            ResolvedJavaType declaringType = LambdaParser.getDirectMethodHandleDeclaringType(appendix, getProviders());
            if (declaringType == null) {
                return;
            }
            ClassInitializationPlugin classInitializationPlugin = graphBuilderConfig.getPlugins().getClassInitializationPlugin();
            if (classInitializationPlugin != null) {
                classInitializationPlugin.apply(this, declaringType, this::createCurrentFrameState);
            }
        }

        private boolean isDirectMethodHandleStaticAccessor(JavaConstant appendix) {
            if (appendix == null) {
                return false;
            }
            ResolvedJavaType appendixType = getMetaAccess().lookupJavaType(appendix);
            return appendixType != null && DIRECT_METHOD_HANDLE_STATIC_ACCESSOR_NAME.equals(appendixType.toJavaName());
        }

        private void createBytecodeExceptionCheck(int bci, LogicNode logicNode, BytecodeExceptionKind exception, boolean passingOnTrue, ValueNode... arguments) {
            AbstractBeginNode passingPath = emitBytecodeExceptionCheck(logicNode, passingOnTrue, exception, arguments);
            IfNode bytecodeExceptionIfNode = (IfNode) passingPath.predecessor();
            FixedWithNextNode bytecodeException = (FixedWithNextNode) (passingOnTrue ? bytecodeExceptionIfNode.falseSuccessor() : bytecodeExceptionIfNode.trueSuccessor()).next();
            InvokeWithExceptionNode bootstrapMethodError = bootstrapMethodHandler.throwBootstrapMethodError(bci, bytecodeException);
            FixedNode bytecodeExceptionNext = bytecodeException.next();
            bytecodeException.setNext(bootstrapMethodError);
            bootstrapMethodError.setNext(bytecodeExceptionNext);
        }

        @Override
        protected void genStoreField(ValueNode receiver, ResolvedJavaField field, ValueNode value) {
            hostVM.recordFieldStore(field, method);
            super.genStoreField(receiver, field, value);
        }

        @Override
        protected FrameStateBuilder createFrameStateForExceptionHandling(int bci) {
            var dispatchState = super.createFrameStateForExceptionHandling(bci);
            /*
             * It is beneficial to eagerly clear all non-live locals on the exception object before
             * entering the dispatch target. This helps us prune unneeded values from the graph,
             * which can positively impact our analysis. Unless the method is registered as
             * deoptimizable, deoptimization is not possible, so there is no risk in clearing the
             * unneeded locals.
             *
             * When this method is inlined during parsing, the graph's root method is checked too:
             * the frames inlined into a deoptimizable method can deoptimize as well.
             */
            AnalysisMethod aMethod = (AnalysisMethod) method;
            SubstrateCompilationDirectives directives = SubstrateCompilationDirectives.singleton();
            boolean rootDeoptimizable = graph.method() instanceof AnalysisMethod root && !root.equals(aMethod) && directives.isRegisteredAsDeoptimizable(root);
            if (aMethod.isOriginalMethod() && !directives.isRegisteredAsDeoptimizable(aMethod) && !rootDeoptimizable) {
                BciBlockMapping.BciBlock dispatchBlock = getDispatchBlock(bci);
                clearNonLiveLocals(dispatchState, dispatchBlock, true);
            }
            return dispatchState;
        }

        protected boolean strictDynamicAccessInferenceIsApplicable() {
            return true;
        }
    }
}
