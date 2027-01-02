/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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

import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;
import static jdk.graal.compiler.nodes.PiArrayNode.piArrayCastToSnippetReplaceeStamp;
import static jdk.graal.compiler.nodes.PiNode.piCastToSnippetReplaceeStamp;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.EXTREMELY_FAST_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.FAST_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.LIKELY_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;
import static jdk.graal.compiler.replacements.SnippetTemplate.DEFAULT_REPLACER;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.allocationprofile.AllocationSite;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.meta.SubstrateLoweringProvider;
import com.oracle.svm.core.graal.nodes.NewPodInstanceNode;
import com.oracle.svm.core.graal.nodes.NewStoredContinuationNode;
import com.oracle.svm.core.graal.nodes.SubstrateFieldLocationIdentity;
import com.oracle.svm.core.heap.PodBuildTimeSupport;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.metadata.MetadataTracer;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.SubstrateGCOptions.TLABPolicy;
import com.oracle.svm.guest.staging.core.allocationprofile.AllocationCounter;
import com.oracle.svm.guest.staging.core.graal.snippets.AllocationRuntimeCalls;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.hub.DynamicHubCompanion;
import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.jvmci.shared.meta.SharedType;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.api.replacements.Snippet;
import jdk.graal.compiler.api.replacements.Snippet.ConstantParameter;
import jdk.graal.compiler.api.replacements.Snippet.NonNullParameter;
import jdk.graal.compiler.api.replacements.Snippet.VarargsParameter;
import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.core.common.spi.MetaAccessExtensionProvider;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.Node.ConstantNodeParameter;
import jdk.graal.compiler.graph.Node.NodeIntrinsic;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.GraphState.StageFlag;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.PiNode;
import jdk.graal.compiler.nodes.SnippetAnchorNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnreachableNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;
import jdk.graal.compiler.nodes.extended.ForeignCallWithExceptionNode;
import jdk.graal.compiler.nodes.java.DynamicNewArrayNode;
import jdk.graal.compiler.nodes.java.DynamicNewArrayWithExceptionNode;
import jdk.graal.compiler.nodes.java.DynamicNewInstanceNode;
import jdk.graal.compiler.nodes.java.DynamicNewInstanceWithExceptionNode;
import jdk.graal.compiler.nodes.java.NewArrayNode;
import jdk.graal.compiler.nodes.java.NewArrayWithExceptionNode;
import jdk.graal.compiler.nodes.java.NewInstanceNode;
import jdk.graal.compiler.nodes.java.NewInstanceWithExceptionNode;
import jdk.graal.compiler.nodes.java.NewMultiArrayNode;
import jdk.graal.compiler.nodes.java.NewMultiArrayWithExceptionNode;
import jdk.graal.compiler.nodes.java.ValidateNewInstanceClassNode;
import jdk.graal.compiler.nodes.spi.LoweringTool;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.AllocationSnippets;
import jdk.graal.compiler.replacements.ReplacementsUtil;
import jdk.graal.compiler.replacements.SnippetTemplate;
import jdk.graal.compiler.replacements.SnippetTemplate.Arguments;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.graal.compiler.vector.replacements.LoweredDynamicNewObjectArrayNode;
import jdk.graal.compiler.vector.replacements.LoweredDynamicNewUnknownArrayNode;
import jdk.graal.compiler.vector.replacements.LoweredNewArrayNode;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaType;

// The runtime compiler retains its stateless snippet receiver in the application heap.
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
public class SubstrateAllocationSnippets extends AllocationSnippets<AllocationCounter> {
    public static final LocationIdentity TLAB_START_IDENTITY = NamedLocationIdentity.mutable("TLAB.start");
    public static final LocationIdentity TLAB_TOP_IDENTITY = NamedLocationIdentity.mutable("TLAB.top");
    public static final LocationIdentity TLAB_END_IDENTITY = NamedLocationIdentity.mutable("TLAB.end");
    public static final Object[] ALLOCATION_LOCATIONS = {TLAB_START_IDENTITY, TLAB_TOP_IDENTITY, TLAB_END_IDENTITY, IdentityHashCodeSupport.IDENTITY_HASHCODE_SALT_LOCATION,
                    ReflectionUtil.lookupField(AllocationCounter.class, "count"), ReflectionUtil.lookupField(AllocationCounter.class, "size")};
    public static final LocationIdentity[] GC_LOCATIONS = {TLAB_START_IDENTITY, TLAB_TOP_IDENTITY, TLAB_END_IDENTITY, IdentityHashCodeSupport.IDENTITY_HASHCODE_SALT_LOCATION};

    private static final SubstrateForeignCallDescriptor NEW_MULTI_ARRAY = SnippetRuntime.findForeignCall(AllocationRuntimeCalls.class, "newMultiArrayStub", NO_SIDE_EFFECT);
    private static final SubstrateForeignCallDescriptor TRACE_UNSAFE_ALLOCATION = SnippetRuntime.findForeignCall(AllocationRuntimeCalls.class, "traceUnsafeAllocation", NO_SIDE_EFFECT);
    private static final SubstrateForeignCallDescriptor SLOW_PATH_HUB_OR_UNSAFE_INSTANTIATE_ERROR = SnippetRuntime.findForeignCall(AllocationRuntimeCalls.class,
                    "slowPathHubOrUnsafeInstantiationError", NO_SIDE_EFFECT);
    private static final SubstrateForeignCallDescriptor ARRAY_HUB_ERROR = SnippetRuntime.findForeignCall(AllocationRuntimeCalls.class, "arrayHubErrorStub", NO_SIDE_EFFECT);
    private static final SubstrateForeignCallDescriptor[] UNCONDITIONAL_FOREIGN_CALLS = {NEW_MULTI_ARRAY, TRACE_UNSAFE_ALLOCATION, SLOW_PATH_HUB_OR_UNSAFE_INSTANTIATE_ERROR, ARRAY_HUB_ERROR};

    private static final SubstrateForeignCallDescriptor GET_OR_CREATE_ARRAY_HUB = SnippetRuntime.findForeignCall(AllocationRuntimeCalls.class, "getOrCreateArrayHub", NO_SIDE_EFFECT);

