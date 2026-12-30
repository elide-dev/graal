/*
 * Copyright (c) 2012, 2026, Oracle and/or its affiliates. All rights reserved.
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

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.annotation.Annotation;
import java.lang.annotation.AnnotationFormatError;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.reflect.AnnotatedElement;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.AnnotationAccess;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.CHeader;
import org.graalvm.nativeimage.c.constant.CEnum;
import org.graalvm.nativeimage.c.function.CLibrary;
import org.graalvm.nativeimage.c.struct.CPointerTo;
import org.graalvm.nativeimage.c.struct.CStruct;
import org.graalvm.nativeimage.c.struct.RawPointerTo;
import org.graalvm.nativeimage.c.struct.RawStructure;

import com.oracle.graal.pointsto.ExtensionPolicy;
import com.oracle.graal.pointsto.flow.MethodFlowsGraph;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.util.HostedSubstrateUtil;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.imagelayer.LayeredDispatchTableFeature;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.HostedModuleSupport;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.TypeResult;

import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.vmaccess.ResolvedJavaModule;
import jdk.graal.compiler.vmaccess.ResolvedJavaModuleLayer;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.annotation.Annotated;

/**
 * This class maintains a dictionary of the classes {@linkplain #loadAllClasses() loaded} from the
 * Native Image builder class-path and module-path. Until Terminus is done, it unfortunately also
 * includes classes loaded from the application class-path and module-path. Terminus is working to
 * ensure the latter are _only_ managed by {@link GuestTypes}.
 */
public final class ImageClassLoader {
    /**
     * The types, methods and fields available in the guest context.
     */
    public final GuestTypes guestTypes;

    /**
     * The platform of the target image being built.
     */
    public final Platform platform;

    public final NativeImageClassLoaderSupport classLoaderSupport;
    /** The module path used to create the guest, including modules invisible to the builder. */
    final ModuleFinder guestModules;
    /** Application roots and resolved system modules, excluding private VMAccess modules. */
    final Map<String, ModuleReference> guestImageModules;

    /** Guest-only modules are represented by the prototypes maintained by ModuleLayerFeature. */
    private Function<ResolvedJavaType, Module> resourceModule = type -> OriginalClassProvider.getJavaClass(type).getModule();

    private Function<String, Optional<Module>> namedResourceModule = this::findModule;
    private Function<Module, JavaConstant> guestResourceModule;

    void setResourceModuleLookup(Function<ResolvedJavaType, Module> lookup, Function<String, Optional<Module>> namedLookup, Function<Module, JavaConstant> guestLookup) {
        resourceModule = lookup;
        namedResourceModule = namedLookup;
        guestResourceModule = guestLookup;
    }

    /** Application modules that have no java.lang.Module in the builder's boot layer. */
    public boolean isGuestApplicationModule(String name) {
        return GuestAccess.get().isFullyIsolated() && guestModules.find(name).isPresent();
    }

    /** The isolated application layer has a single loader, so packages have at most one owner. */
    public Optional<String> guestModuleForPackage(String packageName) {
        return guestModules.findAll().stream().map(ModuleReference::descriptor)
                        .filter(descriptor -> descriptor.packages().contains(packageName))
                        .map(descriptor -> descriptor.name()).findFirst();
    }

    /**
     * The isolated boot layer also contains the VMAccess bridge and private runtime bytecodes.
     * These are visible to features enumerating the boot layer but are not image modules. Never
     * use a same-named module in the builder as the source of their resources.
     */
    boolean isBuildTimeOnlyGuestModule(String name) {
        GuestAccess guest = GuestAccess.get();
        return guest.isFullyIsolated() && !guestImageModules.containsKey(name) && guest.bootModuleLayer().findModule(name).isPresent();
    }

    Optional<Module> findResourceModule(String name) {
        return namedResourceModule.apply(name);
    }

    JavaConstant guestResourceModule(Module module) {
        return module == null ? JavaConstant.NULL_POINTER : guestResourceModule.apply(module);
    }

    Module resourceModule(ResolvedJavaType type) {
        return resourceModule.apply(type);
    }

    /** Private guest code used for runtime substitutions and snippets, outside the image path. */
    private final ModuleReference runtimeBytecodes;
    private Set<String> guestRuntimeClasses = Set.of();

