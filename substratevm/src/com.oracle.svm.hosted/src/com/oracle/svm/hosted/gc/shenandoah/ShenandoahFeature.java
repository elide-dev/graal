/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.gc.shenandoah;

import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.core.code.RuntimeCodeInstallation;
import jdk.vm.ci.meta.JavaConstant;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.core.GuestImageSingletonSupport;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.impl.PinnedObjectSupport;

import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.svm.core.GCRelatedMXBeans;
import com.oracle.svm.core.SubstrateDiagnostics;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.shared.config.ObjectLayout.IdentityHashMode;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.gc.shared.graal.NativeGCAllocationSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahCommittedMemoryProvider;
import com.oracle.svm.core.gc.shenandoah.ShenandoahConstants;
import com.oracle.svm.core.gc.shenandoah.ShenandoahHeap;
import com.oracle.svm.core.gc.shenandoah.ShenandoahImageHeapInfo;
import com.oracle.svm.core.gc.shenandoah.ShenandoahMetaspace;
import com.oracle.svm.core.gc.shenandoah.ShenandoahObjectHeader;
import com.oracle.svm.core.gc.shenandoah.ShenandoahOptions;
import com.oracle.svm.core.gc.shenandoah.ShenandoahPerfData;
import com.oracle.svm.core.gc.shenandoah.ShenandoahPinnedObjectSupport;
import com.oracle.svm.core.gc.shenandoah.ShenandoahRelatedMXBeans;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahAllocationSupport;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahBarrierSupport;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahBitcodeBarrierSupport;
import com.oracle.svm.core.gc.shenandoah.nativelib.ShenandoahLibraryDependencies;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.ObjectScanner;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.svm.core.snippets.SnippetRuntime.SubstrateForeignCallDescriptor;
import com.oracle.svm.core.gc.shenandoah.graal.ShenandoahBarrierSetProvider;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.core.graal.snippets.GCAllocationSupport;
import com.oracle.svm.core.graal.snippets.NodeLoweringProvider;
import com.oracle.svm.core.graal.snippets.SubstrateAllocationSnippets;
import com.oracle.svm.core.heap.AllocationFeature;
import com.oracle.svm.core.heap.BarrierSetProvider;
import com.oracle.svm.guest.staging.core.heap.FillerArray;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.image.ImageHeapLayouter;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jfr.HasJfrSupport;
import com.oracle.svm.core.jfr.JfrGCNames;
import com.oracle.svm.core.jvmstat.PerfDataFeature;
import com.oracle.svm.core.jvmstat.PerfManager;
import com.oracle.svm.core.metaspace.AbstractMetaspace;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.shared.option.SubstrateOptionKey;
import com.oracle.svm.core.os.CommittedMemoryProvider;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.core.threadlocal.VMThreadLocalOffsetProvider;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocal;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.AfterAbstractImageCreationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeCompilationAccessImpl;
import com.oracle.svm.hosted.gc.shared.NativeGCAccessedFields;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.hosted.thread.VMThreadFeature;

