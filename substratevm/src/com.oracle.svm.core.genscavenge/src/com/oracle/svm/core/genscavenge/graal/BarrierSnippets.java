/*
 * Copyright (c) 2014, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.genscavenge.graal;

import static jdk.graal.compiler.core.common.spi.ForeignCallDescriptor.CallSideEffect.NO_SIDE_EFFECT;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.FREQUENT_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.NOT_FREQUENT_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.NOT_LIKELY_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.SLOW_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;
import static jdk.graal.compiler.nodes.memory.address.AddressNode.Address;

import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.genscavenge.SerialGCOptions;
import com.oracle.svm.core.genscavenge.remset.CardTableBarrier;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.meta.SubstrateLoweringProvider;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.graal.snippets.SubstrateTemplates;
import com.oracle.svm.core.snippets.SnippetRuntime;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.core.genscavenge.GenScavengeObjectHeader;
import com.oracle.svm.guest.staging.core.genscavenge.graal.GenScavengeRuntimeCalls;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.heap.StoredContinuation;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.api.replacements.Snippet;
import jdk.graal.compiler.api.replacements.Snippet.ConstantParameter;
import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.Node.ConstantNodeParameter;
import jdk.graal.compiler.graph.Node.NodeIntrinsic;
import jdk.graal.compiler.nodes.BreakpointNode;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.extended.FixedValueAnchorNode;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;
import jdk.graal.compiler.nodes.gc.SerialArrayRangeWriteBarrierNode;
import jdk.graal.compiler.nodes.gc.SerialWriteBarrierNode;
import jdk.graal.compiler.nodes.gc.WriteBarrierNode;
import jdk.graal.compiler.nodes.memory.address.OffsetAddressNode;
import jdk.graal.compiler.nodes.spi.LoweringTool;
import jdk.graal.compiler.nodes.type.StampTool;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.replacements.SnippetTemplate;
import jdk.graal.compiler.replacements.SnippetTemplate.Arguments;
import jdk.graal.compiler.replacements.SnippetTemplate.SnippetInfo;
import jdk.graal.compiler.replacements.Snippets;
import jdk.graal.compiler.replacements.gc.WriteBarrierSnippets;
import jdk.graal.compiler.word.WordCastNode;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Instances and hybrid objects like pods (in contrast to arrays) are always in aligned chunks,
 * except for {@link StoredContinuation} objects, but these are immutable and do not need barriers.
 *
 * Imprecise card marking means that the card corresponding to the object start is dirtied. This is
 * used for all objects in aligned chunks.
 *
 * Precise card marking means that the card corresponding to the actual write address is dirtied.
 * This is only used for object arrays in unaligned chunks.
 */
public class BarrierSnippets extends SubstrateTemplates implements Snippets {
    /** A LocationIdentity to distinguish card locations from other locations. */
    public static final LocationIdentity CARD_REMEMBERED_SET_LOCATION = NamedLocationIdentity.mutable("CardRememberedSet");

    private static final SnippetRuntime.SubstrateForeignCallDescriptor POST_WRITE_BARRIER = SnippetRuntime.findForeignCall(GenScavengeRuntimeCalls.class, "postWriteBarrierStub",
                    NO_SIDE_EFFECT, CARD_REMEMBERED_SET_LOCATION);
    private static final SnippetRuntime.SubstrateForeignCallDescriptor ARRAY_RANGE_POST_WRITE_BARRIER = SnippetRuntime.findForeignCall(GenScavengeRuntimeCalls.class, "arrayRangePostWriteBarrierStub",
                    NO_SIDE_EFFECT, CARD_REMEMBERED_SET_LOCATION);

    private final SnippetInfo postWriteBarrierSnippet;
    private final SnippetInfo arrayRangePostWriteBarrierSnippet;

