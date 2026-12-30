/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.fieldvaluetransformer.FieldValueTransformerWithAvailability;
import com.oracle.svm.core.fieldvaluetransformer.JavaConstantWrapper;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.jdk.ResourceLoaderKeys;
import com.oracle.svm.hosted.imagelayer.CrossLayerConstantRegistry;
import com.oracle.svm.hosted.jdk.HostedClassLoaderPackageManagement;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.guest.staging.core.classinitialization.ClassInitializationInfo;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIFieldValueTransformer;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.loader.ClassLoaders;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
public class ClassLoaderFeature implements InternalFeature {

    private static final String APP_PACKAGE_KEY_NAME = "ClassLoader.Packages#App";
    private static final String PLATFORM_PACKAGE_KEY_NAME = "ClassLoader.Packages#Platform";
    private static final String BOOT_PACKAGE_KEY_NAME = "ClassLoader.Packages#Boot";

    /**
     * Field {@link NativeImageSystemClassLoader#defaultSystemClassLoader} contains the original
     * {@code jdk.internal.loader.ClassLoaders.AppClassLoader} of the VM that runs the builder. This
     * is what we want in the image.
     */
    private static final ClassLoader appClassLoader = NativeImageSystemClassLoader.singleton().defaultSystemClassLoader;

    private static final ClassLoader platformClassLoader = ClassLoaders.platformClassLoader();
    private static final ClassLoader bootClassLoader = BootLoaderSupport.getBootLoader();

    public static ClassLoader getRuntimeClassLoader(ClassLoader original) {
        if (replaceWithAppClassLoader(original)) {
            return appClassLoader;
        }

        return original;
    }

    private static boolean replaceWithAppClassLoader(ClassLoader loader) {
        // A compiled builder has its own wrapper. The bootstrap wrapper is replaced by the
        // application loader in the image heap and cannot be retained as a hosted constant.
        NativeImageSystemClassLoader nativeImageSystemClassLoader = NativeImageSystemClassLoader.singleton();
        if (loader == nativeImageSystemClassLoader) {
            return true;
        }
        if (nativeImageSystemClassLoader.isNativeImageClassLoader(loader)) {
            return true;
        }
        return false;
    }

    private Object runtimeClassLoaderObjectReplacer(Object replaceCandidate) {
        if (replaceCandidate instanceof ClassLoader loader) {
            return getRuntimeClassLoader(loader);
        }
        return replaceCandidate;
    }

    JavaConstant replaceClassLoadersWithLayerConstant(CrossLayerConstantRegistry registry, Object object) {
        if (object instanceof ClassLoader loader) {
            if (replaceWithAppClassLoader(loader) || loader == appClassLoader) {
                return registry.getConstant(ResourceLoaderKeys.APP);
            } else if (loader == platformClassLoader) {
                return registry.getConstant(ResourceLoaderKeys.PLATFORM);
            } else if (loader == bootClassLoader) {
                return registry.getConstant(ResourceLoaderKeys.BOOT);
            } else if (HostedClassLoaderPackageManagement.singleton().isApplicationLoader(loader)) {
                // These instances remain local even during the final scan, after serialization
                // metadata has been sealed.
                return null;
            } else if (HostedClassLoaderPackageManagement.isGeneratedSerializationClassLoader(loader)) {
                return registry.getConstant(HostedClassLoaderPackageManagement.getClassLoaderSerializationLookupKey(loader));
            } else {
                throw VMError.shouldNotReachHere("Currently unhandled class loader seen in extension layer: %s", loader);
            }
        }

        return null;
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ResourceLoaderKeys.initializeHostedResourceLoaderSupport(appClassLoader, platformClassLoader, bootClassLoader, ClassLoaderFeature::getRuntimeClassLoader);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var initialize = guest.lookupMethod(guest.lookupType(ResourceLoaderKeys.class), "initializeGuestResourceLoaderSupport", ClassLoader.class);
            guest.invokeStatic(initialize, BootLoaderSupport.getGuestBootLoader());
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        var packageManager = HostedClassLoaderPackageManagement.singleton();
        var registry = CrossLayerConstantRegistry.singletonOrNull();
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            packageManager.initialize(appClassLoader, registry);
        }