    /** Returns whether this builder class is also packaged in the private guest archive. */
    public boolean hasGuestRuntimeBytecodes(Class<?> type) {
        return guestRuntimeClasses.contains(type.getName()) && getBuilderModules().contains(type.getModule());
    }

    public final DeadlockWatchdog watchdog;

    /**
     * The set of builder-context classes compatible with the {@linkplain #platform target platform}
     * that should _not_ end up in the image. Once project Terminus is resolved, this should be
     * deleted and only {@link #hostedOnlyClasses} remains.
     */
    private final EconomicSet<Class<?>> builderClasses = EconomicSet.create();

    /**
     * The set of hosted-only classes loaded from the Native Image class-path and module-path.
     */
    private final EconomicSet<Class<?>> hostedOnlyClasses = EconomicSet.create();

    /**
     * Builder modules that comprise the Native Image builder. This does not describe which modules are
     * visible in a guest VM access context.
     */
    private Set<Module> builderModules;

    /**
     * Modules containing SVM runtime code rather than application code. Membership in this set is used
     * by {@link SVMHost#isCoreType(ResolvedJavaType)} to classify SVM runtime types. In an open type
     * world, {@link ExtensionPolicy#isTypeClosed(AnalysisType)} treats their type hierarchies as closed,
     * {@link ExtensionPolicy#isFieldClosed(ResolvedJavaField)} treats their fields as closed by default, and
     * {@link MethodFlowsGraph} excludes their methods from open-world saturation.
     * <p>
     * In layered builds, {@link ExtensionLayerImageFeature} requires these types and their subtypes to
     * be complete in the initial layer, while {@link LayeredDispatchTableFeature} omits calls involving
     * these modules from virtual-call roots persisted for later layers. At image run time,
     * {@link #getDynamicHubClassLoader(Class)} assigns these classes the null class loader.
     * <p>
     * During the Terminus migration, non-isolated builds also include builder modules that still contain
     * SVM runtime code.
     */
    private Set<ResolvedJavaModule> coreGuestModules;

    /**
     * The guest resolves upgrade and system modules before the application module path. Keep
     * shadowed descriptors out of package ownership, service discovery and resource readers.
     */
    private record ApplicationModuleFinder(ModuleFinder path, ModuleFinder system) implements ModuleFinder {
        @Override
        public Optional<ModuleReference> find(String name) {
            return system.find(name).isPresent() ? Optional.empty() : path.find(name);
        }

        @Override
        public Set<ModuleReference> findAll() {
            Set<ModuleReference> visible = path.findAll().stream().filter(ref -> system.find(ref.descriptor().name()).isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
            return Collections.unmodifiableSet(visible);
        }
    }

    ImageClassLoader(Platform platform, NativeImageClassLoaderSupport classLoaderSupport, ModuleFinder guestModules, ModuleReference runtimeBytecodes) {
        this.guestModules = GuestAccess.get().isFullyIsolated() ? new ApplicationModuleFinder(guestModules, classLoaderSupport.upgradeAndSystemModuleFinder) : guestModules;
        this.runtimeBytecodes = runtimeBytecodes;
        this.platform = platform;
        this.classLoaderSupport = classLoaderSupport;

        OptionValues parsedHostedOptions = classLoaderSupport.getParsedHostedOptions();
        int watchdogInterval = SubstrateOptions.DeadlockWatchdogInterval.getValue(parsedHostedOptions);
        boolean watchdogExitOnTimeout = SubstrateOptions.DeadlockWatchdogExitOnTimeout.getValue(parsedHostedOptions);
        this.watchdog = new DeadlockWatchdog(watchdogInterval, watchdogExitOnTimeout);
        this.guestTypes = new GuestTypes(GuestAccess.get(), platform);
        this.guestImageModules = collectGuestImageModules(GuestAccess.get());
        classLoaderSupport.getBuildClassPath().stream().map(Path::toUri).forEach(this.guestTypes.builderURILocations::add);
    }

