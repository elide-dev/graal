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
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.collections.Equivalence;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.LocationIdentity;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.flow.AnalysisParsedGraph;
import com.oracle.svm.core.ReservedRegisters;
import com.oracle.svm.core.SkipEpilogueSafepointCheck;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.graal.meta.KnownOffsets;
import com.oracle.svm.core.graal.nodes.LoweredDeadEndNode;
import com.oracle.svm.core.graal.nodes.ReadReservedRegisterFloatingNode;
import com.oracle.svm.core.graal.nodes.SubstrateFieldLocationIdentity;
import com.oracle.svm.core.graal.thread.LoadVMThreadLocalNode;
import com.oracle.svm.core.graal.thread.StoreVMThreadLocalNode;
import com.oracle.svm.core.heap.RestrictHeapAccessCallees;
import com.oracle.svm.core.nodes.SubstrateMethodCallTargetNode;
import com.oracle.svm.core.threadlocal.VMThreadLocalInfo;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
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
import jdk.graal.compiler.core.common.type.FloatStamp;
import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.RawPointerStamp;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeSourcePosition;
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
import jdk.graal.compiler.nodes.calc.IntegerBelowNode.BelowOp;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode.LessThanOp;
import jdk.graal.compiler.nodes.java.InstanceOfNode;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.StoreIndexedNode;
import jdk.vm.ci.code.Register;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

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

    record Result(byte[] bytes, String rejection) {
        private static final Result INELIGIBLE = new Result(null, null);
    }

    private static Result reject(String reason, Object detail) {
        if (EXPLAIN) {
            String key = detail == null ? reason : reason + "." + detail.getClass().getName();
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

    static Result compute(HostedMethod method, StructuredGraph graph, List<HostedMethod> callees) {
        if (!method.equals(graph.method()) || graph.isOSR() || graph.isSubstitution() || graph.getSpeculationLog() != null ||
                        graph.getAssumptions() != null || graph.getCallerContext() != null || method.compilationInfo.specializedArguments != null) {
            return reject("graph-context", null);
        }
        List<HostedType> typeChecks = null;
        for (Node node : graph.getNodes()) {
            if (!SUPPORTED_NODES.get(node.getClass()) || node instanceof StoreIndexedNode store && store.elementKind() == JavaKind.Object) {
                return reject("node", node);
            }
            if (node instanceof InstanceOfNode test) {
                // Exact checks and profile hints compare heap hub constants. Open-world
                // interfaces require additional hashing/itable and array-marker assumptions.
                var checked = test.type();
                if (test.profile() != null || checked == null || checked.isExact() || !(checked.getType() instanceof HostedType type) ||
                                !SubstrateOptions.useClosedTypeWorldHubLayout() && type.getTypeIDDepth() < 0) {
                    return reject("type-test", null);
                }
                if (typeChecks == null) {
                    typeChecks = new ArrayList<>();
                }
                typeChecks.add(type);
            }
            if (node instanceof Invoke invoke) {
                // Trivial inlining has already happened. If the high tier could still inline a
                // callee, the caller's graph does not cover the inputs that produced its body.
                if (!(invoke.callTarget() instanceof MethodCallTargetNode call) || !call.invokeKind().isDirect() ||
                                !(call.targetMethod() instanceof HostedMethod target) || target.forceIndirectCall()) {
                    return reject("indirect-call", null);
                }
                if (callees == null && invoke.useForInlining() && target.canBeInlined() && (SubstrateOptions.AOTPriorityInline.getValue() || RuntimeCompilation.isEnabled())) {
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
        return digest(method, graph.getGraphState(), encoded, typeChecks, callees);
    }

    /*
     * Keep this a positive list. In particular, allocation, dynamic type tests, array store
     * checks, raw accesses, indirect dispatch and custom feature nodes can embed
     * image-specific data that is absent from an encoded graph.
     */
    private static final ClassValue<Boolean> SUPPORTED_NODES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return supportedNode(type);
        }
    };

    private static boolean supportedNode(Class<?> node) {
        if (node == SubstrateMethodCallTargetNode.class || node == LoweredDeadEndNode.class || node == ReadReservedRegisterFloatingNode.class ||
                        node == LoadVMThreadLocalNode.class || node == StoreVMThreadLocalNode.class) {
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
                                "LoopBeginNode", "LoopEndNode", "LoopExitNode", "PiNode", "PiArrayNode", "ValuePhiNode", "ValueProxyNode",
                                "GuardPhiNode", "GuardProxyNode", "InvokeNode", "InvokeWithExceptionNode", "UnwindNode", "SafepointNode", "PauseNode", "DeadEndNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.calc" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "AbsNode", "AddNode", "AndNode", "ConditionalNode", "CopySignNode", "FloatConvertNode", "FloatDivNode", "FloatEqualsNode", "FloatLessThanNode",
                                "IntegerBelowNode", "IntegerEqualsNode", "IntegerLessThanNode", "IntegerTestNode", "IsNullNode", "LeftShiftNode", "MaxNode", "MinNode", "MulNode",
                                "NarrowNode", "NegateNode", "NotNode", "ObjectEqualsNode", "OrNode", "ReinterpretNode", "RightShiftNode", "SignExtendNode", "SubNode",
                                "UnsignedRightShiftNode", "XorNode", "ZeroExtendNode", "UnsignedMinNode", "UnsignedMaxNode", "IntegerMulHighNode", "RoundFloatToIntegerNode",
                                "SignedDivNode", "UnsignedDivNode", "SignedRemNode", "UnsignedRemNode", "SignedFloatingIntegerDivNode", "SignedFloatingIntegerRemNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.java" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "ArrayLengthNode", "LoadIndexedNode", "StoreIndexedNode", "LoadFieldNode", "StoreFieldNode", "MethodCallTargetNode", "ExceptionObjectNode", "InstanceOfNode" -> true;
                default -> false;
            };
            case "jdk.graal.compiler.nodes.extended" -> switch (ClassUtil.getUnqualifiedName(node)) {
                case "BytecodeExceptionNode", "IntegerSwitchNode", "ValueAnchorNode", "FixedValueAnchorNode", "StateSplitProxyNode", "MembarNode" -> true;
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

    private static Result digest(HostedMethod method, GraphState state, EncodedGraph graph, List<HostedType> typeChecks, List<HostedMethod> callees) {
        if (graph.getAssumptions() != null || graph.hasUnsafeAccess()) {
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
            if (!writeObject(out, method) || !writeObject(out, state.getFutureRequiredStages()) || !writeObject(out, state.getStageFlags())) {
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
                    if (!(inlined instanceof HostedMethod target) || !writeMethod(out, target)) {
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
                if (!writeObject(out, value)) {
                    return reject("binding", value);
                }
            }
            if (typeChecks != null) {
                writeTypeChecks(out, typeChecks);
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
    private static void writeTypeChecks(DataOutputStream out, List<HostedType> checks) throws IOException {
        boolean closed = SubstrateOptions.useClosedTypeWorldHubLayout();
        out.writeBoolean(closed);
        out.writeInt(checks.size());
        if (closed) {
            // TypeSnippets.InstanceOfLowering
            out.writeInt(KnownOffsets.singleton().getTypeIDSlotsOffset());
            for (var type : checks) {
                out.writeUTF(JVMCIReflectionUtil.getTypeDescriptor(type));
                out.writeShort(type.getTypeCheckStart());
                out.writeShort(type.getTypeCheckRange());
                out.writeShort(type.getTypeCheckSlot());
            }
        } else {
            // OpenTypeWorldSnippets.classTypeCheck
            var offsets = DynamicHubOffsets.singleton();
            out.writeInt(offsets.getNumClassTypesOffset());
            out.writeInt(offsets.getOpenTypeWorldTypeCheckSlotsOffset());
            for (var type : checks) {
                out.writeUTF(JVMCIReflectionUtil.getTypeDescriptor(type));
                out.writeInt(type.getTypeID());
                out.writeInt(type.getTypeIDDepth());
                out.writeLong(ObjectLayoutCompilerSupport.getArrayElementOffset(ObjectLayout.singleton(), JavaKind.Int, type.getTypeIDDepth()));
            }
        }
    }

    private static boolean writeMethod(DataOutputStream out, HostedMethod method) throws IOException {
        if (!method.isOriginalMethod() || method.isEntryPoint() || method.canDeoptimize() || method.forceIndirectCall() ||
                        method.getCallingConventionKind() != SubstrateCallingConventionKind.Java || method.isBytecodeHandlerStub() || method.getDeoptStubType() != DeoptStub.StubType.NoDeoptStub ||
                        !writeType(out, method.getDeclaringClass())) {
            return false;
        }
        out.writeUTF(method.getName());
        out.writeUTF(method.getSignature().toMethodDescriptor());
        out.writeInt(method.getModifiers());
        // The stack-overflow slow path chooses a cached exception when any transitive caller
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

    private static boolean writeType(DataOutputStream out, HostedType type) throws IOException {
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

    private static boolean writeField(DataOutputStream out, HostedField field) throws IOException {
        if (field.isStatic() || !field.hasLocation() || !writeType(out, field.getDeclaringClass()) || !writeName(out, field.getType())) {
            return false;
        }
        out.writeUTF(field.getName());
        out.writeUTF(field.getStorageKind().name());
        out.writeInt(field.getModifiers());
        out.writeInt(field.getLocation());
        out.writeBoolean(field.isRead());
        out.writeBoolean(field.isWritten());
        return true;
    }

    private static boolean writeObject(DataOutputStream out, Object value) throws IOException {
        if (value == null) {
            out.writeUTF("");
            return true;
        }
        Class<?> kind = value.getClass();
        out.writeUTF(kind.getName());
        if (value instanceof HostedType type) {
            return writeType(out, type);
        } else if (value instanceof HostedMethod method) {
            return writeMethod(out, method);
        } else if (value instanceof HostedField field) {
            return writeField(out, field);
        } else if (kind == FieldLocationIdentity.class || kind == SubstrateFieldLocationIdentity.class) {
            var location = (FieldLocationIdentity) value;
            out.writeBoolean(location.isImmutable());
            return location.getField() instanceof HostedField field && writeField(out, field);
        } else if (kind == ResolvedJavaMethodBytecode.class) {
            var code = (ResolvedJavaMethodBytecode) value;
            return code.getOrigin() == ResolvedJavaMethodBytecodeProvider.INSTANCE && code.getMethod() instanceof HostedMethod method && writeMethod(out, method);
        } else if (kind == NodeSourcePosition.class) {
            for (var frame = (NodeSourcePosition) value; frame != null; frame = frame.getCaller()) {
                out.writeBoolean(true);
                if (frame.getSourceLanguage() != null || !(frame.getMethod() instanceof HostedMethod method) || !writeMethod(out, method)) {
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
