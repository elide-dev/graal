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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.collections.Equivalence;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.LocationIdentity;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.flow.AnalysisParsedGraph;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SkipEpilogueSafepointCheck;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.allocationprofile.AllocationSite;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.graal.meta.KnownOffsets;
import com.oracle.svm.core.graal.nodes.LoweredDeadEndNode;
import com.oracle.svm.core.graal.nodes.ReadReservedRegisterFloatingNode;
import com.oracle.svm.core.graal.nodes.SubstrateFieldLocationIdentity;
import com.oracle.svm.core.graal.nodes.ThrowBytecodeExceptionNode;
import com.oracle.svm.core.graal.thread.LoadVMThreadLocalNode;
import com.oracle.svm.core.graal.thread.StoreVMThreadLocalNode;
import com.oracle.svm.core.heap.RestrictHeapAccessCallees;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.identityhashcode.SubstrateIdentityHashCodeNode;
import com.oracle.svm.core.meta.SubstrateMethodPointerConstant;
import com.oracle.svm.core.meta.SubstrateMethodRefStamp;
import com.oracle.svm.core.meta.SubstrateObjectConstant;
import com.oracle.svm.core.nodes.SubstrateMethodCallTargetNode;
import com.oracle.svm.core.threadlocal.VMThreadLocalInfo;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.hosted.meta.HostedArrayClass;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedInstanceClass;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;
import com.oracle.svm.jvmci.shared.meta.DeoptStub;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.util.ClassUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.HostModuleUtil;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecode;
import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecodeProvider;
import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.graal.compiler.core.common.type.FloatStamp;
import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.RawPointerStamp;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.nodes.DynamicPiNode;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.GraphState;
import jdk.graal.compiler.nodes.Invoke;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ProfileData.LoopFrequencyData;
import jdk.graal.compiler.nodes.ProfileData.SwitchProbabilityData;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnreachableBeginNode;
import jdk.graal.compiler.nodes.UnreachableControlSinkNode;
import jdk.graal.compiler.nodes.calc.IntegerBelowNode.BelowOp;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode.LessThanOp;
import jdk.graal.compiler.nodes.calc.PointerEqualsNode;
import jdk.graal.compiler.nodes.extended.ClassIsArrayNode;
import jdk.graal.compiler.nodes.extended.LoadArrayComponentHubNode;
import jdk.graal.compiler.nodes.extended.LoadMethodNode;
import jdk.graal.compiler.nodes.extended.ObjectIsArrayNode;
import jdk.graal.compiler.nodes.extended.RawLoadNode;
import jdk.graal.compiler.nodes.java.AccessFieldNode;
import jdk.graal.compiler.nodes.java.ClassIsAssignableFromNode;
import jdk.graal.compiler.nodes.java.InstanceOfDynamicNode;
import jdk.graal.compiler.nodes.java.InstanceOfNode;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.NewArrayNode;
import jdk.graal.compiler.nodes.java.NewInstanceNode;
import jdk.graal.compiler.nodes.java.StoreIndexedNode;
import jdk.graal.compiler.nodes.type.StampTool;
import jdk.graal.compiler.nodes.virtual.CommitAllocationNode;
import jdk.graal.compiler.nodes.virtual.VirtualArrayNode;
import jdk.graal.compiler.nodes.virtual.VirtualInstanceNode;
import jdk.graal.compiler.nodes.virtual.VirtualObjectNode;
import jdk.graal.compiler.nodes.virtual.VirtualObjectState;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.arraycopy.ArrayCopyNode;
import jdk.graal.compiler.vector.replacements.CopyOfNode;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaMethodProfile;
import jdk.vm.ci.meta.JavaTypeProfile;
import jdk.vm.ci.meta.PrimitiveConstant;
import jdk.vm.ci.meta.ResolvedJavaField;

/**
 * Fingerprint of a hosted graph immediately before Graal compilation. The caller must separately
 * bind the SDK contents, compiler configuration, target, ABI, object layout and runtime options.
 * The graph contains symbol table indices, so hashing its bytes alone would conflate different
 * constants, callees, type assumptions and field locations.
 */
final class CompilationGraphFingerprint {
    private static final boolean EXPLAIN = Boolean.getBoolean("svm.roteCode.explain");
    private static final ConcurrentHashMap<String, LongAdder> REASONS = EXPLAIN ? new ConcurrentHashMap<>() : null;

    private CompilationGraphFingerprint() {
    }

    /** Image-specific inputs consulted by lowering after the compilation checkpoint. */
    static final class Bindings {
        final Providers providers;
        final RoteHeapPaths paths;
        final ConstantReflectionProvider reflection;
        final RoteMonitors monitors = new RoteMonitors();
        final List<SubstrateIdentityHashCodeNode> identityHashes = new ArrayList<>();
        final List<RawLoadNode> rawLoads = new ArrayList<>();
        final RoteHeapConstants heapObjects = new RoteHeapConstants();
        RoteStaticFields staticFields;
        HostedMethod deoptTarget;
        boolean hasRemainingInliner;
        List<ArrayCopyNode> copies;
        boolean copyOf;
        boolean methodRelocation;
        boolean arrayHubAccess;
        boolean allocation;
        boolean useTLAB;
        boolean dynamicType;
        boolean dynamicSubtype;
        boolean unsafeAccess;
        final List<HostedType> hubs = new ArrayList<>();
        final List<SubstrateMethodPointerConstant> methodPointers = new ArrayList<>();
        final Set<HostedMethod> methodLoads = new LinkedHashSet<>();
        final Set<HostedMethod> dispatches = new LinkedHashSet<>();
        final List<InstanceOfNode> typeChecks = new ArrayList<>();
        final List<RoteVirtualObjects.Layout> virtualLayouts = new ArrayList<>();