    private Map<String, ModuleReference> collectGuestImageModules(GuestAccess guest) {
        if (!guest.isFullyIsolated()) {
            return Map.of();
        }
        // The native builder's boot layer can differ from the guest's in both directions.
        // Keep system providers first and let guest path entries supply their own bytes.
        Map<String, ModuleReference> modules = new LinkedHashMap<>();
        var boot = guest.bootModuleLayer();
        for (ModuleReference ref : classLoaderSupport.upgradeAndSystemModuleFinder.findAll()) {
            String name = ref.descriptor().name();
            if (boot.findModule(name).isPresent()) {
                modules.put(name, ref);
            }
        }
        guestModules.findAll().forEach(ref -> modules.put(ref.descriptor().name(), ref));
        return Collections.unmodifiableMap(modules);
    }

    @SuppressWarnings("unused")
    public void loadAllClasses() throws InterruptedException {
        ForkJoinPool executor = ForkJoinPool.commonPool();
        try {
            classLoaderSupport.loadAllClasses(executor, this);
        } finally {
            boolean isQuiescence = false;
            while (!isQuiescence) {
                isQuiescence = executor.awaitQuiescence(10, TimeUnit.MINUTES);
                if (!isQuiescence) {
                    LogUtils.warning("Class loading is slow. Waiting for tasks to complete...");
                    /* DeadlockWatchdog should fail the build eventually. */
                }
            }
        }
        classLoaderSupport.allClassesLoaded();
        guestTypes.reportBuilderClassesInApplication(classLoaderSupport.getParsedHostedOptions());

    }

    /**
     * Register substitutions, native libraries, C entry points and C layouts from the private runtime archive.
     * Avoid scanning unrelated snippet signatures, which can refer to compiler-only types.
     * Register a class with multiple annotations only once.
     */
    private void registerRuntimeTypes() {
        // The compiled builder has already substituted some of these classes and cannot
        // enumerate the original declarations. Inspect the same archive the guest loads.
        var annotations = List.of(TargetClass.class, CContext.class, CEnum.class, CHeader.class, CLibrary.class, CPointerTo.class, CStruct.class, RawPointerTo.class, RawStructure.class);
        Set<String> descriptors = annotations.stream().map(Class::descriptorString).collect(Collectors.toSet());
        var classFile = ClassFile.of();
        try (var reader = runtimeBytecodes.open()) {
            for (String name : guestRuntimeClasses) {
                String resource = name.replace('.', '/') + ".class";
                try (var stream = reader.open(resource).orElseThrow()) {
                    var model = classFile.parse(stream.readAllBytes());
                    var visible = model.findAttribute(Attributes.runtimeVisibleAnnotations());
                    if (visible.isPresent() && visible.get().annotations().stream().anyMatch(annotation -> descriptors.contains(annotation.className().stringValue()))) {
                        guestTypes.registerBuilderType(GuestAccess.get().lookupType(name));
                    }
                }
            }
        } catch (IOException ex) {
            throw VMError.shouldNotReachHere("Cannot inspect Native Image runtime types", ex);
        }
    }

    /**
     * Controls printing of otherwise silently swallowed LinkageErrors. This can be very useful when
     * diagnosing obscure Native Image problems.
     */
    private static final boolean PRINT_LINKAGE_ERRORS = Boolean.getBoolean(ImageClassLoader.class.getName() + ".traceSwallowedLinkageErrors");

    @SuppressWarnings("unused")
    static void handleClassLoadingError(LinkageError t, String format, Object... args) {
        /* we ignore class loading errors due to incomplete paths that people often have */
        if (PRINT_LINKAGE_ERRORS) {
            PrintStream out = System.out;
            out.println("Error " + format.formatted(args));
            t.printStackTrace(out);
        }
    }

    private static Class<?> getEnclosingClassOrNull(Class<?> clazz) {
        try {
            return clazz.getEnclosingClass();
        } catch (LinkageError e) {
            return null;
        }
    }

    public ClassLoader getDynamicHubClassLoader(Class<?> clazz) {
        if (isCoreType(clazz)) {
            /*
             * Use null-loader for VM implementation classes. Our own VM implementation code (e.g.
             * com.oracle.svm.core classes) are unrelated to the application code of the image and
             * should not share the same classloader at image run-time. Using null as the
             * classloader for such classes is in line with other use of the null-loader in Java.
             */
            return null;
        } else {
            /*
             * If the class is an application class then it was loaded by NativeImageClassLoader.
             * The ClassLoaderFeature object replacer will unwrap the original AppClassLoader from
             * the NativeImageClassLoader.
             */
            return clazz.getClassLoader();
        }
    }

