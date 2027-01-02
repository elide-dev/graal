/*
 * Copyright (c) 2021, 2027, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import static com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHereAtRuntime;

import java.lang.module.Configuration;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.module.ResolutionException;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.FieldValueTransformer;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.NativeImageClassLoaderOptions;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.encoder.SymbolEncoder;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.core.fieldvaluetransformer.JavaConstantWrapper;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.LayeredModuleSingleton;
import com.oracle.svm.core.jdk.ModuleNameMap;
import com.oracle.svm.core.jdk.ModuleTargetSet;
import com.oracle.svm.core.jdk.Resources;
import com.oracle.svm.core.util.HostedSubstrateUtil;
import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.guest.staging.core.jdk.ResetModuleReferenceLocation;
import com.oracle.svm.guest.staging.core.jdk.RuntimeBootLayer;
import com.oracle.svm.guest.staging.core.jdk.RuntimeClassLoaderValueSupport;
import com.oracle.svm.guest.staging.option.RuntimeBootModuleLayerOptions;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.hosted.FeatureImpl.AfterAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.AnalysisAccessBase;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.NativeImageClassLoaderSupport.AddExportsAndOpensAndReadsFormatValue;
import com.oracle.svm.hosted.imagelayer.CrossLayerConstantRegistryFeature;
import com.oracle.svm.hosted.reflect.proxy.ProxyRenamingSubstitutionProcessor;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.HostedModuleSupport;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.internal.loader.BuiltinClassLoader;
import jdk.internal.loader.ClassLoaderValue;
import jdk.internal.loader.ClassLoaders;
import jdk.internal.module.DefaultRoots;
import jdk.internal.module.ModuleBootstrap;
import jdk.internal.module.ModuleLoaderMap;
import jdk.internal.module.ModuleReferenceImpl;
import jdk.internal.module.ServicesCatalog;
import jdk.internal.module.SystemModuleFinders;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * This feature:
 * <ul>
 * <li>synthesizes the runtime boot module layer and all reachable module layers initialized at
 * image-build time</li>
 * <li>replicates build-time module relations at runtime (i.e., reads, opens and exports)</li>
 * <li>an object replacer that replaces references to hosted modules with appropriate runtime module
 * instances</li>
 * </ul>
 * <p>
 * This feature synthesizes the runtime module layers by using type reachability information. If a
 * type is reachable, its module is also reachable and therefore that module should be included in
 * the runtime module layer corresponding to the hosted module layer. Additionally, any required
 * modules (e.g., via {@code requires} keyword) will also be included.
 * </p>
 * <p>
 * Modules with the same module name can be loaded by different classloaders, therefore this feature
 * keeps track of the runtime modules, separately for every loader. Mappings from module name to
 * module loader are calculated based on the hosted module layer information. This ensures that the
 * mapping is correct, i.e., there cannot exist two different mappings for the same module name,
 * otherwise the mapping used in the hosted module layer would have the same problem.
 * </p>
 * <p>
 * The configuration for the runtime boot module layer is synthesized using the module reachability
 * data provided to us by the analysis as resolve roots. Runtime boot module configuration is
 * special because it needs to include modules from the module layer used for image build. For all
 * other module layers, it is sufficient to reuse hosted configurations.
 * </p>
 * <p>
 * This feature purposefully avoids public API for module layer creation, such as
 * {@link ModuleLayer#defineModulesWithOneLoader(Configuration, ClassLoader)}, because as a side
 * effect these methods create a new class loader. Instead, this feature uses a private
 * {@link ModuleLayer} constructor to construct the {@link ModuleLayer} instance. This instance
 * needs to be patched to use the runtime module layer configuration and name-to-module mappings.
 * This behavior should be updated if JDK-8277013 gets resolved, which will greatly simplify
 * name-to-module mapping synthesizing.
 * </p>
 */
@AutomaticallyRegisteredFeature
@SuppressWarnings("unused")
public class ModuleLayerFeature implements InternalFeature {
    private ModuleLayerFeatureUtils moduleLayerFeatureUtils;
    private ModuleLayer bootLayer;
    private IsolatedModuleLayer isolated;

    private final ScanReason scanReason = new OtherReason("Manual rescan triggered from " + ModuleLayerFeature.class);

    @Override
    public void duringSetup(DuringSetupAccess access) {
        FeatureImpl.DuringSetupAccessImpl accessImpl = (FeatureImpl.DuringSetupAccessImpl) access;
        moduleLayerFeatureUtils = new ModuleLayerFeatureUtils(accessImpl.imageClassLoader);
        Resources.currentLayer().setHostedToRuntimeModuleMapper(m -> moduleLayerFeatureUtils.getOrCreateRuntimeModuleForHostedModule(m, accessImpl));

        /*
         * Register an object replacer that will ensure all references to hosted module instances
         * are replaced with the appropriate runtime module instance.
         */
        if (GuestAccess.get().isFullyIsolated()) {
            isolated = new IsolatedModuleLayer(accessImpl.imageClassLoader, moduleLayerFeatureUtils.everyoneModule, moduleLayerFeatureUtils.allUnnamedModule, scanReason);
            registerGuestClassModules(accessImpl);
            accessImpl.imageClassLoader.setResourceModuleLookup(moduleLayerFeatureUtils::moduleForGuestType, moduleLayerFeatureUtils::findImageModule, isolated::module);
        } else {
            if (ImageLayerBuildingSupport.lastImageBuild()) {
                // Application-layer singleton keys must match the concrete implementation class.
                ImageSingletons.add(RuntimeBootLayer.class, new RuntimeBootLayer());
            }
            accessImpl.registerTypedObjectReplacer(source -> replaceHostedModules(source, accessImpl), Module.class, Class.class, DynamicHub.class);
        }
    }

    /**
     * A class or hub can be the only reference to its module. Observe it in the guest while the
     * runtime module registry still uses builder-side loaders and descriptors. The class or hub
     * itself must be preserved, even when the module field is unreachable.
     */
    private void registerGuestClassModules(FeatureImpl.DuringSetupAccessImpl access) {
        GuestAccess guest = GuestAccess.get();
        var classType = guest.elements.java_lang_Class;
        var hubType = DynamicHubUtils.guestType();
        var classGetModule = guest.lookupMethod(classType, "getModule");
        var hubGetModule = guest.lookupMethod(hubType, "getModule");
        var hostVM = access.getHostVM();
        Map<JavaConstant, JavaConstant> registered = new ConcurrentHashMap<>();
        var moduleType = guest.lookupType(Module.class);
        access.registerJVMCIObjectReplacer(source -> {
            if (!hostVM.isRelocatedPointer(source)) {
                boolean isModule = moduleType.isInstance(source);
                var getModule = classType.isInstance(source) ? classGetModule : hubType.isInstance(source) ? hubGetModule : null;
                if (isModule || getModule != null) {
                    JavaConstant original = isModule ? source : guest.invoke(getModule, source);
                    if (!original.isNull() && !isolated.isRuntimeModule(original)) {
                        JavaConstant replacement = registered.computeIfAbsent(original, module -> moduleLayerFeatureUtils.registerGuestModule(module, access));
                        if (isModule) {
                            return replacement;
                        }
                    }
                }
            }
            return source;
        });
    }