        var accessImpl = (FeatureImpl.DuringSetupAccessImpl) access;
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            // Only the two builder loaders recognized by replaceWithAppClassLoader need remapping.
            accessImpl.registerTypedObjectReplacer(this::runtimeClassLoaderObjectReplacer, NativeImageSystemClassLoader.class, NativeImageClassLoader.class);
            if (ImageLayerBuildingSupport.buildingInitialLayer()) {
                accessImpl.registerObjectReachabilityHandler(classLoader -> {
                    if (HostedClassLoaderPackageManagement.isGeneratedSerializationClassLoader(classLoader)) {
                        registry.registerHeapConstant(HostedClassLoaderPackageManagement.getClassLoaderSerializationLookupKey(classLoader), classLoader);
                    }
                }, ClassLoader.class);
            }
        } else {
            var hostedValuesProvider = accessImpl.getUniverse().getHostedValuesProvider();
            var elements = GuestAccess.elements();
            var hostVM = accessImpl.getHostVM();
            // GR-72593: Layer lookups still require the hosted loaders and packages.
            accessImpl.registerJVMCIObjectToConstantReplacer(constant -> {
                if (hostVM.isRelocatedPointer(constant)) {
                    return null;
                }
                if (elements.java_lang_ClassLoader.isInstance(constant)) {
                    return (ImageHeapConstant) replaceClassLoadersWithLayerConstant(registry, hostedValuesProvider.asObject(ClassLoader.class, constant));
                }
                if (elements.java_lang_Package.isInstance(constant)) {
                    return packageManager.replaceWithPriorLayerPackage(hostedValuesProvider.asObject(Package.class, constant));
                }
                return null;
            });
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        var config = (FeatureImpl.BeforeAnalysisAccessImpl) access;
        GuestAccess guest = GuestAccess.get();
        var loaderType = guest.lookupType(ClassLoader.class);
        var parallelLoadersType = guest.lookupBootClassLoaderType("java.lang.ClassLoader$ParallelLoaders");
        var parallelLoaders = new ParallelLoaderTypesTransformer(config.getHostVM(), parallelLoadersType);
        config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(parallelLoadersType, "loaderTypes"), parallelLoaders);
        if (RuntimeClassLoading.isSupported()) {
            parallelLoaders.reachableTypes.add(config.asAnalysisType(loaderType));
            config.registerSubtypeReachabilityHandler((_, type) -> parallelLoaders.reachableTypes.add(config.asAnalysisType(type)), loaderType);
        }
        var packagesField = JVMCIReflectionUtil.getUniqueDeclaredField(loaderType, "packages");
        if (!ImageLayerBuildingSupport.buildingImageLayer()) {
            config.registerFieldValueTransformer(packagesField, new TraditionalPackageMapTransformer());
        } else if (ImageLayerBuildingSupport.buildingInitialLayer()) {
            config.registerFieldValueTransformer(packagesField, new InitialLayerPackageMapTransformer());
        } else {
            // Only explicitly registered application loaders have local package maps in extensions.
            config.registerFieldValueTransformer(packagesField, new ApplicationLayerPackageMapTransformer());
        }

        if (ImageLayerBuildingSupport.buildingInitialLayer()) {
            /*
             * Note we cannot register these heap constants until the field value transformer has
             * been registered. Otherwise there is a race between this feature and
             * ObservableImageHeapMapProviderImpl#beforeAnalysis, as during heap scanning all
             * fieldValueInterceptors will be computed for the scanned objects.
             */
            var registry = CrossLayerConstantRegistry.singletonOrNull();
            registry.registerHeapConstant(ResourceLoaderKeys.APP, appClassLoader);
            registry.registerHeapConstant(ResourceLoaderKeys.PLATFORM, platformClassLoader);
            registry.registerHeapConstant(ResourceLoaderKeys.BOOT, bootClassLoader);
            registry.registerFutureHeapConstant(APP_PACKAGE_KEY_NAME, config.getMetaAccess().lookupJavaType(ConcurrentHashMap.class));
            registry.registerFutureHeapConstant(PLATFORM_PACKAGE_KEY_NAME, config.getMetaAccess().lookupJavaType(ConcurrentHashMap.class));
            registry.registerFutureHeapConstant(BOOT_PACKAGE_KEY_NAME, config.getMetaAccess().lookupJavaType(ConcurrentHashMap.class));
        }

        if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            /*
             * We need to scan this because the final package info cannot be installed until after
             * analysis has completed.
             */
            ScanReason reason = new OtherReason("Manual rescan triggered from " + ClassLoaderFeature.class);
            config.rescanObject(HostedClassLoaderPackageManagement.singleton().getPriorAppClassLoaderPackages(), reason);
            config.rescanObject(HostedClassLoaderPackageManagement.singleton().getPriorPlatformClassLoaderPackages(), reason);
            config.rescanObject(HostedClassLoaderPackageManagement.singleton().getPriorBootClassLoaderPackages(), reason);
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        // Register the future constant
        if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            var registry = CrossLayerConstantRegistry.singletonOrNull();
            registry.finalizeFutureHeapConstant(APP_PACKAGE_KEY_NAME, HostedClassLoaderPackageManagement.singleton().getAppClassLoaderPackages());
            registry.finalizeFutureHeapConstant(PLATFORM_PACKAGE_KEY_NAME, HostedClassLoaderPackageManagement.singleton().getPlatformClassLoaderPackages());
            registry.finalizeFutureHeapConstant(BOOT_PACKAGE_KEY_NAME, HostedClassLoaderPackageManagement.singleton().getBootClassLoaderPackages());
        }
    }

    /// Preserve registrations for image-resident classes without retaining the builder's loaders.
    /// Runtime-initialized classes register when their class initializer runs in the image.
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jvmci-25.6-b27/src/java.base/share/classes/java/lang/ClassLoader.java#L247-L287")
    private static final class ParallelLoaderTypesTransformer implements JVMCIFieldValueTransformer {
        private final SVMHost hostVM;
        private final ResolvedJavaType parallelLoadersType;
        private final Set<AnalysisType> reachableTypes = ConcurrentHashMap.newKeySet();

        private ParallelLoaderTypesTransformer(SVMHost hostVM, ResolvedJavaType parallelLoadersType) {
            this.hostVM = hostVM;
            this.parallelLoadersType = parallelLoadersType;
        }

        @Override
        public boolean isAvailable() {
            return !RuntimeClassLoading.isSupported() || BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            GuestAccess guest = GuestAccess.get();
            var newSet = guest.lookupMethod(guest.lookupType(Collections.class), "newSetFromMap", Map.class);
            JavaConstant result = guest.invokeStatic(newSet, JVMCIReflectionUtil.newInstance(guest.lookupType(WeakHashMap.class)));
            if (RuntimeClassLoading.isSupported()) {
                /* The JDK accessor synchronizes on the guest registry. Use the image hub for simulated initialization. */
                var isRegistered = guest.lookupMethod(parallelLoadersType, "isRegistered", Class.class);
                var getInfo = guest.lookupMethod(DynamicHubUtils.guestType(), "getClassInitializationInfo");
                var isBuildTimeInitialized = guest.lookupMethod(guest.lookupType(ClassInitializationInfo.class), "isBuildTimeInitialized");
                var add = guest.lookupMethod(guest.lookupType(Set.class), "add", Object.class);
                for (AnalysisType type : reachableTypes) {
                    JavaConstant mirror = guest.getProviders().getConstantReflection().asJavaClass(OriginalClassProvider.getOriginalType(type));
                    if (guest.invokeStatic(isRegistered, mirror).asBoolean() &&
                                    guest.invoke(isBuildTimeInitialized, guest.invoke(getInfo, hostVM.dynamicHubConstant(type))).asBoolean()) {
                        guest.invoke(add, result, mirror);
                    }
                }
            }
            return result;
        }
    }

    abstract static class PackageMapTransformer implements FieldValueTransformerWithAvailability {
        // JVMCI migration blocked by GR-72593: Migrate ClassLoaderFeature to terminus

        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        Object doTransform(Object receiver, Object originalValue) {
            assert receiver instanceof ClassLoader : receiver;
            assert originalValue instanceof ConcurrentHashMap : "Underlying representation has changed: " + originalValue;

            /* Retrieving initial package state for this class loader. */
            ConcurrentHashMap<String, Package> packages = HostedClassLoaderPackageManagement.singleton().getRegisteredPackages((ClassLoader) receiver);
            /* If no package state is available then we must create a clean state. */
            return packages == null ? new ConcurrentHashMap<>() : packages;
        }
    }

    static final class TraditionalPackageMapTransformer implements JVMCIFieldValueTransformer {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            return HostedClassLoaderPackageManagement.singleton().getGuestPackages(receiver);
        }
    }

    static final class ApplicationLayerPackageMapTransformer extends PackageMapTransformer {
        @Override
        public Object transform(Object receiver, Object originalValue) {
            return doTransform(receiver, originalValue);
        }
    }

    static final class InitialLayerPackageMapTransformer extends PackageMapTransformer {
        final CrossLayerConstantRegistry registry = CrossLayerConstantRegistry.singletonOrNull();

        @Override
        public Object transform(Object receiver, Object originalValue) {
            if (receiver == appClassLoader) {
                /*
                 * This map will be assigned within the application layer. Within this layer we
                 * register a relocatable constant.
                 */
                return new JavaConstantWrapper(registry.getConstant(APP_PACKAGE_KEY_NAME));
            } else if (receiver == platformClassLoader) {
                return new JavaConstantWrapper(registry.getConstant(PLATFORM_PACKAGE_KEY_NAME));
            } else if (receiver == bootClassLoader) {
                return new JavaConstantWrapper(registry.getConstant(BOOT_PACKAGE_KEY_NAME));
            }

            return doTransform(receiver, originalValue);
        }
    }
}