    public boolean isCoreType(Class<?> clazz) {
        GuestAccess guestAccess = GuestAccess.get();
        return isCoreType(guestAccess.lookupType(clazz));
    }

    public boolean isCoreType(ResolvedJavaType type) {
        return getCoreGuestModules().contains(GuestAccess.get().getModule(type));
    }

    JavaConstant getDynamicHubClassLoader(ResolvedJavaType originalType, boolean isProxyClass) {
        /* Proxy arrays inherit the remapped loader of their elemental proxy class. */
        ResolvedJavaType elementalType = originalType.getElementalType();
        boolean isElementalProxyClass = originalType.isArray() ? JVMCIReflectionUtil.isProxyClass(elementalType) : isProxyClass;
        if (!isElementalProxyClass) {
            return getReportedClassLoader(originalType);
        }

        ResolvedJavaType[] interfaces = elementalType.getInterfaces();
        JavaConstant commonLoader = JavaConstant.NULL_POINTER;
        ResolvedJavaType commonInterface = null;
        for (ResolvedJavaType intf : interfaces) {
            JavaConstant intfLoader = getReportedClassLoader(intf);
            if (isSameOrParentGuestClassLoader(commonLoader, intfLoader)) {
                commonLoader = intfLoader;
                commonInterface = intf;
            } else if (!isSameOrParentGuestClassLoader(intfLoader, commonLoader)) {
                throw incompatibleGuestClassLoaders(commonInterface, commonLoader, intf, intfLoader);
            }
        }
        return commonLoader;
    }

    private JavaConstant getReportedClassLoader(ResolvedJavaType type) {
        if (isCoreType(type)) {
            return JavaConstant.NULL_POINTER;
        }
        return JVMCIReflectionUtil.getClassLoader(type);
    }

    /*
     * Module prototypes and symbol names still use ClassLoader keys. A loader created by
     * application code, or by the JDK for generated classes, exists only in the guest. Give
     * each such loader a distinct key for this image build. Never use it to load a class.
     */
    private static final class GuestLoaderKey extends ClassLoader {
        private final JavaConstant guestLoader;

        private GuestLoaderKey(JavaConstant loader) {
            super(displayName(loader), null);
            this.guestLoader = loader;
        }

        private static String displayName(JavaConstant loader) {
            GuestAccess guest = GuestAccess.get();
            String name = guest.asHostString(JVMCIReflectionUtil.readInstanceField(loader, guest.elements.java_lang_ClassLoader, "name"));
            return name != null ? name : guest.getProviders().getMetaAccess().lookupJavaType(loader).toClassName();
        }
    }

    private final ConcurrentHashMap<JavaConstant, ClassLoader> isolatedLoaders = new ConcurrentHashMap<>();

    /** Map a defining loader to the builder identity used for module metadata and link symbols. */
    ClassLoader hostedLoader(JavaConstant loader) {
        GuestAccess guest = GuestAccess.get();
        if (loader.isNull()) {
            return null;
        }
        if (!guest.isFullyIsolated()) {
            return guest.asHostObject(ClassLoader.class, loader);
        }
        return isolatedLoaders.computeIfAbsent(loader, this::resolveIsolatedLoader);
    }

    private ClassLoader resolveIsolatedLoader(JavaConstant loader) {
        GuestAccess guest = GuestAccess.get();
        if (loader.equals(classLoaderSupport.getGuestClassLoader())) {
            return getClassLoader();
        }
        if (loader.equals(guest.invokeStatic(guest.elements.java_lang_ClassLoader_getPlatformClassLoader))) {
            return ClassLoader.getPlatformClassLoader();
        }
        if (loader.equals(BootLoaderSupport.getGuestBootLoader())) {
            return BootLoaderSupport.getBootLoader();
        }
        return new GuestLoaderKey(loader);
    }