    private Object replaceHostedModules(Object source, AnalysisAccessBase access) {
        if (source instanceof Module module) {
            return moduleLayerFeatureUtils.getOrCreateRuntimeModuleForHostedModule(module, access);
        } else if (source instanceof Class<?> clazz) {
            /*
             * If the field Class(=DynamicHub).module is not reachable, we do not see all Module
             * instances directly. So we also need to scan the module in Class/DynamicHub objects.
             */
            moduleLayerFeatureUtils.getOrCreateRuntimeModuleForHostedModule(clazz.getModule(), access);
        } else if (source instanceof DynamicHub hub) {
            moduleLayerFeatureUtils.getOrCreateRuntimeModuleForHostedModule(hub.getModule(), access);
        }
        return source;
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        List<Module> bootLayerAutomaticModules = ModuleLayer.boot().modules()
                        .stream()
                        .filter(m -> m.isNamed() && m.getDescriptor().isAutomatic())
                        .toList();
        if (!bootLayerAutomaticModules.isEmpty()) {
            LogUtils.warning(
                            "Detected automatic module(s) on the module-path of the image builder:%n%s%nExtending the image builder with automatic modules is not supported and might result in failed build. " +
                                            "This is probably caused by specifying a jar-file that is not a proper module on the module-path. " +
                                            "Please ensure that only proper modules are found on the module-path.",
                            bootLayerAutomaticModules.stream().map(ModuleLayerFeatureUtils::formatModule).collect(Collectors.joining(System.lineSeparator())));
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        BeforeAnalysisAccessImpl access = (BeforeAnalysisAccessImpl) a;
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            AnalysisType futureType = access.getMetaAccess().lookupJavaType(HashMap.class);
            access.registerFieldValueTransformer(moduleLayerFeatureUtils.moduleOpenPackagesField, new LayerPackagesTransformer(PackageType.OPENED, futureType));
            access.registerFieldValueTransformer(moduleLayerFeatureUtils.moduleExportedPackagesField, new LayerPackagesTransformer(PackageType.EXPORTED, futureType));
        } else if (isolated == null) {
            // IsolatedModuleLayer materializes the configuration in the guest VM.
            // The JDK stores the same local modules in two independently hashed tables.
            var indexes = new ConcurrentHashMap<Configuration, ModuleNameMap>();
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(Configuration.class, "nameToModule"),
                            (receiver, original) -> indexes.computeIfAbsent((Configuration) receiver, ModuleNameMap::new));
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(Configuration.class, "modules"),
                            (receiver, original) -> indexes.computeIfAbsent((Configuration) receiver, ModuleNameMap::new).moduleSet());
        }

        GuestAccess guest = GuestAccess.get();
        ModuleLayer prototype = scanRuntimeBootLayerPrototype(access);
        if (isolated == null) {
            scanRuntimeClassLoaderValueMapPrototype(access, prototype);
            access.registerFieldValueTransformer(moduleLayerFeatureUtils.builtinClassLoaderPackageToModuleField, (receiver, originalValue) -> moduleLayerFeatureUtils.runtimePackageToModule);
        } else {
            access.imageClassLoader.classLoaderSupport.resolveImageGrants(prototype::findModule);
            JavaConstant runtimeLayer = isolated.materialize(prototype, access, shouldCompactModuleMetadata());
            var bootLayerField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(RuntimeBootLayer.class), "bootLayer");
            /*
             * Preserving java.lang also exposes System.bootLayer. Its original value includes
             * VMAccess implementation modules. Match ModuleLayer.boot() and publish the final
             * runtime layer only after the prototype has been replaced.
             */
            var systemBootLayer = JVMCIReflectionUtil.getUniqueDeclaredField(guest.elements.java_lang_System, "bootLayer");
            access.registerJVMCIReachabilityHandler(_ -> access.rescanConstant(runtimeLayer, scanReason), bootLayerField, systemBootLayer);
            access.registerFieldValueTransformer(systemBootLayer, new JVMCIFieldValueTransformerWithAvailability() {
                @Override
                public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                    return guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeBootLayer.class), "get"));
                }

                @Override
                public boolean isAvailable() {
                    return BuildPhaseProvider.isHostedUniverseBuilt();
                }
            });
            JavaConstant prototypeMap = GuestClassLoaderValueSupport.createPrototype(runtimeLayer);
            var clvField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(ClassLoader.class), "classLoaderValueMap");
            access.registerJVMCIReachabilityHandler(_ -> access.rescanConstant(prototypeMap, scanReason), clvField);
            access.registerFieldValueTransformer(guest.lookupField(moduleLayerFeatureUtils.builtinClassLoaderPackageToModuleField), (receiver, originalValue) -> isolated.packageToModule());
            access.registerFieldValueTransformer(guest.lookupField(moduleLayerFeatureUtils.builtinClassLoaderNameToModuleField), isolated::loaderModules);
        }

        ModuleFinder finder = isolated == null ? access.imageClassLoader.classLoaderSupport.modulepathModuleFinder : access.imageClassLoader.guestModules;
        JavaConstant transformer = ModuleLayerFeatureUtils.createModuleReferenceLocationTransformer(finder.findAll());
        for (Field field : List.of(moduleLayerFeatureUtils.moduleReferenceLocationField, moduleLayerFeatureUtils.moduleReferenceImplLocationField,
                        moduleLayerFeatureUtils.jarModuleReaderJfField, moduleLayerFeatureUtils.jarModuleReaderUriField, moduleLayerFeatureUtils.moduleReference1ValFileStringField,
                        moduleLayerFeatureUtils.moduleReference1ValUriField, moduleLayerFeatureUtils.loadedModuleClassCodeSourceURLField, moduleLayerFeatureUtils.loadedModuleClassURIField)) {
            access.registerFieldValueTransformer(guest.lookupField(field), transformer);
        }
    }

    /**
     * This transformer delays the Module#open/exportedPackages fields computation until the
     * application layer.
     */
    static class LayerPackagesTransformer implements FieldValueTransformer {
        final CrossLayerConstantRegistryFeature registry = CrossLayerConstantRegistryFeature.singleton();
        private final PackageType type;
        private final AnalysisType futureType;

        LayerPackagesTransformer(PackageType packageType, AnalysisType futureType) {
            this.type = packageType;
            this.futureType = futureType;
        }

        @Override
        public Object transform(Object receiver, Object originalValue) {
            Module module = (Module) receiver;

            if (!LayeredModuleSingleton.singleton().containsModule(module)) {
                /*
                 * Modules that are not processed by the LayeredModuleSingleton don't need to be
                 * delayed until the application layer.
                 */
                return originalValue;
            }
            /*
             * This key is unique because layered images require all modules to have a different
             * name. This is ensured in LayeredModuleSingleton.setPackages.
             */
            String keyName = type.getModuleKeyName(module);
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                /*
                 * Once the constant is finalized, or if the field was not reachable in any previous
                 * layer, the final constant can be computed and returned.
                 */
                return originalValue;
            } else {
                if (registry.constantExists(keyName)) {
                    return new JavaConstantWrapper(registry.getConstant(keyName));
                } else {
                    if (ProxyRenamingSubstitutionProcessor.isModuleDynamic(module)) {
                        LogUtils.warning("Dynamic module %s was found in runtime module opens/exports, which might lead to missing relations from the shared layers at runtime", module);
                    }
                    return new JavaConstantWrapper(registry.registerFutureHeapConstant(keyName, futureType));
                }
            }
        }

        @Override
        public boolean isAvailable() {
            /*
             * This transformer needs to be computed after all module relations are finalized in the
             * application layer as transformer are computed only once and the value is then cached.
             */
            return ImageLayerBuildingSupport.buildingSharedLayer() || BuildPhaseProvider.isHostedUniverseBuilt();
        }
    }

    private enum PackageType {

        OPENED("opened"),
        EXPORTED("exported");

        private static final String PACKAGE_TYPE_SEPARATOR = ".";

        private final String packageType;

        PackageType(String packageType) {
            this.packageType = packageType;
        }

        public String getModuleKeyName(Module module) {
            return module.getName() + PACKAGE_TYPE_SEPARATOR + packageType;
        }
    }

    /**
     * Generate a temporary module layer to serve as a prototype object for
     * {@link RuntimeBootLayer}.bootLayer. The value doesn't need to actually be set in the
     * field, just scanned such that the analysis sees the deep type hierarchy. The field value
     * wouldn't be processed during analysis anyway since the field is annotated with
     * {@link UnknownObjectField}, only the field declared type is injected in the type flow graphs.
     * The concrete value is set in {@link ModuleLayerFeature#afterAnalysis}. Later when the field
     * is read the lazy value supplier scans the concrete value and patches the shadow heap.
     */
    private ModuleLayer scanRuntimeBootLayerPrototype(BeforeAnalysisAccessImpl accessImpl) {
        Set<String> baseModules = candidateModuleNames(ModuleLayer.boot(), accessImpl.imageClassLoader);
        Function<String, ClassLoader> clf = moduleLayerFeatureUtils::getClassLoaderForBootLayerModule;
        if (isolated != null) {
            clf = name -> moduleLayerFeatureUtils.getClassLoaderForModuleInModuleLayer(ModuleLayer.boot(), name);
        }
        ModuleLayer runtimeBootLayer = synthesizeRuntimeModuleLayer(new ArrayList<>(List.of(ModuleLayer.empty())), accessImpl, accessImpl.imageClassLoader, baseModules, EconomicSet.emptySet(), clf,
                        null);
        if (!ImageLayerBuildingSupport.buildingImageLayer()) {
            // The final module tables are installed after analysis. Show their concrete types on
            // the actual Module fields now, before analysis devirtualizes Map.get / Set.contains.
            try {
                moduleLayerFeatureUtils.orderModuleTables(accessImpl);
            } catch (IllegalAccessException ex) {
                throw VMError.shouldNotReachHere(ex);
            }
        }
        /* Only scan the value if module support is enabled and bootLayer field is reachable. */
        if (isolated == null) {
            accessImpl.registerReachabilityHandler(a -> {
                accessImpl.rescanObject(runtimeBootLayer, scanReason);
                /*
                 * A single prototype lets graph strengthening mistake its configuration, name index
                 * or readability graph for a unique constant. The actual boot configuration is built
                 * after analysis. Scan a second layer with an independent configuration so that the
                 * analysis sees distinct identities all the way from ModuleLayer.cf to the resolved
                 * modules. Neither prototype is installed in the runtime image.
                 */
                var minimal = Configuration.empty().resolve(ModuleFinder.ofSystem(), ModuleFinder.of(), Set.of("java.base"));
                try {
                    accessImpl.rescanObject(moduleLayerFeatureUtils.createNewModuleLayerInstance(minimal), scanReason);
                } catch (ReflectiveOperationException ex) {
                    throw VMError.shouldNotReachHere(ex);
                }
            }, ReflectionUtil.lookupField(RuntimeBootLayer.class, "bootLayer"));
        }
        return runtimeBootLayer;
    }

    /**
     * ClassLoaderValue maps are filled after analysis, but reflective access to {@code ClassLoader}
     * can make those maps part of the hosted heap verification roots. Scan a prototype map early so
     * that the key and value types are admitted before the universe is sealed.
     */
    private void scanRuntimeClassLoaderValueMapPrototype(BeforeAnalysisAccessImpl accessImpl, ModuleLayer runtimeBootLayer) {
        ConcurrentHashMap<Object, Object> prototypeMap = new ConcurrentHashMap<>();
        prototypeMap.put(new ClassLoaderValue<List<ModuleLayer>>(), new CopyOnWriteArrayList<>(List.of(runtimeBootLayer)));
        prototypeMap.put(new ClassLoaderValue<ServicesCatalog>(), ServicesCatalog.create());
        accessImpl.registerReachabilityHandler((a) -> accessImpl.rescanObject(prototypeMap, scanReason), ReflectionUtil.lookupField(ClassLoader.class, "classLoaderValueMap"));
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        AfterAnalysisAccessImpl accessImpl = (AfterAnalysisAccessImpl) access;

        Set<Module> runtimeImageModules = accessImpl.getUniverse().getTypes()
                        .stream()
                        .filter(t1 -> !t1.isInSharedLayer() && typeIsReachable(t1))
                        .map(t -> isolated == null ? OriginalClassProvider.getJavaClass(t).getModule() : moduleLayerFeatureUtils.moduleForGuestType(t))
                        .collect(Collectors.toSet());

        Set<Module> runtimeImageNamedModules = runtimeImageModules.stream().filter(Module::isNamed).collect(Collectors.toSet()); // noEconomicSet(streaming)
        Set<Module> runtimeImageUnnamedModules = runtimeImageModules.stream().filter(Predicate.not(Module::isNamed)).collect(Collectors.toSet()); // noEconomicSet(streaming)

        /*
         * Parse explicitly added modules via --add-modules and add the system modules required by
         * application module-path entries. This is done early as this information is required when
         * filtering the analysis reachable module set.
         */
        Set<String> extraModules = HostedModuleSupport.parseModuleSetModifierProperty(HostedModuleSupport.PROPERTY_IMAGE_EXPLICITLY_ADDED_MODULES);
        extraModules.addAll(accessImpl.imageClassLoader.classLoaderSupport.imageModulePathRequiredSystemModules);
        extraModules.addAll(Resources.getIncludedResourcesModules());
        extraModules.stream().filter(Predicate.not(HostedModuleSupport.nonExplicitModules::contains)).forEach(moduleName -> {
            Optional<Module> module = moduleLayerFeatureUtils.findImageModule(moduleName);
            if (module.isEmpty()) {
                throw VMError.shouldNotReachHere("Explicitly required module " + moduleName + " is not available");
            }
            runtimeImageNamedModules.add(module.get());
        });

        /*
         * We need to include synthetic modules in the runtime module system. Some modules, such as
         * jdk.proxy, are created for all class loaders, so we need to make sure to not include
         * those made for the builder class loader.
         */
        Set<Module> analysisReachableSyntheticModules = runtimeImageNamedModules
                        .stream()
                        .filter(ModuleLayerFeatureUtils::isModuleSynthetic)
                        .filter(m -> m.getClassLoader() != accessImpl.imageClassLoader.getClassLoader())
                        .collect(Collectors.toSet());

        /*
         * Find reachable module layers and process them in order of distance from the boot module
         * layer. This order is important because in order to synthesize a module layer, all of its
         * parent module layers also need to be synthesized as well.
         */
        List<ModuleLayer> reachableModuleLayers = runtimeImageNamedModules
                        .stream()
                        .map(Module::getLayer)
                        .filter(Objects::nonNull)
                        .distinct()
                        .sorted(Comparator.comparingInt(ModuleLayerFeatureUtils::distanceFromBootModuleLayer))
                        .collect(Collectors.toList());

        if (isolated != null) {
            /* Espresso resolves the application module path into its boot layer. */
            reachableModuleLayers = List.of(ModuleLayer.boot());
        } else if (reachableModuleLayers.isEmpty() && ImageLayerBuildingSupport.buildingExtensionLayer()) {
            /*
             * An extension layer can be small enough to have no reachable types from named modules.
             * We still need to synthesize the runtime boot layer, so use the hosted boot layer as
             * the minimal input when no other module layer is reachable.
             */
            reachableModuleLayers = List.of(ModuleLayer.boot());
        }

        /*
         * Remove once GR-44584 is merged. See
         * com.oracle.svm.driver.NativeImage.BuildConfiguration.getImageProvidedJars().
         */
        if (!accessImpl.imageClassLoader.applicationClassPath().isEmpty()) {
            extraModules.add("ALL-MODULE-PATH");
        }

        Set<String> rootModules = calculateRootModules(extraModules);
        List<ModuleLayer> runtimeModuleLayers = synthesizeRuntimeModuleLayers(accessImpl, reachableModuleLayers, runtimeImageNamedModules, analysisReachableSyntheticModules, rootModules);
        ModuleLayer runtimeBootLayer = runtimeModuleLayers.getFirst();
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            SharedLayerBootLayerModulesSingleton.singleton().setBootLayer(runtimeBootLayer);
        }
        if (isolated == null && ImageLayerBuildingSupport.lastImageBuild()) {
            /*
             * In a compiled builder this singleton backs the running generator's ModuleLayer.boot().
             * An isolated build publishes its own layer through IsolatedModuleLayer below. Replacing
             * the builder layer would give newly defined classes different module identities from
             * their already loaded superclasses.
             */
            ImageSingletons.lookup(RuntimeBootLayer.class).setBootLayer(runtimeBootLayer);
        }
        bootLayer = runtimeBootLayer;
        if (isolated == null) {
            RuntimeClassLoaderValueSupport.instance().update(runtimeModuleLayers);
        }

        if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            /*
             * Shared-layer types are excluded from runtimeImageModules above. Their modules still
             * need to acquire visibility changes made while building the application layer, such
             * as opening a JDK package to an application module.
             */
            for (String moduleName : SharedLayerBootLayerModulesSingleton.singleton().getSharedBootLayerModules()) {
                accessImpl.imageClassLoader.findModule(moduleName).ifPresent(runtimeImageNamedModules::add);
            }
        }

        /*
         * Ensure that runtime modules have the same relations (i.e., reads, opens and exports) as
         * the originals.
         */
        replicateVisibilityModifications(runtimeBootLayer, accessImpl, accessImpl.imageClassLoader, runtimeImageNamedModules, runtimeImageUnnamedModules);
        replicateNativeAccess(accessImpl, runtimeImageNamedModules);
        if (isolated != null) {
            VMError.guarantee(runtimeModuleLayers.size() == 1, "Unexpected guest layer hierarchy");
            isolated.publish(isolated.materialize(runtimeBootLayer, accessImpl, shouldCompactModuleMetadata()));
        }
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            /*
             * The packages fields need to be rescanned to ensure that all the future constants are
             * finalized, even if they were not modified in the application layer.
             */
            FeatureImpl.BeforeCompilationAccessImpl access = (FeatureImpl.BeforeCompilationAccessImpl) a;
            CrossLayerConstantRegistryFeature singleton = CrossLayerConstantRegistryFeature.singleton();
            for (var module : LayeredModuleSingleton.singleton().getModules()) {
                finalizeFutureHeapConstant(singleton, module, PackageType.OPENED, moduleLayerFeatureUtils.moduleOpenPackagesField);
                finalizeFutureHeapConstant(singleton, module, PackageType.EXPORTED, moduleLayerFeatureUtils.moduleExportedPackagesField);
            }
        }
    }

    private static void finalizeFutureHeapConstant(CrossLayerConstantRegistryFeature singleton, Module module, PackageType packageType, Field field) {
        String moduleKeyName = packageType.getModuleKeyName(module);
        if (singleton.constantExists(moduleKeyName)) {
            singleton.finalizeFutureHeapConstant(moduleKeyName, ReflectionUtil.readField(Module.class, field.getName(), module));
        }
    }

    private ModuleFinder upgradeModuleFinder() {
        // The guest can replace JDK placeholder modules with different requires directives.
        return NativeImageClassLoaderSupport.finderFor(isolated == null ? "jdk.module.upgrade.path" : "polyglot.java.Properties.jdk.module.upgrade.path");
    }

    /**
     * This method is a custom version of jdk.internal.module.ModuleBootstrap#boot2() used to
     * compute the root module set that should be seen at image runtime. It reuses the same methods
     * as the original (via reflective invokes).
     */
    private Set<String> calculateRootModules(Collection<String> addModules) {
        ModuleFinder upgradeModulePath = upgradeModuleFinder();
        ModuleFinder appModulePath = moduleLayerFeatureUtils.getAppModuleFinder();
        String mainModule = ModuleLayerFeatureUtils.getMainModuleName();
        Set<String> limitModules = HostedModuleSupport.parseModuleSetModifierProperty(HostedModuleSupport.PROPERTY_IMAGE_EXPLICITLY_LIMITED_MODULES);

        Object systemModules = null;
        ModuleFinder systemModuleFinder;

        boolean haveModulePath = appModulePath != null || upgradeModulePath != null;

        if (!haveModulePath && addModules.isEmpty() && limitModules.isEmpty()) {
            systemModules = moduleLayerFeatureUtils.invokeSystemModuleFinderSystemModules(mainModule);
        }
        if (systemModules == null) {
            systemModules = moduleLayerFeatureUtils.invokeSystemModuleFinderAllSystemModules();
        }
        if (systemModules != null) {
            systemModuleFinder = moduleLayerFeatureUtils.invokeSystemModuleFinderOf(systemModules);
        } else {
            systemModuleFinder = SystemModuleFinders.ofSystem();
        }

        /*
         * We need to include module roots required for Native Image to work at runtime.
         */
        // Resolve transitive guest dependencies without adding support modules as application roots.
        ModuleFinder builderModuleFinder = NativeImageClassLoaderSupport.finderFor(isolated == null ? "jdk.module.path" : NativeImageGeneratorRunner.GUEST_SUPPORT_PATH);
        if (builderModuleFinder != null) {
            systemModuleFinder = ModuleFinder.compose(systemModuleFinder, builderModuleFinder);
        }

        if (upgradeModulePath != null) {
            systemModuleFinder = ModuleFinder.compose(upgradeModulePath, systemModuleFinder);
        }

        ModuleFinder finder;
        if (appModulePath != null) {
            finder = ModuleFinder.compose(systemModuleFinder, appModulePath);
        } else {
            finder = systemModuleFinder;
        }

        Set<String> roots = new HashSet<>(); // noEconomicSet(streaming)

        if (mainModule != null) {
            roots.add(mainModule);
        }

        boolean addAllDefaultModules = false;
        boolean addAllSystemModules = false;
        boolean addAllApplicationModules = false;
        for (String mod : addModules) {
            switch (mod) {
                case HostedModuleSupport.MODULE_SET_ALL_DEFAULT:
                    addAllDefaultModules = true;
                    break;
                case HostedModuleSupport.MODULE_SET_ALL_SYSTEM:
                    addAllSystemModules = true;
                    break;
                case HostedModuleSupport.MODULE_SET_ALL_MODULE_PATH:
                    addAllApplicationModules = true;
                    break;
                default:
                    roots.add(mod);
            }
        }

        if (!limitModules.isEmpty()) {
            finder = moduleLayerFeatureUtils.invokeModuleBootstrapLimitFinder(finder, limitModules, roots);
        }

        if (mainModule == null || addAllDefaultModules) {
            roots.addAll(moduleLayerFeatureUtils.invokeDefaultRootsComputeMethod(systemModuleFinder, finder));
        }

        if (addAllSystemModules) {
            ModuleFinder f = finder;
            systemModuleFinder.findAll()
                            .stream()
                            .map(ModuleReference::descriptor)
                            .map(ModuleDescriptor::name)
                            .filter(mn -> f.find(mn).isPresent())
                            .forEach(roots::add);
        }

        if (appModulePath != null && addAllApplicationModules) {
            ModuleFinder f = finder;
            appModulePath.findAll()
                            .stream()
                            .map(ModuleReference::descriptor)
                            .map(ModuleDescriptor::name)
                            .filter(mn -> f.find(mn).isPresent())
                            .forEach(roots::add);
        }

        return roots;
    }

    private static boolean typeIsReachable(AnalysisType t) {
        return t.isReachable() && !t.isArray();
    }

    /*
     * Creates a stream of module names that are reachable from a given module through "requires"
     */
    private static Stream<String> extractRequiredModuleNames(Module m) {
        Stream<String> requiredModules = m.getDescriptor().requires().stream().map(ModuleDescriptor.Requires::name);
        return Stream.concat(Stream.of(m.getName()), requiredModules);
    }

    /**
     * A compiled builder's boot layer also contains its own dynamic modules. Their names (for
     * example jdk.proxy2) are local to that VM. Only modules in the configuration can be matched
     * by name across VMs. Dynamic modules must use their guest descriptor and defining loader.
     */
    static boolean hasModuleReference(Module module) {
        ModuleLayer layer = module.getLayer();
        return layer != null && layer.configuration().findModule(module.getName()).isPresent();
    }

    private Set<String> candidateModuleNames(ModuleLayer layer, ImageClassLoader loader) {
        if (isolated != null) {
            return new HashSet<>(loader.guestImageModules.keySet());
        }
        return layer.modules().stream().map(Module::getName).collect(Collectors.toSet());
    }

    private List<ModuleLayer> synthesizeRuntimeModuleLayers(AfterAnalysisAccessImpl accessImpl, List<ModuleLayer> hostedModuleLayers, Collection<Module> reachableNamedModules,
                    Collection<Module> reachableSyntheticModules, Collection<String> rootModuleNames) {
        /*
         * A mapping from hosted to runtime module layers. Used when looking up runtime module layer
         * instances for hosted parent module layers.
         */
        Map<ModuleLayer, ModuleLayer> moduleLayerPairs = new HashMap<>(hostedModuleLayers.size());
        moduleLayerPairs.put(ModuleLayer.empty(), ModuleLayer.empty());

        /*
         * Include explicitly required modules that are not necessarily reachable
         */
        Set<String> allReachableAndRequiredModuleNames = reachableNamedModules
                        .stream()
                        .flatMap(ModuleLayerFeature::extractRequiredModuleNames)
                        .collect(Collectors.toSet());

        for (ModuleLayer hostedModuleLayer : hostedModuleLayers) {
            if (hostedModuleLayer == accessImpl.imageClassLoader.classLoaderSupport.moduleLayerForImageBuild) {
                continue;
            }

            boolean isBootModuleLayer = hostedModuleLayer == ModuleLayer.boot();

            Set<String> moduleNames = candidateModuleNames(hostedModuleLayer, accessImpl.imageClassLoader);
            moduleNames.retainAll(allReachableAndRequiredModuleNames);
            if (isBootModuleLayer) {
                moduleNames.addAll(rootModuleNames);
                if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                    moduleNames.addAll(SharedLayerBootLayerModulesSingleton.singleton().getSharedBootLayerModules());
                }
            }

            EconomicSet<Module> syntheticModules = EconomicSet.create();
            if (isBootModuleLayer) {
                syntheticModules.addAll(reachableSyntheticModules);
            }

            List<ModuleLayer> parents = hostedModuleLayer.parents().stream().map(moduleLayerPairs::get).collect(Collectors.toList());

            Configuration cf = isBootModuleLayer ? null : hostedModuleLayer.configuration();
            Function<String, ClassLoader> clf = name -> moduleLayerFeatureUtils.getClassLoaderForModuleInModuleLayer(hostedModuleLayer, name);

            ModuleLayer runtimeModuleLayer = synthesizeRuntimeModuleLayer(parents, accessImpl, accessImpl.imageClassLoader, moduleNames, syntheticModules, clf, cf);
            moduleLayerPairs.put(hostedModuleLayer, runtimeModuleLayer);
        }

        List<ModuleLayer> runtimeModuleLayers = hostedModuleLayers.stream().map(moduleLayerPairs::get).filter(Objects::nonNull).toList();
        return runtimeModuleLayers;
    }

    private ModuleLayer synthesizeRuntimeModuleLayer(List<ModuleLayer> parentLayers, AnalysisAccessBase accessImpl, ImageClassLoader cl, Set<String> reachableModules,
                    EconomicSet<Module> syntheticModules, Function<String, ClassLoader> clf, Configuration cfOverride) {
        /**
         * For consistent module lookup we reuse the {@link ModuleFinder}s defined and used in
         * {@link NativeImageClassLoaderSupport}.
         */
        NativeImageClassLoaderSupport classLoaderSupport = cl.classLoaderSupport;
        ModuleFinder beforeFinder = isolated == null ? classLoaderSupport.modulepathModuleFinder : cl.guestModules;
        ModuleFinder afterFinder = classLoaderSupport.upgradeAndSystemModuleFinder;
        if (isolated != null) {
            ModuleFinder upgrades = upgradeModuleFinder();
            if (upgrades != null) {
                afterFinder = ModuleFinder.compose(upgrades, afterFinder);
            }
            ModuleFinder support = NativeImageClassLoaderSupport.finderFor(NativeImageGeneratorRunner.GUEST_SUPPORT_PATH);
            if (support != null) {
                afterFinder = ModuleFinder.compose(afterFinder, support);
            }
        }
        Configuration runtimeModuleLayerConfiguration;
        if (cfOverride == null) {
            List<Configuration> parentConfigs = parentLayers.stream().map(ModuleLayer::configuration).collect(Collectors.toList());
            runtimeModuleLayerConfiguration = synthesizeRuntimeModuleLayerConfiguration(beforeFinder, parentConfigs, afterFinder, reachableModules);
        } else {
            runtimeModuleLayerConfiguration = cfOverride;
        }
        ModuleLayer runtimeModuleLayer = null;
        try {
            runtimeModuleLayer = moduleLayerFeatureUtils.createNewModuleLayerInstance(runtimeModuleLayerConfiguration);
            Map<String, Module> nameToModule = moduleLayerFeatureUtils.synthesizeNameToModule(accessImpl, runtimeModuleLayer, clf, isRuntimeBootLayer(parentLayers));
            for (Module syntheticModule : syntheticModules) {
                Module runtimeSyntheticModule = moduleLayerFeatureUtils.getOrCreateRuntimeModuleForHostedModule(syntheticModule, accessImpl);
                nameToModule.putIfAbsent(runtimeSyntheticModule.getName(), runtimeSyntheticModule);
                moduleLayerFeatureUtils.patchModuleLayerField(accessImpl, runtimeSyntheticModule, runtimeModuleLayer);
            }
            ServicesCatalog servicesCatalog = synthesizeRuntimeModuleLayerServicesCatalog(nameToModule);
            patchRuntimeModuleLayer(accessImpl, runtimeModuleLayer, nameToModule, parentLayers, servicesCatalog);
            if (!ImageLayerBuildingSupport.buildingImageLayer()) {
                // Keep the layer's lookup map intact. Only replace the JDK's cached Set.copyOf
                // result, which otherwise stores modules in identity-hash order.
                Set<Module> modules = runtimeModuleLayer.modules();
                moduleLayerFeatureUtils.moduleLayerModulesField.set(runtimeModuleLayer, new ModuleTargetSet(modules, moduleLayerFeatureUtils.moduleOrder));
            }
            rescanRuntimeField(accessImpl, runtimeModuleLayer, moduleLayerFeatureUtils.moduleLayerModulesField);
            return runtimeModuleLayer;
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException ex) {
            throw VMError.shouldNotReachHere("Failed to synthesize the runtime module layer: " + runtimeModuleLayer, ex);
        }
    }

    /**
     * Only the shared VM scans these builder objects. An isolated build publishes the complete
     * guest graph in IsolatedModuleLayer.materialize after each round of module synthesis.
     */
    private void rescanRuntimeField(AnalysisAccessBase access, Object receiver, Field field) {
        if (isolated == null) {
            access.rescanField(receiver, field, scanReason);
        }
    }

    private static boolean isRuntimeBootLayer(List<ModuleLayer> parentLayers) {
        return parentLayers.size() == 1 && parentLayers.getFirst() == ModuleLayer.empty();
    }

    public static List<ServicesCatalog.ServiceProvider> snapshotProviders(List<ServicesCatalog.ServiceProvider> providers, Set<String> omitted) {
        /*
         * ServiceLoader leaves the order of modules within a loader unspecified. Only sort
         * peers from the same loader and layer. A stable sort preserves descriptor order and
         * keeps dynamically added providers after the declared providers of their module.
         */
        boolean sort = needsModuleOrder(providers);
        if (omitted == null && !sort) {
            return providers;
        }
        var result = new ArrayList<>(providers);
        if (omitted != null) {
            result.removeIf(provider -> omitted.contains(provider.providerName()));
        }
        if (sort) {
            result.sort(Comparator.comparing(provider -> provider.module().getName()));
        }
        return new CopyOnWriteArrayList<>(result);
    }

    private static boolean needsModuleOrder(List<ServicesCatalog.ServiceProvider> providers) {
        if (providers.size() < 2) {
            return false;
        }
        Module first = providers.getFirst().module();
        String previous = "";
        boolean unordered = false;
        for (var provider : providers) {
            Module module = provider.module();
            if (!module.isNamed() || module.getLayer() != first.getLayer() || module.getClassLoader() != first.getClassLoader()) {
                return false;
            }
            unordered |= previous.compareTo(module.getName()) > 0;
            previous = module.getName();
        }
        return unordered;
    }

    private static ServicesCatalog synthesizeRuntimeModuleLayerServicesCatalog(Map<String, Module> nameToModule) {
        ServicesCatalog servicesCatalog = ServicesCatalog.create();
        for (Module m : nameToModule.values()) {
            servicesCatalog.register(m);
        }
        return servicesCatalog;
    }

    private void replicateVisibilityModifications(ModuleLayer runtimeBootLayer, AfterAnalysisAccessImpl accessImpl, ImageClassLoader cl, Set<Module> analysisReachableNamedModules,
                    Set<Module> analysisReachableUnnamedModules) {
        List<Module> applicationModules = isolated == null ? findApplicationModules(runtimeBootLayer, cl.applicationModulePath())
                        : runtimeBootLayer.modules().stream().filter(m -> cl.guestModules.find(m.getName()).isPresent()).toList();
        Set<String> applicationModuleNames = applicationModules.stream().map(Module::getName).collect(Collectors.toUnmodifiableSet());
        ImageSingletons.add(ApplicationModules.class, new ApplicationModuleImpl(applicationModuleNames));

        Map<Module, Module> namedModulePairs = analysisReachableNamedModules
                        .stream()
                        .collect(Collectors.toMap(Function.identity(), m -> moduleLayerFeatureUtils.getRuntimeModuleForHostedModule(m, false)));
        Map<Module, Module> unnamedModulePairs = analysisReachableUnnamedModules
                        .stream()
                        .collect(Collectors.toMap(Function.identity(), m -> moduleLayerFeatureUtils.getRuntimeModuleForHostedModule(m, false)));
        unnamedModulePairs.put(moduleLayerFeatureUtils.allUnnamedModule, moduleLayerFeatureUtils.allUnnamedModule);
        unnamedModulePairs.put(moduleLayerFeatureUtils.everyoneModule, moduleLayerFeatureUtils.everyoneModule);

        try {
            var builderExports = getBuilderPackageGrants(RuntimeBootModuleLayerOptions.ADD_EXPORTS_PROPERTY_PREFIX);
            var builderOpens = getBuilderPackageGrants(RuntimeBootModuleLayerOptions.ADD_OPENS_PROPERTY_PREFIX);
            // A broad grant can make a later, narrower grant redundant. Replay in a fixed order
            // so that the stored targets are deterministic as well as their iteration order.
            var named = moduleLayerFeatureUtils.orderedPairs(namedModulePairs);
            var unnamed = moduleLayerFeatureUtils.orderedPairs(unnamedModulePairs);
            for (Map.Entry<Module, Module> e1 : named) {
                Module hostedFrom = e1.getKey();
                Module runtimeFrom = e1.getValue();
                for (Map.Entry<Module, Module> e2 : named) {
                    replicateVisibilityModification(accessImpl, hostedFrom, e2.getKey(), runtimeFrom, e2.getValue(), builderExports, builderOpens);
                }
                for (Map.Entry<Module, Module> e2 : unnamed) {
                    replicateVisibilityModification(accessImpl, hostedFrom, e2.getKey(), runtimeFrom, e2.getValue(), builderExports, builderOpens);
                }
            }
            if (isolated != null) {
                // The prototype and final layers reuse runtime Module instances. Only retain
                // grants for members of the final layer, including non-reachable required modules.
                runtimeBootLayer.modules().forEach(m -> namedModulePairs.put(m, m));
            }
            // The runtime configuration supplies declared readability. Replay explicit image reads.
            applyImageReadGrants(accessImpl, namedModulePairs, cl.classLoaderSupport.getImageReads());
            // The same grant can appear in both the builder JVM and Native Image options.
            applyImagePackageGrants(accessImpl, namedModulePairs, cl.classLoaderSupport.getImageOpens(), true);
            applyImagePackageGrants(accessImpl, namedModulePairs, cl.classLoaderSupport.getImageExports(), false);
            for (Module runtimeFrom : namedModulePairs.values()) {
                moduleLayerFeatureUtils.encodeFields(accessImpl, runtimeFrom);
            }
            if (!ImageLayerBuildingSupport.buildingImageLayer()) {
                moduleLayerFeatureUtils.orderModuleTables(accessImpl);
            }
        } catch (IllegalAccessException ex) {
            throw VMError.shouldNotReachHere("Failed to transfer hosted module relations to the runtime boot module layer.", ex);
        }
    }

    private record ModulePair(Module source, Module target) {
    }

    private Map<ModulePair, Set<String>> getBuilderPackageGrants(String propertyPrefix) {
        Map<ModulePair, Set<String>> grants = new HashMap<>();
        for (var grant : NativeImageClassLoaderSupport.builderPackageGrants(propertyPrefix)) {
            Module source = ModuleLayer.boot().findModule(grant.sourceName()).orElse(null);
            Module target = NativeImageClassLoaderSupport.ALL_UNNAMED.equals(grant.targetName())
                            ? moduleLayerFeatureUtils.allUnnamedModule
                            : ModuleLayer.boot().findModule(grant.targetName()).orElse(null);
            if (source != null && target != null) {
                grants.computeIfAbsent(new ModulePair(source, target), _ -> new HashSet<>()).add(grant.packageName());
            }
        }
        return grants;
    }

    private void applyImageReadGrants(AfterAnalysisAccessImpl accessImpl, Map<Module, Module> namedModules, List<AddExportsAndOpensAndReadsFormatValue> grants)
                    throws IllegalAccessException {
        for (var grant : grants) {
            Module source = namedModules.get(grant.module());
            if (source == null) {
                continue;
            }
            if (grant.allUnnamed()) {
                moduleLayerFeatureUtils.addReads(accessImpl, source, moduleLayerFeatureUtils.allUnnamedModule);
            }
            for (Module hostedTarget : grant.targetModules()) {
                Module target = namedModules.get(hostedTarget);
                if (target != null && target != source) {
                    moduleLayerFeatureUtils.addReads(accessImpl, source, target);
                }
            }
        }
    }

    private void applyImagePackageGrants(AfterAnalysisAccessImpl accessImpl, Map<Module, Module> namedModules, List<AddExportsAndOpensAndReadsFormatValue> grants, boolean opens)
                    throws IllegalAccessException {
        for (var grant : grants) {
            Module source = namedModules.get(grant.module());
            if (source == null || !source.getPackages().contains(grant.packageName())) {
                continue;
            }
            if (grant.allUnnamed()) {
                applyImagePackageGrant(accessImpl, source, grant.packageName(), moduleLayerFeatureUtils.allUnnamedModule, opens);
            }
            for (Module hostedTarget : grant.targetModules()) {
                Module target = namedModules.get(hostedTarget);
                if (target != null && target != source) {
                    applyImagePackageGrant(accessImpl, source, grant.packageName(), target, opens);
                }
            }
        }
    }

    private void applyImagePackageGrant(AfterAnalysisAccessImpl accessImpl, Module source, String packageName, Module target, boolean opens) throws IllegalAccessException {
        if (opens) {
            moduleLayerFeatureUtils.addOpens(accessImpl, source, packageName, target);
        } else {
            moduleLayerFeatureUtils.addExports(accessImpl, source, packageName, target);
        }
    }

    private void replicateVisibilityModification(AfterAnalysisAccessImpl accessImpl, Module hostedFrom, Module hostedTo, Module runtimeFrom, Module runtimeTo,
                    Map<ModulePair, Set<String>> builderExports, Map<ModulePair, Set<String>> builderOpens) throws IllegalAccessException {
        if (hostedTo == hostedFrom) {
            return;
        }

        boolean synthetic = ModuleLayerFeatureUtils.isModuleSynthetic(hostedFrom);
        if (synthetic) {
            moduleLayerFeatureUtils.addReads(accessImpl, runtimeFrom, runtimeTo);
        }

        Module builderTarget = !hostedTo.isNamed() && hostedTo != moduleLayerFeatureUtils.everyoneModule ? moduleLayerFeatureUtils.allUnnamedModule : hostedTo;
        var builderPair = new ModulePair(hostedFrom, builderTarget);
        Set<String> jvmExports = builderExports.getOrDefault(builderPair, Set.of());
        Set<String> jvmOpens = builderOpens.getOrDefault(builderPair, Set.of());

        // Preserve the original target. An open also makes isExported report true, so
        // filter JVM-only opens from both queries.
        for (String pn : runtimeFrom.getPackages()) {
            boolean jvmOpen = jvmOpens.contains(pn);
            if (synthetic || (!jvmOpen && hostedFrom.isOpen(pn, hostedTo))) {
                moduleLayerFeatureUtils.addOpens(accessImpl, runtimeFrom, pn, runtimeTo);
            }
            if (synthetic || (!jvmOpen && !jvmExports.contains(pn) && hostedFrom.isExported(pn, hostedTo))) {
                moduleLayerFeatureUtils.addExports(accessImpl, runtimeFrom, pn, runtimeTo);
            }
        }
    }

    private void replicateNativeAccess(AfterAnalysisAccessImpl accessImpl, Set<Module> analysisReachableNamedModules) {
        Map<Module, Module> modulePairs = analysisReachableNamedModules
                        .stream()
                        .collect(Collectors.toMap(m -> m, m -> moduleLayerFeatureUtils.getRuntimeModuleForHostedModule(m, false)));

        for (Map.Entry<Module, Module> modulesPair : modulePairs.entrySet()) {
            Module hosted = modulesPair.getKey();
            Module runtime = modulesPair.getValue();
            if (moduleLayerFeatureUtils.allowsNativeAccess(hosted) || moduleLayerFeatureUtils.isNativeAccessEnabledForRuntimeModule(runtime)) {
                if (!moduleLayerFeatureUtils.allowsNativeAccess(runtime)) {
                    moduleLayerFeatureUtils.enableNativeAccess(accessImpl, runtime);
                }
            }
        }

    }

    private static List<Module> findApplicationModules(ModuleLayer runtimeBootLayer, List<Path> applicationModulePath) {
        List<Module> applicationModules = new ArrayList<>();
        List<String> applicationModuleNames;
        try {
            ModuleFinder applicationModuleFinder = ModuleFinder.of(applicationModulePath.toArray(Path[]::new));
            applicationModuleNames = applicationModuleFinder.findAll()
                            .stream()
                            .map(m -> m.descriptor().name())
                            .toList();
        } catch (FindException | ResolutionException | SecurityException ex) {
            throw VMError.shouldNotReachHere("Failed to locate application modules.", ex);
        }

        for (String moduleName : applicationModuleNames) {
            Optional<Module> module = runtimeBootLayer.findModule(moduleName);
            if (module.isEmpty()) {
                // Module is not reachable
                continue;
            }
            applicationModules.add(module.get());
        }

        return applicationModules;
    }

    private static Configuration synthesizeRuntimeModuleLayerConfiguration(ModuleFinder beforeFinder, List<Configuration> parentConfigs, ModuleFinder afterFinder, Set<String> reachableModules) {
        try {
            ModuleFinder composed = ModuleFinder.compose(beforeFinder, afterFinder);
            List<String> missingModules = new ArrayList<>();
            for (String module : reachableModules) {
                Optional<ModuleReference> mref = composed.find(module);
                if (mref.isEmpty()) {
                    missingModules.add(module);
                }
            }
            reachableModules.removeAll(missingModules);

            return Configuration.resolve(beforeFinder, parentConfigs, afterFinder, reachableModules);
        } catch (FindException | ResolutionException | SecurityException ex) {
            throw VMError.shouldNotReachHere("Failed to synthesize the runtime boot module layer configuration.", ex);
        }
    }

    private void patchRuntimeModuleLayer(AnalysisAccessBase accessImpl, ModuleLayer runtimeModuleLayer, Map<String, Module> nameToModule, List<ModuleLayer> parents, ServicesCatalog servicesCatalog) {
        try {
            moduleLayerFeatureUtils.patchModuleLayerNameToModuleField(accessImpl, runtimeModuleLayer, nameToModule);
            moduleLayerFeatureUtils.patchModuleLayerParentsField(accessImpl, runtimeModuleLayer, parents);
            moduleLayerFeatureUtils.patchModuleLayerServicesCatalogField(accessImpl, runtimeModuleLayer, servicesCatalog);
        } catch (IllegalAccessException ex) {
            throw VMError.shouldNotReachHere("Failed to patch the runtime boot module layer.", ex);
        }

        // Ensure that the lazy modules field gets set
        runtimeModuleLayer.modules();
    }

    /**
     * Compact immutable collections are only safe for closed executable images.
     * Layered image builds keep module metadata mutable/observable across layer patching and
     * rescanning, and shared-library images preserve more runtime module state than ordinary
     * executables.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static boolean shouldCompactModuleMetadata() {
        return !ImageLayerBuildingSupport.buildingImageLayer() && !SubstrateOptions.SharedLibrary.getValue() && !SubstrateOptions.StaticLibrary.getValue();
    }

    private final class ModuleLayerFeatureUtils {
        private final Map<ClassLoader, Map<String, Module>> runtimeModules;
        private final ImageClassLoader imageClassLoader;
        private final SymbolEncoder encoder = SymbolEncoder.singleton();

        private final Module allUnnamedModule;
        private final Set<Module> allUnnamedModuleSet;
        private final Module everyoneModule;
        private final Set<Module> everyoneSet;
        private final Constructor<Module> namedModuleConstructor;
        private final Constructor<Module> unnamedModuleConstructor;
        private final Field moduleDescriptorField;
        private final Field moduleLayerField;
        private final Field moduleLoaderField;
        private final Field moduleReadsField;
        private final Field moduleOpenPackagesField;
        private final Field moduleExportedPackagesField;
        private final Field moduleEnableNativeAccessField;
        private final Method moduleFindModuleMethod;
        private final Method systemModuleFindersAllSystemModulesMethod;
        private final Method systemModuleFindersOfMethod;
        private final Method systemModuleFindersSystemModulesMethod;
        private final Method moduleBootstrapLimitFinderMethod;
        private final Method defaultRootsComputeMethod;
        private final Method classLoadersBootLoaderMethod;
        private final Constructor<ModuleLayer> moduleLayerConstructor;
        private final Field moduleLayerNameToModuleField;
        private final Field moduleLayerParentsField;
        private final Field moduleLayerServicesCatalogField;
        private final Field moduleLayerModulesField;
        private final Field moduleReferenceLocationField;
        private final Field moduleReferenceImplLocationField;
        private final Field jarModuleReaderJfField;
        private final Field jarModuleReaderUriField;
        private final Field moduleReference1ValFileStringField;
        private final Field moduleReference1ValUriField;
        private final Constructor<?> loadedModuleConstructor;
        private final Field loadedModuleClassCodeSourceURLField;
        private final Field loadedModuleClassURIField;
        private final Field builtinClassLoaderNameToModuleField;
        private final Field builtinClassLoaderPackageToModuleField;
        private final Map<String, Object> runtimePackageToModule;
        private final Set<String> nativeAccessEnabled;

        ModuleLayerFeatureUtils(ImageClassLoader cl) {
            runtimeModules = new HashMap<>();
            imageClassLoader = cl;
            nativeAccessEnabled = NativeImageClassLoaderOptions.EnableNativeAccess.getValue().valuesAsSet();
            runtimePackageToModule = new ConcurrentHashMap<>();

            Method classGetDeclaredFields0Method = ReflectionUtil.lookupMethod(Class.class, "getDeclaredFields0", boolean.class);
            try {
                ModuleSupport.accessModuleByClass(ModuleSupport.Access.OPEN, ModuleLayerFeature.class, Module.class);
                Field[] moduleClassFields = (Field[]) classGetDeclaredFields0Method.invoke(Module.class, false);

                Field everyoneModuleField = findFieldByName(moduleClassFields, "EVERYONE_MODULE");
                everyoneModuleField.setAccessible(true);
                everyoneModule = (Module) everyoneModuleField.get(null);

                Field allUnnamedModuleField = findFieldByName(moduleClassFields, "ALL_UNNAMED_MODULE");
                allUnnamedModuleField.setAccessible(true);
                allUnnamedModule = (Module) allUnnamedModuleField.get(null);

                if (ImageLayerBuildingSupport.buildingImageLayer()) {
                    LayeredModuleSingleton singleton = LayeredModuleSingleton.singleton();
                    singleton.setUnnamedModules(everyoneModule, allUnnamedModule);
                }

                moduleDescriptorField = findFieldByName(moduleClassFields, "descriptor");
                moduleLayerField = findFieldByName(moduleClassFields, "layer");
                moduleLoaderField = findFieldByName(moduleClassFields, "loader");
                moduleReadsField = findFieldByName(moduleClassFields, "reads");
                moduleOpenPackagesField = findFieldByName(moduleClassFields, "openPackages");
                moduleExportedPackagesField = findFieldByName(moduleClassFields, "exportedPackages");
                // Only present on JDK 19+
                moduleEnableNativeAccessField = findFieldByName(moduleClassFields, "enableNativeAccess", true);
                moduleDescriptorField.setAccessible(true);
                moduleLayerField.setAccessible(true);
                moduleLoaderField.setAccessible(true);
                moduleReadsField.setAccessible(true);
                moduleOpenPackagesField.setAccessible(true);
                moduleExportedPackagesField.setAccessible(true);
                if (moduleEnableNativeAccessField != null) {
                    moduleEnableNativeAccessField.setAccessible(true);
                }

                allUnnamedModuleSet = new HashSet<>(1); // noEconomicSet(streaming)
                allUnnamedModuleSet.add(allUnnamedModule);
                patchModuleLoaderField(allUnnamedModule, imageClassLoader.getClassLoader());
                everyoneSet = new HashSet<>(1); // noEconomicSet(streaming)
                everyoneSet.add(everyoneModule);

                namedModuleConstructor = ReflectionUtil.lookupConstructor(Module.class, ClassLoader.class, ModuleDescriptor.class);
                unnamedModuleConstructor = ReflectionUtil.lookupConstructor(Module.class, ClassLoader.class);
                moduleFindModuleMethod = ReflectionUtil.lookupMethod(Module.class, "findModule", String.class, Map.class, Map.class, List.class);

                systemModuleFindersAllSystemModulesMethod = ReflectionUtil.lookupMethod(SystemModuleFinders.class, "allSystemModules");
                systemModuleFindersOfMethod = ReflectionUtil.lookupMethod(SystemModuleFinders.class, "of", Class.forName("jdk.internal.module.SystemModules"));
                systemModuleFindersSystemModulesMethod = ReflectionUtil.lookupMethod(SystemModuleFinders.class, "systemModules", String.class);

                moduleBootstrapLimitFinderMethod = ReflectionUtil.lookupMethod(ModuleBootstrap.class, "limitFinder", ModuleFinder.class, Set.class, Set.class);

                defaultRootsComputeMethod = ReflectionUtil.lookupMethod(DefaultRoots.class, "compute", ModuleFinder.class, ModuleFinder.class);
                classLoadersBootLoaderMethod = ReflectionUtil.lookupMethod(ClassLoaders.class, "bootLoader");

                moduleLayerConstructor = ReflectionUtil.lookupConstructor(ModuleLayer.class, Configuration.class, List.class, Function.class);
                moduleLayerNameToModuleField = ReflectionUtil.lookupField(ModuleLayer.class, "nameToModule");
                moduleLayerParentsField = ReflectionUtil.lookupField(ModuleLayer.class, "parents");
                moduleLayerServicesCatalogField = ReflectionUtil.lookupField(ModuleLayer.class, "servicesCatalog");
                moduleLayerModulesField = ReflectionUtil.lookupField(ModuleLayer.class, "modules");
                moduleReferenceLocationField = ReflectionUtil.lookupField(ModuleReference.class, "location");
                moduleReferenceImplLocationField = ReflectionUtil.lookupField(ModuleReferenceImpl.class, "location");
                Class<?> jarModuleReaderClass = ReflectionUtil.lookupClass("jdk.internal.module.ModuleReferences$JarModuleReader");
                jarModuleReaderJfField = ReflectionUtil.lookupField(jarModuleReaderClass, "jf");
                jarModuleReaderUriField = ReflectionUtil.lookupField(jarModuleReaderClass, "uri");
                /*
                 * Supplier<ModuleReader> in ModuleReferences.newJarModule() captures module paths.
                 */
                Class<?> moduleReference1Class = ReflectionUtil.lookupClass("jdk.internal.module.ModuleReferences$1");
                moduleReference1ValFileStringField = ReflectionUtil.lookupField(moduleReference1Class, "val$fileString");
                moduleReference1ValUriField = ReflectionUtil.lookupField(moduleReference1Class, "val$uri");
                Class<?> loadedModuleClass = ReflectionUtil.lookupClass("jdk.internal.loader.BuiltinClassLoader$LoadedModule");
                loadedModuleConstructor = ReflectionUtil.lookupConstructor(loadedModuleClass, BuiltinClassLoader.class, ModuleReference.class);
                loadedModuleClassCodeSourceURLField = ReflectionUtil.lookupField(loadedModuleClass, "codeSourceURL");
                loadedModuleClassURIField = ReflectionUtil.lookupField(loadedModuleClass, "uri");
                builtinClassLoaderNameToModuleField = ReflectionUtil.lookupField(BuiltinClassLoader.class, "nameToModule");
                builtinClassLoaderPackageToModuleField = ReflectionUtil.lookupField(BuiltinClassLoader.class, "packageToModule");

                if (NativeImageGenerator.BuilderFeature.enabled()) {
                    // The executable repeats these lookups for its own layer. Register the exact
                    // bootstrap members, including the Module fields hidden by JDK reflection filters.
                    RuntimeReflection.register(classGetDeclaredFields0Method, namedModuleConstructor, unnamedModuleConstructor, moduleFindModuleMethod,
                                    systemModuleFindersAllSystemModulesMethod, systemModuleFindersOfMethod, systemModuleFindersSystemModulesMethod,
                                    moduleBootstrapLimitFinderMethod, defaultRootsComputeMethod, classLoadersBootLoaderMethod, moduleLayerConstructor, loadedModuleConstructor);
                    RuntimeReflection.register(everyoneModuleField, allUnnamedModuleField, moduleDescriptorField, moduleLayerField, moduleLoaderField,
                                    moduleReadsField, moduleOpenPackagesField, moduleExportedPackagesField, moduleLayerNameToModuleField, moduleLayerParentsField,
                                    moduleLayerServicesCatalogField, moduleLayerModulesField, moduleReferenceLocationField, moduleReferenceImplLocationField,
                                    jarModuleReaderJfField, jarModuleReaderUriField, moduleReference1ValFileStringField, moduleReference1ValUriField,
                                    loadedModuleClassCodeSourceURLField, loadedModuleClassURIField, builtinClassLoaderNameToModuleField, builtinClassLoaderPackageToModuleField);
                    if (moduleEnableNativeAccessField != null) {
                        RuntimeReflection.register(moduleEnableNativeAccessField);
                    }
                }
            } catch (ReflectiveOperationException | NoSuchElementException ex) {
                throw VMError.shouldNotReachHere("Failed to retrieve fields of the Module/ModuleLayer class.", ex);
            }
        }

        private boolean isNativeAccessEnabledForRuntimeBootLayerModule(String runtimeModuleName) {
            return nativeAccessEnabled.contains(runtimeModuleName);
        }

        private boolean isNativeAccessEnabledForRuntimeModule(Module runtimeModule) {
            String runtimeModuleName = runtimeModule.getName();
            return bootLayer == runtimeModule.getLayer() && isNativeAccessEnabledForRuntimeBootLayerModule(runtimeModuleName);
        }

        /**
         * A manual field lookup is necessary due to reflection filters present in newer JDK
         * versions. This method should be removed once {@link ReflectionUtil} becomes immune to
         * reflection filters.
         */
        private static Field findFieldByName(Field[] fields, String name, boolean optional) {
            var res = Arrays.stream(fields).filter(f -> f.getName().equals(name)).findAny();
            if (res.isPresent()) {
                return res.get();
            } else if (optional) {
                return null;
            } else {
                throw shouldNotReachHereAtRuntime();
            }
        }

        private static Field findFieldByName(Field[] fields, String name) {
            return findFieldByName(fields, name, false);
        }

        private static boolean isModuleSynthetic(Module m) {
            return m.getDescriptor() != null && m.getDescriptor().modifiers().contains(ModuleDescriptor.Modifier.SYNTHETIC);
        }

        static String formatModule(Module module) {
            if (!module.isNamed()) {
                return module.toString();
            }
            Optional<ResolvedModule> optionalResolvedModule = module.getLayer().configuration().findModule(module.getName());
            assert optionalResolvedModule.isPresent();
            ResolvedModule resolvedModule = optionalResolvedModule.get();
            Optional<URI> location = resolvedModule.reference().location();
            if (location.isPresent()) {
                return module + ", location: " + location;
            } else {
                return module.toString();
            }
        }

        static int distanceFromBootModuleLayer(ModuleLayer layer) {
            if (layer == ModuleLayer.boot()) {
                return 0;
            }
            return layer.parents()
                            .stream()
                            .map(p -> 1 + ModuleLayerFeatureUtils.distanceFromBootModuleLayer(p))
                            .max(Integer::compareTo)
                            .orElse(0);
        }

        public static String getMainModuleName() {
            String mainModule = SubstrateOptions.Module.getValue();
            return mainModule.isEmpty() ? null : mainModule;
        }

        public ModuleFinder getAppModuleFinder() {
            if (isolated != null) {
                return imageClassLoader.guestModules;
            }
            List<Path> appModulePath = imageClassLoader.applicationModulePath();
            if (appModulePath.isEmpty()) {
                return null;
            } else {
                return ModuleFinder.of(appModulePath.toArray(new Path[0]));
            }
        }

        private Optional<Module> findHostedModule(String name) {
            Optional<Module> hosted = imageClassLoader.findModule(name);
            return isolated == null ? hosted : hosted.filter(ModuleLayerFeature::hasModuleReference);
        }

        /** Use prototypes for guest path modules and system modules absent from the builder. */
        private Optional<Module> findImageModule(String name) {
            Optional<Module> hosted = findHostedModule(name);
            if (isolated != null && imageClassLoader.guestImageModules.containsKey(name) && (hosted.isEmpty() || imageClassLoader.guestModules.find(name).isPresent())) {
                ClassLoader loader = getClassLoaderForModuleInModuleLayer(ModuleLayer.boot(), name);
                return Optional.ofNullable(getRuntimeModuleForHostedModule(loader, name, true));
            }
            return hosted;
        }

        private Module moduleForGuestType(ResolvedJavaType type) {
            var module = JVMCIReflectionUtil.getModule(type);
            if (module.isNamed()) {
                Optional<Module> imageModule = findImageModule(module.getName());
                if (imageModule.isPresent()) {
                    return imageModule.get();
                }
            }
            // Unnamed modules and dynamic proxy modules are identified by their defining loader.
            return getRuntimeModuleForHostedModule(imageClassLoader.hostedLoader(JVMCIReflectionUtil.getClassLoader(OriginalClassProvider.getOriginalType(type))), module.getName(), false);
        }

        public Module getRuntimeModuleForHostedModule(Module hostedModule, boolean optional) {
            return getRuntimeModuleForHostedModule(hostedModule.getClassLoader(), hostedModule.getName(), optional);
        }

        public Module getRuntimeModuleForHostedModule(ClassLoader hostedLoader, String hostedModuleName, boolean optional) {
            ClassLoader loader = HostedSubstrateUtil.getRuntimeClassLoader(hostedLoader);
            Map<String, Module> loaderRuntimeModules = runtimeModules.get(loader);
            if (loaderRuntimeModules == null) {
                if (optional) {
                    return null;
                } else {
                    throw VMError.shouldNotReachHere(
                                    "Failed to find runtime module for hosted module " + hostedModuleName + ". No runtime modules have been registered for class loader: " + loader);
                }
            }
            Module runtimeModule = loaderRuntimeModules.get(hostedModuleName);
            if (runtimeModule == null) {
                if (optional) {
                    return null;
                } else {
                    throw VMError.shouldNotReachHere("Runtime module " + hostedModuleName + " is not registered for class loader: " + loader);
                }
            } else {
                return runtimeModule;
            }
        }

        /**
         * Map guest loaders by identity. An application module may belong to a guest-only loader
         * or come from a module path that the builder does not load into its own module layer.
         */
        private JavaConstant registerGuestModule(JavaConstant module, AnalysisAccessBase access) {
            GuestAccess guest = GuestAccess.get();
            var moduleType = guest.lookupType(Module.class);
            String name = guest.asHostString(JVMCIReflectionUtil.readInstanceField(module, moduleType, "name"));
            JavaConstant loader = JVMCIReflectionUtil.readInstanceField(module, moduleType, "loader");
            ClassLoader hostedLoader = imageClassLoader.hostedLoader(loader);
            JavaConstant guestDescriptor = JVMCIReflectionUtil.readInstanceField(module, moduleType, "descriptor");
            ModuleDescriptor descriptor = null;
            if (name != null) {
                descriptor = imageClassLoader.guestModules.find(name).map(ModuleReference::descriptor)
                                .or(() -> findHostedModule(name).map(Module::getDescriptor))
                                // A system module resolved by the guest need not occur in the builder's boot layer.
                                .or(() -> imageClassLoader.classLoaderSupport.upgradeAndSystemModuleFinder.find(name).map(ModuleReference::descriptor))
                                .orElseGet(() -> {
                                    if (ProxyRenamingSubstitutionProcessor.isDynamicModuleName(name)) {
                                        return isolated.proxyDescriptor(name, guestDescriptor);
                                    }
                                    throw VMError.shouldNotReachHere("No descriptor for guest module %s", name);
                                });
            }
            boolean enableNativeAccess = JVMCIReflectionUtil.readInstanceField(module, moduleType, "enableNativeAccess").asBoolean() || isNativeAccessEnabledForRuntimeBootLayerModule(name);
            Module runtimeModule = getOrCreateRuntimeModuleForHostedModule(hostedLoader, name, descriptor, access, enableNativeAccess);
            if (enableNativeAccess && !allowsNativeAccess(runtimeModule)) {
                enableNativeAccess(access, runtimeModule);
            }
            return isolated.runtimeModule(runtimeModule, guestDescriptor);
        }

        public Module getOrCreateRuntimeModuleForHostedModule(Module hostedModule, AnalysisAccessBase access) {
            /*
             * Special module instances such as ALL_UNNAMED and EVERYONE_MODULE are not replicated
             * as they only serve as marker modules (all their fields are null, including the loader
             * field).
             */
            if (hostedModule == allUnnamedModule || hostedModule == everyoneModule) {
                return hostedModule;
            } else {
                boolean enableNativeAccess = allowsNativeAccess(hostedModule) || isNativeAccessEnabledForRuntimeBootLayerModule(hostedModule.getName());
                return getOrCreateRuntimeModuleForHostedModule(hostedModule.getClassLoader(), hostedModule.getName(), hostedModule.getDescriptor(), access, enableNativeAccess);
            }
        }

        public Module getOrCreateRuntimeModuleForHostedModule(ClassLoader hostedLoader, String hostedModuleName, ModuleDescriptor runtimeModuleDescriptor, AnalysisAccessBase access,
                        boolean enableNativeAccess) {
            ClassLoader loader = HostedSubstrateUtil.getRuntimeClassLoader(hostedLoader);
            synchronized (runtimeModules) {
                Module runtimeModule = getRuntimeModuleForHostedModule(loader, hostedModuleName, true);
                if (runtimeModule != null) {
                    return runtimeModule;
                }

                try {
                    if (hostedModuleName == null) {
                        runtimeModule = unnamedModuleConstructor.newInstance(loader);
                    } else {
                        runtimeModule = namedModuleConstructor.newInstance(loader, runtimeModuleDescriptor);
                    }
                } catch (InstantiationException | IllegalAccessException | InvocationTargetException ex) {
                    throw VMError.shouldNotReachHere("Failed to reflectively construct a runtime Module object.", ex);
                }
                if (isolated != null) {
                    isolated.registerModule(runtimeModule, loader, hostedModuleName);
                }
                runtimeModules.putIfAbsent(loader, new HashMap<>());
                runtimeModules.get(loader).put(hostedModuleName, runtimeModule);
                if (enableNativeAccess) {
                    enableNativeAccess(access, runtimeModule);
                }
                return runtimeModule;
            }
        }

        /**
         * This method creates Module instances that will populate the runtime boot module layer of
         * the image. This implementation is copy-pasted from Module#defineModules(Configuration,
         * Function, ModuleLayer) with few simplifications (removing multiple classloader support)
         * and removal of VM state updates (otherwise we would be re-defining modules to the host
         * VM).
         */
        Map<String, Module> synthesizeNameToModule(AnalysisAccessBase access, ModuleLayer runtimeModuleLayer, Function<String, ClassLoader> clf, boolean patchPackageToModule)
                        throws IllegalAccessException, InvocationTargetException {
            Configuration cf = runtimeModuleLayer.configuration();

            int cap = (int) (cf.modules().size() / 0.75f + 1.0f);
            Map<String, Module> nameToModule = new HashMap<>(cap);
            Map<BuiltinClassLoader, Map<String, ModuleReference>> builtinLoaderNameToModule = new HashMap<>();
            Map<BuiltinClassLoader, Map<String, ModuleReference>> builtinLoaderPackageToModule = patchPackageToModule ? new HashMap<>() : null;

            /*
             * Remove mapping of modules to classloaders. Create module instances without defining
             * them to the VM
             */
            for (ResolvedModule resolvedModule : cf.modules()) {
                ModuleReference mref = resolvedModule.reference();
                ModuleDescriptor descriptor = mref.descriptor();
                String name = descriptor.name();
                ClassLoader hostedLoader = clf.apply(name);
                ClassLoader loader = HostedSubstrateUtil.getRuntimeClassLoader(hostedLoader);
                boolean nativeAccess = false;
                Module m = getOrCreateRuntimeModuleForHostedModule(loader, name, descriptor, access, nativeAccess);
                if (!descriptor.equals(m.getDescriptor())) {
                    moduleDescriptorField.set(m, descriptor);
                    rescanRuntimeField(access, m, moduleDescriptorField);
                }
                patchModuleLayerField(access, m, runtimeModuleLayer);
                nameToModule.put(name, m);
                BuiltinClassLoader builtinLoader = runtimeBuiltinLoaderForModuleLoader(loader);
                if (builtinLoader != null) {
                    builtinLoaderNameToModule.computeIfAbsent(builtinLoader, ignored -> new HashMap<>()).put(name, mref);
                    if (patchPackageToModule) {
                        for (String packageName : descriptor.packages()) {
                            builtinLoaderPackageToModule.computeIfAbsent(builtinLoader, ignored -> new HashMap<>()).put(packageName, mref);
                        }
                    }
                }
            }

            if (isolated == null) {
                for (Map.Entry<BuiltinClassLoader, Map<String, ModuleReference>> entry : builtinLoaderNameToModule.entrySet()) {
                    patchBuiltinClassLoaderNameToModuleField(access, entry.getKey(), entry.getValue());
                }
                if (patchPackageToModule) {
                    patchBuiltinClassLoaderPackageToModuleField(access, builtinLoaderPackageToModule);
                }
            }

            /*
             * Setup readability and exports/opens. This part is unchanged, save for field setters
             * and VM update removals. Exports, reads, and opens collections are tightly packed as
             * they aren't likely to grow after the initial setup.
             */
            for (ResolvedModule resolvedModule : cf.modules()) {
                ModuleReference mref = resolvedModule.reference();
                ModuleDescriptor descriptor = mref.descriptor();

                String mn = descriptor.name();
                Module m = nameToModule.get(mn);
                assert m != null;

                Set<Module> reads = new HashSet<>(resolvedModule.reads().size()); // noEconomicSet(streaming)
                for (ResolvedModule other : resolvedModule.reads()) {
                    Module m2 = nameToModule.get(other.name());
                    reads.add(m2);
                }

                if (descriptor.isAutomatic()) {
                    reads.add(allUnnamedModule);
                }
                moduleReadsField.set(m, reads);
                rescanRuntimeField(access, m, moduleReadsField);

                if (!descriptor.isOpen() && !descriptor.isAutomatic()) {
                    if (descriptor.opens().isEmpty()) {
                        Map<String, Set<Module>> exportedPackages = new HashMap<>(m.getDescriptor().exports().size());
                        addPreviousLayerExportedPackages(m, exportedPackages, moduleName -> getModule(moduleName, nameToModule));
                        for (ModuleDescriptor.Exports exports : m.getDescriptor().exports()) {
                            String source = exports.source();
                            if (exports.isQualified()) {
                                Set<Module> targets = exportedPackages.getOrDefault(source, new HashSet<>(exports.targets().size())); // noEconomicSet(streaming)
                                for (String target : exports.targets()) {
                                    Module m2 = nameToModule.get(target);
                                    if (m2 != null) {
                                        targets.add(m2);
                                    }
                                }
                                if (!targets.isEmpty()) {
                                    exportedPackages.put(source, targets);
                                }
                            } else {
                                exportedPackages.put(source, everyoneSet);
                            }
                        }
                        moduleExportedPackagesField.set(m, exportedPackages);
                        if (ImageLayerBuildingSupport.buildingImageLayer()) {
                            LayeredModuleSingleton.singleton().setExportedPackages(m, exportedPackages);
                        }
                        rescan(access, exportedPackages, m, moduleExportedPackagesField);
                    } else {
                        Map<String, Set<Module>> openPackages = new HashMap<>(descriptor.opens().size());
                        addPreviousLayerOpenPackages(m, openPackages, moduleName -> getModule(moduleName, nameToModule));
                        for (ModuleDescriptor.Opens opens : descriptor.opens()) {
                            String source = opens.source();
                            if (opens.isQualified()) {
                                Set<Module> targets = openPackages.getOrDefault(source, new HashSet<>(opens.targets().size())); // noEconomicSet(streaming)
                                for (String target : opens.targets()) {
                                    Module m2 = (Module) moduleFindModuleMethod.invoke(null, target, Map.of(), nameToModule, runtimeModuleLayer.parents());
                                    if (m2 != null) {
                                        targets.add(m2);
                                    }
                                }
                                if (!targets.isEmpty()) {
                                    openPackages.put(source, targets);
                                }
                            } else {
                                openPackages.put(source, everyoneSet);
                            }
                        }

                        Map<String, Set<Module>> exportedPackages = new HashMap<>(descriptor.exports().size());
                        addPreviousLayerExportedPackages(m, exportedPackages, moduleName -> getModule(moduleName, nameToModule));
                        for (ModuleDescriptor.Exports exports : descriptor.exports()) {
                            String source = exports.source();
                            Set<Module> openToTargets = openPackages.get(source);
                            if (openToTargets != null && openToTargets.contains(everyoneModule)) {
                                continue;
                            }

                            if (exports.isQualified()) {
                                Set<Module> targets = exportedPackages.getOrDefault(source, new HashSet<>(exports.targets().size())); // noEconomicSet(streaming)
                                for (String target : exports.targets()) {
                                    Module m2 = (Module) moduleFindModuleMethod.invoke(null, target, Map.of(), nameToModule, runtimeModuleLayer.parents());
                                    if (m2 != null) {
                                        if (openToTargets == null || !openToTargets.contains(m2)) {
                                            targets.add(m2);
                                        }
                                    }
                                }
                                if (!targets.isEmpty()) {
                                    exportedPackages.put(source, targets);
                                }
                            } else {
                                exportedPackages.put(source, everyoneSet);
                            }
                        }

                        moduleOpenPackagesField.set(m, openPackages);
                        moduleExportedPackagesField.set(m, exportedPackages);
                        if (ImageLayerBuildingSupport.buildingImageLayer()) {
                            LayeredModuleSingleton singleton = LayeredModuleSingleton.singleton();
                            singleton.setOpenPackages(m, openPackages);
                            singleton.setExportedPackages(m, exportedPackages);
                        }
                        rescan(access, openPackages, m, moduleOpenPackagesField);
                        rescan(access, exportedPackages, m, moduleExportedPackagesField);
                    }
                }
                if (isolated == null) {
                    access.rescanObject(m, scanReason);
                }
            }

            return nameToModule;
        }

        /**
         * Module equality is identity based. Use names only to order storage, never to decide
         * membership. The two special unnamed targets have the same loader and a null name.
         */
        private int moduleKind(Module module) {
            if (module == everyoneModule) {
                return 0;
            }
            if (module == allUnnamedModule) {
                return 1;
            }
            return module.isNamed() ? 2 : 3;
        }

        private final Comparator<Module> moduleOrder = Comparator.comparingInt(this::moduleKind)
                        .thenComparing(Module::getName, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(m -> m.getClassLoader() == null ? "" : m.getClassLoader().getClass().getName())
                        .thenComparing(m -> m.getClassLoader() == null ? null : m.getClassLoader().getName(), Comparator.nullsFirst(Comparator.naturalOrder()));

        private List<Map.Entry<Module, Module>> orderedPairs(Map<Module, Module> pairs) {
            var entries = new ArrayList<>(pairs.entrySet());
            if (!ImageLayerBuildingSupport.buildingImageLayer()) {
                entries.sort(Map.Entry.comparingByValue(moduleOrder));
            }
            return entries;
        }

        private Set<Module> orderedTargets(Set<Module> targets) {
            if (shouldCompactModuleMetadata()) {
                return targets.size() <= 1 ? Set.copyOf(targets) : new ModuleTargetSet(targets, moduleOrder);
            }
            List<Module> sorted = new ArrayList<>(targets);
            sorted.sort(moduleOrder);
            return new CopyOnWriteArraySet<>(sorted);
        }

        /**
         * Include modules resolved as dependencies even if no class of the module was reachable.
         * Install the tables only after replaying the last explicit grant.
         */
        @SuppressWarnings("unchecked")
        void orderModuleTables(AnalysisAccessBase access) throws IllegalAccessException {
            List<Module> modules = new ArrayList<>();
            synchronized (runtimeModules) {
                runtimeModules.values().forEach(byName -> modules.addAll(byName.values()));
            }
            modules.sort(moduleOrder);
            Module previous = null;
            for (Module module : modules) {
                if (previous != null && moduleOrder.compare(previous, module) == 0) {
                    LogUtils.warning("Cannot order distinct modules named %s with identical class loader types and names deterministically. Both identities are retained.", module.getName());
                }
                previous = module;
                var reads = (Set<Module>) moduleReadsField.get(module);
                if (reads != null) {
                    moduleReadsField.set(module, orderedTargets(reads));
                    rescanRuntimeField(access, module, moduleReadsField);
                }
                orderPackages(module, moduleOpenPackagesField, access);
                orderPackages(module, moduleExportedPackagesField, access);
            }
        }

        @SuppressWarnings("unchecked")
        private void orderPackages(Module module, Field field, AnalysisAccessBase access) throws IllegalAccessException {
            var packages = (Map<String, Set<Module>>) field.get(module);
            if (packages == null) {
                return;
            }
            // Inserting in sorted order also makes the shape of the tree independent of the input.
            var sorted = new TreeMap<String, Set<Module>>();
            for (String name : packages.keySet().stream().sorted().toList()) {
                sorted.put(name, orderedTargets(packages.get(name)));
            }
            field.set(module, sorted);
            rescanRuntimeField(access, module, field);
        }

        /// Gets the runtime built-in class loader that owns module metadata for `loader`.
        ///
        /// The JDK represents boot modules with a `null` module class loader, but
        /// `BuiltinClassLoader.packageToModule` stores `LoadedModule` entries against the boot
        /// `BuiltinClassLoader` instance. This method performs that conversion while preserving
        /// non-built-in class loaders as unsupported for the built-in loader maps.
        private BuiltinClassLoader runtimeBuiltinLoaderForModuleLoader(ClassLoader loader) {
            if (loader == null) {
                try {
                    return (BuiltinClassLoader) classLoadersBootLoaderMethod.invoke(null);
                } catch (IllegalAccessException | InvocationTargetException ex) {
                    throw VMError.shouldNotReachHere("Failed to retrieve the boot BuiltinClassLoader.", ex);
                }
            }
            return loader instanceof BuiltinClassLoader builtinLoader ? builtinLoader : null;
        }

        private void rescan(AnalysisAccessBase access, Map<String, Set<Module>> packages, Module m, Field modulePackagesField) {
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                access.rescanObject(packages, scanReason);
            } else {
                rescanRuntimeField(access, m, modulePackagesField);
            }
        }

        private Module getModule(String moduleName, Map<String, Module> nameToModule) {
            if (moduleName.equals(LayeredModuleSingleton.ALL_UNNAMED_MODULE_NAME)) {
                return allUnnamedModule;
            } else if (moduleName.equals(LayeredModuleSingleton.EVERYONE_MODULE_NAME)) {
                return everyoneModule;
            } else {
                return nameToModule.get(moduleName);
            }
        }

        private Module getModule(String moduleName, AnalysisAccessBase access) {
            if (moduleName.equals(LayeredModuleSingleton.ALL_UNNAMED_MODULE_NAME)) {
                return allUnnamedModule;
            } else if (moduleName.equals(LayeredModuleSingleton.EVERYONE_MODULE_NAME)) {
                return everyoneModule;
            } else {
                return imageClassLoader.findModule(moduleName).map(value -> getOrCreateRuntimeModuleForHostedModule(value, access)).orElse(null);
            }
        }

        @SuppressWarnings("unchecked")
        void addReads(AfterAnalysisAccessImpl accessImpl, Module module, Module other) throws IllegalAccessException {
            Set<Module> oldReads = (Set<Module>) moduleReadsField.get(module);
            Set<Module> reads = oldReads == null ? new HashSet<>(1) : new HashSet<>(oldReads); // noEconomicSet(streaming)
            reads.add(other == null ? allUnnamedModule : other);
            moduleReadsField.set(module, reads);
            rescanRuntimeField(accessImpl, module, moduleReadsField);
        }

        @SuppressWarnings("unchecked")
        void addExports(AfterAnalysisAccessImpl accessImpl, Module module, String pn, Module other) throws IllegalAccessException {
            if (other != null && module.isExported(pn, other)) {
                return;
            }

            Map<String, Set<Module>> exports = (Map<String, Set<Module>>) moduleExportedPackagesField.get(module);
            if (exports == null) {
                exports = new HashMap<>(1);
                addPreviousLayerExportedPackages(module, exports, moduleName -> getModule(moduleName, accessImpl));
                moduleExportedPackagesField.set(module, exports);
            }

            Set<Module> prev;
            if (other == null) {
                prev = exports.putIfAbsent(pn, allUnnamedModuleSet);
            } else {
                HashSet<Module> targets = new HashSet<>(1); // noEconomicSet(streaming)
                targets.add(other);
                prev = exports.putIfAbsent(pn, targets);
            }

            if (prev != null) {
                prev.add(other == null ? allUnnamedModule : other);
            }
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                LayeredModuleSingleton.singleton().setExportedPackages(module, exports);
            }
            rescan(accessImpl, exports, module, moduleExportedPackagesField);
        }

        /**
         * Encodes the "opens" and "exports" package names.
         */
        void encodeFields(AfterAnalysisAccessImpl accessImpl, Module module) throws IllegalAccessException {
            encodeField(moduleExportedPackagesField, accessImpl, module);
            encodeField(moduleOpenPackagesField, accessImpl, module);
        }

        @SuppressWarnings("unchecked")
        private void encodeField(Field field, AfterAnalysisAccessImpl accessImpl, Module module) throws IllegalAccessException {
            Map<String, Set<Module>> fieldValue = (Map<String, Set<Module>>) field.get(module);
            if (fieldValue == null) {
                return;
            }
            Map<String, Set<Module>> encodedFieldValue = new HashMap<>(fieldValue.size());
            for (Map.Entry<String, Set<Module>> entry : fieldValue.entrySet()) {
                encodedFieldValue.put(encoder.encodePackage(entry.getKey()), entry.getValue());
            }
            field.set(module, encodedFieldValue);
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                accessImpl.rescanObject(encodedFieldValue, scanReason);
            } else {
                rescanRuntimeField(accessImpl, module, field);
            }
        }

        @SuppressWarnings("unchecked")
        void addOpens(AfterAnalysisAccessImpl accessImpl, Module module, String pn, Module other) throws IllegalAccessException {
            if (other != null && module.isOpen(pn, other)) {
                return;
            }

            Map<String, Set<Module>> opens = (Map<String, Set<Module>>) moduleOpenPackagesField.get(module);
            if (opens == null) {
                opens = new HashMap<>(1);
                addPreviousLayerOpenPackages(module, opens, moduleName -> getModule(moduleName, accessImpl));
                moduleOpenPackagesField.set(module, opens);
            }

            Set<Module> prev;
            if (other == null) {
                prev = opens.putIfAbsent(pn, allUnnamedModuleSet);
            } else {
                HashSet<Module> targets = new HashSet<>(1); // noEconomicSet(streaming)
                targets.add(other);
                prev = opens.putIfAbsent(pn, targets);
            }

            if (prev != null) {
                prev.add(other == null ? allUnnamedModule : other);
            }
            if (ImageLayerBuildingSupport.buildingImageLayer()) {
                LayeredModuleSingleton.singleton().setOpenPackages(module, opens);
            }
            rescan(accessImpl, opens, module, moduleOpenPackagesField);
        }

        private void addPreviousLayerOpenPackages(Module module, Map<String, Set<Module>> packages, Function<String, Module> nameToModule) {
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                addPreviousLayerPackages(packages, nameToModule, LayeredModuleSingleton.singleton().getOpenPackages(module));
            }
        }

        private void addPreviousLayerExportedPackages(Module module, Map<String, Set<Module>> packages, Function<String, Module> nameToModule) {
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                addPreviousLayerPackages(packages, nameToModule, LayeredModuleSingleton.singleton().getExportedPackages(module));
            }
        }

        private static void addPreviousLayerPackages(Map<String, Set<Module>> packages, Function<String, Module> nameToModule, Map<String, Set<String>> previousOpens) {
            if (previousOpens != null) {
                for (var entry : previousOpens.entrySet()) {
                    packages.put(entry.getKey(), entry.getValue().stream().map(nameToModule).filter(Objects::nonNull).collect(Collectors.toCollection(HashSet::new)));
                }
            }
        }

        void patchModuleLayerField(AnalysisAccessBase accessImpl, Module module, ModuleLayer runtimeBootLayer) throws IllegalAccessException {
            moduleLayerField.set(module, runtimeBootLayer);
            rescanRuntimeField(accessImpl, module, moduleLayerField);
        }

        void patchModuleLoaderField(Module module, ClassLoader loader) throws IllegalAccessException {
            moduleLoaderField.set(module, loader);
        }

        ModuleLayer createNewModuleLayerInstance(Configuration cf) throws InvocationTargetException, InstantiationException, IllegalAccessException {
            return moduleLayerConstructor.newInstance(cf, List.of(), null);
        }

        void patchModuleLayerNameToModuleField(AnalysisAccessBase accessImpl, ModuleLayer moduleLayer, Map<String, Module> nameToModule) throws IllegalAccessException {
            Map<String, Module> runtimeNameToModule = shouldCompactModuleMetadata() ? Map.copyOf(nameToModule) : nameToModule;
            moduleLayerNameToModuleField.set(moduleLayer, runtimeNameToModule);
            rescanRuntimeField(accessImpl, moduleLayer, moduleLayerNameToModuleField);
        }

        void patchModuleLayerParentsField(AnalysisAccessBase accessImpl, ModuleLayer moduleLayer, List<ModuleLayer> parents) throws IllegalAccessException {
            moduleLayerParentsField.set(moduleLayer, parents);
            rescanRuntimeField(accessImpl, moduleLayer, moduleLayerParentsField);
        }

        void patchModuleLayerServicesCatalogField(AnalysisAccessBase accessImpl, ModuleLayer moduleLayer, ServicesCatalog servicesCatalog) throws IllegalAccessException {
            moduleLayerServicesCatalogField.set(moduleLayer, servicesCatalog);
            rescanRuntimeField(accessImpl, moduleLayer, moduleLayerServicesCatalogField);
        }

        @SuppressWarnings("unchecked")
        void patchBuiltinClassLoaderNameToModuleField(AnalysisAccessBase accessImpl, BuiltinClassLoader loader, Map<String, ModuleReference> nameToModule) throws IllegalAccessException {
            Map<String, ModuleReference> builtinLoaderNameToModule = (Map<String, ModuleReference>) builtinClassLoaderNameToModuleField.get(loader);
            boolean changed = false;
            for (Map.Entry<String, ModuleReference> entry : nameToModule.entrySet()) {
                ModuleReference previous = builtinLoaderNameToModule.put(entry.getKey(), entry.getValue());
                changed |= previous != entry.getValue();
            }
            if (changed) {
                if (ImageLayerBuildingSupport.buildingImageLayer()) {
                    /*
                     * GR-75458 tracks whether BuiltinClassLoader.nameToModule needs dedicated
                     * layered-image handling similar to Module open/exported package maps.
                     */
                    accessImpl.rescanObject(builtinLoaderNameToModule, scanReason);
                } else {
                    rescanRuntimeField(accessImpl, loader, builtinClassLoaderNameToModuleField);
                }
            }
        }

        /// Rebuilds the runtime `BuiltinClassLoader.packageToModule` entries for packages selected
        /// by analysis.
        ///
        /// Packages in the same module share one JDK `LoadedModule` instance, matching
        /// `BuiltinClassLoader.loadModule`. The map is cleared before repopulating it so the final
        /// boot layer synthesis replaces the broader before-analysis prototype. The static field is
        /// transformed into `runtimePackageToModule` during image heap scanning, so rescanning that
        /// map is enough to keep the image heap and the JDK lookup table consistent.
        void patchBuiltinClassLoaderPackageToModuleField(AnalysisAccessBase accessImpl, Map<BuiltinClassLoader, Map<String, ModuleReference>> packageToModule) {
            runtimePackageToModule.clear();
            for (Map.Entry<BuiltinClassLoader, Map<String, ModuleReference>> loaderEntry : packageToModule.entrySet()) {
                BuiltinClassLoader loader = loaderEntry.getKey();
                Map<ModuleReference, Object> loadedModules = new HashMap<>();
                for (Map.Entry<String, ModuleReference> packageEntry : loaderEntry.getValue().entrySet()) {
                    try {
                        ModuleReference moduleReference = packageEntry.getValue();
                        Object loadedModule = loadedModules.get(moduleReference);
                        if (loadedModule == null) {
                            loadedModule = loadedModuleConstructor.newInstance(loader, moduleReference);
                            loadedModules.put(moduleReference, loadedModule);
                        }
                        runtimePackageToModule.put(packageEntry.getKey(), loadedModule);
                    } catch (InstantiationException | IllegalAccessException | InvocationTargetException ex) {
                        throw VMError.shouldNotReachHere("Failed to create a runtime BuiltinClassLoader.LoadedModule.", ex);
                    }
                }
            }
            accessImpl.rescanObject(runtimePackageToModule, scanReason);
        }

        ClassLoader getClassLoaderForBootLayerModule(String name) {
            Optional<Module> module = ModuleLayer.boot().findModule(name);
            assert module.isPresent();
            return module.get().getClassLoader();
        }

        ClassLoader getClassLoaderForModuleInModuleLayer(ModuleLayer hostedModuleLayer, String name) {
            Optional<Module> module = hostedModuleLayer.findModule(name);
            if (module.isPresent() && (isolated == null || hasModuleReference(module.get()))) {
                return module.get().getClassLoader();
            }
            if (ModuleLoaderMap.bootModules().contains(name)) {
                return null;
            }
            if (ModuleLoaderMap.platformModules().contains(name)) {
                return ClassLoaders.platformClassLoader();
            }
            return imageClassLoader.getClassLoader();
        }

        Object invokeSystemModuleFinderAllSystemModules() {
            try {
                return systemModuleFindersAllSystemModulesMethod.invoke(null);
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively invoke SystemModuleFinders.allSystemModules().", e);
            }
        }

        ModuleFinder invokeSystemModuleFinderOf(Object systemModules) {
            try {
                return (ModuleFinder) systemModuleFindersOfMethod.invoke(null, systemModules);
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively invoke SystemModuleFinders.of().", e);
            }
        }

        Object invokeSystemModuleFinderSystemModules(String mainModule) {
            try {
                return systemModuleFindersSystemModulesMethod.invoke(null, mainModule);
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively invoke SystemModuleFinders.systemModules().", e);
            }
        }

        ModuleFinder invokeModuleBootstrapLimitFinder(ModuleFinder finder, Set<String> roots, Set<String> otherModules) {
            try {
                return (ModuleFinder) moduleBootstrapLimitFinderMethod.invoke(null, finder, roots, otherModules);
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively invoke ModuleBootstrap.limitFinder().", e);
            }
        }

        @SuppressWarnings("unchecked")
        Set<String> invokeDefaultRootsComputeMethod(ModuleFinder finder1, ModuleFinder finder2) {
            try {
                return (Set<String>) defaultRootsComputeMethod.invoke(null, finder1, finder2);
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively invoke DefaultRoots.compute().", e);
            }
        }

        /**
         * In the future, this can be replaced by calling Module#isNativeAccessEnabled(). We
         * currently do it this way to still be compatible with older JDKs.
         */
        boolean allowsNativeAccess(Module module) {
            assert moduleEnableNativeAccessField != null : "Only available on JDK19+";
            try {
                return (boolean) moduleEnableNativeAccessField.get(module);
            } catch (IllegalAccessException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively access Module.enableNativeAccess.", e);
            }

        }

        /**
         * Allows the given module to perform native access.
         */
        void enableNativeAccess(AnalysisAccessBase access, Module module) {
            VMError.guarantee(!allowsNativeAccess(module), "Cannot reset native access");
            assert moduleEnableNativeAccessField != null : "Only available on JDK19+";
            try {
                moduleEnableNativeAccessField.set(module, true);
                rescanRuntimeField(access, module, moduleEnableNativeAccessField);
            } catch (IllegalAccessException e) {
                throw VMError.shouldNotReachHere("Failed to reflectively set Module.enableNativeAccess.", e);
            }
        }

        /**
         * Send only the file locations and module names to the guest. The guest transformer can
         * then inspect its own module references and preserve non-file objects by identity.
         */
        private static @GuestType(FieldValueTransformer.class) JavaConstant createModuleReferenceLocationTransformer(Collection<ModuleReference> moduleReferences) {
            List<String> names = new ArrayList<>();
            List<String> locations = new ArrayList<>();
            for (ModuleReference reference : moduleReferences) {
                URI location = reference.location().orElse(null);
                if (location != null && "file".equalsIgnoreCase(location.getScheme())) {
                    names.add(reference.descriptor().name());
                    locations.add(location.toString());
                }
            }

            GuestAccess guest = GuestAccess.get();
            var create = guest.lookupMethod(guest.lookupType(ResetModuleReferenceLocation.class), "create", String[].class, String[].class);
            return guest.invokeStatic(create, guest.asGuestStringArray(names.toArray(String[]::new)), guest.asGuestStringArray(locations.toArray(String[]::new)));
        }
    }

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    public record ApplicationModuleImpl(Set<String> names) implements ApplicationModules {
    }

}