    @SuppressWarnings("this-escape")
    public BarrierSnippets(OptionValues options, Providers providers) {
        super(options, providers);

        this.postWriteBarrierSnippet = snippet(providers, BarrierSnippets.class, "postWriteBarrierSnippet", CARD_REMEMBERED_SET_LOCATION);
        this.arrayRangePostWriteBarrierSnippet = snippet(providers, BarrierSnippets.class, "arrayRangePostWriteBarrierSnippet", CARD_REMEMBERED_SET_LOCATION);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private BarrierSnippets(Providers providers, SnippetInfo postWrite, SnippetInfo arrayRangePostWrite) {
        super(RuntimeOptionValues.singleton().get(), providers);
        postWriteBarrierSnippet = postWrite;
        arrayRangePostWriteBarrierSnippet = arrayRangePostWrite;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static SnippetInfo[] getRuntimeSnippets(Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        var postWrite = (PostWriteBarrierLowering) lowerings.get(SerialWriteBarrierNode.class);
        return postWrite == null ? new SnippetInfo[0] : postWrite.runtimeSnippets();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    static void registerGuestLowerings(RuntimeConfiguration config, ResolvedJavaType storedContinuationType, SnippetInfo postWrite, SnippetInfo arrayRangePostWrite) {
        var providers = config.getProviders();
        var lowerer = (SubstrateLoweringProvider) providers.getLowerer();
        new BarrierSnippets(providers, postWrite, arrayRangePostWrite).registerLowerings(storedContinuationType, lowerer.getLowerings());
    }

    public void registerLowerings(MetaAccessProvider metaAccess, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        registerLowerings(metaAccess.lookupJavaType(StoredContinuation.class), lowerings);
    }

    private void registerLowerings(ResolvedJavaType storedContinuationType, Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings) {
        lowerings.put(SerialWriteBarrierNode.class, new PostWriteBarrierLowering(storedContinuationType));
        lowerings.put(SerialArrayRangeWriteBarrierNode.class, new ArrayRangePostWriteBarrierLowering(storedContinuationType));
    }

    public static void registerForeignCalls(SubstrateForeignCallsProvider provider) {
        provider.register(POST_WRITE_BARRIER);
        provider.register(ARRAY_RANGE_POST_WRITE_BARRIER);
    }

    @Fold
    static ForeignCallDescriptor postWriteBarrierDescriptor() {
        return POST_WRITE_BARRIER;
    }

    @Fold
    static ForeignCallDescriptor arrayRangePostWriteBarrierDescriptor() {
        return ARRAY_RANGE_POST_WRITE_BARRIER;
    }

    @NodeIntrinsic(ForeignCallNode.class)
    private static native void callPostWriteBarrierStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Object object, Pointer address);

    @NodeIntrinsic(ForeignCallNode.class)
    private static native void callArrayRangePostWriteBarrierStub(@ConstantNodeParameter ForeignCallDescriptor descriptor, Object object, Pointer startAddress, Pointer endAddress);

    @Snippet
    public static void postWriteBarrierSnippet(Object object, Address address, @ConstantParameter boolean shouldOutline, @ConstantParameter boolean precise, @ConstantParameter boolean eliminated) {
        boolean shouldVerify = getWriteBarriersValue();
        if (!shouldVerify && eliminated) {
            return;
        }

        Object fixedObject = FixedValueAnchorNode.getObject(object);
        ObjectHeader oh = ObjectHeader.singleton();
        UnsignedWord objectHeader = oh.readHeaderFromObject(fixedObject);

        if (shouldVerify && !precise) {
            /*
             * To increase verification coverage, we do the verification before checking if a
             * barrier is needed at all.
             */
            if (probability(SLOW_PATH_PROBABILITY, GenScavengeObjectHeader.isUnalignedHeader(objectHeader))) {
                BreakpointNode.breakpoint();
            }
            if (probability(SLOW_PATH_PROBABILITY, fixedObject == null)) {
                BreakpointNode.breakpoint();
            }
        }

        boolean needsBarrier = GenScavengeObjectHeader.hasRememberedSet(objectHeader);
        if (probability(FREQUENT_PROBABILITY, !needsBarrier)) {
            return;
        }

        Word addr = WordCastNode.castToWord(address);

        if (shouldOutline && !eliminated) {
            callPostWriteBarrierStub(postWriteBarrierDescriptor(), fixedObject, addr);
            return;
        }

        if (precise) {
            boolean unaligned = GenScavengeObjectHeader.isUnalignedHeader(objectHeader);
            if (probability(NOT_LIKELY_PROBABILITY, unaligned)) {
                CardTableBarrier.dirtyCardForUnalignedObject(fixedObject, addr, eliminated);
                return;
            }
        }

        CardTableBarrier.dirtyCardForAlignedObject(fixedObject, eliminated);
    }

    /**
     * Workaround for {@code CheckSVMInvariant} since HostedOptionValue.getValue() is no longer
     * folded on hotspot, which makes {@code SVMInvariantsCheck} complain. Factoring it out in its
     * own {@link Fold} method avoids this issue.
     */
    @Fold
    static boolean getWriteBarriersValue() {
        return SerialGCOptions.VerifyWriteBarriers.getValue();
    }

    @Snippet
    public static void arrayRangePostWriteBarrierSnippet(Object object, Address address, long length, @ConstantParameter int elementStride, @ConstantParameter boolean shouldOutline) {
        if (probability(NOT_FREQUENT_PROBABILITY, length == 0)) {
            return;
        }

        Object fixedObject = FixedValueAnchorNode.getObject(object);
        ObjectHeader oh = ObjectHeader.singleton();
        UnsignedWord objectHeader = oh.readHeaderFromObject(fixedObject);

        boolean needsBarrier = GenScavengeObjectHeader.hasRememberedSet(objectHeader);
        if (probability(FREQUENT_PROBABILITY, !needsBarrier)) {
            return;
        }

        Word addr = WordCastNode.castToWord(address);
        Word startAddress = WriteBarrierSnippets.getPointerToFirstArrayElement(addr, length, elementStride);
        Word endAddress = WriteBarrierSnippets.getPointerToLastArrayElement(addr, length, elementStride);

        if (shouldOutline) {
            callArrayRangePostWriteBarrierStub(arrayRangePostWriteBarrierDescriptor(), fixedObject, startAddress, endAddress);
            return;
        }

        boolean unaligned = GenScavengeObjectHeader.isUnalignedHeader(objectHeader);
        if (probability(NOT_LIKELY_PROBABILITY, unaligned)) {
            CardTableBarrier.dirtyCardRangeForUnalignedObject(fixedObject, startAddress, endAddress);
            return;
        }

        CardTableBarrier.dirtyCardForAlignedObject(fixedObject, false);
    }

    private class PostWriteBarrierLowering implements NodeLoweringProvider<SerialWriteBarrierNode> {
        private final ResolvedJavaType storedContinuationType;

        PostWriteBarrierLowering(ResolvedJavaType storedContinuationType) {
            this.storedContinuationType = storedContinuationType;
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        private SnippetInfo[] runtimeSnippets() {
            return new SnippetInfo[]{postWriteBarrierSnippet, arrayRangePostWriteBarrierSnippet};
        }

        @Override
        public void lower(SerialWriteBarrierNode barrier, LoweringTool tool) {
            Arguments args = new Arguments(postWriteBarrierSnippet, barrier.graph(), tool.getLoweringStage());
            OffsetAddressNode address = (OffsetAddressNode) barrier.getAddress();

            ResolvedJavaType baseType = StampTool.typeOrNull(address.getBase());
            assert baseType == null || !storedContinuationType.isAssignableFrom(baseType) : "StoredContinuation should be effectively immutable and references only be written by GC";

            args.add("object", address.getBase());
            args.add("address", address);
            args.add("shouldOutline", shouldOutline(barrier));
            args.add("precise", barrier.usePrecise());
            args.add("eliminated", tryEliminate(barrier));

            template(tool, barrier, args).instantiate(tool.getMetaAccess(), barrier, SnippetTemplate.DEFAULT_REPLACER, args);
        }
    }

    private class ArrayRangePostWriteBarrierLowering implements NodeLoweringProvider<SerialArrayRangeWriteBarrierNode> {
        private final ResolvedJavaType storedContinuationType;

        ArrayRangePostWriteBarrierLowering(ResolvedJavaType storedContinuationType) {
            this.storedContinuationType = storedContinuationType;
        }

        @Override
        public void lower(SerialArrayRangeWriteBarrierNode barrier, LoweringTool tool) {
            Arguments args = new Arguments(arrayRangePostWriteBarrierSnippet, barrier.graph(), tool.getLoweringStage());
            OffsetAddressNode address = (OffsetAddressNode) barrier.getAddress();

            ResolvedJavaType baseType = StampTool.typeOrNull(address.getBase());
            assert baseType == null || !storedContinuationType.isAssignableFrom(baseType) : "StoredContinuation should be effectively immutable and references only be written by GC";

            args.add("object", address.getBase());
            args.add("address", address);
            args.add("length", barrier.getLengthAsLong());
            args.add("elementStride", barrier.getElementStride());
            args.add("shouldOutline", shouldOutline(barrier));

            template(tool, barrier, args).instantiate(tool.getMetaAccess(), barrier, SnippetTemplate.DEFAULT_REPLACER, args);
        }

    }

    private static boolean shouldOutline(WriteBarrierNode barrier) {
        SubstrateGCOptions.OutlineWriteBarriers outlining = SubstrateGCOptions.WriteBarrierOutlining.getValue();
        if (outlining == SubstrateGCOptions.OutlineWriteBarriers.Always) {
            return true;
        } else if (outlining == SubstrateGCOptions.OutlineWriteBarriers.Never) {
            return false;
        }

        OptionValues graphOptions = barrier.graph().getOptions();
        if (GraalOptions.ReduceCodeSize.getValue(graphOptions) && outlining == SubstrateGCOptions.OutlineWriteBarriers.Auto) {
            return true;
        }

        /*
         * Newly allocated objects are likely in the young generation, so we can outline the write
         * barrier with minimal performance impact.
         */
        assert outlining == SubstrateGCOptions.OutlineWriteBarriers.Auto || outlining == SubstrateGCOptions.OutlineWriteBarriers.YoungOnly;
        return barrier instanceof SerialWriteBarrierNode serialBarrier && serialBarrier.getBaseStatus().likelyYoung();
    }

    private static boolean tryEliminate(WriteBarrierNode barrier) {
        if (barrier instanceof SerialWriteBarrierNode serialBarrier) {
            return serialBarrier.isEliminated() || serialBarrier.getBaseStatus() == SerialWriteBarrierNode.BaseStatus.NO_LOOP_OR_SAFEPOINT;
        }
        return false;
    }

}