    /** Recover the guest instance for a runtime module's defining loader. */
    JavaConstant guestLoader(ClassLoader loader) {
        GuestAccess guest = GuestAccess.get();
        VMError.guarantee(guest.isFullyIsolated());
        if (loader == null) {
            return JavaConstant.NULL_POINTER;
        } else if (loader == BootLoaderSupport.getBootLoader()) {
            return BootLoaderSupport.getGuestBootLoader();
        } else if (loader == ClassLoader.getPlatformClassLoader()) {
            return guest.invokeStatic(guest.elements.java_lang_ClassLoader_getPlatformClassLoader);
        } else if (loader instanceof GuestLoaderKey key) {
            return key.guestLoader;
        }
        VMError.guarantee(loader == HostedSubstrateUtil.getRuntimeClassLoader(ClassLoader.getSystemClassLoader()), "Unsupported guest loader: %s", loader);
        return classLoaderSupport.getGuestClassLoader();
    }

    static boolean isSameOrParentGuestClassLoader(JavaConstant parent, JavaConstant child) {
        if (parent.isNull()) {
            return true;
        }
        GuestAccess guestAccess = GuestAccess.get();
        JavaConstant current = child;
        while (!current.isNull()) {
            if (parent.equals(current)) {
                return true;
            }
            current = guestAccess.invoke(guestAccess.elements.java_lang_ClassLoader_getParent, current);
        }
        return false;
    }

    private static IllegalArgumentException incompatibleGuestClassLoaders(ResolvedJavaType firstInterface, JavaConstant firstLoader,
                    ResolvedJavaType secondInterface, JavaConstant secondLoader) {
        return new IllegalArgumentException("Proxy interfaces have incomparable effective class loaders: " +
                        firstInterface.toClassName() + " (" + firstLoader + ") and " + secondInterface.toClassName() + " (" + secondLoader + ")");
    }

    /**
     * Type of result returned by {@link ImageClassLoader#isPlatformSupported}.
     */
    public enum PlatformSupportResult {
        /**
         * The element is not supported.
         */
        NO,

        /**
         * The element is supported but only during native image generation.
         */
        HOSTED,

        /**
         * The element is supported.
         */
        YES;

        /**
         * Returns the most restrictive value between this result and {@code other}.
         */
        public PlatformSupportResult and(PlatformSupportResult other) {
            if (ordinal() < other.ordinal()) {
                return this;
            }
            return other;
        }

        static {
            assert NO.and(YES) == NO;
            assert YES.and(NO) == NO;
            assert NO.and(HOSTED) == NO;
            assert HOSTED.and(NO) == NO;
            assert YES.and(HOSTED) == HOSTED;
            assert HOSTED.and(YES) == HOSTED;
        }
    }

    /**
     * Determines if {@code element} is supported on {@code thePlatform} by consulting the
     * {@link Platforms} annotation on {@code element}.
     * <p>
     * If {@code element} is a {@link ResolvedJavaType}, the {@link Platforms} annotation on its
     * enclosing classes and package are consulted as well.
     */
    public PlatformSupportResult isPlatformSupported(Annotated element, Platform thePlatform) {
        return guestTypes.isPlatformSupported(element, thePlatform);
    }

    /* GR-79036: Unify this core-reflection path with guest type platform filtering. */
    private static PlatformSupportResult isBuilderPlatformSupported(Class<?> clazz, Platform thePlatform) {
        PlatformSupportResult res = isBuilderPlatformSupported0(clazz, thePlatform);
        if (res == PlatformSupportResult.NO) {
            return res;
        }
        Package p = clazz.getPackage();
        if (p != null) {
            res = res.and(isBuilderPlatformSupported0(p, thePlatform));
            if (res == PlatformSupportResult.NO) {
                return res;
            }
        }
        Class<?> enclosingClass = getEnclosingClassOrNull(clazz);
        while (enclosingClass != null && res != PlatformSupportResult.NO) {
            res = res.and(isBuilderPlatformSupported0(enclosingClass, thePlatform));
            enclosingClass = getEnclosingClassOrNull(enclosingClass);
        }
        return res;
    }

    private static PlatformSupportResult isBuilderPlatformSupported0(AnnotatedElement element, Platform thePlatform) {
        if (thePlatform == null) {
            return PlatformSupportResult.YES;
        }
        Platforms platforms = getPlatformsAnnotation(element);
        if (platforms != null) {
            for (Class<? extends Platform> platformGroup : platforms.value()) {
                if (platformGroup == Platform.HOSTED_ONLY.class) {
                    return PlatformSupportResult.HOSTED;
                }
            }
            if (!NativeImageGenerator.includedIn(thePlatform, platforms)) {
                return PlatformSupportResult.NO;
            }
        }
        return PlatformSupportResult.YES;
    }