import jdk.graal.compiler.core.common.NumUtil;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Shenandoah GC support. */
@AutomaticallyRegisteredFeature
public class ShenandoahFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return SubstrateOptions.useShenandoahGC();
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return Arrays.asList(VMThreadFeature.class, PerfDataFeature.class, AllocationFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        verifyOptionsAndPlatform();

        boolean useCompressedReferences = SubstrateOptions.useCompressedReferences();
        ImageSingletons.add(BarrierSetProvider.class, new ShenandoahBarrierSetProvider());
        ImageSingletons.add(ObjectLayout.class, createObjectLayout(useCompressedReferences));

        ShenandoahCommittedMemoryProvider memoryProvider = new ShenandoahCommittedMemoryProvider();
        ImageSingletons.add(CommittedMemoryProvider.class, memoryProvider);
        ImageSingletons.add(ShenandoahCommittedMemoryProvider.class, memoryProvider);
        GuestImageSingletonSupport.installRuntimeInstance(ShenandoahCommittedMemoryProvider.class, CommittedMemoryProvider.class, ShenandoahCommittedMemoryProvider.class);

        if (RuntimeClassLoading.isSupported() && ImageLayerBuildingSupport.firstImageBuild()) {
            ImageSingletons.add(Metaspace.class, new ShenandoahMetaspace());
            GuestImageSingletonSupport.installRuntimeInstance(ShenandoahMetaspace.class, Metaspace.class);
        }

        ImageSingletons.add(GCRelatedMXBeans.class, new ShenandoahRelatedMXBeans());
        GuestImageSingletonSupport.installRuntimeInstance(ShenandoahRelatedMXBeans.class, GCRelatedMXBeans.class);
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        int reservedMetaspaceSize = RuntimeClassLoading.isSupported()
                        ? NumUtil.roundUp(SubstrateGCOptions.ConcealedOptions.getMaxMetaspaceSize(), ShenandoahOptions.ShenandoahRegionSize.getValue())
                        : 0;
        if (RuntimeClassLoading.isSupported() && ImageLayerBuildingSupport.firstImageBuild()) {
            /* CompressEncoding is installed after feature registration, before setup. */
            /* The aligned metaspace reservation must leave room for image-heap hubs. */
            if (!new ShenandoahObjectHeader().isInHubAddressSpace(ShenandoahHeap.getNullRegionSize() + reservedMetaspaceSize)) {
                throw UserError.invalidOptionValue(SubstrateGCOptions.ConcealedOptions.MaxMetaspaceSize, SubstrateGCOptions.ConcealedOptions.MaxMetaspaceSize.getValue(),
                                "The metaspace reservation leaves no address space for image-heap hubs with the selected Shenandoah object layout");
            }
        }

        ShenandoahPerfData perfData = null;
        if (ImageSingletons.contains(PerfManager.class)) {
            perfData = new ShenandoahPerfData();
        }

        // The builder selects these entry points from feature registrations, including when
        // the runtime heap and its C entry point literals are created in the guest.
        boolean continuations = ContinuationSupport.isSupported();
        boolean runtimeCodeInstallation = RuntimeCodeInstallation.isEnabled();
        int heapBaseAlignment = ShenandoahHeap.getNullRegionSize();
        int imageHeapAlignment = ShenandoahOptions.ShenandoahRegionSize.getValue();
        ShenandoahHeap heap = new ShenandoahHeap(perfData, continuations, runtimeCodeInstallation, heapBaseAlignment, imageHeapAlignment, reservedMetaspaceSize);
        ImageSingletons.add(Heap.class, heap);
        ImageSingletons.add(ShenandoahHeap.class, heap);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var heapType = guest.lookupType(ShenandoahHeap.class);
            var perfType = guest.lookupType(ShenandoahPerfData.class);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(heapType, perfType, guest.elements.primitiveBoolean, guest.elements.primitiveBoolean,
                            guest.elements.primitiveInt, guest.elements.primitiveInt, guest.elements.primitiveInt);
            JavaConstant guestPerfData = perfData == null ? JavaConstant.NULL_POINTER : JVMCIReflectionUtil.newInstance(perfType);
            JavaConstant guestHeap = guest.invoke(constructor, null, guestPerfData, JavaConstant.forBoolean(continuations), JavaConstant.forBoolean(runtimeCodeInstallation),
                            JavaConstant.forInt(heapBaseAlignment), JavaConstant.forInt(imageHeapAlignment), JavaConstant.forInt(reservedMetaspaceSize));
            // Startup, allocation and heap layout must all see the same heap and object header.
            GuestImageSingletonSupport.add(Heap.class, guestHeap);
            GuestImageSingletonSupport.add(heapType, guestHeap);
            GuestImageSingletonSupport.add(ObjectHeader.class, guest.invoke(guest.lookupMethod(heapType, "getObjectHeader"), guestHeap));
        }
        ImageSingletons.add(PinnedObjectSupport.class, new ShenandoahPinnedObjectSupport());
        GuestImageSingletonSupport.installRuntimeInstance(ShenandoahPinnedObjectSupport.class, PinnedObjectSupport.class);

        if (ImageLayerBuildingSupport.firstImageBuild()) {
            registerDiagnosticThunks();
        }

        ShenandoahAllocationSupport allocationSupport = new ShenandoahAllocationSupport();
        ImageSingletons.add(GCAllocationSupport.class, allocationSupport);
        ImageSingletons.add(NativeGCAllocationSupport.class, allocationSupport);
        GuestImageSingletonSupport.installRuntimeInstance(ShenandoahAllocationSupport.class, NativeGCAllocationSupport.class);
    }

    private static void registerDiagnosticThunks() {
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new ShenandoahHeap.DumpHeapSettingsAndGCInternalState());
        if (RuntimeClassLoading.isSupported()) {
            SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new AbstractMetaspace.DumpMetaspaceInfo());
        }
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new ShenandoahHeap.DumpRegionInformation());
        SubstrateDiagnostics.DiagnosticThunkRegistry.singleton().add(new ShenandoahHeap.DumpCurrentGCThreadName());
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        BeforeAnalysisAccessImpl accessImpl = (BeforeAnalysisAccessImpl) access;
        verifyNativeLibraryAvailable(accessImpl.getNativeLibraries().getLibraryPaths());

        /* Ensure that thread locals whose offsets are only used by native code are discovered. */
        ResolvedJavaType shenandoahHeapType = accessImpl.getMetaAccess().lookupJavaType(ShenandoahHeap.class);
        accessImpl.registerAsRead((AnalysisField) JVMCIReflectionUtil.getUniqueDeclaredField(shenandoahHeapType, "barrierAndAllocationDataTL"),
                        "its offset is used by Shenandoah native code");
        accessImpl.registerAsRead((AnalysisField) JVMCIReflectionUtil.getUniqueDeclaredField(shenandoahHeapType, "javaThreadTL"),
                        "its offset is used by Shenandoah native code");

        ResolvedJavaType allocationType = accessImpl.getMetaAccess().lookupJavaType(NativeGCAllocationSupport.class);
        accessImpl.registerAsRead((AnalysisField) JVMCIReflectionUtil.getUniqueDeclaredField(allocationType, "podReferenceMapTL"),
                        "its offset is used by Shenandoah native code");

        NativeGCAccessedFields.markAsAccessed(accessImpl, ShenandoahAccessedFields.ACCESSED_CLASSES);

        /* Shenandoah needs a custom filler array class that does not match int[].class. */
        accessImpl.registerAsUsed(FillerArray.class);

        /* Needed for the barrier set. */
        accessImpl.registerAsUsed(Object[].class);

        /*
         * The Shenandoah barriers are emitted at the LIR level and their foreign-call targets are
         * therefore not reachable through any analyzed graph. Register them as roots explicitly
         * (mirrors StubForeignCallsFeatureBase).
         */
        for (SubstrateForeignCallDescriptor descriptor : barrierCalls()) {
            AnalysisMethod method = (AnalysisMethod) descriptor.findMethod(accessImpl.getMetaAccess());
            accessImpl.registerAsRoot(method, true, "Shenandoah barrier foreign call, registered in " + ShenandoahFeature.class);
        }

        /*
         * Ensure that SVM knows about all runtime options that Shenandoah parses on the C++ side.
         */
        registerRuntimeOptionsAsRead(accessImpl);

        /*
         * Register a GC name for JFR (mirrors genscavenge's JfrGCEventFeature, which registers
         * "serial"). The JfrGCNameSerializer unconditionally writes all registered GC names into
         * every chunk's GCName constant pool; without at least one registered name that pool would
         * be empty, which is rejected when a JFR recording is parsed/verified.
         */
        if (HasJfrSupport.get()) {
            JfrGCNames.singleton().addGCName("Shenandoah");
        }
    }

    private static void registerRuntimeOptionsAsRead(BeforeAnalysisAccessImpl accessImpl) {
        for (Field field : ShenandoahOptions.getOptionFields()) {
            if (RuntimeOptionKey.class.isAssignableFrom(field.getType())) {
                accessImpl.registerAsRead(field, "it is a GC option field");
            }
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        ImageSingletons.add(ImageHeapLayouter.class, new ShenandoahImageHeapLayouter());
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        assert hotThreadLocalDataHasSmallOffsets();

        BeforeCompilationAccessImpl access = (BeforeCompilationAccessImpl) a;
        GuestAccess guest = GuestAccess.get();

        /* Mark the image heap info as immutable. */
        JavaConstant imageHeapInfo = ShenandoahImageHeapLayouter.guestImageHeapInfo();
        ResolvedJavaType imageHeapInfoType = guest.lookupType(ShenandoahImageHeapInfo.class);
        access.registerAsImmutable(imageHeapInfo);
        access.registerAsImmutable(JVMCIReflectionUtil.readInstanceField(imageHeapInfo, imageHeapInfoType, "regionTypes"));
        access.registerAsImmutable(JVMCIReflectionUtil.readInstanceField(imageHeapInfo, imageHeapInfoType, "regionFreeSpaces"));

        /* Collect data and offsets that are needed when initializing Shenandoah. */
        byte[] fieldOffsets = NativeGCAccessedFields.writeOffsets(access, ShenandoahObjectHeader.getMarkWordOffset(), ShenandoahHeap.barrierAndAllocationDataTL,
                        ShenandoahHeap.javaThreadTL, ShenandoahAllocationSupport.podReferenceMapTL, ShenandoahAccessedFields.ACCESSED_CLASSES);
        ShenandoahHeap.get().setAccessedFieldOffsets(fieldOffsets);
        JavaConstant guestOffsets = guest.getSnippetReflection().forObject(fieldOffsets);
        if (guest.isFullyIsolated()) {
            var setter = guest.lookupMethod(guest.lookupType(ShenandoahHeap.class), "setAccessedFieldOffsets", byte[].class);
            guest.invoke(setter, GuestImageSingletonSupport.lookup(ShenandoahHeap.class), guestOffsets);
        }
        access.registerAsImmutable(guestOffsets);
    }

    @Override
    public void afterAbstractImageCreation(AfterAbstractImageCreationAccess a) {
        AfterAbstractImageCreationAccessImpl access = (AfterAbstractImageCreationAccessImpl) a;
        finalizeImageHeapInfo(access.getImage().getHeap());
    }

    /** Updates the arrays in the image heap info, now that the layouting is done. */
    private static void finalizeImageHeapInfo(NativeImageHeap nativeImageHeap) {
        JavaConstant imageHeapInfo = ShenandoahImageHeapLayouter.guestImageHeapInfo();
        ImageHeapScanner heapScanner = nativeImageHeap.aUniverse.getHeapScanner();
        ResolvedJavaType imageHeapInfoType = GuestAccess.get().lookupType(ShenandoahImageHeapInfo.class);
        ObjectScanner.ScanReason reason = new ObjectScanner.OtherReason("Manual rescan triggered from " + ShenandoahImageHeapLayouter.class);
        heapScanner.rescanFieldConstant(imageHeapInfo, JVMCIReflectionUtil.getUniqueDeclaredField(imageHeapInfoType, "regionTypes"), reason);
        heapScanner.rescanFieldConstant(imageHeapInfo, JVMCIReflectionUtil.getUniqueDeclaredField(imageHeapInfoType, "regionFreeSpaces"), reason);
    }

    @Override
    public void registerForeignCalls(SubstrateForeignCallsProvider foreignCalls) {
        ShenandoahAllocationSupport.registerForeignCalls(foreignCalls);
        foreignCalls.register(barrierCalls());
    }

    private static SubstrateForeignCallDescriptor[] barrierCalls() {
        return SubstrateOptions.useLLVMCodegen() && SubstrateOptions.useBitcodeBackend() ? ShenandoahBitcodeBarrierSupport.ForeignCalls.FOREIGN_CALLS
                        : ShenandoahBarrierSupport.ForeignCalls.FOREIGN_CALLS;
    }

    @Override
    public void registerLowerings(RuntimeConfiguration runtimeConfig, OptionValues options, Providers providers,
                    Map<Class<? extends Node>, NodeLoweringProvider<?>> lowerings, boolean hosted) {
        SubstrateAllocationSnippets.Templates templates = new SubstrateAllocationSnippets.Templates(options, providers);
        templates.registerLowering(lowerings);
    }

    private static void verifyOptionsAndPlatform() {
        UserError.guarantee(Platform.includedIn(Platform.LINUX_AMD64.class) || Platform.includedIn(Platform.LINUX_AARCH64.class) || Platform.includedIn(Platform.DARWIN_AARCH64.class),
                        "The Shenandoah garbage collector ('--gc=shenandoah') is currently only supported on linux/amd64, linux/aarch64, and darwin/aarch64.");

        verifyOptionEnabled(SubstrateOptions.SpawnIsolates);
        verifyOptionEnabled(SubstrateOptions.AllowVMInternalThreads);
        verifyOptionEnabled(SubstrateOptions.ConcealedOptions.UseDedicatedVMOperationThread);
        verifyOptionEnabled(SubstrateOptions.ConcealedOptions.AutomaticReferenceHandling);
        verifyOptionEnabled(SubstrateOptions.UseNullRegion);
        if (SubstrateOptions.useLIRBackend() && !ShenandoahOptions.isStopTheWorld()) {
            // The barrier ops only declare their argument and result registers as clobbered.
            verifyOptionEnabled(SubstrateOptions.UseCalleeSavedRegisters);
        }
        if (SubstrateOptions.useCompressedReferences()) {
            verifyOptionEnabled(SubstrateOptions.ConcealedOptions.UseCompressedReferenceShift);
        }

        UserError.guarantee(!SubstrateOptions.SupportCompileInIsolates.getValue(), "The Shenandoah garbage collector ('--gc=shenandoah') does not support isolated compilation.");
        /* Only the in-process bitcode generator lowers the Shenandoah barrier nodes. */
        UserError.guarantee(!SubstrateOptions.useLLVMCodegen() || SubstrateOptions.useBitcodeBackend(),
                        "The Shenandoah garbage collector ('--gc=shenandoah') requires the Graal or bitcode backend.");

        SubstrateGCOptions.validateMaxMetaspaceSize(ShenandoahOptions.ShenandoahRegionSize.getValue(), ShenandoahHeap.getNullRegionSize());
    }

    /**
     * The Shenandoah library is not part of the default Native Image distribution. Without this
     * check, a missing library is only reported by the linker after the whole image was built.
     */
    private static void verifyNativeLibraryAvailable(Collection<String> libraryPaths) {
        String library = new ShenandoahLibraryDependencies().getLibraries().getFirst();
        for (String libraryPath : libraryPaths) {
            for (String suffix : new String[]{".a", ".so", ".dylib"}) {
                if (Files.isRegularFile(Path.of(libraryPath, "lib" + library + suffix))) {
                    return;
                }
            }
        }
        throw UserError.abort("The Shenandoah garbage collector ('--gc=shenandoah') requires the native library 'lib%s', which was not found in the native library search path %s. " +
                        "Use a GraalVM distribution that includes the SubstrateVM GC component (svmgc), or add the directory that contains the library with '-H:CLibraryPath=<dir>'.",
                        library, libraryPaths);
    }

    private static void verifyOptionEnabled(SubstrateOptionKey<Boolean> option) {
        String optionMustBeEnabledFmt = "When using the Shenandoah garbage collector ('--gc=shenandoah'), please note that option '%s' must be enabled.";
        UserError.guarantee(option.getValue(), optionMustBeEnabledFmt, option.getName());
    }

    /**
     * Layout of instance objects.
     * <ul>
     * <li>32/64 bit mark word/identity hashcode</li>
     * <li>32 bit hub reference</li>
     * <li>instance fields (references, primitives)</li>
     * <li>32/64 bit object monitor reference (if needed)</li>
     * </ul>
     *
     * Layout of array objects:
     * <ul>
     * <li>32/64 bit mark word/identity hashcode</li>
     * <li>32 bit hub reference</li>
     * <li>32 bit array length</li>
     * <li>array elements (length * elementSize)</li>
     * </ul>
     */
    private static ObjectLayout createObjectLayout(boolean useCompressedReferences) {
        SubstrateTarget target = SubstrateTarget.singleton();
        int referenceSize = computeReferenceSize(target, useCompressedReferences);
        int intSize = target.arch.getPlatformKind(JavaKind.Int).getSizeInBytes();
        int objectAlignment = 8;

        int markWordSize = referenceSize;
        int hubSize = Integer.BYTES;

        int markWordOffset = ShenandoahObjectHeader.getMarkWordOffset();
        int headerIdentityHashOffset = markWordOffset;
        int headerSize = headerIdentityHashOffset + markWordSize + hubSize + SubstrateOptions.AdditionalHeaderBytes.getValue();

        int hubOffset = markWordOffset + markWordSize;
        int firstFieldOffset = headerSize;
        int arrayLengthOffset = headerSize;
        int arrayBaseOffset = arrayLengthOffset + intSize;

        int identityHashNumBits = 31;
        int identityHashShift = 6;

        return new ObjectLayout(referenceSize, objectAlignment, hubSize, hubOffset, firstFieldOffset, arrayLengthOffset, arrayBaseOffset,
                        headerIdentityHashOffset, IdentityHashMode.OBJECT_HEADER, identityHashNumBits, identityHashShift);
    }

    private static int computeReferenceSize(SubstrateTarget target, boolean useCompressedReferences) {
        JavaKind referenceKind = JavaKind.Object;
        if (useCompressedReferences) {
            referenceKind = JavaKind.Int;
        }
        return target.arch.getPlatformKind(referenceKind).getSizeInBytes();
    }

    private static boolean hotThreadLocalDataHasSmallOffsets() {
        VMThreadLocalOffsetProvider offsetProvider = ImageSingletons.lookup(VMThreadLocalOffsetProvider.class);
        int structOffset = offsetProvider.offsetOf(ShenandoahHeap.barrierAndAllocationDataTL);
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.gcStateOffsetRel());
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.satbIndexOffsetRel());
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.satbBufferOffsetRel());
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.tlabTopOffset());
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.tlabEndOffset());
        assert hasSmallThreadLocalOffset(structOffset, ShenandoahConstants.cardTableOffsetRel());
        return true;
    }

    private static boolean hasSmallThreadLocalOffset(int structOffset, int fieldOffset) {
        int offset = structOffset + fieldOffset;
        return offset <= FastThreadLocal.BYTE_OFFSET;
    }
}
