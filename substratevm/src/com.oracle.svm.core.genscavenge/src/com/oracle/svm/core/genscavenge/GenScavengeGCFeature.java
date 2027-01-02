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
package com.oracle.svm.core.genscavenge;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.impl.PinnedObjectSupport;

import com.oracle.svm.core.GCRelatedMXBeans;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateDiagnostics;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.VMInspectionOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.genscavenge.graal.BarrierSnippets;
import com.oracle.svm.core.genscavenge.graal.GenScavengeAllocationSnippets;
import com.oracle.svm.core.genscavenge.graal.GenScavengeAllocationSupport;
import com.oracle.svm.core.genscavenge.graal.GenScavengeRelatedMXBeans;
import com.oracle.svm.core.genscavenge.graal.SubstrateCardTableBarrierSet;
import com.oracle.svm.core.genscavenge.jvmstat.EpsilonGCPerfData;
import com.oracle.svm.core.genscavenge.jvmstat.SerialGCPerfData;
import com.oracle.svm.core.genscavenge.metaspace.MetaspaceImpl;
import com.oracle.svm.core.genscavenge.remset.CardTableBasedRememberedSet;
import com.oracle.svm.core.genscavenge.remset.NoRememberedSet;
import com.oracle.svm.core.genscavenge.remset.RememberedSet;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.snippets.GCAllocationSupport;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.heap.AllocationFeature;
import com.oracle.svm.core.heap.BarrierSetProvider;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.core.genscavenge.CollectionPolicyOptions.SerialGCConfiguration;
import com.oracle.svm.guest.staging.core.genscavenge.HeapChunkHeaders.PaddingConfiguration;
import com.oracle.svm.guest.staging.core.genscavenge.graal.GenScavengeRuntimeCalls.WriteBarrierSupport;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.image.ImageHeapLayouter;
import com.oracle.svm.core.imagelayer.DynamicImageLayerInfo;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.SystemPropertiesSupport;
import com.oracle.svm.core.jvmstat.PerfDataFeature;
import com.oracle.svm.core.jvmstat.PerfDataHolder;
import com.oracle.svm.core.jvmstat.PerfManager;
import com.oracle.svm.core.metaspace.AbstractMetaspace;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;
import com.oracle.svm.core.os.CommittedMemoryProvider;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.LayeredImageSingletonSupport;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.UnsignedUtils;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.CompressEncoding;
import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.gc.BarrierSet;
import jdk.graal.compiler.nodes.gc.NoBarrierSet;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
class GenScavengeGCFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return new com.oracle.svm.core.genscavenge.UseSerialOrEpsilonGC().getAsBoolean();
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return Arrays.asList(PerfDataFeature.class, AllocationFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType type = guest.lookupType(PaddingConfiguration.class);
        ResolvedJavaMethod constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveInt);
        GuestImageSingletonSupport.add(type, guest.invoke(constructor, null, JavaConstant.forInt(SerialAndEpsilonGCOptions.HeapChunkHeaderPadding.getValue())));

        if (SubstrateOptions.useSerialGC()) {
            boolean useRememberedSet = SerialGCOptions.useRememberedSet();
            ImageSingletons.add(SerialGCConfiguration.class, new SerialGCConfiguration(useRememberedSet));
            if (guest.isFullyIsolated()) {
                ResolvedJavaType configuration = guest.lookupType(SerialGCConfiguration.class);
                ResolvedJavaMethod ctor = JVMCIReflectionUtil.getDeclaredConstructor(configuration, guest.elements.primitiveBoolean);
                GuestImageSingletonSupport.add(configuration, guest.invoke(ctor, null, JavaConstant.forBoolean(useRememberedSet)));
            }
        }

        HeapParameters.Configuration configuration = new HeapConfiguration();
        ImageSingletons.add(HeapParameters.Configuration.class, configuration);
        if (guest.isFullyIsolated()) {
            ResolvedJavaType key = guest.lookupType(HeapParameters.Configuration.class);
            GuestImageSingletonSupport.add(key, guest.createHostProxy(configuration, key));
        }

        RememberedSet rememberedSet = createRememberedSet();
        ImageSingletons.add(RememberedSet.class, rememberedSet);
        ImageSingletons.add(WriteBarrierSupport.class, rememberedSet);
        ImageSingletons.add(BarrierSetProvider.class, new GenScavengeBarrierSetProvider(rememberedSet instanceof CardTableBasedRememberedSet));
        GuestImageSingletonSupport.installRuntimeInstance(rememberedSet.getClass(), RememberedSet.class, WriteBarrierSupport.class);

        if (ImageLayerBuildingSupport.firstImageBuild()) {
            GenScavengeMemoryPoolMXBeans memoryPoolMXBeans = new GenScavengeMemoryPoolMXBeans();
            ImageSingletons.add(GenScavengeMemoryPoolMXBeans.class, memoryPoolMXBeans);
            boolean serialGC = SubstrateOptions.useSerialGC();
            ImageSingletons.add(GCRelatedMXBeans.class, new GenScavengeRelatedMXBeans(memoryPoolMXBeans, serialGC));
            if (guest.isFullyIsolated()) {
                var poolType = guest.lookupType(GenScavengeMemoryPoolMXBeans.class);
                var poolConstructor = JVMCIReflectionUtil.getDeclaredConstructor(poolType, guest.elements.primitiveBoolean);
                JavaConstant pools = guest.invoke(poolConstructor, null, JavaConstant.forBoolean(serialGC));
                GuestImageSingletonSupport.add(poolType, pools);
                // Collection notifications and ManagementFactory must see the same pool instances.
                var beans = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(GenScavengeRelatedMXBeans.class), poolType, guest.elements.primitiveBoolean);
                GuestImageSingletonSupport.add(GCRelatedMXBeans.class, guest.invoke(beans, null, pools, JavaConstant.forBoolean(serialGC)));
            }
        }

        if (RuntimeClassLoading.isSupported() && ImageLayerBuildingSupport.firstImageBuild()) {
            ImageSingletons.add(Metaspace.class, new MetaspaceImpl());
            GuestImageSingletonSupport.installRuntimeInstance(MetaspaceImpl.class, Metaspace.class);
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        ImageSingletons.add(Heap.class, new HeapImpl());
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            ResolvedJavaType heapType = guest.lookupType(HeapImpl.class);
            JavaConstant heap = JVMCIReflectionUtil.newInstance(heapType);
            GuestImageSingletonSupport.add(Heap.class, heap);
            GuestImageSingletonSupport.add(ObjectHeader.class, guest.invoke(guest.lookupMethod(heapType, "getObjectHeader"), heap));
        }
        ImageSingletons.add(ImageHeapInfo.class, new ImageHeapInfo());
        GuestImageSingletonSupport.installRuntimeInstance(ImageHeapInfo.class, ImageHeapInfo.class);
        ImageSingletons.add(GCAllocationSupport.class, new GenScavengeAllocationSupport());

        if (SubstrateGCOptions.VerifyHeap.getValue()) {
            ImageSingletons.add(HeapVerifier.class, new HeapVerifier());
            GuestImageSingletonSupport.installRuntimeInstance(HeapVerifier.class, HeapVerifier.class);
        }

        if (ImageLayerBuildingSupport.firstImageBuild()) {
            TlabOptionCache tlabOptionCache = new TlabOptionCache();
            ImageSingletons.add(TlabOptionCache.class, tlabOptionCache);
            GuestImageSingletonSupport.installRuntimeInstance(TlabOptionCache.class, TlabOptionCache.class);
            TlabOptionCache.registerOptionValidations();
            if (guest.isFullyIsolated()) {
                guest.invoke(guest.lookupMethod(guest.lookupType(TlabOptionCache.class), "registerOptionValidations"), null);
            }

            ImageSingletons.add(PinnedObjectSupport.class, new PinnedObjectSupportImpl());
            GuestImageSingletonSupport.installRuntimeInstance(PinnedObjectSupportImpl.class, PinnedObjectSupport.class);
            if (VMInspectionOptions.hasJvmstatSupport() && ImageSingletons.contains(PerfManager.class)) {
                ImageSingletons.lookup(PerfManager.class).register(createPerfData());
            }

            registerDiagnosticThunks();
        }

        HeapParameters.initialize();
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    @Platforms(Platform.HOSTED_ONLY.class)
    private static final class HeapConfiguration implements HeapParameters.Configuration {
        @Override
        public int maxSurvivorSpaces() {
            if (SubstrateOptions.useEpsilonGC() || !SerialGCOptions.useRememberedSet()) {
                return 0;
            }

            Integer value = SerialGCOptions.ConcealedOptions.MaxSurvivorSpaces.getValue();
            UserError.guarantee(value == null || value >= 0, "%s value must be greater than or equal to 0", SerialGCOptions.ConcealedOptions.MaxSurvivorSpaces.getName());
            return (value != null) ? value : AbstractCollectionPolicy.MAX_TENURING_THRESHOLD;
        }

        @Override
        public boolean useCompactingOldGen() {
            return SerialGCOptions.useCompactingOldGen();
        }

        @Override
        public boolean trackReferenceDemographics() {
            return SerialGCOptions.GreyToBlackObjRefDemographics.getValue();
        }

        @Override
        public boolean hasShift() {
            return ImageSingletons.lookup(CompressEncoding.class).hasShift();
        }

        @Override
        public int maxInstanceSize() {
            return NumUtil.safeToInt(HeapParameters.imageChunkCapacity());
        }

        @Override
        public int imageHeapAlignment() {
            return UnsignedUtils.safeToInt(HeapParameters.getAlignedHeapChunkAlignment());
        }

        @Override
        public int imageHeapOffsetInAddressSpace() {
            int result = HeapImpl.getNullRegionSize() + HeapImpl.getReservedMetaspaceSize();
            assert result % imageHeapAlignment() == 0 : "start of image heap must be aligned";
            return result;
        }
    }

    private static void registerDiagnosticThunks() {
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new HeapImpl.DumpHeapSettingsAndStatistics());
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new HeapImpl.DumpHeapUsage());
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new HeapImpl.DumpGCPolicy());
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new HeapImpl.DumpImageHeapInfo());
        if (RuntimeClassLoading.isSupported()) {
            SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new AbstractMetaspace.DumpMetaspaceInfo());
        }
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new HeapImpl.DumpChunkInfo());
    }

    @Override
    public void registerLowerings(RuntimeConfiguration runtimeConfig, OptionValues options, Providers providers,
                    Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings, boolean hosted) {
        if (SerialGCOptions.useRememberedSet()) {
            BarrierSnippets barrierSnippets = new BarrierSnippets(options, providers);
            barrierSnippets.registerLowerings(providers.getMetaAccess(), lowerings);
        }

        SubstrateAllocationSnippets.Templates templates = new SubstrateAllocationSnippets.Templates(options, providers);
        templates.registerLowering(lowerings);

        GenScavengeAllocationSnippets.Templates genScavengeTemplates = new GenScavengeAllocationSnippets.Templates(options, providers);
        genScavengeTemplates.registerLowering(lowerings);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            if (!ImageSingletons.contains(CommittedMemoryProvider.class)) {
                CommittedMemoryProvider provider = createCommittedMemoryProvider();
                ImageSingletons.add(CommittedMemoryProvider.class, provider);
                GuestImageSingletonSupport.installRuntimeInstance(provider.getClass(), CommittedMemoryProvider.class);
            }

            // If building libgraal, set system property showing gc algorithm
            SystemPropertiesSupport.singleton().setLibGraalRuntimeProperty("gc", Heap.getHeap().getGC().getName());
        }

        // Needed for the barrier set.
        access.registerAsUsed(Object[].class);

    }

    private static ImageHeapInfo getCurrentLayerImageHeapInfo() {
        return LayeredImageSingletonSupport.singleton().lookup(ImageHeapInfo.class, false, true);
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        // The generator may run a different collector from the image being laid out.
        ImageHeapLayouter heapLayouter = new ChunkedImageHeapLayouter(getCurrentLayerImageHeapInfo(), getCurrentLayerImageHeapStartOffset(), HeapParameters.imageChunkCapacity());
        ImageSingletons.add(ImageHeapLayouter.class, heapLayouter);
    }

    private static long getCurrentLayerImageHeapStartOffset() {
        if (ImageLayerBuildingSupport.buildingExtensionLayer()) {
            /* To avoid unnecessary padding, each layer's image heap starts at an aligned offset. */
            return NumUtil.roundUp(DynamicImageLayerInfo.singleton().getPreviousImageHeapEndOffset(), Heap.getHeap().getImageHeapAlignment());
        } else {
            return Heap.getHeap().getImageHeapOffsetInAddressSpace();
        }
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (GuestAccess.get().isFullyIsolated()) {
            ((JVMCIFeatureAccess.BeforeCompilationAccess) access).registerAsImmutable(GuestImageSingletonSupport.lookup(ImageHeapInfo.class));
        } else {
            access.registerAsImmutable(getCurrentLayerImageHeapInfo());
        }
    }

    @Override
    public void afterHeapLayout(AfterHeapLayoutAccess access) {
        if (GuestAccess.get().isFullyIsolated()) {
            // The layouter records image constants, including simulated objects that cannot be
            // passed to ImageHeapInfo.initialize in the guest. Install them in the snapshot.
            ImageHeapInfo info = getCurrentLayerImageHeapInfo();
            var layout = (JVMCIFeatureAccess.AfterHeapLayoutAccess) access;
            layout.initializeLayoutFields(GuestImageSingletonSupport.lookup(ImageHeapInfo.class), name -> switch (name) {
                case "firstAlignedReadOnlyObject" -> boundary(info.firstAlignedReadOnlyObject);
                case "lastAlignedReadOnlyObject" -> boundary(info.lastAlignedReadOnlyObject);
                case "firstAlignedReadOnlyRelocatableObject" -> boundary(info.firstAlignedReadOnlyRelocatableObject);
                case "lastAlignedReadOnlyRelocatableObject" -> boundary(info.lastAlignedReadOnlyRelocatableObject);
                case "firstAlignedWritableObject" -> boundary(info.firstAlignedWritableObject);
                case "lastAlignedWritableObject" -> boundary(info.lastAlignedWritableObject);
                case "firstAlignedWritablePatchedObject" -> boundary(info.firstAlignedWritablePatchedObject);
                case "lastAlignedWritablePatchedObject" -> boundary(info.lastAlignedWritablePatchedObject);
                case "firstUnalignedWritableObject" -> boundary(info.firstUnalignedWritableObject);
                case "lastUnalignedWritableObject" -> boundary(info.lastUnalignedWritableObject);
                case "firstUnalignedReadOnlyObject" -> boundary(info.firstUnalignedReadOnlyObject);
                case "lastUnalignedReadOnlyObject" -> boundary(info.lastUnalignedReadOnlyObject);
                case "firstObject" -> boundary(info.firstObject);
                case "lastObject" -> boundary(info.lastObject);
                case "offsetOfFirstWritableAlignedChunk" -> JavaConstant.forLong(info.offsetOfFirstWritableAlignedChunk);
                case "offsetOfFirstWritableUnalignedChunk" -> JavaConstant.forLong(info.offsetOfFirstWritableUnalignedChunk);
                case "offsetOfLastWritableUnalignedChunk" -> JavaConstant.forLong(info.offsetOfLastWritableUnalignedChunk);
                case "dynamicHubCount" -> JavaConstant.forInt(info.dynamicHubCount);
                default -> throw VMError.shouldNotReachHereUnexpectedInput(name);
            });
        }
    }

    private static JavaConstant boundary(Object object) {
        return object == null ? JavaConstant.NULL_POINTER : (JavaConstant) object;
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        BarrierSnippets.registerForeignCalls(foreignCalls);
        GenScavengeAllocationSupport.registerForeignCalls(foreignCalls);
    }

    /** Barrier nodes belong to the compiler. The runtime remembered set only updates cards. */
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    private record GenScavengeBarrierSetProvider(boolean useCardTable) implements BarrierSetProvider {
        @Override
        public BarrierSet createBarrierSet(MetaAccessProvider metaAccess) {
            return useCardTable ? new SubstrateCardTableBarrierSet(metaAccess.lookupJavaType(Object[].class)) : new NoBarrierSet();
        }
    }

    private static RememberedSet createRememberedSet() {
        if (SerialGCOptions.useRememberedSet()) {
            return new CardTableBasedRememberedSet();
        }
        return new NoRememberedSet();
    }

    private static PerfDataHolder createPerfData() {
        if (SubstrateOptions.useSerialGC()) {
            return new SerialGCPerfData();
        }

        assert SubstrateOptions.useEpsilonGC();
        return new EpsilonGCPerfData();
    }

    private static CommittedMemoryProvider createCommittedMemoryProvider() {
        return new AddressRangeCommittedMemoryProvider();
    }
}