    private static Platforms getPlatformsAnnotation(AnnotatedElement element) {
        try {
            Platforms platforms;
            // Checkstyle: allow direct annotation access
            platforms = element.getAnnotation(Platforms.class);
            // Checkstyle: disallow direct annotation access
            return platforms;
        } catch (LinkageError | AnnotationFormatError e) {
            return null;
        }
    }

    /**
     * Registers a class loaded from the image class-path or module-path.
     */
    void registerClass(Class<?> clazz) {
        PlatformSupportResult res;
        try {
            ResolvedJavaType type = GuestAccess.get().lookupType(clazz);
            res = isPlatformSupported(type, platform);
        } catch (LinkageError error) {
            handleClassLoadingError(error, "host: getting @Platforms annotation value for %s", clazz);
            res = PlatformSupportResult.NO;
        }

        registerClass(clazz, res);
    }

    /**
     * Registers a class loaded from a builder module that is not visible to the guest context.
     */
    void registerBuilderClass(Class<?> clazz) {
        registerClass(clazz, isBuilderPlatformSupported(clazz, platform));
    }

    private void registerClass(Class<?> clazz, PlatformSupportResult res) {
        if (res == PlatformSupportResult.HOSTED) {
            synchronized (hostedOnlyClasses) {
                hostedOnlyClasses.add(clazz);
            }
        } else if (res == PlatformSupportResult.YES) {
            synchronized (builderClasses) {
                builderClasses.add(clazz);
            }
        }
    }

    public Enumeration<URL> findResourcesByName(String resource) throws IOException {
        return classLoaderSupport.findConfigurationResources(resource, guestModules);
    }

    /**
     * Find an implementation in a Native Image builder module without consulting application or
     * guest loaders. Substitutions can be contributed by separate modules, such as FFM support.
     */
    public <T> Class<? extends T> findBuilderClass(String name, Class<T> service) {
        for (Module module : getBuilderModules()) {
            if (module.getName().startsWith(NativeImageGeneratorRunner.NATIVE_IMAGE_MODULE_PREFIX)) {
                Class<?> type = Class.forName(module, name);
                if (type != null && service.isAssignableFrom(type)) {
                    return type.asSubclass(service);
                }
            }
        }
        return null;
    }

    /**
     * Find class or fail if exception occurs.
     */
    public Class<?> findClassOrFail(String name) {
        return findClass(name).getOrFail();
    }

    /**
     * Find class, return result encoding class or failure reason.
     */
    public TypeResult<Class<?>> findClass(String name) {
        return findClass(name, true);
    }

    /**
     * Find class, return result encoding class or failure reason.
     */
    public TypeResult<Class<?>> findClass(String name, boolean allowPrimitives) {
        return findClass(name, allowPrimitives, getClassLoader());
    }

    /**
     * Find class, return result encoding class or failure reason.
     */
    public static TypeResult<Class<?>> findClass(String name, boolean allowPrimitives, ClassLoader loader) {
        try {
            if (allowPrimitives && name.indexOf('.') == -1) {
                Class<?> primitive = forPrimitive(name);
                if (primitive != null) {
                    return TypeResult.forClass(primitive);
                }
            }
            return TypeResult.forClass(forName(name, false, loader));
        } catch (ClassNotFoundException | LinkageError ex) {
            return TypeResult.forException(name, ex);
        }
    }

    public static Class<?> forPrimitive(String name) {
        return switch (name) {
            case "boolean" -> boolean.class;
            case "char" -> char.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "void" -> void.class;
            default -> null;
        };
    }

    public Class<?> forName(String className) throws ClassNotFoundException {
        return forName(className, false);
    }

    public Class<?> forName(String className, boolean initialize) throws ClassNotFoundException {
        return forName(className, initialize, getClassLoader());
    }

    public static Class<?> forName(String className, boolean initialize, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(className, initialize, loader);
    }