    @Platforms(Platform.HOSTED_ONLY.class)
    public static void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        foreignCalls.register(UNCONDITIONAL_FOREIGN_CALLS);
        if (RuntimeClassLoading.isSupported()) {
            foreignCalls.register(GET_OR_CREATE_ARRAY_HUB);
        }
    }

    @Snippet
    protected Object allocateInstance(@NonNullParameter DynamicHub hub,
                    @ConstantParameter long size,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter AllocationCounter allocationCounter,
                    @ConstantParameter boolean withException) {
        Object result = allocateInstanceImpl(encodeAsTLABObjectHeader(hub), Word.unsigned(size), useTLAB, fillContents, emitMemoryBarrier, true, allocationCounter, withException);
        return piCastToSnippetReplaceeStamp(result);
    }

    @Snippet
    protected Object allocateInstanceConstantHeader(long objectHeader,
                    @ConstantParameter long size,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter AllocationCounter allocationCounter,
                    @ConstantParameter boolean withException) {
        Object result = allocateInstanceImpl(Word.unsigned(objectHeader), Word.unsigned(size), useTLAB, fillContents, emitMemoryBarrier, true, allocationCounter, withException);
        return piCastToSnippetReplaceeStamp(result);
    }

    @Snippet
    public Object allocateArray(@NonNullParameter DynamicHub hub,
                    int length,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter int arrayBaseOffset,
                    @ConstantParameter int log2ElementSize,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter boolean maybeUnroll,
                    @ConstantParameter boolean supportsBulkZeroing,
                    @ConstantParameter boolean supportsOptimizedFilling,
                    @ConstantParameter AllocationCounter allocationCounter,
                    @ConstantParameter boolean withException) {
        Object result = allocateArrayImpl(encodeAsTLABObjectHeader(hub), length, useTLAB, arrayBaseOffset, log2ElementSize, fillContents,
                        afterArrayLengthOffset(), emitMemoryBarrier, maybeUnroll, supportsBulkZeroing, supportsOptimizedFilling, allocationCounter, withException);
        return piArrayCastToSnippetReplaceeStamp(result, length);
    }

    @Snippet
    public Object allocateArrayConstantHeader(long objectHeader,
                    int length,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter int arrayBaseOffset,
                    @ConstantParameter int log2ElementSize,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter boolean maybeUnroll,
                    @ConstantParameter boolean supportsBulkZeroing,
                    @ConstantParameter boolean supportsOptimizedFilling,
                    @ConstantParameter AllocationCounter allocationCounter,
                    @ConstantParameter boolean withException) {
        Object result = allocateArrayImpl(Word.unsigned(objectHeader), length, useTLAB, arrayBaseOffset, log2ElementSize, fillContents,
                        afterArrayLengthOffset(), emitMemoryBarrier, maybeUnroll, supportsBulkZeroing, supportsOptimizedFilling, allocationCounter, withException);
        return piArrayCastToSnippetReplaceeStamp(result, length);
    }

    @Snippet
    public Object allocateStoredContinuation(@NonNullParameter DynamicHub hub,
                    int length,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter int arrayBaseOffset,
                    @ConstantParameter int log2ElementSize,
                    @ConstantParameter long ipOffset,
                    @ConstantParameter long codeTethersOffset,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter AllocationCounter allocationCounter) {
        Word threadLocalData = getThreadLocalData();
        Word top = readTlabTop(threadLocalData);
        Word end = readTlabEnd(threadLocalData);
        ReplacementsUtil.dynamicAssert(end.subtract(top).belowOrEqual(Integer.MAX_VALUE), "TLAB is too large");

        // A negative array length will result in an array size larger than the largest possible
        // TLAB. Therefore, this case will always end up in the stub call.
        UnsignedWord allocationSize = arrayAllocationSize(length, arrayBaseOffset, log2ElementSize);
        Word newTop = top.add(allocationSize);

        Object result;
        if (useTLAB && probability(FAST_PATH_PROBABILITY, shouldAllocateInTLAB(allocationSize, true)) && probability(FAST_PATH_PROBABILITY, newTop.belowOrEqual(end))) {
            writeTlabTop(threadLocalData, newTop);
            emitPrefetchAllocate(newTop, true);
            result = formatStoredContinuation(encodeAsTLABObjectHeader(hub), allocationSize, length, top, emitMemoryBarrier, ipOffset, codeTethersOffset);
        } else {
            result = callSlowNewStoredContinuation(newStoredContinuationDescriptor(), encodeAsTLABObjectHeader(hub), length);
        }
        profileAllocation(allocationCounter, allocationSize);
        return piArrayCastToSnippetReplaceeStamp(verifyOop(result), length);
    }

    @Snippet
    public Object allocatePod(@NonNullParameter DynamicHub hub,
                    int arrayLength,
                    @ConstantParameter boolean useTLAB,
                    byte[] referenceMap,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter boolean maybeUnroll,
                    @ConstantParameter boolean supportsBulkZeroing,
                    @ConstantParameter boolean supportsOptimizedFilling,
                    @ConstantParameter AllocationCounter allocationCounter) {
        Word threadLocalData = getThreadLocalData();
        Word top = readTlabTop(threadLocalData);
        Word end = readTlabEnd(threadLocalData);
        ReplacementsUtil.dynamicAssert(end.subtract(top).belowOrEqual(Integer.MAX_VALUE), "TLAB is too large");

        // A negative array length will result in an array size larger than the largest possible
        // TLAB. Therefore, this case will always end up in the stub call.
        int arrayBaseOffset = LayoutEncoding.getArrayBaseOffsetAsInt(hub.getLayoutEncoding());
        UnsignedWord allocationSize = arrayAllocationSize(arrayLength, arrayBaseOffset, 0);
        Word newTop = top.add(allocationSize);

        Object result;
        if (useTLAB && probability(FAST_PATH_PROBABILITY, shouldAllocateInTLAB(allocationSize, true)) && probability(FAST_PATH_PROBABILITY, newTop.belowOrEqual(end))) {
            writeTlabTop(threadLocalData, newTop);
            emitPrefetchAllocate(newTop, true);
            result = formatPod(encodeAsTLABObjectHeader(hub), hub, allocationSize, arrayLength, referenceMap, top, AllocationSnippets.FillContent.WITH_ZEROES,
                            emitMemoryBarrier, maybeUnroll, supportsBulkZeroing, supportsOptimizedFilling);
        } else {
            result = callSlowNewPodInstance(newPodInstanceDescriptor(), encodeAsTLABObjectHeader(hub), arrayLength, referenceMap);
        }
        profileAllocation(allocationCounter, allocationSize);
        return piArrayCastToSnippetReplaceeStamp(verifyOop(result), arrayLength);
    }

    @Snippet
    public Object allocateInstanceDynamic(@NonNullParameter DynamicHub hub,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter AllocationCounter allocationCounter,
                    @ConstantParameter boolean withException) {
        // The hub was already verified by a ValidateNewInstanceClassNode.
        UnsignedWord size = LayoutEncoding.getPureInstanceAllocationSize(hub.getLayoutEncoding());
        Object result = allocateInstanceImpl(encodeAsTLABObjectHeader(hub), size, useTLAB, fillContents, emitMemoryBarrier, false, allocationCounter, withException);
        return piCastToSnippetReplaceeStamp(result);
    }

    @Snippet
    public Object allocateArrayDynamic(DynamicHub elementType,
                    int length,
                    @ConstantParameter boolean useTLAB,
                    @ConstantParameter FillContent fillContents,
                    @ConstantParameter boolean emitMemoryBarrier,
                    @ConstantParameter boolean supportsBulkZeroing,
                    @ConstantParameter boolean supportsOptimizedFilling,
                    @ConstantParameter boolean withException,
                    @ConstantParameter AllocationCounter allocationCounter) {
        DynamicHub checkedArrayHub = getCheckedArrayHub(elementType);

        int layoutEncoding = checkedArrayHub.getLayoutEncoding();
        int arrayBaseOffset = getArrayBaseOffset(layoutEncoding);
        int log2ElementSize = LayoutEncoding.getArrayIndexShift(layoutEncoding);

        Object result = allocateArrayImpl(encodeAsTLABObjectHeader(checkedArrayHub), length, useTLAB, arrayBaseOffset, log2ElementSize, fillContents,
                        arrayBaseOffset, emitMemoryBarrier, false, supportsBulkZeroing, supportsOptimizedFilling, allocationCounter, withException);

        return piArrayCastToSnippetReplaceeStamp(result, length);
    }

    @Snippet
    protected Object newmultiarray(DynamicHub hub, @ConstantParameter int rank, @ConstantParameter boolean withException, @VarargsParameter int[] dimensions) {
        return newMultiArrayImpl(Word.objectToUntrackedWord(hub), rank, withException, dimensions);
    }

    @Snippet
    private static DynamicHub validateNewInstanceClass(DynamicHub hub) {
        if (probability(EXTREMELY_FAST_PATH_PROBABILITY, hub != null)) {
            DynamicHub nonNullHub = (DynamicHub) PiNode.piCastNonNull(hub, SnippetAnchorNode.anchor());
            if (metadataTracingSupported()) {
                traceUnsafeAllocationStub(traceUnsafeAllocationDescriptor(), DynamicHub.toClass(nonNullHub));
            }
            if (probability(EXTREMELY_FAST_PATH_PROBABILITY, nonNullHub.canUnsafeInstantiateAsInstanceFastPath())) {
                return nonNullHub;
            }
        }
        DynamicHub slowPathStub = slowPathHubOrUnsafeInstantiationErrorStub(slowPathHubOrUnsafeInstantiationErrorDescriptor(), DynamicHub.toClass(hub));
        return (DynamicHub) PiNode.piCastNonNull(slowPathStub, SnippetAnchorNode.anchor());
    }

    /** Include the tracing stub only in images that can enable tracing at run time. */
    @Fold
    static boolean metadataTracingSupported() {
        return MetadataTracer.Options.MetadataTracingSupport.getValue();
    }

    @Fold
    static ForeignCallDescriptor traceUnsafeAllocationDescriptor() {
        return TRACE_UNSAFE_ALLOCATION;
    }

    @Fold
    static ForeignCallDescriptor slowPathHubOrUnsafeInstantiationErrorDescriptor() {
        return SLOW_PATH_HUB_OR_UNSAFE_INSTANTIATE_ERROR;
    }

    @NodeIntrinsic(value = ForeignCallWithExceptionNode.class)
    private static native DynamicHub traceUnsafeAllocationStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Class<?> hub);

    @NodeIntrinsic(value = ForeignCallWithExceptionNode.class)
    private static native DynamicHub slowPathHubOrUnsafeInstantiationErrorStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Class<?> hub);

    @Fold
    static boolean supportsRuntimeClassLoading() {
        return RuntimeClassLoading.isSupported();
    }

    private static DynamicHub getCheckedArrayHub(DynamicHub elementType) {
        if (probability(EXTREMELY_FAST_PATH_PROBABILITY, elementType != null) && probability(EXTREMELY_FAST_PATH_PROBABILITY, elementType != DynamicHub.fromClass(void.class))) {
            DynamicHub nonNullElementType = (DynamicHub) PiNode.piCastNonNull(elementType, SnippetAnchorNode.anchor());
            DynamicHub arrayHub = nonNullElementType.getArrayHub();
            if (probability(EXTREMELY_FAST_PATH_PROBABILITY, arrayHub != null)) {
                DynamicHub nonNullArrayHub = (DynamicHub) PiNode.piCastNonNull(arrayHub, SnippetAnchorNode.anchor());
                if (probability(EXTREMELY_FAST_PATH_PROBABILITY, nonNullArrayHub.isInstantiated())) {
                    return nonNullArrayHub;
                }
            } else if (supportsRuntimeClassLoading()) {
                arrayHub = callCreateArrayHubStub(getOrCreateArrayHubDescriptor(), DynamicHub.toClass(elementType));
                if (probability(EXTREMELY_FAST_PATH_PROBABILITY, arrayHub != null)) {
                    return (DynamicHub) PiNode.piCastNonNull(arrayHub, SnippetAnchorNode.anchor());
                }
            }
        }

        callArrayHubErrorStub(arrayHubErrorDescriptor(), DynamicHub.toClass(elementType));
        throw UnreachableNode.unreachable();
    }

    @Fold
    static ForeignCallDescriptor getOrCreateArrayHubDescriptor() {
        return GET_OR_CREATE_ARRAY_HUB;
    }

    @Fold
    static ForeignCallDescriptor arrayHubErrorDescriptor() {
        return ARRAY_HUB_ERROR;
    }

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native void callArrayHubErrorStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Class<?> elementType);

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native DynamicHub callCreateArrayHubStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Class<?> elementType);

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native Object callSlowNewPodInstance(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int length, byte[] referenceMap);

    public Object formatArray(Word hub, UnsignedWord allocationSize, int length, Word memory, FillContent fillContents, boolean emitMemoryBarrier, boolean maybeUnroll, boolean supportsBulkZeroing,
                    boolean supportsOptimizedFilling) {
        return formatArray(hub, allocationSize, length, memory, fillContents, emitMemoryBarrier, SubstrateAllocationSnippets.afterArrayLengthOffset(), maybeUnroll, supportsBulkZeroing,
                        supportsOptimizedFilling, null);
    }

    public Object formatStoredContinuation(Word objectHeader, UnsignedWord allocationSize, int arrayLength, Word memory, boolean emitMemoryBarrier, long ipOffset,
                    long codeTethersOffset) {
        Object result = formatArray(objectHeader, allocationSize, arrayLength, memory, FillContent.DO_NOT_FILL, false, false, false, false);
        memory.writeWord(Word.unsigned(ipOffset), Word.nullPointer(), initLocation());
        /* The GC walks this reference field even before ip is set, so it must be null (all zero bits). */
        if (ObjectLayout.singleton().getReferenceSize() == Integer.BYTES) {
            memory.writeInt(Word.unsigned(codeTethersOffset), 0, initLocation());
        } else {
            memory.writeLong(Word.unsigned(codeTethersOffset), 0L, initLocation());
        }
        emitMemoryBarrierIf(emitMemoryBarrier);
        return result;
    }

    public Object formatPod(Word objectHeader, DynamicHub hub, UnsignedWord allocationSize, int arrayLength, byte[] referenceMap, Word memory, FillContent fillContents, boolean emitMemoryBarrier,
                    boolean maybeUnroll, boolean supportsBulkZeroing, boolean supportsOptimizedFilling) {
        Object result = formatArray(objectHeader, allocationSize, arrayLength, memory, fillContents, false, maybeUnroll, supportsBulkZeroing, supportsOptimizedFilling);

        int fromOffset = byteArrayBaseOffset();
        int toOffset = LayoutEncoding.getArrayBaseOffsetAsInt(hub.getLayoutEncoding()) + arrayLength - referenceMap.length;
        for (int i = 0; probability(LIKELY_PROBABILITY, i < referenceMap.length); i++) {
            byte b = ObjectAccess.readByte(referenceMap, fromOffset + i, byteArrayIdentity());
            ObjectAccess.writeByte(result, toOffset + i, b, initLocation());
        }
        emitMemoryBarrierIf(emitMemoryBarrier);
        return result;
    }

    @Fold
    static LocationIdentity initLocation() {
        return LocationIdentity.init();
    }

    @Fold
    static int byteArrayBaseOffset() {
        return ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), JavaKind.Byte);
    }

    @Fold
    static LocationIdentity byteArrayIdentity() {
        return NamedLocationIdentity.getArrayLocation(JavaKind.Byte);
    }

    @Fold
    @Override
    protected final int getPrefetchStyle() {
        return SubstrateOptions.getAllocatePrefetchStyle();
    }

    @Fold
    @Override
    protected int getPrefetchLines(boolean isArray) {
        if (isArray) {
            return SubstrateOptions.AllocatePrefetchLines.getValue();
        } else {
            return SubstrateOptions.AllocateInstancePrefetchLines.getValue();
        }
    }

    @Fold
    @Override
    protected final int getPrefetchStepSize() {
        return SubstrateOptions.AllocatePrefetchStepSize.getValue();
    }

    @Fold
    @Override
    protected final int getPrefetchDistance() {
        return SubstrateOptions.AllocatePrefetchDistance.getValue();
    }

    @Override
    protected final int instanceHeaderSize() {
        return ObjectLayout.singleton().getFirstFieldOffset();
    }

    @Fold
    static int afterArrayLengthOffset() {
        return ObjectLayout.singleton().getArrayLengthOffset() + ObjectLayoutCompilerSupport.sizeInBytes(ObjectLayout.singleton(), JavaKind.Int);
    }

    @Override
    protected final void profileAllocation(AllocationCounter allocationCounter, UnsignedWord size) {
        if (allocationProfilingEnabled()) {
            allocationCounter.incrementCount();
            allocationCounter.incrementSize(size.rawValue());
        }
    }

    @Fold
    static boolean allocationProfilingEnabled() {
        return AllocationSite.Options.AllocationProfiling.getValue();
    }

    @Fold
    @Override
    protected int getMinimalBulkZeroingSize() {
        return GraalOptions.MinimalBulkZeroingSize.getValue(HostedOptionValues.singleton().get());
    }

    @Override
    protected final Object verifyOop(Object obj) {
        return obj;
    }

    @Override
    public final int arrayLengthOffset() {
        return ObjectLayout.singleton().getArrayLengthOffset();
    }

    @Override
    protected final int objectAlignment() {
        return ObjectLayout.singleton().getAlignment();
    }

    private static int getArrayBaseOffset(int layoutEncoding) {
        return (int) LayoutEncoding.getArrayBaseOffset(layoutEncoding).rawValue();
    }

    public static Word encodeAsTLABObjectHeader(DynamicHub hub) {
        return ObjectHeader.singleton().encodeAsTLABObjectHeader(hub);
    }

    @Override
    protected final Object callNewInstanceStub(Word objectHeader, boolean withException) {
        if (withException) {
            return callSlowNewInstanceWithException(newInstanceDescriptor(), objectHeader);
        }
        return callSlowNewInstance(newInstanceDescriptor(), objectHeader);
    }

    @Override
    protected final Object callNewArrayStub(Word objectHeader, int length, boolean withException) {
        if (withException) {
            return callSlowNewArrayWithException(newArrayDescriptor(), objectHeader, length);
        }
        return callSlowNewArray(newArrayDescriptor(), objectHeader, length);
    }

    @Override
    protected final Object callNewMultiArrayStub(Word objectHeader, int rank, Word dims, boolean withException) {
        if (withException) {
            return callNewMultiArrayWithException(newMultiArrayDescriptor(), objectHeader, rank, dims);
        }
        return callNewMultiArray(newMultiArrayDescriptor(), objectHeader, rank, dims);
    }

    @Fold
    static ForeignCallDescriptor newInstanceDescriptor() {
        return gcAllocationSupport().getNewInstanceStub();
    }

    @Fold
    static ForeignCallDescriptor newArrayDescriptor() {
        return gcAllocationSupport().getNewArrayStub();
    }

    @Fold
    static ForeignCallDescriptor newStoredContinuationDescriptor() {
        return gcAllocationSupport().getNewStoredContinuationStub();
    }

    @Fold
    static ForeignCallDescriptor newPodInstanceDescriptor() {
        return gcAllocationSupport().getNewPodInstanceStub();
    }

    @Fold
    static ForeignCallDescriptor newMultiArrayDescriptor() {
        return NEW_MULTI_ARRAY;
    }

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native Object callSlowNewInstance(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub);

    @NodeIntrinsic(value = ForeignCallWithExceptionNode.class)
    private static native Object callSlowNewInstanceWithException(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub);

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native Object callSlowNewArray(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int length);

    @NodeIntrinsic(value = ForeignCallWithExceptionNode.class)
    private static native Object callSlowNewArrayWithException(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int length);

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native Object callSlowNewStoredContinuation(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int length);

    @NodeIntrinsic(value = ForeignCallNode.class)
    private static native Object callNewMultiArray(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int rank, Word dimensions);

    @NodeIntrinsic(value = ForeignCallWithExceptionNode.class)
    private static native Object callNewMultiArrayWithException(@ConstantNodeParameter ForeignCallDescriptor descriptor, Word hub, int rank, Word dimensions);

    @Override
    public void initializeObjectHeader(Word memory, Word objectHeader, boolean isArrayLike) {
        ObjectHeader.singleton().initializeHeaderOfNewObjectInit(memory, objectHeader, isArrayLike);
    }

    @Override
    protected boolean shouldAllocateInTLAB(UnsignedWord size, boolean isArray) {
        return gcAllocationSupport().shouldAllocateInTLAB(size, isArray);
    }

    @Override
    public Word getThreadLocalData() {
        return gcAllocationSupport().getThreadLocalData();
    }

    @Override
    public Word readTlabTop(Word threadLocalData) {
        return threadLocalData.readWord(gcAllocationSupport().tlabTopOffset(), tlabTopIdentity());
    }

    @Override
    public Word readTlabEnd(Word threadLocalData) {
        return threadLocalData.readWord(gcAllocationSupport().tlabEndOffset(), tlabEndIdentity());
    }

    @Override
    public void writeTlabTop(Word threadLocalData, Word newTop) {
        threadLocalData.writeWord(gcAllocationSupport().tlabTopOffset(), newTop, tlabTopIdentity());
    }

    @Fold
    static LocationIdentity tlabTopIdentity() {
        return TLAB_TOP_IDENTITY;
    }

    @Fold
    static LocationIdentity tlabEndIdentity() {
        return TLAB_END_IDENTITY;
    }

    @Fold
    static GCAllocationSupport gcAllocationSupport() {
        return ImageSingletons.lookup(GCAllocationSupport.class);
    }

    /** The hosted compiler needs an image heap constant for a guest-owned allocation counter. */
    public interface AllocationCounterProvider {
        JavaConstant createAllocationCounter(String siteName, String className, String counterName);
    }

    public static class Templates extends SubstrateTemplates {
        private final SnippetInfo allocateInstance;
        private final SnippetInfo allocateInstanceConstantHeader;
        private final SnippetInfo allocateArray;
        private final SnippetInfo allocateArrayConstantHeader;
        private final SnippetInfo newmultiarray;

        private final SnippetInfo allocateArrayDynamic;
        private final SnippetInfo allocateInstanceDynamic;

        private final SnippetInfo validateNewInstanceClass;

        private final SnippetInfo allocateStoredContinuation;
        private final SnippetInfo allocatePod;

        @SuppressWarnings("this-escape")
        public Templates(OptionValues options, Providers providers) {
            super(options, providers);
            SubstrateAllocationSnippets receiver = ImageSingletons.lookup(SubstrateAllocationSnippets.class);

            allocateInstance = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateInstance",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);
            allocateInstanceConstantHeader = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateInstanceConstantHeader",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);
            allocateArray = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateArray",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);
            allocateArrayConstantHeader = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateArrayConstantHeader",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);
            allocateInstanceDynamic = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateInstanceDynamic",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);

            allocateArrayDynamic = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "allocateArrayDynamic",
                            null,
                            receiver,
                            getDynamicArrayAllocationLocations(providers));
            newmultiarray = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "newmultiarray",
                            null,
                            receiver,
                            ALLOCATION_LOCATIONS);
            validateNewInstanceClass = snippet(providers,
                            SubstrateAllocationSnippets.class,
                            "validateNewInstanceClass",
                            null,
                            ALLOCATION_LOCATIONS);

            SnippetInfo allocateStoredContinuationSnippet = null;
            if (ContinuationSupport.isSupported()) {
                allocateStoredContinuationSnippet = snippet(providers,
                                SubstrateAllocationSnippets.class,
                                "allocateStoredContinuation",
                                null,
                                receiver,
                                ALLOCATION_LOCATIONS);
            }
            allocateStoredContinuation = allocateStoredContinuationSnippet;

            SnippetInfo allocatePodSnippet = null;
            if (PodBuildTimeSupport.hasRuntimeSupport()) {
                Object[] podLocations = SubstrateAllocationSnippets.ALLOCATION_LOCATIONS;
                podLocations = Arrays.copyOf(podLocations, podLocations.length + 1);
                podLocations[podLocations.length - 1] = byteArrayIdentity();
                allocatePodSnippet = snippet(providers,
                                SubstrateAllocationSnippets.class,
                                "allocatePod",
                                null,
                                receiver,
                                podLocations);
            }
            allocatePod = allocatePodSnippet;
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        public static SnippetInfo[] getRuntimeSnippets(Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
            var lowering = (NewInstanceLowering) lowerings.get(NewInstanceNode.class);
            return lowering == null ? new SnippetInfo[0] : lowering.runtimeSnippets();
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        static void installGuestLowerings(RuntimeConfiguration config, SnippetInfo[] snippets) {
            var providers = config.getProviders();
            var lowerer = (SubstrateLoweringProvider) providers.getLowerer();
            new Templates(RuntimeOptionValues.singleton().get(), providers, snippets).registerLowering(lowerer.getLowerings());
        }

        /** Bind the builder's selected snippets by method name, including optional allocations. */
        @Platforms(Platform.HOSTED_ONLY.class)
        private Templates(OptionValues options, Providers providers, SnippetInfo[] snippets) {
            super(options, providers);
            Map<String, SnippetInfo> byName = new HashMap<>();
            for (SnippetInfo info : snippets) {
                String name = info.getMethod().getName();
                VMError.guarantee(byName.put(name, info) == null, "Duplicate allocation snippet %s", name);
            }
            allocateInstance = take(byName, "allocateInstance");
            allocateInstanceConstantHeader = take(byName, "allocateInstanceConstantHeader");
            allocateArray = take(byName, "allocateArray");
            allocateArrayConstantHeader = take(byName, "allocateArrayConstantHeader");
            allocateInstanceDynamic = take(byName, "allocateInstanceDynamic");
            allocateArrayDynamic = take(byName, "allocateArrayDynamic");
            newmultiarray = take(byName, "newmultiarray");
            validateNewInstanceClass = take(byName, "validateNewInstanceClass");
            allocateStoredContinuation = byName.remove("allocateStoredContinuation");
            allocatePod = byName.remove("allocatePod");
            VMError.guarantee(byName.isEmpty(), "Unexpected allocation snippets %s", byName.keySet());
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        private static SnippetInfo take(Map<String, SnippetInfo> snippets, String name) {
            SnippetInfo info = snippets.remove(name);
            VMError.guarantee(info != null, "Missing allocation snippet %s", name);
            return info;
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        private static Object[] getDynamicArrayAllocationLocations(Providers providers) {
            if (!RuntimeClassLoading.isSupported()) {
                return ALLOCATION_LOCATIONS;
            }
            /*
             * Since crema can allocate array types at runtime, the DynamicHubCompanion.arrayHub
             * location is not immutable. It instead needs to be considered "private" for this
             * snippet. This is OK because any code that sees arrayHub being null will call
             * createArrayHub and use its return value.
             */
            ResolvedJavaType dynamicHubCompanionType = providers.getMetaAccess().lookupJavaType(DynamicHubCompanion.class);
            ResolvedJavaField arrayHubField = JVMCIReflectionUtil.getUniqueDeclaredField(dynamicHubCompanionType, "arrayHub");
            LocationIdentity arrayHubIdentity = new SubstrateFieldLocationIdentity(arrayHubField, false);

            Object[] dynamicArrayAllocationLocations = Arrays.copyOf(ALLOCATION_LOCATIONS, ALLOCATION_LOCATIONS.length + 1);
            dynamicArrayAllocationLocations[ALLOCATION_LOCATIONS.length] = arrayHubIdentity;
            return dynamicArrayAllocationLocations;
        }

        public void registerLowering(Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
            lowerings.put(NewInstanceNode.class, new NewInstanceLowering());
            lowerings.put(NewInstanceWithExceptionNode.class, new NewInstanceLowering());

            NewArrayLowering newArrayLowering = new NewArrayLowering();
            lowerings.put(NewArrayNode.class, newArrayLowering);
            lowerings.put(NewArrayWithExceptionNode.class, newArrayLowering);
            lowerings.put(LoweredNewArrayNode.class, newArrayLowering);

            lowerings.put(DynamicNewInstanceNode.class, new DynamicNewInstanceLowering());
            lowerings.put(DynamicNewInstanceWithExceptionNode.class, new DynamicNewInstanceWithExceptionLowering());

            DynamicNewArrayLowering dynamicNewArrayLowering = new DynamicNewArrayLowering();
            lowerings.put(DynamicNewArrayNode.class, dynamicNewArrayLowering);
            lowerings.put(LoweredDynamicNewObjectArrayNode.class, dynamicNewArrayLowering);
            lowerings.put(LoweredDynamicNewUnknownArrayNode.class, dynamicNewArrayLowering);
            lowerings.put(DynamicNewArrayWithExceptionNode.class, new DynamicNewArrayWithExceptionLowering());

            lowerings.put(NewMultiArrayNode.class, new NewMultiArrayLowering());
            lowerings.put(NewMultiArrayWithExceptionNode.class, new NewMultiArrayWithExceptionLowering());

            lowerings.put(ValidateNewInstanceClassNode.class, new ValidateNewInstanceClassLowering());

            if (allocateStoredContinuation != null) {
                lowerings.put(NewStoredContinuationNode.class, new NewStoredContinuationLowering());
            }
            if (allocatePod != null) {
                lowerings.put(NewPodInstanceNode.class, new NewPodInstanceLowering());
            }
        }

        /**
         * Only the counter itself is read or written by the generated code. Bind a constant null
         * when profiling is disabled so all sites can reuse the same specialized template.
         */
        private JavaConstant getAllocationCounter(ValueNode node, ResolvedJavaType type) {
            if (!AllocationSite.Options.AllocationProfiling.getValue()) {
                return JavaConstant.NULL_POINTER;
            }
            String siteName = "[others]";
            if (node.getNodeSourcePosition() != null) {
                siteName = node.getNodeSourcePosition().getMethod().asStackTraceElement(node.getNodeSourcePosition().getBCI()).toString();
            }
            String className = "[dynamic]";
            if (type != null) {
                className = type.toJavaName(true);
            }

            String counterName = node.graph().name;
            if (counterName == null) {
                counterName = node.graph().method().format("%H.%n(%p)");
            }
            if (snippetReflection instanceof AllocationCounterProvider provider) {
                return provider.createAllocationCounter(siteName, className, counterName);
            }
            return snippetReflection.forObject(AllocationSite.createCounter(siteName, className, counterName));
        }

        public static boolean shouldUseTLAB(StructuredGraph graph) {
            Boolean useTLAB = SubstrateGCOptions.UseTLAB.getValue();
            if (!useTLAB) {
                /* Never use a TLAB. */
                return false;
            }

            TLABPolicy policy = SubstrateGCOptions.TLABUsagePolicy.getValue();
            if (policy == TLABPolicy.Always) {
                return true;
            }

            /*
             * Use a TLAB by default, except when we optimize for code size or when we do an image
             * build for a non-native platform.
             */
            assert policy == TLABPolicy.Auto;
            return !GraalOptions.ReduceCodeSize.getValue(graph.getOptions());
        }

        public static boolean canUseOptimizedFilling(StructuredGraph graph, LoweringTool tool) {
            /* Economy graphs fix reads in the high tier and have no vector lowering phase. */
            return graph.isBeforeStage(StageFlag.FIXED_READS) && tool.getLowerer().supportsOptimizedFilling(graph.getOptions());
        }

        private final class NewInstanceLowering implements NodeLoweringProvider<FixedNode> {
            @Platforms(Platform.HOSTED_ONLY.class)
            private SnippetInfo[] runtimeSnippets() {
                return new SnippetInfo[]{allocateInstance, allocateInstanceConstantHeader, allocateArray, allocateArrayConstantHeader, allocateInstanceDynamic,
                                allocateArrayDynamic, newmultiarray, validateNewInstanceClass, allocateStoredContinuation, allocatePod};
            }

            @Override
            public void lower(FixedNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                SharedType type;
                boolean fillContents;
                boolean emitMemoryBarrier;
                boolean withException;
                if (node instanceof NewInstanceNode n) {
                    type = (SharedType) n.instanceClass();
                    fillContents = n.fillContents();
                    emitMemoryBarrier = n.emitMemoryBarrier();
                    withException = false;
                } else if (node instanceof NewInstanceWithExceptionNode n) {
                    type = (SharedType) n.instanceClass();
                    fillContents = n.fillContents();
                    emitMemoryBarrier = n.emitMemoryBarrier();
                    withException = true;
                } else {
                    throw VMError.shouldNotReachHereUnexpectedInput(node);
                }

                ensureMarkedAsInstantiated(type);
                JavaConstant hub = tool.getConstantReflection().asJavaClass(type);
                long size = LayoutEncoding.getPureInstanceAllocationSize(type.getLayoutEncoding()).rawValue();
                Arguments args;

                ValueNode objectHeaderConstant = snippetReflection.forTLABObjectHeader(hub, graph);
                if (objectHeaderConstant != null) {
                    args = new Arguments(allocateInstanceConstantHeader, graph, tool.getLoweringStage());
                    args.add("objectHeader", objectHeaderConstant);
                } else {
                    ConstantNode hubConstant = ConstantNode.forConstant(hub, tool.getMetaAccess(), graph);
                    args = new Arguments(allocateInstance, graph, tool.getLoweringStage());
                    args.add("hub", hubConstant);
                }

                args.add("size", size);
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("fillContents", FillContent.fromBoolean(fillContents));
                args.add("emitMemoryBarrier", emitMemoryBarrier);
                args.add("allocationCounter", getAllocationCounter(node, type));
                args.add("withException", withException);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, DEFAULT_REPLACER, args);
            }
        }

        private final class NewStoredContinuationLowering implements NodeLoweringProvider<NewStoredContinuationNode> {
            @Override
            public void lower(NewStoredContinuationNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                SharedType instanceClass = (SharedType) node.instanceClass();
                ValueNode length = node.length();
                JavaConstant hub = tool.getConstantReflection().asJavaClass(instanceClass);
                int layoutEncoding = instanceClass.getLayoutEncoding();
                int arrayBaseOffset = LayoutEncoding.getArrayBaseOffsetAsInt(layoutEncoding);
                int log2ElementSize = LayoutEncoding.getArrayIndexShift(layoutEncoding);

                ConstantNode hubConstant = ConstantNode.forConstant(hub, tool.getMetaAccess(), graph);

                Arguments args = new Arguments(allocateStoredContinuation, graph, tool.getLoweringStage());
                args.add("hub", hubConstant);
                args.add("length", length.isAlive() ? length : graph.addOrUniqueWithInputs(length));
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("arrayBaseOffset", arrayBaseOffset);
                args.add("log2ElementSize", log2ElementSize);
                args.add("ipOffset", ContinuationSupport.singleton().getIPOffset());
                args.add("codeTethersOffset", ContinuationSupport.singleton().getCodeTethersOffset());
                args.add("emitMemoryBarrier", node.emitMemoryBarrier());
                args.add("allocationCounter", getAllocationCounter(node, instanceClass));

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class NewArrayLowering implements NodeLoweringProvider<FixedNode> {
            @Override
            public void lower(FixedNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                ValueNode length;
                SharedType type;
                boolean fillContents;
                boolean emitMemoryBarrier;
                boolean withException;
                if (node instanceof NewArrayNode n) {
                    length = n.length();
                    type = (SharedType) n.elementType().getArrayClass();
                    fillContents = n.fillContents();
                    emitMemoryBarrier = n.emitMemoryBarrier();
                    withException = false;
                } else if (node instanceof NewArrayWithExceptionNode n) {
                    length = n.length();
                    type = (SharedType) n.elementType().getArrayClass();
                    fillContents = n.fillContents();
                    emitMemoryBarrier = n.emitMemoryBarrier();
                    withException = true;
                } else {
                    throw VMError.shouldNotReachHereUnexpectedInput(node);
                }

                ensureMarkedAsInstantiated(type);
                JavaConstant hub = tool.getConstantReflection().asJavaClass(type);
                int layoutEncoding = type.getLayoutEncoding();
                int arrayBaseOffset = getArrayBaseOffset(layoutEncoding);
                int log2ElementSize = LayoutEncoding.getArrayIndexShift(layoutEncoding);
                Arguments args;

                ValueNode objectHeaderConstant = snippetReflection.forTLABObjectHeader(hub, graph);
                if (objectHeaderConstant != null) {
                    args = new Arguments(allocateArrayConstantHeader, graph, tool.getLoweringStage());
                    args.add("objectHeader", objectHeaderConstant);
                } else {
                    ConstantNode hubConstant = ConstantNode.forConstant(hub, tool.getMetaAccess(), graph);
                    args = new Arguments(allocateArray, graph, tool.getLoweringStage());
                    args.add("hub", hubConstant);
                }

                args.add("length", length.isAlive() ? length : graph.addOrUniqueWithInputs(length));
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("arrayBaseOffset", arrayBaseOffset);
                args.add("log2ElementSize", log2ElementSize);
                args.add("fillContents", FillContent.fromBoolean(fillContents));
                args.add("emitMemoryBarrier", emitMemoryBarrier);
                args.add("maybeUnroll", length.isConstant());
                args.add("supportsBulkZeroing", tool.getLowerer().supportsBulkZeroingOfEden());
                args.add("supportsOptimizedFilling", canUseOptimizedFilling(graph, tool));
                args.add("allocationCounter", getAllocationCounter(node, type));
                args.add("withException", withException);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class NewMultiArrayLowering implements NodeLoweringProvider<NewMultiArrayNode> {
            @Override
            public void lower(NewMultiArrayNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                int rank = node.dimensionCount();
                ValueNode[] dims = new ValueNode[rank];
                for (int i = 0; i < node.dimensionCount(); i++) {
                    dims[i] = node.dimension(i);
                }

                SharedType type = (SharedType) node.type();
                ConstantNode hubConstant = ConstantNode.forConstant(tool.getConstantReflection().asJavaClass(type), tool.getMetaAccess(), graph);

                Arguments args = new Arguments(newmultiarray, graph, tool.getLoweringStage());
                args.add("hub", hubConstant);
                args.add("rank", rank);
                args.add("withException", false);
                args.addVarargs("dimensions", int.class, StampFactory.forKind(JavaKind.Int), dims);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class NewMultiArrayWithExceptionLowering implements NodeLoweringProvider<NewMultiArrayWithExceptionNode> {
            @Override
            public void lower(NewMultiArrayWithExceptionNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                int rank = node.dimensionCount();
                ValueNode[] dims = new ValueNode[rank];
                for (int i = 0; i < node.dimensionCount(); i++) {
                    dims[i] = node.dimension(i);
                }

                SharedType type = (SharedType) node.type();
                ConstantNode hubConstant = ConstantNode.forConstant(tool.getConstantReflection().asJavaClass(type), tool.getMetaAccess(), graph);

                Arguments args = new Arguments(newmultiarray, graph, tool.getLoweringStage());
                args.add("hub", hubConstant);
                args.add("rank", rank);
                args.add("withException", true);
                args.addVarargs("dimensions", int.class, StampFactory.forKind(JavaKind.Int), dims);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class DynamicNewInstanceLowering implements NodeLoweringProvider<DynamicNewInstanceNode> {
            @Override
            public void lower(DynamicNewInstanceNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                Arguments args = new Arguments(allocateInstanceDynamic, graph, tool.getLoweringStage());
                args.add("hub", node.getInstanceType());
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("fillContents", FillContent.fromBoolean(node.fillContents()));
                args.add("emitMemoryBarrier", node.emitMemoryBarrier());
                args.add("allocationCounter", getAllocationCounter(node, null));
                args.add("withException", false);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class DynamicNewInstanceWithExceptionLowering implements NodeLoweringProvider<DynamicNewInstanceWithExceptionNode> {
            @Override
            public void lower(DynamicNewInstanceWithExceptionNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                Arguments args = new Arguments(allocateInstanceDynamic, graph, tool.getLoweringStage());
                args.add("hub", node.getInstanceType());
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("fillContents", FillContent.fromBoolean(node.fillContents()));
                args.add("emitMemoryBarrier", true/* barriers */);
                args.add("allocationCounter", getAllocationCounter(node, null));
                args.add("withException", true);

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class DynamicNewArrayLowering implements NodeLoweringProvider<DynamicNewArrayNode> {
            @Override
            public void lower(DynamicNewArrayNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                Arguments args = new Arguments(allocateArrayDynamic, graph, tool.getLoweringStage());
                args.add("elementType", node.getElementType());
                args.add("length", node.length());
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("fillContents", FillContent.fromBoolean(node.fillContents()));
                args.add("emitMemoryBarrier", node.emitMemoryBarrier());
                args.add("supportsBulkZeroing", tool.getLowerer().supportsBulkZeroingOfEden());
                args.add("supportsOptimizedFilling", canUseOptimizedFilling(graph, tool));
                args.add("withException", false);
                args.add("allocationCounter", getAllocationCounter(node, null));

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class DynamicNewArrayWithExceptionLowering implements NodeLoweringProvider<DynamicNewArrayWithExceptionNode> {
            @Override
            public void lower(DynamicNewArrayWithExceptionNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                Arguments args = new Arguments(allocateArrayDynamic, graph, tool.getLoweringStage());
                args.add("elementType", node.getElementType());
                args.add("length", node.length());
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("fillContents", FillContent.fromBoolean(node.fillContents()));
                args.add("emitMemoryBarrier", true/* barriers */);
                args.add("supportsBulkZeroing", tool.getLowerer().supportsBulkZeroingOfEden());
                args.add("supportsOptimizedFilling", canUseOptimizedFilling(graph, tool));
                args.add("withException", true);
                args.add("allocationCounter", getAllocationCounter(node, null));

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class ValidateNewInstanceClassLowering implements NodeLoweringProvider<ValidateNewInstanceClassNode> {
            @Override
            public void lower(ValidateNewInstanceClassNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();

                Arguments args = new Arguments(validateNewInstanceClass, graph, tool.getLoweringStage());
                args.add("hub", node.getInstanceType());

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }

        private final class NewPodInstanceLowering implements NodeLoweringProvider<NewPodInstanceNode> {
            @Override
            public void lower(NewPodInstanceNode node, LoweringTool tool) {
                StructuredGraph graph = node.graph();
                if (graph.getGuardsStage().areFrameStatesAtSideEffects()) {
                    return;
                }

                assert node.getKnownInstanceType() == null || (node.getHub().isConstant() &&
                                tool.getConstantReflection().asJavaType(node.getHub().asConstant()).equals(node.getKnownInstanceType()));
                assert node.fillContents() : "fillContents must be true for hybrid allocations";

                Arguments args = new Arguments(allocatePod, graph, tool.getLoweringStage());
                args.add("hub", node.getHub());
                args.add("arrayLength", node.getArrayLength());
                args.add("useTLAB", shouldUseTLAB(graph));
                args.add("referenceMap", node.getReferenceMap());
                args.add("emitMemoryBarrier", node.emitMemoryBarrier());
                args.add("maybeUnroll", node.getArrayLength().isConstant());
                args.add("supportsBulkZeroing", tool.getLowerer().supportsBulkZeroingOfEden());
                args.add("supportsOptimizedFilling", canUseOptimizedFilling(graph, tool));
                args.add("allocationCounter", getAllocationCounter(node, node.getKnownInstanceType()));

                template(tool, node, args).instantiate(tool.getMetaAccess(), node, SnippetTemplate.DEFAULT_REPLACER, args);
            }
        }
    }

    /**
     * Verify that we do not need to check at run time if a type coming from a
     * {@link NewInstanceNode} or {@link NewArrayNode} is instantiated. All allocations with a
     * constant type before static analysis result in the type being marked as instantiated.
     * {@link DynamicNewInstanceNode} and {@link DynamicNewArrayNode} whose type gets folded to a
     * constant late during compilation remain a dynamic allocation because
     * {@link MetaAccessExtensionProvider#canConstantFoldDynamicAllocation} returns false.
     */
    private static void ensureMarkedAsInstantiated(SharedType type) {
        if (!type.isInstantiated()) {
            throw VMError.shouldNotReachHere("Cannot allocate type that is not marked as instantiated: " + type.toJavaName());
        }
    }
}
