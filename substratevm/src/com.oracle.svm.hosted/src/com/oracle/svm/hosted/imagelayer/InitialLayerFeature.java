/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.imagelayer;

import static com.oracle.svm.sdk.staging.layeredimage.LayeredCompilationBehavior.Behavior.PINNED_TO_INITIAL_LAYER;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.function.Consumer;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.impl.RuntimeStateTrimConfig;

import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.MemoryWalker;
import com.oracle.svm.core.OS;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.bootstrap.BootstrapMethodInfo;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.guest.staging.core.c.enums.CEnumArrayLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumMapLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumNoLookup;
import com.oracle.svm.guest.staging.core.c.enums.CEnumRuntimeData;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo;
import com.oracle.svm.core.code.FrameSourceInfo;
import com.oracle.svm.core.code.RuntimeCodeInfoMemory;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.graal.snippets.NonSnippetLowerings;
import com.oracle.svm.core.heap.CodeReferenceMapEncoder;
import com.oracle.svm.core.heap.InstanceReferenceMapEncoder;
import com.oracle.svm.guest.staging.core.heap.Pod;
import com.oracle.svm.core.heap.ReferenceMapEncoder;
import com.oracle.svm.guest.staging.core.heap.ReferenceMapIndex;
import com.oracle.svm.core.heap.SubstrateReferenceMap;
import com.oracle.svm.core.hub.ImageReflectionMetadata;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.invoke.ResolvedMember;
import com.oracle.svm.core.jdk.Resources;
import com.oracle.svm.core.jdk.UninterruptibleUtils;
import com.oracle.svm.core.jdk.localization.bundles.DelayedBundle;
import com.oracle.svm.core.jdk.localization.bundles.ExtractedBundle;
import com.oracle.svm.core.jni.JNITestingBackdoor;
import com.oracle.svm.core.jni.headers.JNIFunctionPointerTypes;
import com.oracle.svm.core.jvmstat.PerfUnit;
import com.oracle.svm.core.jvmstat.PerfVariability;
import com.oracle.svm.core.log.DebugLog;
import com.oracle.svm.core.methodhandles.MethodHandleLinkInfo;
import com.oracle.svm.core.os.RawFileOperationSupport;
import com.oracle.svm.core.reflect.ReflectionIntrospectorImpl;
import com.oracle.svm.core.stringformat.StringFormat;
import com.oracle.svm.core.stringformat.StringFormatPhase;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator;
import com.oracle.svm.core.thread.SafepointCheckCounter;
import com.oracle.svm.core.util.ByteArrayReader;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointSetup;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.heap.FillerArray;
import com.oracle.svm.guest.staging.core.heap.SmallestPossibleObject;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.core.thread.OSThreadHandle;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.guest.staging.util.ClassKeyEquivalence;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.jdk.localization.LocalizationFeature;
import com.oracle.svm.sdk.staging.hosted.layeredimage.LayeredCompilationSupport;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionValues;
import jdk.internal.misc.Unsafe;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
public class InitialLayerFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(Feature.IsInConfigurationAccess access) {
        return ImageLayerBuildingSupport.buildingInitialLayer();
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        DuringSetupAccessImpl access = (DuringSetupAccessImpl) a;
        /*
         * Make sure that critical VM components are included in the base layer by registering
         * runtime APIs as entry points. Although the types below are part of java.base, so they
         * would anyway be included in every base layer created with module=java.base, this ensures
         * that the base layer is usable regardless of the class inclusion policy.
         */
        var compilationSupport = LayeredCompilationSupport.singleton();
        /* Keep the generated type switch with the initial-layer reflection implementation. */
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(ReflectionIntrospectorImpl.class, "isInvocable", Executable.class), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(Unsafe.class, "getUnsafe"), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(Unsafe.class, "allocateInstance", Class.class), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(Runtime.class, "getRuntime"), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(Runtime.class, "gc"), PINNED_TO_INITIAL_LAYER);
        /*
         * A library initialized by the application must be recorded without calling JNI_OnLoad
         * again. Keep the initialize=false path in the base's shared library loader even if all
         * initial-layer callers request initialization.
         */
        Class<?> librarySupport = ReflectionUtil.lookupClass("com.oracle.svm.core.jdk.NativeLibrarySupport");
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(librarySupport, "registerInitializedLibrary", String.class), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(Class.class, "getResource", String.class), PINNED_TO_INITIAL_LAYER);
        Class<?> runtimeOptionSupportImpl = ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.option.RuntimeOptionsSupportImpl");
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(runtimeOptionSupportImpl, "get", String.class), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(OptionKey.class, "getValue", OptionValues.class), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(ReflectionUtil.lookupMethod(RuntimeStateTrimConfig.Builder.class, "build"), PINNED_TO_INITIAL_LAYER);
        GuestAccess guestAccess = GuestAccess.get();
        // C enum conversions live in guest staging, which does not depend on the layered SDK.
        for (ResolvedJavaMethod conversion : guestAccess.lookupType(CEnumRuntimeData.class).getDeclaredMethods(false)) {
            if (conversion.isPublic() && !conversion.isStatic()) {
                compilationSupport.registerCompilationBehavior(getRequiredJavaMethod(conversion), PINNED_TO_INITIAL_LAYER);
            }
        }
        ResolvedJavaType dynamicHubType = guestAccess.lookupType(DynamicHub.class);
        compilationSupport.registerCompilationBehavior(getRequiredJavaMethod(guestAccess.lookupMethod(dynamicHubType, "createEnumConstantsSupplier", Method.class)), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(getRequiredJavaMethod(guestAccess.lookupMethod(dynamicHubType, "createEnumConstantsErrorSupplier", String.class)), PINNED_TO_INITIAL_LAYER);
        compilationSupport.registerCompilationBehavior(getRequiredJavaMethod(guestAccess.lookupMethod(dynamicHubType, "getClasses")), PINNED_TO_INITIAL_LAYER);

        AnalysisMetaAccess metaAccess = access.getMetaAccess();
        registerAnnotationAndProxy(access, GuestAccess.elements().Uninterruptible);
        registerAnnotationAndProxy(access, guestAccess.lookupType(SubstrateForeignCallTarget.class));
        metaAccess.lookupJavaType(UninterruptibleUtils.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(com.oracle.svm.guest.staging.core.jdk.UninterruptibleUtils.CodeUtil.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(BootstrapMethodInfo.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(BootstrapMethodInfo.ExceptionWrapper.class).registerAsInstantiated("Core type");
        /*
         * Reach the launcher type and the receiver of the pinned startup methods here. The Java
         * main entry points and their method handles belong to the application layer.
         */
        access.getUniverse().lookup(guestAccess.lookupType(com.oracle.svm.guest.staging.JavaMainWrapper.class)).registerAsReachable("Java main launcher");
        metaAccess.lookupJavaType(com.oracle.svm.core.JavaMainWrapper.class).registerAsInstantiated("Java main startup receiver");
        metaAccess.lookupJavaType(UnmanagedMemory.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(UnmanagedMemoryUtil.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(OSThreadHandle.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.jdk.Util_java_lang_reflect_Array")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.core.hub.DynamicHub$ClassRedefinedCountAccessors")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.core.hub.DynamicHub$EnumConstantsSupplier")).registerAsReachable("Core type");
        if (Platform.includedIn(Platform.LINUX.class) || Platform.includedIn(Platform.DARWIN.class)) {
            metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.core.posix.headers.Pthread$pthread_t")).registerAsReachable("Core type");
        }
        metaAccess.lookupJavaType(ByteArrayReader.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReferenceMapEncoder.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReferenceMapEncoder.Input.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReferenceMapEncoder.OffsetIterator.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReferenceMapIndex.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.hub.registry.AbstractClassRegistry$InterpreterJNIIdMaps")).registerAsReachable("Core type");
        if (RuntimeCompilation.isEnabled()) {
            registerRuntimeCompilerDependencies(metaAccess);
        }
        metaAccess.lookupJavaType(ResolvedMember.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(MethodHandleLinkInfo.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.thread.ContinuationShadowStack$SavedCarrierState")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.thread.ContinuationShadowStack$Segments")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ContinuationShadowStackAllocator.Backend.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ContinuationShadowStackAllocator.Budget.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.thread.ContinuationShadowStackAllocator$Chunk")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(JNITestingBackdoor.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ClassInitializationInfo.TestingBackdoor.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(SafepointCheckCounter.TestingBackdoor.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(MemoryWalker.ImageHeapRegionVisitor.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(KnownIntrinsics.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(FrameSourceInfo.MethodFlags.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(FutureDefaultsOptions.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(NonSnippetLowerings.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(RawFileOperationSupport.FileCreationMode.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(SmallestPossibleObject.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(FillerArray[].class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(FillerArray[][].class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.methodhandles.RuntimeCallSiteTargetSupport$CallSiteDependencyState")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.GenScavengeMemoryPoolMXBeans$EpsilonMemoryPoolMXBean")).registerAsReachable("Core type");
        // A later Truffle layer embeds the class-key strategy in its node class map.
        metaAccess.lookupJavaType(ClassKeyEquivalence.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(Pod.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(Pod.Builder.class).registerAsInstantiated("Core type");
        // Truffle static shapes can reference the field layout even when Pod factories are unavailable.
        metaAccess.lookupJavaType(Pod.Field.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.jdk.AtomicFieldUpdaterAccessCheck")).registerAsReachable("Core type");
        metaAccess.lookupJavaType(OS.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.HeapImpl$ClassListBuilderVisitor")).registerAsInstantiated("Core type");
        // Layered hub metadata is allocated by the hosted encoder after analysis.
        metaAccess.lookupJavaType(ImageReflectionMetadata.class).registerAsInstantiated("Layered reflection metadata");
        metaAccess.lookupJavaType(ReflectionUtil.ReflectionUtilError.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(CodeReferenceMapEncoder.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(SubstrateReferenceMap.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(SubstrateReferenceMap.SubstrateReferenceMapOffsetIterator.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(InstanceReferenceMapEncoder.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(SubstrateOptions.OptimizationLevel.class).registerAsInstantiated("Core type");
        // Language resources can use outlined data even without a runtime compiler.
        metaAccess.lookupJavaType(OutlinedData.class).registerAsReachable("Core type");
        metaAccess.lookupJavaType(Resources.RequestedPattern.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(DebugLog.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(RuntimeCodeInfoMemory.SizeCounters.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(CEnumArrayLookup.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(CEnumMapLookup.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(CEnumNoLookup.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(PerfVariability.class).registerAsInstantiated("Core type");
        metaAccess.lookupJavaType(PerfUnit.class).registerAsInstantiated("Core type");
        if (LocalizationFeature.Options.LocalizationSubstituteLoadLookup.getValue()) {
            metaAccess.lookupJavaType(ExtractedBundle.class).registerAsInstantiated("Core type");
            metaAccess.lookupJavaType(DelayedBundle.class).registerAsInstantiated("Core type");
        }

        registerAllTypes(metaAccess.lookupJavaType(JNIFunctionPointerTypes.class), t -> t.registerAsReachable("Core type"));
        registerAllTypes(metaAccess.lookupJavaType(CEntryPointOptions.class), t -> t.registerAsReachable("Core type"));

        pinDeclaredMethodsToInitialLayer(metaAccess.lookupJavaType(CEntryPointSetup.class));
        if (StringFormatPhase.Options.IntrinsifyStringFormat.getValue()) {
            /*
             * Compile the four methods called by StringFormatPhase in the initial layer.
             * Register them as analysis roots so their parameter analysis uses the declared
             * types instead of only the inputs supplied by initial-layer callers. Later
             * layers reuse these methods and can introduce calls with different inputs.
             */
            for (AnalysisMethod method : metaAccess.lookupJavaType(StringFormat.class).getDeclaredMethods(false)) {
                if (!method.isPrivate() && (method.getName().equals("format") || method.getName().equals("formatWithFormatterFallback"))) {
                    method.setPinnedToInitialLayer();
                }
            }
        }
    }

    /** Closed VM dependencies of code installation and Serial GC lowering. */
    private static void registerRuntimeCompilerDependencies(AnalysisMetaAccess metaAccess) {
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.code.AbstractRuntimeCodeInstaller$InstallCodeOperation")).registerAsInstantiated("Runtime code installation");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.code.CodeInfoTable$InvalidateInstalledCodeOperation")).registerAsInstantiated("Runtime code installation");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.SubstrateOptions$TruffleStableOptions")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.AlignedHeapChunk$AlignedHeader")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.HeapChunk$Header")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.HeapChunk$HeaderPadding")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.HeapChunk$HeaderPaddingSizeProvider")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.MarkStack$Segment")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.genscavenge.UnalignedHeapChunk$UnalignedHeader")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.hub.DynamicHubUtils")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.hub.InteriorObjRefWalker$1")).registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.interpreter.InterpreterEnterStub")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.core.interpreter.InterpreterEnterStub")).getArrayClass().registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.graal.isolated.IsolatedObjectConstant")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.SubstrateGCOptions$OutlineWriteBarriers")).registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.SubstrateGCOptions$OutlineWriteBarriers")).getArrayClass().registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.SubstrateGCOptions$TLABPolicy")).registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.SubstrateGCOptions$TLABPolicy")).getArrayClass().registerAsInstantiated("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.guest.staging.reflect.RuntimeConstantPool")).registerAsReachable("Runtime compiler dependency");
        metaAccess.lookupJavaType(ReflectionUtil.lookupClass("com.oracle.svm.shared.util.LogUtils")).registerAsReachable("Runtime compiler dependency");
    }

    private static Executable getRequiredJavaMethod(ResolvedJavaMethod method) {
        return Objects.requireNonNull(OriginalMethodProvider.getJavaMethod(method), "Initial-layer registration requires an original Java method");
    }

    /* Reading a core annotation in an extension can instantiate its proxy for the first time. */
    private static void registerAnnotationAndProxy(DuringSetupAccessImpl setup, ResolvedJavaType annotationType) {
        setup.getUniverse().lookup(annotationType).registerAsReachable("Core type");

        GuestAccess access = GuestAccess.get();
        MetaAccessProvider metaAccess = access.getProviders().getMetaAccess();
        ConstantReflectionProvider constantReflection = access.getProviders().getConstantReflection();

        ResolvedJavaMethod getProxyClassMethod = JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, access.elements.java_lang_reflect_Proxy, "getProxyClass", ClassLoader.class, Class[].class);
        ResolvedJavaMethod appClassLoaderMethod = JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, access.elements.jdk_internal_loader_ClassLoaders, "appClassLoader");

        JavaConstant appClassLoader = access.invoke(appClassLoaderMethod, null);
        JavaConstant interfaces = access.asArrayConstant(access.elements.java_lang_Class, constantReflection.asJavaClass(annotationType));

        JavaConstant proxyClass = access.invoke(getProxyClassMethod, null, appClassLoader, interfaces);
        setup.getUniverse().lookup(constantReflection.asJavaType(proxyClass)).registerAsInstantiated("Core type");
    }

    public static void registerAllTypes(AnalysisType type, Consumer<AnalysisType> registration) {
        registration.accept(type);
        for (AnalysisType nestedType : type.getDeclaredTypes()) {
            registerAllTypes(nestedType, registration);
        }
    }

    private static void pinDeclaredMethodsToInitialLayer(AnalysisType type) {
        for (AnalysisMethod method : type.getDeclaredMethods(false)) {
            method.setPinnedToInitialLayer();
        }
        for (AnalysisType nestedType : type.getDeclaredTypes()) {
            pinDeclaredMethodsToInitialLayer(nestedType);
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        // GR-71504 automatically detect accesses to fields of application layer only singletons
        access.registerAsUnsafeAccessed(ReflectionUtil.lookupField(RuntimeOptionValues.class, "v"));
    }
}