    public Class<?> forName(String className, Module module) throws ClassNotFoundException {
        if (module == null) {
            return forName(className);
        }
        return classLoaderSupport.loadClassFromModule(module, className);
    }

    /**
     * Deprecated. Use {@link ImageClassLoader#classpath()} instead.
     *
     * @return image classpath as a list of strings.
     */
    @Deprecated
    public List<String> getClasspath() {
        return classpath().stream().map(Path::toString).collect(Collectors.toList());
    }

    public List<Path> classpath() {
        return classLoaderSupport.classpath();
    }

    public List<Path> modulepath() {
        return classLoaderSupport.modulepath();
    }

    public List<Path> applicationClassPath() {
        return classLoaderSupport.applicationClassPath();
    }

    public List<Path> applicationModulePath() {
        return classLoaderSupport.applicationModulePath();
    }

    public <T> List<Class<? extends T>> findSubclasses(Class<T> baseClass, boolean includeHostedOnly) {
        ArrayList<Class<? extends T>> subclasses = new ArrayList<>();
        addSubclasses(builderClasses, baseClass, subclasses);
        if (includeHostedOnly) {
            addSubclasses(hostedOnlyClasses, baseClass, subclasses);
        }

        return subclasses;
    }

    private static <T> void addSubclasses(EconomicSet<Class<?>> classes, Class<T> baseClass, ArrayList<Class<? extends T>> result) {
        for (Class<?> c : classes) {
            if (baseClass.isAssignableFrom(c)) {
                result.add(c.asSubclass(baseClass));
            }
        }
    }

    public List<Class<?>> findAnnotatedClasses(Class<? extends Annotation> annotationClass, boolean includeHostedOnly) {
        ArrayList<Class<?>> result = new ArrayList<>();
        addAnnotatedClasses(builderClasses, annotationClass, result);
        if (includeHostedOnly) {
            addAnnotatedClasses(hostedOnlyClasses, annotationClass, result);
        }
        return result;
    }

    private static void addAnnotatedClasses(EconomicSet<Class<?>> classes, Class<? extends Annotation> annotationClass, ArrayList<Class<?>> result) {
        for (Class<?> c : classes) {
            if (AnnotationAccess.isAnnotationPresent(c, annotationClass)) {
                result.add(c);
            }
        }
    }

    public ClassLoader getClassLoader() {
        return classLoaderSupport.getClassLoader();
    }

    public Optional<Module> findModule(String moduleName) {
        return classLoaderSupport.findModule(moduleName);
    }

    public String getMainClassNotFoundErrorMessage(String className) {
        List<Path> classPath = applicationClassPath();
        String classPathString = classPath.isEmpty() ? "empty classpath" : "classpath: '%s'".formatted(pathsToString(classPath));
        List<Path> modulePath = applicationModulePath();
        String modulePathString = modulePath.isEmpty() ? "empty modulepath" : "modulepath: '%s'".formatted(pathsToString(modulePath));
        return String.format("Main entry point class '%s' neither found on %n%s nor%n%s.", className, classPathString, modulePathString);
    }

    private static String pathsToString(List<Path> paths) {
        return paths.stream().map(String::valueOf).collect(Collectors.joining(File.pathSeparator));
    }

    public Set<Module> getBuilderModules() {
        assert builderModules != null : "Builder modules not yet initialized.";
        return builderModules;
    }

    public void initBuilderModules() {
        builderModules = Collections.unmodifiableSet(NativeImageGeneratorRunner.getNativeImageBuilderModules());
        if (runtimeBytecodes != null) {
            // Hosted option overrides are copied before feature registration and initCoreModules.
            try (var reader = runtimeBytecodes.open(); var files = reader.list()) {
                guestRuntimeClasses = files.filter(name -> name.endsWith(".class"))
                                .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                                .collect(Collectors.toUnmodifiableSet());
            } catch (IOException ex) {
                throw VMError.shouldNotReachHere("Cannot read Native Image runtime types", ex);
            }
        }
    }

    public Set<ResolvedJavaModule> getCoreGuestModules() {
        assert coreGuestModules != null : "Core modules not yet initialized.";
        return coreGuestModules;
    }