        Bindings(Providers providers, RoteHeapPaths paths) {
            this.paths = paths;
            this.providers = providers;
            this.reflection = providers.getConstantReflection();
        }
    }

    record Result(byte[] bytes, String rejection) {
        private static final Result INELIGIBLE = new Result(null, null);
    }

    private static Result reject(String reason, Object detail) {
        if (EXPLAIN) {
            String key = detail == null ? reason : reason + "." + detail.getClass().getName();
            if (detail instanceof ImageHeapConstant heap) {
                key += "." + JVMCIReflectionUtil.getTypeDescriptor(heap.getType());
            }
            REASONS.computeIfAbsent(key, _ -> new LongAdder()).increment();
            return new Result(null, key);
        }
        return Result.INELIGIBLE;
    }

    /** Called after all compiler tasks have finished. Each graph contributes to one category. */
    public static void report() {
        if (EXPLAIN) {
            REASONS.keySet().stream().sorted().forEach(key -> System.out.printf("Rote code fingerprint %s=%d%n", key, REASONS.get(key).sum()));
            REASONS.clear();
        }
    }

    static Result compute(HostedMethod method, StructuredGraph graph, List<HostedMethod> callees, Bindings bindings) {
        if (!method.equals(graph.method()) || graph.isOSR() || graph.isSubstitution() || graph.getSpeculationLog() != null ||
                        graph.getAssumptions() != null || graph.getCallerContext() != null || method.compilationInfo.specializedArguments != null) {
            return reject("graph-context", null);
        }
        if (method.isDeoptTarget()) {
            bindings.deoptTarget = method;
            if (bindings.hasRemainingInliner) {
                return reject("deopt-inliner", null);
            }
        }
        for (Node node : graph.getNodes()) {
            if (!SUPPORTED_NODES.get(node.getClass()) && !(bindings.deoptTarget != null && RoteDeoptTargets.supportedNode(node))) {
                return reject("node", node);
            }
            if (node instanceof LoadMethodNode load) {
                if (!RoteCompilationCache.DEPENDENCIES || !(load.getMethod() instanceof HostedMethod target) || !RoteDispatch.supported(target)) {
                    return reject("load-method", null);
                }
                // A slot read alone does not authorize an indirect call in the result.
                bindings.methodLoads.add(target);
            }
            if (node instanceof ArrayCopyNode copy) {
                if (!RoteCompilationCache.DEPENDENCIES) {
                    return reject("array-copy", null);
                }
                if (bindings.copies == null) {
                    bindings.copies = new ArrayList<>();
                }
                bindings.copies.add(copy);
            }
            if (node instanceof CopyOfNode copy) {
                if (!RoteCompilationCache.DEPENDENCIES || !bindCopyOf(graph, bindings, copy)) {
                    return reject("copy-of", null);
                }
                bindings.copyOf = true;
            }
            if (node instanceof ObjectIsArrayNode || node instanceof ClassIsArrayNode || node instanceof LoadArrayComponentHubNode) {
                bindings.arrayHubAccess = true;
            }
            if (node instanceof StoreIndexedNode store && store.elementKind() == JavaKind.Object && store.getStoreCheck() == null && !StampTool.isPointerAlwaysNull(store.value())) {
                // Lowering can introduce an array store check after this checkpoint. Only an
                // exact Object[] needs no additional component-type test.
                var array = StampTool.typeReferenceOrNull(store.array());
                if (array == null || !array.isExact() || !array.getType().isArray() || !array.getType().getComponentType().isJavaLangObject()) {
                    return reject("array-store", node);
                }
            }
            if (node instanceof NewArrayNode array) {
                if (!(array.elementType() instanceof HostedType element) || !addAllocation(graph, bindings, element.getArrayClass())) {
                    return reject("allocation", node);
                }
            } else if (node instanceof NewInstanceNode instance) {
                if (!(instance.instanceClass() instanceof HostedInstanceClass type) || !addAllocation(graph, bindings, type)) {
                    return reject("allocation", node);
                }
            }
            if (!bindings.monitors.accept(node)) {
                return reject("monitor", node);
            }
            if (node instanceof SubstrateIdentityHashCodeNode hash) {
                if (bindings.reflection.getClass() != HostedConstantReflectionProvider.class || hash.object().isConstant()) {
                    return reject("identity-input", hash.object());
                }
                bindings.identityHashes.add(hash);
            }
            if (node instanceof RawLoadNode load) {
                bindings.rawLoads.add(load);
            }
            if (node instanceof VirtualObjectNode object) {
                if (!(object.type() instanceof HostedType type) || !supportsVirtualObject(object, type)) {
                    return reject("virtual-layout", node);
                }
                bindings.virtualLayouts.add(new RoteVirtualObjects.Layout(type, object.entryCount()));
                bindings.hubs.add(type);
            } else if (node instanceof VirtualObjectState state && state.values().size() != state.object().entryCount()) {
                return reject("virtual-state", node);
            } else if (node instanceof CommitAllocationNode commit && !supportsCommit(commit)) {
                return reject("virtual-commit", node);
            }
            if (node instanceof AccessFieldNode access && access.isStatic()) {
                if (bindings.staticFields == null) {
                    bindings.staticFields = new RoteStaticFields();
                }
                if (!bindings.staticFields.add(access, bindings.providers)) {
                    return reject("static-field", access);
                }
            }
            if (node instanceof InstanceOfDynamicNode test) {
                if (test.getMirrorOrHub().isConstant()) {
                    return reject("dynamic-mirror", test.getMirrorOrHub());
                }
                bindings.dynamicType = true;
                bindings.dynamicSubtype |= !test.isExact();
            } else if (node instanceof ClassIsAssignableFromNode) {
                bindings.dynamicType = true;
                bindings.dynamicSubtype = true;
            } else if (node instanceof DynamicPiNode) {
                bindings.dynamicType = true;
            }
            if (node instanceof InstanceOfNode test) {
                var checked = test.type();
                if (checked == null || !(checked.getType() instanceof HostedType type)) {
                    return reject("type-test", null);
                }
                if (checked.isExact()) {
                    bindings.hubs.add(type);
                }
                bindings.typeChecks.add(test);
            }
            if (node instanceof Invoke invoke) {
                // Trivial inlining has already happened. If the high tier could still inline a
                // callee, the caller's graph does not cover the inputs that produced its body.
                if (!(invoke.callTarget() instanceof MethodCallTargetNode call) || !(call.targetMethod() instanceof HostedMethod target) || target.forceIndirectCall()) {
                    return reject("indirect-call", null);
                }
                if (call.invokeKind().isIndirect()) {
                    if (!RoteCompilationCache.DEPENDENCIES || !RoteDispatch.supported(target)) {
                        return reject("indirect-call", null);
                    }
                    bindings.dispatches.add(target);
                }
                if (callees == null && bindings.deoptTarget == null && (call.invokeKind().isIndirect() || target.canBeInlined()) &&
                                (SubstrateOptions.AOTPriorityInline.getValue() || RuntimeCompilation.isEnabled())) {
                    return reject("inlineable-call", null);
                }
            }
        }

        // CompilationGraph uses process-global node ids. A fresh dictionary gives the same graph
        // the same ids across builds and includes any changes made since the last decode.
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE, null, new NodeClassMap());
        encoder.prepare(graph);
        encoder.finishPrepare();
        int offset = encoder.encode(graph);
        var encoded = new EncodedGraph(encoder.getEncoding(), offset, encoder.getObjects(), encoder.getNodeClasses(), graph);
        return digest(method, graph.getGraphState(), encoded, bindings, callees);
    }

    /*
     * Keep this a positive list. Lowering can embed image-specific data that is absent
     * from the encoded graph. Only accept type tests, virtual allocations and dispatch
     * when we can bind their additional inputs in this image.
     */
    private static final ClassValue<Boolean> SUPPORTED_NODES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return supportedNode(type);
        }
    };

    private static boolean supportedNode(Class<?> node) {
        if (node == UnreachableBeginNode.class || node == UnreachableControlSinkNode.class || node == LoadMethodNode.class || node == PointerEqualsNode.class ||
                        node == ArrayCopyNode.class || node == CopyOfNode.CopyOf.class || node == CopyOfNode.CopyOfRange.class ||
                        node == SubstrateMethodCallTargetNode.class || node == LoweredDeadEndNode.class || node == ReadReservedRegisterFloatingNode.class ||
                        node == ThrowBytecodeExceptionNode.class || node == SubstrateIdentityHashCodeNode.class || node == LoadVMThreadLocalNode.class || node == StoreVMThreadLocalNode.class) {
            return true;
        }
        if (!HostModuleUtil.sameHostedModule(node, Node.class)) {
            return false;
        }
        String name = node.getName();
        int separator = name.lastIndexOf('.');
        return separator > 0 && switch (name.substring(0, separator)) {
            case "jdk.graal.compiler.nodes" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "StartNode", "BeginNode", "BeginStateSplitNode", "ReturnNode", "ParameterNode", "FrameState", "ConstantNode",
                                "MergeNode", "EndNode", "IfNode", "LogicConstantNode", "LogicNegationNode", "ShortCircuitOrNode",
                                "LoopBeginNode", "LoopEndNode", "LoopExitNode", "DynamicPiNode", "PiNode", "PiArrayNode", "ValuePhiNode", "ValueProxyNode",
                                "GuardPhiNode", "GuardProxyNode", "InvokeNode", "InvokeWithExceptionNode", "UnwindNode", "SafepointNode", "PauseNode", "DeadEndNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.calc" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "AbsNode", "AddNode", "AndNode", "ConditionalNode", "CopySignNode", "FloatConvertNode", "FloatDivNode", "FloatEqualsNode", "FloatLessThanNode",
                                "IntegerBelowNode", "IntegerEqualsNode", "IntegerNormalizeCompareNode", "IntegerLessThanNode", "IntegerTestNode", "IsNullNode", "LeftShiftNode", "MaxNode", "MinNode",
                                "MulNode",
                                "ReverseBytesNode", "NarrowNode", "NegateNode", "NotNode", "ObjectEqualsNode", "OrNode", "ReinterpretNode", "RightShiftNode", "SignExtendNode", "SubNode",
                                "UnsignedRightShiftNode", "XorNode", "ZeroExtendNode", "UnsignedMinNode", "UnsignedMaxNode", "IntegerMulHighNode", "RoundFloatToIntegerNode",
                                "SignedDivNode", "UnsignedDivNode", "SignedRemNode", "UnsignedRemNode", "SignedFloatingIntegerDivNode", "SignedFloatingIntegerRemNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.java" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "ArrayLengthNode", "LoadIndexedNode", "StoreIndexedNode", "LoadFieldNode", "StoreFieldNode", "MethodCallTargetNode", "ExceptionObjectNode", "InstanceOfNode",
                                "InstanceOfDynamicNode",
                                "MonitorEnterNode", "MonitorExitNode", "MonitorIdNode", "NewInstanceNode", "NewArrayNode", "FinalFieldBarrierNode", "ReachabilityFenceNode",
                                "ClassIsAssignableFromNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.extended" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "RawLoadNode", "GetClassNode", "UnboxNode", "LoadHubNode", "ObjectIsArrayNode", "ClassIsArrayNode", "LoadArrayComponentHubNode",
                                "BytecodeExceptionNode", "IntegerSwitchNode", "ValueAnchorNode", "FixedValueAnchorNode", "StateSplitProxyNode", "MembarNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.virtual" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "VirtualBoxingNode", "VirtualInstanceNode", "VirtualArrayNode", "VirtualObjectState", "MaterializedObjectState", "AllocatedObjectNode", "CommitAllocationNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.replacements.nodes" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "ArrayCompareToNode", "ArrayCopyWithConversionsNode", "ArrayCopyWithConversionsSingleKillNode", "ArrayEqualsNode", "ArrayIndexOfNode",
                                "ArrayRegionCompareToNode", "ArrayRegionEqualsNode", "ArrayRegionEqualsWithMaskNode", "BitCountNode", "CountLeadingZerosNode",
                                "CountTrailingZerosNode", "CountPositivesNode", "EncodeArrayNode", "CalcStringAttributesNode", "VectorizedMismatchNode" -> true;
                default -> false;
            };
            default -> false;
        };
    }

    static byte[] digest(HostedMethod method, GraphState state, EncodedGraph graph) {
        return digest(method, state, graph, null, null).bytes();
    }

    private static Result digest(HostedMethod method, GraphState state, EncodedGraph graph, Bindings bindings, List<HostedMethod> callees) {
        if (graph.getAssumptions() != null || graph.hasUnsafeAccess() && (bindings == null || bindings.rawLoads.isEmpty())) {
            return reject("assumptions-or-unsafe", null);
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            // Distinguish a pre-inlining key even when canonicalization produces the same
            // nodes. A callee that folded away can no longer be found in the encoded graph.
            if (callees == null) {
                out.writeUTF("svm.hosted.graph.3");
            } else {
                out.writeUTF("svm.hosted.graph.post-inline.1");
                out.writeInt(callees.size());
                for (HostedMethod callee : callees) {
                    if (!writeMethod(out, callee)) {
                        return reject("callee-binding", null);
                    }
                }
            }
            if (bindings != null && bindings.deoptTarget != null && !RoteDeoptTargets.write(out, method)) {
                return reject("deopt-state", null);
            }
            if (!writeObject(out, method, bindings) || !writeObject(out, state.getFutureRequiredStages()) || !writeObject(out, state.getStageFlags())) {
                return reject("method-context", null);
            }
            out.writeUTF(state.getGuardsStage().name());
            out.writeBoolean(state.isFrameStateVerificationDisabled());
            out.writeUTF(state.getFrameStateVerification().name());
            for (var stage : GraphState.StageFlag.values()) {
                if (state.isDuringStage(stage)) {
                    return reject("phase-in-progress", null);
                }
            }
            out.writeBoolean(graph.trackNodeSourcePosition());
            out.writeBoolean(graph.isRecordingInlinedMethods());
            if (graph.isRecordingInlinedMethods()) {
                out.writeInt(graph.getInlinedMethods().size());
                for (var inlined : graph.getInlinedMethods()) {
                    if (!(inlined instanceof HostedMethod target) || !writeMethod(out, target, bindings)) {
                        return reject("inlined-method", null);
                    }
                }
            }
            out.writeInt(graph.getStartOffset());
            out.writeInt(graph.getEncoding().length);
            out.write(graph.getEncoding());
            out.writeInt(graph.getNodeClasses().size());
            for (var node : graph.getNodeClasses()) {
                out.writeUTF(node.getClazz().getName());
            }
            out.writeInt(graph.getNumObjects());
            for (Object value : graph.getObjects()) {
                if ((value instanceof ImageHeapConstant || value instanceof SubstrateObjectConstant) && bindings != null) {
                    JavaConstant constant = (JavaConstant) value;
                    var plain = CompressibleConstant.uncompress(constant);
                    out.writeUTF(value.getClass().getName());
                    out.writeBoolean(CompressibleConstant.isCompressed(constant));
                    if (!(plain instanceof ImageHeapConstant image && !image.isBackedByHostedObject()) &&
                                    bindings.reflection.asJavaType(plain) instanceof HostedType type) {
                        out.writeBoolean(true);
                        if (!writeType(out, type)) {
                            return reject("class-literal", null);
                        }
                        bindings.hubs.add(type);
                    } else {
                        out.writeBoolean(false);
                        if (!(plain instanceof ImageHeapConstant object) || !bindings.heapObjects.write(out, object, bindings)) {
                            return reject("binding", value);
                        }
                    }
                } else if (!writeObject(out, value, bindings)) {
                    return reject("binding", value);
                }
            }
            if (bindings != null) {
                bindings.unsafeAccess = graph.hasUnsafeAccess();
                out.writeBoolean(bindings.unsafeAccess);
                if (!RoteRawAccess.write(out, bindings.rawLoads)) {
                    return reject("raw-access", null);
                }
                if (!bindings.monitors.write(out, bindings.reflection, bindings.providers.getMetaAccess(), bindings.providers.getSnippetReflection())) {
                    return reject("monitor-layout", null);
                }
                if (!writeVirtualLayouts(out, bindings.virtualLayouts)) {
                    return reject("virtual-type", null);
                }
                if (!RoteDispatch.write(out, bindings.dispatches)) {
                    return reject("dispatch-binding", null);
                }
                if (!bindings.methodLoads.isEmpty() && !RoteDispatch.write(out, bindings.methodLoads)) {
                    return reject("method-slot", null);
                }
                if (bindings.copies != null) {
                    out.writeInt(bindings.copies.size());
                    for (var copy : bindings.copies) {
                        // AMD64ArrayCopyLowering chooses the specialized path using isExact().
                        out.writeBoolean(copy.isExact());
                        JavaKind kind = copy.getElementKind();
                        out.writeUTF(kind == null ? "" : kind.name());
                        if (kind != null) {
                            out.writeInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), kind));
                            out.writeInt(ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), kind));
                        }
                    }
                }
                if (!writeTypeChecks(out, bindings)) {
                    return reject("type-test", null);
                }
                if (!bindings.identityHashes.isEmpty() && !RoteIdentityHash.write(out, bindings.identityHashes)) {
                    return reject("identity-layout", null);
                }
                if (bindings.arrayHubAccess) {
                    var offsets = DynamicHubOffsets.forHostedCompilation();
                    if (!RoteDynamicTypeChecks.writeOffsets(out, offsets.getHubTypeOffset(), offsets.getComponentTypeOffset())) {
                        return reject("array-hub", null);
                    }
                }
                if (bindings.allocation) {
                    out.writeBoolean(bindings.useTLAB);
                }
                if (bindings.dynamicType && !RoteDynamicTypeChecks.write(out, bindings.providers, bindings.dynamicSubtype)) {
                    return reject("dynamic-layout", null);
                }
            }
            if (EXPLAIN) {
                REASONS.computeIfAbsent("eligible", _ -> new LongAdder()).increment();
            }
            return new Result(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()), null);
        } catch (UTFDataFormatException e) {
            return reject("oversize-symbol", null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Bind only the type checks that can lower to embedded constants. Other type references
     * (e.g. parameter stamps) remain portable across images with different type numbering.
     */
    private static boolean writeTypeChecks(DataOutputStream out, Bindings bindings) throws IOException {
        boolean closed = SubstrateOptions.useClosedTypeWorldHubLayout();
        out.writeBoolean(closed);
        out.writeInt(bindings.typeChecks.size());
        for (var test : bindings.typeChecks) {
            var type = (HostedType) test.type().getType();
            if (!writeType(out, type)) {
                return false;
            }
            out.writeBoolean(test.allowsNull());
            out.writeBoolean(test.type().isExact());
            if (test.type().isExact()) {
                // TypeSnippets.typeEquality compares the current hub by identity.
                continue;
            }
            // Profile hints can embed both positive and negative results in the snippet.
            var profile = test.profile();
            out.writeBoolean(profile != null);
            if (profile != null) {
                if (!RoteDispatch.writeProfile(out, profile)) {
                    return false;
                }
                for (var hint : profile.getTypes()) {
                    var receiver = (HostedType) hint.getType();
                    out.writeBoolean(type.isAssignableFrom(receiver));
                    bindings.hubs.add(receiver);
                }
            }
            if (closed) {
                out.writeInt(KnownOffsets.singleton().getTypeIDSlotsOffset());
                out.writeShort(type.getTypeCheckStart());
                out.writeShort(type.getTypeCheckRange());
                out.writeShort(type.getTypeCheckSlot());
            } else {
                // OpenTypeWorldSnippets uses a different lookup for interfaces.
                int depth = type.getTypeIDDepth();
                out.writeInt(depth);
                if (depth >= 0) {
                    var offsets = DynamicHubOffsets.forHostedCompilation();
                    out.writeInt(offsets.getNumClassTypesOffset());
                    out.writeInt(offsets.getOpenTypeWorldTypeCheckSlotsOffset());
                    out.writeInt(type.getTypeID());
                    out.writeLong(ObjectLayoutCompilerSupport.getArrayElementOffset(ObjectLayout.singleton(), JavaKind.Int, depth));
                } else if (!type.isInterface() || !RoteDispatch.writeInterfaceLayout(out, type)) {
                    // Interface arrays also depend on marker IDs and the elemental hub.
                    return false;
                }
            }
        }
        // The archive can only refer to a hub by its index in this graph's dictionary.
        out.writeInt(bindings.hubs.size());
        for (var hub : bindings.hubs) {
            if (!writeType(out, hub)) {
                return false;
            }
        }
        return true;
    }

    static boolean writeMethod(DataOutputStream out, HostedMethod method) throws IOException {
        return writeMethod(out, method, null);
    }

    private static boolean writeMethod(DataOutputStream out, HostedMethod method, Bindings bindings) throws IOException {
        if (!method.isOriginalMethod() && (bindings == null || !method.equals(bindings.deoptTarget))) {
            return false;
        }
        if (method.isEntryPoint() || method.canDeoptimize() || method.forceIndirectCall() ||
                        method.getCallingConventionKind() != SubstrateCallingConventionKind.Java || method.isBytecodeHandlerStub() || method.getDeoptStubType() != DeoptStub.StubType.NoDeoptStub ||
                        !writeType(out, method.getDeclaringClass())) {
            return false;
        }
        if (bindings != null && bindings.deoptTarget != null) {
            out.writeBoolean(method.equals(bindings.deoptTarget));
        }
        out.writeUTF(method.getName());
        out.writeUTF(method.getSignature().toMethodDescriptor());
        out.writeInt(method.getModifiers());
        // Stack overflow and implicit exception slow paths choose a cached exception when any transitive caller
        // forbids allocation. That decision is made during lowering, after graph encoding.
        out.writeBoolean(ImageSingletons.lookup(RestrictHeapAccessCallees.class).mustNotAllocate(method));
        out.writeBoolean(method.needStackOverflowCheck());
        out.writeBoolean(method.needSafepointCheck());
        out.writeBoolean(GuestAnnotationAccess.isAnnotationPresent(method, SkipEpilogueSafepointCheck.class));
        out.writeBoolean(method.hasCalleeSavedRegisters());
        out.writeBoolean(method.isUninterruptible());
        out.writeBoolean(method.canBeInlined());
        out.writeBoolean(method.shouldBeInlined());
        out.writeBoolean(method.isForeignCallTarget());
        var signature = method.getSignature();
        for (int i = 0; i < signature.getParameterCount(false); i++) {
            out.writeUTF(signature.getParameterType(i).getStorageKind().name());
        }
        out.writeUTF(signature.getReturnType().getStorageKind().name());
        return true;
    }

    static boolean writeType(DataOutputStream out, HostedType type) throws IOException {
        if (!writeName(out, type)) {
            return false;
        }
        out.writeUTF(type.getStorageKind().name());
        out.writeInt(type.getModifiers());
        out.writeBoolean(type.isInstantiated());
        if (type instanceof HostedInstanceClass instance) {
            out.writeInt(instance.getInstanceSize());
            out.writeInt(instance.getMonitorFieldOffset());
            out.writeInt(instance.getIdentityHashOffset());
        }
        return writeName(out, type.getSingleImplementor()) && writeName(out, type.getStrengthenStampType());
    }

    private static boolean writeName(DataOutputStream out, HostedType type) throws IOException {
        if (type == null) {
            out.writeUTF("");
            return true;
        }
        String name = origin(type);
        if (name == null) {
            return false;
        }
        out.writeUTF(name);
        out.writeUTF(JVMCIReflectionUtil.getTypeDescriptor(type));
        // A type appearing only in a signature can have no initialization metadata.
        // Distinguish that case from every state of a reachable type.
        var initialization = type.getHub().getClassInitializationInfo();
        out.writeBoolean(initialization != null);
        if (initialization != null) {
            out.writeUTF(initialization.getInitState().name());
            out.writeUTF(initialization.getTypeReached().name());
            out.writeBoolean(initialization.isBuildTimeInitialized());
            out.writeBoolean(initialization.isSlowPathRequired());
            out.writeBoolean(initialization.hasInitializer());
        }
        return true;
    }

    /**
     * Apply the same provenance check to input graphs and targets introduced during lowering.
     * A dependency binding includes the verified SDK and exact JAR digests, and distinguishes
     * named modules from classes on the class path. Array classes follow their component.
     */
    static String origin(HostedType type) {
        var component = type.getBaseType();
        var base = OriginalClassProvider.getOriginalType(component);
        if (base.isHidden()) {
            return null;
        }
        var guest = GuestAccess.get();
        var module = guest.getModule(base);
        String name = module.getName();
        var analysis = component.getWrapped().getUniverse().getBigbang();
        if (name != null && (((name.startsWith("java.") || name.startsWith("jdk.")) && guest.bootModuleLayer().findModule(name).filter(module::equals).isPresent()) ||
                        analysis.getHostVM().isCoreType(base))) {
            return name;
        }
        if (RoteCompilationCache.DEPENDENCIES && analysis instanceof PointsToAnalysis pointsTo && base.equals(component.getWrapped().getWrapped())) {
            String artifact = pointsTo.roteArtifact(component.getWrapped());
            if (artifact != null) {
                return "jar/" + artifact + "/" + (name == null ? "" : name);
            }
        }
        return null;
    }

    /*
     * AnalysisToHostedGraphTransplanter reorders fields and drops unreachable ones. The graph
     * encoder stores virtual state values by index, so check and bind the actual hosted order.
     * The encoded node already includes its identity flag, object id and (for arrays) length.
     */
    private static boolean supportsVirtualObject(VirtualObjectNode object, HostedType type) {
        int layout = type.getHub().getLayoutEncoding();
        if (object instanceof VirtualInstanceNode instance) {
            return type instanceof HostedInstanceClass && LayoutEncoding.isPureInstance(layout) && Arrays.equals(instance.getFields(), type.getInstanceFields(true));
        }
        return object instanceof VirtualArrayNode array && type instanceof HostedArrayClass && LayoutEncoding.isArray(layout) &&
                        type.getComponentType().equals(array.componentType()) && array.entryCount() >= 0;
    }

    /* Allocation lowering reads the same layout as materialization of a virtual object. */
    private static boolean bindCopyOf(StructuredGraph graph, Bindings bindings, CopyOfNode copy) {
        // CopyOf can allocate during lowering. Only accept a statically known result array.
        HostedType type;
        JavaKind kind = copy.getElementKind();
        if (kind == JavaKind.Object) {
            var newType = copy.getNewObjectArrayType();
            if (newType == null || !newType.isJavaConstant() || newType.asJavaConstant().isNull() || !(bindings.reflection.asJavaType(newType.asJavaConstant()) instanceof HostedArrayClass array) ||
                            array.getComponentType().getStorageKind() != JavaKind.Object) {
                return false;
            }
            type = array;
        } else if (kind != null && kind.isPrimitive() && bindings.providers.getMetaAccess().lookupJavaType(kind.toJavaClass()) instanceof HostedType element) {
            type = element.getArrayClass();
        } else {
            return false;
        }
        return addAllocation(graph, bindings, type);
    }

    private static boolean addAllocation(StructuredGraph graph, Bindings bindings, HostedType type) {
        if (type == null || !type.isInstantiated() || AllocationSite.Options.AllocationProfiling.getValue()) {
            return false;
        }
        int layout = type.getHub().getLayoutEncoding();
        if (type instanceof HostedArrayClass ? !LayoutEncoding.isArray(layout) : !LayoutEncoding.isPureInstance(layout)) {
            return false;
        }
        bindings.allocation = true;
        bindings.useTLAB = SubstrateAllocationSnippets.Templates.shouldUseTLAB(graph);
        bindings.hubs.add(type);
        // A negative count binds the allocation layout but cannot authorize a debug object.
        bindings.virtualLayouts.add(new RoteVirtualObjects.Layout(type, -1));
        return true;
    }

    private static boolean supportsCommit(CommitAllocationNode commit) {
        if (!commit.getLocks().isEmpty() || commit.getVirtualObjects().size() != commit.getEnsureVirtual().size()) {
            return false;
        }
        long entries = 0;
        for (var object : commit.getVirtualObjects()) {
            entries += object.entryCount();
        }
        return entries == commit.getValues().size();
    }

    private static boolean writeVirtualLayouts(DataOutputStream out, List<RoteVirtualObjects.Layout> layouts) throws IOException {
        out.writeInt(layouts.size());
        for (var layout : layouts) {
            out.writeInt(layout.entries());
            var type = layout.type();
            if (!writeType(out, type)) {
                return false;
            }
            var hub = type.getHub();
            out.writeInt(hub.getLayoutEncoding());
            out.writeInt(hub.getMonitorOffset());
            out.writeInt(hub.getIdentityHashOffsetOrZero());
            if (type instanceof HostedArrayClass array) {
                var kind = array.getComponentType().getStorageKind();
                out.writeUTF(kind.name());
                out.writeInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), kind));
                out.writeInt(ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), kind));
            }
        }
        return true;
    }

    /*
     * CommitAllocationNode stores lock indexes and ensure-virtual flags as separate data fields.
     * Accept only lock-free commits without a pending virtualization assertion. Keep the kinds
     * distinct even when all entries are zero.
     */
    private static boolean writeCommitData(DataOutputStream out, List<?> entries) throws IOException {
        if (entries.isEmpty()) {
            return false;
        }
        boolean indexes = entries.getFirst() instanceof Integer;
        for (Object entry : entries) {
            if (indexes ? !Integer.valueOf(0).equals(entry) : !Boolean.FALSE.equals(entry)) {
                return false;
            }
        }
        out.writeBoolean(indexes);
        out.writeInt(entries.size());
        return true;
    }

    static boolean writeField(DataOutputStream out, HostedField field) throws IOException {
        return writeField(out, field, null);
    }

    private static boolean writeField(DataOutputStream out, HostedField field, Bindings bindings) throws IOException {
        if (field.isStatic() && (bindings == null || bindings.staticFields == null || bindings.staticFields.slot(field) < 0)) {
            return false;
        }
        if (!field.hasLocation() || !writeType(out, field.getDeclaringClass()) || !writeName(out, field.getType())) {
            return false;
        }
        out.writeUTF(field.getName());
        out.writeUTF(field.getStorageKind().name());
        out.writeInt(field.getModifiers());
        // The image assigns primitive static offsets independently. A negative value binds
        // the symbolic slot to this field and cannot alias an instance offset.
        out.writeInt(field.isStatic() ? ~bindings.staticFields.slot(field) : field.getLocation());
        out.writeBoolean(field.isRead());
        out.writeBoolean(field.isWritten());
        return true;
    }

    private static boolean writeObject(DataOutputStream out, Object value) throws IOException {
        return writeObject(out, value, null);
    }

    private static boolean writeObject(DataOutputStream out, Object value, Bindings bindings) throws IOException {
        if (value == null) {
            out.writeUTF("");
            return true;
        }
        Class<?> kind = value.getClass();
        out.writeUTF(kind.getName());
        if (value instanceof HostedType type) {
            return writeType(out, type);
        } else if (value instanceof HostedMethod method) {
            return writeMethod(out, method, bindings);
        } else if (value instanceof SubstrateMethodPointerConstant pointer) {
            if (bindings == null || !RoteCompilationCache.DEPENDENCIES || !(pointer.getMethod() instanceof HostedMethod target) || target.isAbstract() ||
                            target.isCompiledInPriorLayer() || !writeMethod(out, target)) {
                return false;
            }
            out.writeBoolean(pointer.permitsRewriteToPLT());
            bindings.methodPointers.add(pointer);
        } else if (value instanceof SubstrateMethodRefStamp stamp) {
            out.writeBoolean(stamp.isOffset());
            out.writeBoolean(stamp.nonNull());
            out.writeBoolean(stamp.alwaysNull());
        } else if (value instanceof JavaTypeProfile profile) {
            return RoteDispatch.writeProfile(out, profile);
        } else if (value instanceof JavaMethodProfile profile) {
            return RoteDispatch.writeProfile(out, profile);
        } else if (value instanceof HostedField field) {
            return writeField(out, field, bindings);
        } else if (value instanceof ResolvedJavaField[] fields) {
            out.writeInt(fields.length);
            for (var entry : fields) {
                if (!(entry instanceof HostedField field) || !writeField(out, field)) {
                    return false;
                }
            }
        } else if (kind == ArrayList.class) {
            return writeCommitData(out, (ArrayList<?>) value);
        } else if (kind == FieldLocationIdentity.class || kind == SubstrateFieldLocationIdentity.class) {
            var location = (FieldLocationIdentity) value;
            if (!(location.getField() instanceof HostedField field)) {
                return false;
            }
            // Equality also uses the original immutable bit. A hosted location can report
            // immutable solely because the field was never written in this application.
            out.writeBoolean(location.isImmutable());
            if (location.isImmutable() && kind == SubstrateFieldLocationIdentity.class) {
                out.writeBoolean(location.equals(new FieldLocationIdentity(field, true)));
            }
            return writeField(out, field, bindings);
        } else if (kind == ResolvedJavaMethodBytecode.class) {
            var code = (ResolvedJavaMethodBytecode) value;
            // Replacement graphs can use a separate instance of the same stateless provider.
            // Subclasses can override bytecode lookup and must still miss.
            return code.getOrigin() != null && code.getOrigin().getClass() == ResolvedJavaMethodBytecodeProvider.class &&
                            code.getMethod() instanceof HostedMethod method && writeMethod(out, method, bindings);
        } else if (kind == NodeSourcePosition.class) {
            for (var frame = (NodeSourcePosition) value; frame != null; frame = frame.getCaller()) {
                out.writeBoolean(true);
                if (frame.getSourceLanguage() != null || !(frame.getMethod() instanceof HostedMethod method) || !writeMethod(out, method, bindings)) {
                    return false;
                }
                out.writeInt(frame.getBCI());
                out.writeBoolean(frame.isPlaceholder());
                out.writeBoolean(frame.isSubstitution());
            }
            out.writeBoolean(false);
        } else if (value instanceof Enum<?> item) {
            if (!HostModuleUtil.sameHostedModule(kind, Node.class) && !HostModuleUtil.sameHostedModule(kind, JavaKind.class)) {
                return false;
            }
            out.writeUTF(item.name());
        } else if (value instanceof EnumSet<?> flags) {
            out.writeInt(flags.size());
            for (var flag : flags) {
                if (!(flag instanceof GraphState.StageFlag)) {
                    return false;
                }
                out.writeUTF(flag.name());
            }
        } else if (value instanceof StampPair pair) {
            return writeObject(out, pair.getTrustedStamp()) && writeObject(out, pair.getUncheckedStamp());
        } else if (kind == IntegerStamp.class) {
            var stamp = (IntegerStamp) value;
            if (!stamp.hasValues()) {
                return false;
            }
            out.writeInt(stamp.getBits());
            out.writeLong(stamp.lowerBound());
            out.writeLong(stamp.upperBound());
            out.writeLong(stamp.mustBeSet());
            out.writeLong(stamp.mayBeSet());
            out.writeBoolean(stamp.contains(0));
        } else if (kind == FloatStamp.class) {
            var stamp = (FloatStamp) value;
            if (!stamp.hasValues()) {
                return false;
            }
            out.writeInt(stamp.getBits());
            out.writeLong(Double.doubleToRawLongBits(stamp.lowerBound()));
            out.writeLong(Double.doubleToRawLongBits(stamp.upperBound()));
            out.writeBoolean(stamp.isNonNaN());
        } else if (kind == ObjectStamp.class) {
            var stamp = (ObjectStamp) value;
            out.writeBoolean(stamp.isExactType());
            out.writeBoolean(stamp.nonNull());
            out.writeBoolean(stamp.alwaysNull());
            out.writeBoolean(stamp.isAlwaysArray());
            return stamp.type() == null ? writeName(out, null) : stamp.type() instanceof HostedType type && writeType(out, type);
        } else if (value instanceof PrimitiveConstant constant) {
            out.writeUTF(constant.getJavaKind().name());
            out.writeLong(constant.getRawValue());
        } else if (value instanceof BranchProbabilityData branch) {
            out.writeUTF(branch.getProfileSource().name());
            out.writeLong(Double.doubleToRawLongBits(branch.getDesignatedSuccessorProbability()));
        } else if (value instanceof LoopFrequencyData loop) {
            out.writeUTF(loop.getProfileSource().name());
            out.writeLong(Double.doubleToRawLongBits(loop.getLoopFrequency()));
        } else if (value instanceof SwitchProbabilityData probabilities) {
            out.writeUTF(probabilities.getProfileSource().name());
            out.writeInt(probabilities.getKeyProbabilities().length);
            for (double probability : probabilities.getKeyProbabilities()) {
                out.writeLong(Double.doubleToRawLongBits(probability));
            }
        } else if (value instanceof int[] keys) {
            out.writeInt(keys.length);
            for (int key : keys) {
                out.writeInt(key);
            }
        } else if (kind == VMThreadLocalInfo.class) {
            var local = (VMThreadLocalInfo) value;
            if (local.storageKind == null || local.name == null || local.offset < 0 || local.sizeInBytes <= 0) {
                return false;
            }
            out.writeUTF(local.name);
            out.writeUTF(local.threadLocalClass.getName());
            out.writeUTF(local.storageKind.name());
            out.writeUTF(local.valueClass == null ? "" : local.valueClass.getName());
            out.writeBoolean(local.isObject);
            out.writeBoolean(local.allowFloatingReads);
            out.writeInt(local.offset);
            out.writeInt(local.sizeInBytes);
        } else if (value instanceof Register register) {
            var reserved = ReservedRegisters.singleton();
            if (!reserved.isReservedRegister(register)) {
                return false;
            }
            out.writeUTF(register.name);
            out.writeInt(register.number);
            out.writeInt(register.encoding());
            out.writeBoolean(register.equals(reserved.getThreadRegister()));
            out.writeBoolean(register.equals(reserved.getHeapBaseRegister()));
            out.writeBoolean(register.equals(reserved.getCodeBaseRegister()));
            out.writeBoolean(register.equals(reserved.getFrameRegister()));
        } else if (kind == NamedLocationIdentity.class) {
            var location = (NamedLocationIdentity) value;
            if (!Equivalence.IDENTITY.equals(location, NamedLocationIdentity.ARRAY_LENGTH_LOCATION) && !Equivalence.IDENTITY.equals(location, NamedLocationIdentity.OFF_HEAP_LOCATION) &&
                            !NamedLocationIdentity.isArrayLocation(location)) {
                return false;
            }
            out.writeUTF(location.toString());
        } else {
            // These classes represent singletons or stateless operations. Other objects,
            // especially hosted heap constants, have no portable binding here.
            return Equivalence.IDENTITY.equals(value, LocationIdentity.any()) || JavaConstant.NULL_POINTER.equals(value) || Equivalence.IDENTITY.equals(value, StampFactory.forKind(JavaKind.Void)) ||
                            kind == RawPointerStamp.class || kind == BelowOp.class || kind == LessThanOp.class;
        }
        return true;
    }
}