    public void initCoreModules() {
        VMError.guarantee(BuildPhaseProvider.isFeatureRegistrationFinished(), "Querying core modules is only possible after feature registration is finished.");
        GuestAccess guestAccess = GuestAccess.get();
        Set<ResolvedJavaModule> modules = new LinkedHashSet<>();
        /*
         * Runtime code still spans host SVM modules until GR-76917 moves the remaining core runtime
         * ownership to guest modules. Non-isolated HostVMAccess can resolve those host modules from
         * host class literals, so include them here. Fully isolated Terminus excludes host-side
         * modules because they are invisible to the guest.
         */
        if (!guestAccess.isFullyIsolated()) {
            VMError.guarantee(ImageSingletons.contains(VMFeature.class), "Querying host-side core modules is only possible after VMFeature is available.");
            modules.add(guestAccess.getModule(guestAccess.lookupType(ImageSingletons.lookup(VMFeature.class).getClass())));
            modules.add(guestAccess.getModule(guestAccess.lookupType(SVMHost.class)));
        }
        ResolvedJavaModuleLayer guestModuleLayer = guestModuleLayer(guestAccess);
        if (runtimeBytecodes != null) {
            addCoreModule(modules, guestModuleLayer, runtimeBytecodes.descriptor().name());
            registerRuntimeTypes();
        }
        HostedModuleSupport.STANDARD_GUEST_MODULES.forEach(moduleName -> addCoreModule(modules, guestModuleLayer, moduleName));
        if (SubstrateOptions.EnableJVMCIGuest.getValue(HostedOptionValues.singleton().get())) {
            HostedModuleSupport.JVMCI_GUEST_MODULES.forEach(moduleName -> addCoreModule(modules, guestModuleLayer, moduleName));
        }
        if (SubstrateOptions.useLLVMBackend() || SubstrateOptions.useBitcodeBackend()) {
            String llvmBackendModule = SubstrateOptions.useBitcodeBackend() ? "org.graalvm.nativeimage.bitcode" : "org.graalvm.nativeimage.llvm";
            String llvmBackendTool = SubstrateOptions.useBitcodeBackend() ? "bitcode-backend" : "llvm-backend";
            modules.add(guestAccess.bootModuleLayer().findModule(llvmBackendModule)
                            .orElseThrow(() -> UserError.abort("The LLVM backend module '%s' is not available. Use --tool:%s or select a different compiler backend.",
                                            llvmBackendModule, llvmBackendTool)));
        }
        coreGuestModules = Collections.unmodifiableSet(modules);
    }

    private static void addCoreModule(Set<ResolvedJavaModule> modules, ResolvedJavaModuleLayer moduleLayer, String moduleName) {
        ResolvedJavaModule module = moduleLayer.findModule(moduleName)
                        .orElseThrow(() -> VMError.shouldNotReachHere("Could not resolve SVM core module in active VMAccess context: " + moduleName));
        VMError.guarantee(moduleName.equals(module.getName()), "Expected to resolve SVM core module %s, got %s.", moduleName, module.getName());
        modules.add(module);
    }

    private static ResolvedJavaModuleLayer guestModuleLayer(GuestAccess guestAccess) {
        /*
         * The guest module layer is not necessarily the boot module layer in HostVMAccess. Locate it
         * through a dedicated marker in the pure guest module so all guest modules can be resolved
         * uniformly. The builder module does not read the guest module, so the marker must be looked
         * up by name rather than referenced with a class literal.
         */
        String markerClassName = "com.oracle.svm.guest.GuestModuleLayerMarker";
        ResolvedJavaType markerType = guestAccess.lookupType(markerClassName);
        VMError.guarantee(markerType != null, "Could not resolve guest module layer marker class %s.", markerClassName);
        ResolvedJavaModule markerModule = guestAccess.getModule(markerType);
        String markerModuleName = "org.graalvm.nativeimage.guest";
        VMError.guarantee(markerModuleName.equals(markerModule.getName()), "Expected guest module layer marker class %s to resolve module %s, got %s.",
                        markerClassName, markerModuleName, markerModule.getName());
        ResolvedJavaModuleLayer moduleLayer = markerModule.getLayer();
        VMError.guarantee(moduleLayer != null, "Guest module layer marker class %s is not in a module layer.", markerClassName);
        return moduleLayer;
    }
}
