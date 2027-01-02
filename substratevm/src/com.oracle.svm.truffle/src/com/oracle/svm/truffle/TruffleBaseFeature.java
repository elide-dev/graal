/*
 * Copyright (c) 2013, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.truffle;

import static com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import static com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import static com.oracle.svm.shared.util.VMError.shouldNotReachHere;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.graalvm.collections.EconomicSet;
import org.graalvm.collections.Pair;
import org.graalvm.home.HomeFinder;
import org.graalvm.home.Version;
import org.graalvm.home.impl.DefaultHomeFinder;
import org.graalvm.nativeimage.AnnotationAccess;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;
import org.graalvm.nativeimage.hosted.RuntimeResourceAccess;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess.Optimized;

import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.AssertionsSupport;
import com.oracle.svm.core.BuildArtifacts;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.AnnotateOriginal;
import com.oracle.svm.core.annotate.Delete;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.RecomputeFieldValue.Kind;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.fieldvaluetransformer.FieldValueTransformerWithAvailability;
import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.core.fieldvaluetransformer.NewInstanceFieldValueTransformer;
import com.oracle.svm.core.graal.word.SubstrateWordTypes;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.imagelayer.LayeredImageOptions;
import com.oracle.svm.guest.staging.core.heap.Pod;
import com.oracle.svm.core.reflect.target.ReflectionSubstitutionSupport;
import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.guest.staging.core.stack.StackOverflowCheck;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.graal.hosted.runtimecompilation.GraalGraphObjectReplacer;
import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompilationFeature;
import com.oracle.svm.graal.hosted.runtimecompilation.SubstrateGraalCompilerSetup;
import com.oracle.svm.graal.hosted.runtimecompilation.SubstrateRuntimeProviders;
import com.oracle.svm.graal.meta.SubstrateUniverseFactory;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.GuestTypes;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.heap.PodSupport;
import com.oracle.svm.hosted.image.ImageHeapValueIdentityHashCodes;
import com.oracle.svm.hosted.jdk.HostedClassLoaderPackageManagement;
import com.oracle.svm.hosted.snippets.SubstrateGraphBuilderPlugins;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.TruffleRuntime;
import com.oracle.truffle.api.dsl.InlineSupport.InlinableField;
import com.oracle.truffle.api.impl.DefaultTruffleRuntime;
import com.oracle.truffle.api.instrumentation.TruffleInstrument;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.GenerateLibrary;
import com.oracle.truffle.api.library.LibraryExport;
import com.oracle.truffle.api.library.LibraryFactory;
import com.oracle.truffle.api.library.provider.DefaultExportProvider;
import com.oracle.truffle.api.nodes.DenyReplace;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.Node.Child;
import com.oracle.truffle.api.nodes.NodeClass;
import com.oracle.truffle.api.nodes.NodeInterface;
import com.oracle.truffle.api.object.DynamicObject;
import com.oracle.truffle.api.profiles.Profile;
import com.oracle.truffle.api.staticobject.StaticProperty;
import com.oracle.truffle.api.staticobject.StaticShape;

import jdk.graal.compiler.debug.MethodFilter;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration.Plugins;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInlineOnlyInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins.Registration;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.phases.util.Providers;
import jdk.graal.compiler.truffle.host.TruffleHostEnvironment;
import jdk.graal.compiler.truffle.substitutions.TruffleInvocationPlugins;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.internal.misc.TerminatingThreadLocal;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Base feature for using Truffle in the SVM. If only this feature is used (not included through
 * {@link TruffleFeature}'s dependency), then {@link TruffleRuntime} <b>must</b> be set to the
 * {@link DefaultTruffleRuntime}.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class TruffleBaseFeature implements InternalFeature {

    private static final MethodHandle VERSION_GET_COMPONENT = findVersionGetComponent();
    private static final String SUBSTRATE_RUNTIME = "com.oracle.svm.truffle.api.SubstrateTruffleRuntime";
    private static final String OPTIMIZED_RUNTIME = "com.oracle.truffle.runtime.OptimizedTruffleRuntime";

    @SuppressWarnings("unchecked")
    private static MethodHandle findVersionGetComponent() {
        try {
            return MethodHandles.lookup().findVirtual(Version.class, "getComponent", MethodType.methodType(int.class, int.class));
        } catch (ReflectiveOperationException e) {
            /*
             * Old org.graalvm.polyglot module without Version#getComponent(int) method.
             */
            return null;
        }
    }

    private static final String NATIVE_IMAGE_FILELIST_FILE_NAME = "native-image-resources.filelist";
    /**
     * When modifying the version values defined below, ensure that the corresponding version fields
     * in {@code TruffleVersions} are also updated accordingly to maintain consistency.
     */
    private static final Version NEXT_POLYGLOT_VERSION_UPDATE = Version.create(25, 8);
    private static final int MAX_JDK_VERSION = 26;

    @Override
    public String getURL() {
        return "https://github.com/oracle/graal/blob/master/substratevm/src/com.oracle.svm.truffle/src/com/oracle/svm/truffle/TruffleBaseFeature.java";
    }

    @Override
    public String getDescription() {
        return "Provides internal support for Truffle";
    }

    public static Class<?> lookupClass(String className) {
        try {
            return Class.forName(className, false, TruffleBaseFeature.class.getClassLoader());
        } catch (ClassNotFoundException ex) {
            throw new AssertionError(ex);
        }
    }

    public static class Options {

        @Option(help = "Check that context pre-initialization does not introduce absolute TruffleFiles into the image heap.")//
        public static final HostedOptionKey<Boolean> TruffleCheckPreinitializedFiles = new HostedOptionKey<>(true);

        @Option(help = "Treat methods matching the comma-separated MethodFilter patterns as Truffle runtime compilation boundaries.")//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> TruffleRuntimeCompilationExcludes = new HostedOptionKey<>(
                        AccumulatingLocatableMultiOptionValue.Strings.build());
    }

    public static final class IsEnabled implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            boolean enabled = ImageSingletons.contains(TruffleBaseFeature.class);
            if (enabled) {
                // Workaround for GR-75049: @SVMTest does not correctly process
                // META-INF/native-image.properties directives
                Module javaBase = ModuleLayer.boot().findModule("java.base").orElseThrow();
                ModuleSupport.accessModuleByClass(ModuleSupport.Access.EXPORT, TruffleBaseFeature.class, javaBase, "jdk.internal.misc");
            }
            return enabled;
        }
    }

    public static final class IsCreateProcessDisabled implements BooleanSupplier {
        static boolean query() {
            try {
                Class<?> clazz = Class.forName("com.oracle.truffle.polyglot.PolyglotEngineImpl");
                final boolean allowCreateProcess = ReflectionUtil.readField(clazz, "ALLOW_CREATE_PROCESS", null);
                return !allowCreateProcess;
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere(e);
            }
        }

        static final boolean ALLOW_CREATE_PROCESS = query();

        @Override
        public boolean getAsBoolean() {
            return ALLOW_CREATE_PROCESS;
        }
    }

    private static final Method NODE_CLASS_getAccesssedFields = ReflectionUtil.lookupMethod(NodeClass.class, "getAccessedFields");


    private ClassLoader imageClassLoader;
    private AnalysisMetaAccess metaAccess;
    private GraalGraphObjectReplacer graalGraphObjectReplacer;
    private RuntimeCompilationFeature guestCompilation;
    private MethodFilter runtimeCompilationExcludes;
    private final EconomicSet<ResolvedJavaType> guestNodes = EconomicSet.create();
    private final EconomicSet<ResolvedJavaType> registeredFactories = EconomicSet.create();
    private final EconomicSet<Class<?>> registeredClasses = EconomicSet.create();
    private final EconomicSet<ResolvedJavaType> registeredExportLibraryClasses = EconomicSet.create();
    private final EconomicSet<ResolvedJavaType> registeredExportLibraryReceiverClasses = EconomicSet.create();
    private final Set<ResolvedJavaType> pendingExportLibraryReceiverClasses = ConcurrentHashMap.newKeySet();
    private final Map<Class<?>, PossibleReplaceCandidatesSubtypeHandler> subtypeChecks = new HashMap<>();
    private boolean profilingEnabled;
    private ResolvedJavaField uncachedDispatchField;
    private ResolvedJavaField layoutInfoMapField;
    private ResolvedJavaField layoutMapField;
    private ResolvedJavaField libraryFactoryCacheField;
    private ResolvedJavaField staticShapeExceptionCacheField;
    private ResolvedJavaField imageLayoutsField;
    private ResolvedJavaField imageDispatchesField;
    private static final String RESOLVED_DISPATCH = "com.oracle.truffle.api.library.LibraryFactory$ResolvedDispatch";

    private record LanguageHome(Path source, Path relativePath) {
    }

    private final Map<String, LanguageHome> languageHomesToCopy = new LinkedHashMap<>();

    private Consumer<ResolvedJavaField> markAsUnsafeAccessed;
    private final ConcurrentMap<JavaConstant, Boolean> processedInlinedFields = new ConcurrentHashMap<>();

    private boolean needsAllEncodings;

    private boolean copyLanguageResources;
    private boolean includeLanguageResources;

    private final ScanReason scanReason = new OtherReason("Manual rescan triggered from " + TruffleBaseFeature.class);

    private static JavaConstant invokeGuest(String type, String name) {
        GuestAccess guest = GuestAccess.get();
        VMError.guarantee(guest.isFullyIsolated(), "Guest Truffle initialization requires a separate application VM");
        return guest.invokeStatic(guest.lookupMethod(guest.lookupType(type), name));
    }

    static JavaConstant guestRuntime() {
        return invokeGuest("com.oracle.truffle.api.Truffle", "getRuntime");
    }

    void initializeGuestRuntime(RuntimeCompilationFeature compilation) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant runtime = guestRuntime();
        UserError.guarantee(!runtime.isNull(), "TruffleRuntime not available in the application VM");
        ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(runtime);
        if (type.equals(guest.lookupType(DefaultTruffleRuntime.class))) {
            JavaConstant reason = guest.invoke(guest.lookupMethod(type, "getFallbackReason"), runtime);
            throw UserError.abort("Failed to create the optimized Truffle runtime in the application VM: %s", reason.isNull() ? type.toJavaName() : guest.asHostString(reason));
        }
        UserError.guarantee(SUBSTRATE_RUNTIME.equals(type.toJavaName()), "Expected %s in the application VM, found %s", SUBSTRATE_RUNTIME, type.toJavaName());

        // Leave the auxiliary engine cache disabled in isolated builds. In particular, never
        // reset the compiler or engine cache of the builder's live Espresso runtime.
        guest.invoke(guest.lookupMethod(type, "resetHosted"), runtime);
        setProfilingEnabled(guest.invoke(guest.lookupMethod(type, "isProfilingEnabled"), runtime).asBoolean());
        guestCompilation = compilation;
    }

    static boolean isGuestJavaInstrumentationActive() {
        GuestAccess guest = GuestAccess.get();
        JavaConstant runtime = guestRuntime();
        var type = guest.lookupType(OPTIMIZED_RUNTIME);
        return guest.invoke(guest.lookupMethod(type, "isJavaInstrumentationActive"), runtime).asBoolean();
    }

    static void initializeGuestKnownMethods(BeforeAnalysisAccessImpl config) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant runtime = guestRuntime();
        RuntimeCompilationFeature compilation = RuntimeCompilationFeature.singleton();
        ResolvedJavaMethod[] frames = guest.asResolvedJavaMethods(invokeGuest(OPTIMIZED_RUNTIME, "knownFrameMethods"));
        JavaConstant[] methods = new JavaConstant[frames.length];
        for (int i = 0; i < frames.length; i++) {
            var method = config.getUniverse().lookup(frames[i]);
            // Stack walking needs frame information even when the application includes no language.
            compilation.requireFrameInformationForMethod(method, config, true);
            methods[i] = compilation.guestMethod(method);
        }
        var initialize = guest.lookupMethod(guest.lookupType(OPTIMIZED_RUNTIME), "initializeImageKnownMethods", ResolvedJavaMethod[].class);
        guest.invoke(initialize, runtime, guest.asArrayConstant(guest.lookupType(ResolvedJavaMethod.class), methods));
    }

    static void preInitializeGuestEngine() {
        // Discard a fallback engine created by profiling queries before capturing application state.
        invokeGuest("com.oracle.truffle.polyglot.PolyglotEngineImpl", "resetFallbackEngine");
        invokeGuest("org.graalvm.polyglot.Engine$ImplHolder", "preInitializeEngine");
        invokeGuest("com.oracle.truffle.api.impl.ThreadLocalHandshake", "resetNativeImageState");
    }

    private void initializeGuestTruffle() {
        GuestAccess guest = GuestAccess.get();
        JavaConstant loader = guest.invokeStatic(guest.elements.java_lang_ClassLoader_getSystemClassLoader);
        invokeGuest("com.oracle.truffle.api.impl.Accessor", "getTVMCI");
        for (String cache : List.of("InternalResourceCache", "LanguageCache", "InstrumentCache")) {
            var type = guest.lookupType("com.oracle.truffle.polyglot." + cache);
            guest.invokeStatic(guest.lookupMethod(type, "initializeNativeImageState", ClassLoader.class), loader);
        }
        var home = guest.lookupType(DefaultHomeFinder.class.getName());
        guest.invokeStatic(guest.lookupMethod(home, "setNativeImageLanguages", Set.class), invokeGuest("com.oracle.truffle.polyglot.LanguageCache", "collectLanguages"));
        guest.invokeStatic(guest.lookupMethod(home, "setNativeImageTools", Set.class), invokeGuest("com.oracle.truffle.polyglot.InstrumentCache", "collectInstruments"));
        needsAllEncodings = invokeGuest("com.oracle.truffle.polyglot.LanguageCache", "getNeedsAllEncodings").asBoolean();
        invokeGuest("com.oracle.truffle.api.library.LibraryFactory", "reinitializeNativeImageState");
        invokeGuest("com.oracle.truffle.api.TruffleLogger$LoggerCache", "getInstance");
        invokeGuest("com.oracle.truffle.polyglot.InternalResourceCacheSymbol", "initialize");
    }

    private static void initializeTruffleReflectively(ClassLoader imageClassLoader) {
        invokeStaticMethod("com.oracle.truffle.api.impl.Accessor", "getTVMCI", Collections.emptyList());
        invokeStaticMethod("com.oracle.truffle.polyglot.InternalResourceCache", "initializeNativeImageState",
                        Collections.singletonList(ClassLoader.class), imageClassLoader);
        invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "initializeNativeImageState",
                        Collections.singletonList(ClassLoader.class), imageClassLoader);
        invokeStaticMethod("com.oracle.truffle.polyglot.InstrumentCache", "initializeNativeImageState",
                        Collections.singletonList(ClassLoader.class), imageClassLoader);
    }

    private static void initializeHomeFinder() {
        Set<String> languages = invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "collectLanguages", Collections.emptyList());
        Set<String> tools = invokeStaticMethod("com.oracle.truffle.polyglot.InstrumentCache", "collectInstruments", Collections.emptyList());
        UserError.guarantee(!ImageLayerBuildingSupport.buildingSharedLayer() || languages.isEmpty(),
                        "Install Truffle languages in the final application layer. Found %s in the interpreter layer.", languages);
        invokeStaticMethod(DefaultHomeFinder.class.getName(), "setNativeImageLanguages", List.of(Set.class), languages);
        invokeStaticMethod(DefaultHomeFinder.class.getName(), "setNativeImageTools", List.of(Set.class), tools);
    }

    public static void removeTruffleLanguage(String mimeType) {
        invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "removeLanguageFromNativeImage",
                        Collections.singletonList(String.class), mimeType);
    }

    @SuppressWarnings("unchecked")
    static <T> T invokeStaticMethod(String className, String methodName, Collection<Class<?>> parameterTypes,
                    Object... args) {
        try {
            Class<?> clazz = Class.forName(className);
            Method method = ReflectionUtil.lookupMethod(clazz, methodName, parameterTypes.toArray(new Class<?>[0]));
            return (T) method.invoke(null, args);
        } catch (ReflectiveOperationException e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    static boolean isStaticMethodPresent(String className, String methodName, Collection<Class<?>> parameterTypes) {
        try {
            Class<?> clazz = Class.forName(className);
            Method method = ReflectionUtil.lookupMethod(true, clazz, methodName, parameterTypes.toArray(new Class<?>[0]));
            return method != null;
        } catch (ReflectiveOperationException e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    /**
     * Register all fields accessed by a InlinedField for an instance field or a static field as
     * unsafe accessed, which is necessary for correctness of the static analysis.
     */
    private void processInlinedField(JavaConstant inlinableField) {
        if (processedInlinedFields.putIfAbsent(inlinableField, true) == null) {
            VMError.guarantee(markAsUnsafeAccessed != null, "New InlinedField found after static analysis");
            GuestAccess guest = GuestAccess.get();
            var unsafeField = guest.lookupType(InlinableField.class).getSuperclass();
            String name = guest.asHostString(JVMCIReflectionUtil.readInstanceField(inlinableField, unsafeField, "name"));
            var declaringClass = guest.getProviders().getConstantReflection().asJavaType(JVMCIReflectionUtil.readInstanceField(inlinableField, unsafeField, "declaringClass"));
            markAsUnsafeAccessed.accept(JVMCIReflectionUtil.getUniqueDeclaredField(declaringClass, name));
        }
    }

    @Override
    public void onRegistration(OnRegistrationAccess access) {
        UserError.guarantee(!ImageLayerBuildingSupport.buildingSharedLayer() ||
                        (ImageLayerBuildingSupport.buildingExtensionLayer() && LayeredImageOptions.LayerTruffleInterpreter.getValue()),
                        "Truffle is only supported in a standalone image or the final application layer.");
        String patterns = String.join(",", Options.TruffleRuntimeCompilationExcludes.getValue().values());
        if (!patterns.isBlank()) {
            try {
                runtimeCompilationExcludes = MethodFilter.parse(patterns);
            } catch (IllegalArgumentException e) {
                throw UserError.abort(e, "Invalid value '%s' for option '%s': %s", patterns, Options.TruffleRuntimeCompilationExcludes.getName(), e.getMessage());
            }
        }
        ImageSingletons.add(TruffleBaseFeature.class, this);
        if (!ImageLayerBuildingSupport.buildingImageLayer() && !GuestAccess.get().isFullyIsolated()) {
            ImageSingletons.add(ImageHeapValueIdentityHashCodes.MetadataKeys.class, new TruffleMetadataKeys());
        }
        ImageSingletons.add(TruffleStaticObjectsEnabled.class, new TruffleStaticObjectsEnabled());
    }

    boolean isRuntimeCompilationExcluded(ResolvedJavaMethod method) {
        return runtimeCompilationExcludes != null && runtimeCompilationExcludes.matches(method.getDeclaringClass().toJavaName(), method.getName(), method.getSignature());
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess a) {
        GuestImageSingletonSupport.installRuntimeInstance(TruffleStaticObjectsEnabled.class, TruffleStaticObjectsEnabled.class);
        if (GuestAccess.get().isFullyIsolated()) {
            // TruffleAPIFeature performs the version check in the application VM. Mutating the
            // builder's Truffle caches here would invalidate the live Espresso engine.
            JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime("com.oracle.graalvm.locator",
                            "Truffle classes are always initialized at build time");
            initializeGuestTruffle();
            return;
        }
        /*
         * The actual check is now performed in the Truffle API (TruffleAPIFeature). This fallback
         * branch can be removed once all supported Truffle versions include TruffleAPIFeature.
         */
        if (!Boolean.getBoolean("polyglotimpl.DisableVersionChecks") && !hasTruffleAPIFeature(a)) {
            Version truffleVersion = getTruffleVersion(a);
            Version truffleMajorMinorVersion = stripUpdateVersion(truffleVersion);
            Version featureVersion = getSVMFeatureVersion();
            Version featureMajorMinorVersion = stripUpdateVersion(featureVersion);
            if (featureVersion.compareTo(NEXT_POLYGLOT_VERSION_UPDATE) >= 0) {
                throw new AssertionError("MAX_JDK_VERSION must be updated, please contact the Truffle team!");
            }
            if (featureMajorMinorVersion.compareTo(truffleMajorMinorVersion) > 0) {
                // no forward compatibility
                throw throwVersionError("""
                                Your Java runtime '%s' with native-image feature version '%s' is incompatible with polyglot version '%s'.
                                Update the org.graalvm.polyglot versions to at least '%s' to resolve this.
                                """, Runtime.version(), featureVersion, truffleVersion, featureVersion);
            } else if (truffleVersion.compareTo(NEXT_POLYGLOT_VERSION_UPDATE) >= 0) {
                throw throwVersionError("""
                                Your Java runtime '%s' with native-image feature version '%s' is incompatible with polyglot version '%s'.
                                The Java runtime version must be greater or equal to JDK '%d'.
                                Update your Java runtime to resolve this.
                                """, Runtime.version(), featureVersion, truffleVersion, MAX_JDK_VERSION);
            }
        }
        imageClassLoader = a.getApplicationClassLoader();
        TruffleRuntime runtime = Truffle.getRuntime();
        UserError.guarantee(runtime != null, "TruffleRuntime not available via Truffle.getRuntime()");
        UserError.guarantee(!ImageLayerBuildingSupport.buildingSharedLayer() || runtime instanceof DefaultTruffleRuntime,
                        "Intermediate Truffle layers require the interpreter runtime.");
        UserError.guarantee(isSubstrateRuntime(runtime) || runtime instanceof DefaultTruffleRuntime,
                        "Unsupported TruffleRuntime %s (only SubstrateTruffleRuntime or DefaultTruffleRuntime allowed)",
                        runtime.getClass().getName());

        JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime("com.oracle.graalvm.locator",
                        "Truffle classes are always initialized at build time");

        initializeTruffleReflectively(imageClassLoader);
        initializeHomeFinder();
        needsAllEncodings = invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "getNeedsAllEncodings",
                        Collections.emptyList());

        // reinitialize language cache
        invokeStaticMethod("com.oracle.truffle.api.library.LibraryFactory", "reinitializeNativeImageState",
                        Collections.emptyList());

        // pre-initialize TruffleLogger$LoggerCache.INSTANCE
        invokeStaticMethod("com.oracle.truffle.api.TruffleLogger$LoggerCache", "getInstance", Collections.emptyList());

        // enable InternalResourceCacheSymbol entry point for shared library path lookup
        invokeStaticMethod("com.oracle.truffle.polyglot.InternalResourceCacheSymbol", "initialize", List.of());

        profilingEnabled = false;
    }

    private static boolean hasTruffleAPIFeature(AfterRegistrationAccess a) {
        Class<?> featureClass = a.findClassByName("com.oracle.truffle.api.impl.TruffleAPIFeature");
        return featureClass != null && ((FeatureImpl.AfterRegistrationAccessImpl) a).getFeatureHandler().containsFeature(featureClass);
    }

    /**
     * Reads reflectively the org.graalvm.truffle module version. The method uses reflection to
     * access the {@code PolyglotImpl#TRUFFLE_VERSION} field because the Truffle API may be of a
     * version earlier than graalvm-23.1.2 where the field does not exist.
     *
     * @return the Truffle API version or 23.1.1 if the {@code PolyglotImpl#TRUFFLE_VERSION} field
     *         does not exist.
     */
    private static Version getTruffleVersion(AfterRegistrationAccess config) {
        Class<?> polyglotImplClass = config.findClassByName("com.oracle.truffle.polyglot.PolyglotImpl");
        Field versionField = ReflectionUtil.lookupField(true, polyglotImplClass, "TRUFFLE_VERSION");
        if (versionField != null) {
            try {
                return Version.parse((String) versionField.get(null));
            } catch (ReflectiveOperationException e) {
                throw VMError.shouldNotReachHere(e);
            }
        } else {
            return Version.create(23, 1, 1);
        }
    }

    private Version getSVMFeatureVersion() {
        InputStream in = getClass().getResourceAsStream("/META-INF/graalvm/org.graalvm.truffle.runtime.svm/version");
        if (in == null) {
            throw VMError.shouldNotReachHere("Truffle native image feature must have a version file.");
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return Version.parse(r.readLine());
        } catch (IOException ioe) {
            throw VMError.shouldNotReachHere(ioe);
        }
    }

    private static Version stripUpdateVersion(Version version) {
        if (VERSION_GET_COMPONENT != null) {
            int major;
            int minor;
            try {
                major = (int) VERSION_GET_COMPONENT.invoke(version, 0);
                minor = (int) VERSION_GET_COMPONENT.invoke(version, 1);
            } catch (Throwable t) {
                throw new AssertionError(t);
            }
            if (major != 0 || minor != 0) {
                return Version.create(major, minor);
            } else {
                /*
                 * Version represents a pure snapshot version without any numeric component.
                 * Continue and return the original version.
                 */
            }
        }
        return version;
    }

    private static RuntimeException throwVersionError(String errorFormat, Object... args) {
        StringBuilder errorMessage = new StringBuilder("Polyglot version compatibility check failed.");
        errorMessage.append(System.lineSeparator());
        errorMessage.append(String.format(errorFormat, args));
        errorMessage.append("""
                        To disable this version check the '-Dpolyglotimpl.DisableVersionChecks=true' system property can be used.
                        It is not recommended to disable version checks.
                        """);
        throw UserError.abort(errorMessage.toString());
    }

    @SuppressWarnings({"null", "unused"})
    private static boolean isSubstrateRuntime(TruffleRuntime runtime) {
        /*
         * We cannot directly depend on SubstrateTruffleRuntime from the base feature, as the
         * runtime might not be on the module-path.
         */
        return runtime.getClass().getName().equals(SUBSTRATE_RUNTIME);
    }

    public void setProfilingEnabled(boolean profilingEnabled) {
        this.profilingEnabled = profilingEnabled;
    }

    @Override
    public void cleanup() {
        if (GuestAccess.get().isFullyIsolated()) {
            // The application caches are discarded with the guest context.
            return;
        }

        // clean up the language cache
        invokeStaticMethod("com.oracle.truffle.polyglot.PolyglotFastThreadLocals", "resetNativeImageState", Collections.emptyList());
        invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "resetNativeImageState",
                        Collections.emptyList());
        invokeStaticMethod("com.oracle.truffle.polyglot.InstrumentCache", "resetNativeImageState",
                        Collections.emptyList());
        invokeStaticMethod("com.oracle.truffle.polyglot.InternalResourceCache", "resetNativeImageState", List.of());
        invokeStaticMethod("org.graalvm.polyglot.Engine$ImplHolder", "resetPreInitializedEngine",
                        Collections.emptyList());
        invokeStaticMethod("com.oracle.truffle.api.impl.ThreadLocalHandshake", "resetNativeImageState",
                        Collections.emptyList());
        if (System.getProperty("substratevm.svmtest") == null) {
            invokeStaticMethod("com.oracle.truffle.api.library.LibraryFactory", "resetNativeImageState",
                            Collections.singletonList(ClassLoader.class), imageClassLoader);
        }
        invokeStaticMethod("com.oracle.truffle.api.source.Source", "resetNativeImageState", Collections.emptyList());
    }

    @Override
    public void registerInvocationPlugins(Providers providers, Plugins plugins, ParsingReason reason) {
        StaticObjectSupport.registerInvocationPlugins(plugins, reason);

        /*
         * SIMD intrinsics for TruffleString and ArrayUtils are implemented for AMD64 and AARCH64
         * only, so they need to be turned off when compiling for WebImage.
         */
        Class<?> webImageFeature = ReflectionUtil.lookupClass(true, "com.oracle.svm.webimage.truffle.WebImageTruffleFeature");
        boolean registerSIMDIntrinsics = webImageFeature == null || !ImageSingletons.contains(webImageFeature);
        TruffleInvocationPlugins.register(providers.getLowerer().getTarget().arch, plugins.getInvocationPlugins(), registerSIMDIntrinsics);

        /*
         * We need to constant-fold Profile.isProfilingEnabled already during static analysis, so
         * that we get exact types for fields that store profiles.
         */
        Registration r = new Registration(plugins.getInvocationPlugins(), Profile.class);
        r.register(new RequiredInvocationPlugin("isProfilingEnabled") {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                b.addPush(JavaKind.Boolean, ConstantNode.forBoolean(profilingEnabled));
                return true;
            }
        });

        if (reason != ParsingReason.JITCompilation) {
            r = new Registration(plugins.getInvocationPlugins(), CompilerDirectives.class);
            /*
             * For AOT compilation and static analysis, we intrinsify CompilerDirectives.castExact
             * with explicit exception edges. For runtime compilation, TruffleGraphBuilderPlugins
             * registers a plugin that uses deoptimization.
             */
            SubstrateGraphBuilderPlugins.registerCastExact(r);
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        DuringSetupAccessImpl access = (DuringSetupAccessImpl) a;
        if (!GuestAccess.get().isFullyIsolated() && !ImageSingletons.contains(TruffleFeature.class) && isSubstrateRuntime(Truffle.getRuntime())) {
            VMError.shouldNotReachHere("TruffleFeature is required for SubstrateTruffleRuntime.");
        }
        /*
         * Guest features cannot enumerate image classes, so discover @HostAccess.Optimized interfaces in
         * this builder feature and pass them to the guest-owned PolyglotProxyFeature.
         */
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var reflection = guest.getProviders().getConstantReflection();
            JavaConstant[] interfaces = access.getImageClassLoader().guestTypes.findAnnotatedTypes(Optimized.class, false).stream()
                            .map(reflection::asJavaClass).toArray(JavaConstant[]::new);
            var proxy = guest.lookupType("com.oracle.truffle.polyglot.PolyglotProxyFeature");
            guest.invokeStatic(guest.lookupMethod(proxy, "initializeNativeImageState", Class[].class), guest.asArrayConstant(guest.elements.java_lang_Class, interfaces));
        } else {
            Class<?>[] proxyInterfaces = access.getImageClassLoader().findAnnotatedClasses(Optimized.class, false).toArray(Class<?>[]::new);
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                // Only Truffle's generated classes need these loaders. Keep the storage/factory
                // parent chain and each proxy's loader separate from the shared application loader.
                var packages = HostedClassLoaderPackageManagement.singleton();
                if (proxyInterfaces.length != 0) {
                    packages.registerApplicationLoaderType(generatedLoaderType("com.oracle.truffle.polyglot.PolyglotProxyClass$GeneratedProxyClassLoader"));
                }
                packages.registerApplicationLoaderType(generatedLoaderType("com.oracle.truffle.api.staticobject.GeneratorClassLoaders$StorageClassLoader"));
                packages.registerApplicationLoaderType(generatedLoaderType("com.oracle.truffle.api.staticobject.GeneratorClassLoaders$FactoryClassLoader"));
            }
            invokeStaticMethod("com.oracle.truffle.polyglot.PolyglotProxyFeature", "initializeNativeImageState", List.of(Class[].class), (Object) proxyInterfaces);
        }
        access.registerObjectReachabilityHandler(this::processInlinedField, guest.lookupType(InlinableField.class));

        StaticObjectSupport.duringSetup(a);

        if (SubstrateOptions.TruffleStableOptions.CopyLanguageResources.hasBeenSet() && SubstrateOptions.TruffleStableOptions.IncludeLanguageResources.hasBeenSet() &&
                        SubstrateOptions.TruffleStableOptions.CopyLanguageResources.getValue() && SubstrateOptions.TruffleStableOptions.IncludeLanguageResources.getValue()) {
            throw VMError.shouldNotReachHere("The options CopyLanguageResources and IncludeLanguageResources can't both be set to true!");
        }

        copyLanguageResources = SubstrateOptions.TruffleStableOptions.CopyLanguageResources.getValue();
        includeLanguageResources = SubstrateOptions.TruffleStableOptions.IncludeLanguageResources.getValue();

        if (includeLanguageResources && !guest.isFullyIsolated() && (!isStaticMethodPresent("com.oracle.truffle.polyglot.InternalResourceCache", "includeResourcesForNativeImage", List.of(Path.class, BiConsumer.class)) ||
                        (HomeFinder.getInstance() != null && HomeFinder.getInstance().getLanguageHomes() != null && !HomeFinder.getInstance().getLanguageHomes().isEmpty()))) {
            // IncludeLanguageResources == true, but it is not supported.
            if (SubstrateOptions.TruffleStableOptions.IncludeLanguageResources.hasBeenSet()) {
                throw VMError.shouldNotReachHere("The option IncludeLanguageResources has been set to true, but it is not supported!");
            }
            if (!SubstrateOptions.TruffleStableOptions.CopyLanguageResources.hasBeenSet()) {
                copyLanguageResources = true;
            }
        }

        if (copyLanguageResources) {
            includeLanguageResources = false;
        }

        if (copyLanguageResources) {
            if (guest.isFullyIsolated()) {
                prepareGuestLanguageHomes(guest);
            } else {
                HomeFinder hf = HomeFinder.getInstance();
                if (!(hf instanceof DefaultHomeFinder)) {
                    throw VMError.shouldNotReachHere(String.format("HomeFinder %s cannot be used if CopyLanguageResources option of TruffleBaseFeature is enabled", hf.getClass().getName()));
                }
                Set<String> includedLanguages = invokeStaticMethod("com.oracle.truffle.polyglot.LanguageCache", "collectLanguages", Collections.emptyList());
                for (var entry : hf.getLanguageHomes().entrySet()) {
                    if (includedLanguages.contains(entry.getKey())) {
                        prepareLanguageHome(guest, entry.getKey(), entry.getValue());
                    }
                }
            }
        }

        ImageSingletons.add(NodeClassSupport.class, new NodeClassSupport());
        if (!ImageLayerBuildingSupport.buildingImageLayer() && !ImageSingletons.contains(SubstrateGraalCompilerSetup.class)) {
            ImageSingletons.add(SubstrateGraalCompilerSetup.class, new SubstrateGraalCompilerSetup());
        }

        metaAccess = access.getMetaAccess();

        uncachedDispatchField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(LibraryFactory.class), "uncachedDispatch");
        layoutInfoMapField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType("com.oracle.truffle.api.object.LayoutImpl"), "LAYOUT_INFO_MAP");
        layoutMapField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType("com.oracle.truffle.api.object.LayoutImpl"), "LAYOUT_MAP");
        libraryFactoryCacheField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(RESOLVED_DISPATCH), "CACHE");
        var exceptionCache = guest.lookupType(Target_com_oracle_truffle_api_staticobject_StaticShape_Builder.ExceptionCache.class);
        JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime(exceptionCache, "Static shape validation runs during image analysis");
        staticShapeExceptionCacheField = JVMCIReflectionUtil.getUniqueDeclaredField(exceptionCache, "cache");
        imageLayoutsField = JVMCIReflectionUtil.getUniqueDeclaredField(true, layoutMapField.getDeclaringClass(), "imageLayouts");
        imageDispatchesField = JVMCIReflectionUtil.getUniqueDeclaredField(true, libraryFactoryCacheField.getDeclaringClass(), "imageDispatches");
        if (Options.TruffleCheckPreinitializedFiles.getValue()) {
            var classInitializationSupport = access.getHostVM().getClassInitializationSupport();
            access.registerObjectReachabilityHandler(file -> checkTruffleFile(classInitializationSupport, file), TruffleFile.class);
        }

        if (includeLanguageResources) {
            Path resourcesForNativeImageTempDir;
            try {
                resourcesForNativeImageTempDir = Files.createTempDirectory("resources_for_native_image");
            } catch (IOException e) {
                throw VMError.shouldNotReachHere("Unable to create temporary directory for truffle language resources", e);
            }
            try {
                if (guest.isFullyIsolated()) {
                    JavaConstant directory = guestPath(guest, resourcesForNativeImageTempDir);
                    var cache = guest.lookupType("com.oracle.truffle.polyglot.InternalResourceCache");
                    guest.invokeStatic(guest.lookupMethod(cache, "includeResourcesForNativeImage", Path.class, BiConsumer.class), directory,
                                    invokeGuest("com.oracle.svm.guest.hosted.BuildTimeSupport", "resourceConsumer"));
                } else {
                    invokeStaticMethod("com.oracle.truffle.polyglot.InternalResourceCache", "includeResourcesForNativeImage", List.of(Path.class, BiConsumer.class), resourcesForNativeImageTempDir,
                                    new BiConsumer<Module, Pair<String, byte[]>>() {
                                        @Override
                                        public void accept(Module module, Pair<String, byte[]> resource) {
                                            RuntimeResourceAccess.addResource(module, resource.getLeft(), resource.getRight());
                                        }
                                    });
                }
            } catch (Exception e) {
                throw VMError.shouldNotReachHere("Unable to include truffle language resources in the image.", e);
            } finally {
                try (Stream<Path> filesToDelete = Files.walk(resourcesForNativeImageTempDir)) {
                    filesToDelete.sorted(Comparator.reverseOrder()).forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException ioe) {
                            throw VMError.shouldNotReachHere("Unable to delete temporary directory for truffle language resources", ioe);
                        }
                    });
                } catch (IOException ioe) {
                    throw VMError.shouldNotReachHere("Unable to delete temporary directory for truffle language resources", ioe);
                }
            }
        }
    }

    static void checkTruffleFile(ClassInitializationSupport classInitializationSupport, TruffleFile file) {
        if (file.isAbsolute()) {
            UserError.abort("Detected an absolute TruffleFile %s in the image heap. " +
                            "Files with an absolute path created during the context pre-initialization may not be valid at the image execution time. " +
                            "This check can be disabled using -H:-TruffleCheckPreinitializedFiles." +
                            classInitializationSupport.objectInstantiationTraceMessage(file, "", _ -> ""),
                            file.getPath());
        }
    }

    void setGraalGraphObjectReplacer(GraalGraphObjectReplacer graalGraphObjectReplacer) {
        assert this.graalGraphObjectReplacer == null;
        this.graalGraphObjectReplacer = graalGraphObjectReplacer;
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (needsAllEncodings) {
            access.registerAsUsed(NeedsAllEncodings.class);
        }
        BeforeAnalysisAccessImpl config = (BeforeAnalysisAccessImpl) access;
        GuestTypes guestTypes = config.getImageClassLoader().guestTypes;

        if (imageLayoutsField != null) {
            config.registerFieldValueTransformer(layoutInfoMapField, new NewInstanceFieldValueTransformer());
            config.registerFieldValueTransformer(layoutMapField, new NewInstanceFieldValueTransformer());
        }
        if (imageDispatchesField != null) {
            // Preserve the builder's maps for eager resolution and cleanup. The runtime gets
            // empty writable maps alongside the immutable direct dispatches.
            config.registerFieldValueTransformer(libraryFactoryCacheField, new NewInstanceFieldValueTransformer());
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(libraryFactoryCacheField.getDeclaringClass(), "REGISTRY"), new NewInstanceFieldValueTransformer());
        }
        if (ImageLayerBuildingSupport.buildingSharedLayer()) {
            // The interpreter compiles the consumers of these objects before application
            // interfaces, languages and their local factories can make the concrete types live.
            for (String name : List.of("PolyglotProxyClass", "PolyglotProxyClass$ProxyClassCache")) {
                config.registerAsInHeap(config.findClassByName("com.oracle.truffle.polyglot." + name), "Application layer Truffle proxy metadata");
            }
            // A guest can supply string representations that the host API never constructs.
            // Shared materialization code must still be able to read their payloads.
            for (String storage : List.of("LazyLong", "LazyConcat", "NativePointer")) {
                config.registerAsInHeap(config.findClassByName("com.oracle.truffle.api.strings.AbstractTruffleString$" + storage), "Application layer Truffle string storage");
            }
            for (String local : List.of("LanguageContextLocal", "LanguageContextThreadLocal", "InstrumentContextLocal", "InstrumentContextThreadLocal")) {
                String name = "com.oracle.truffle.polyglot.PolyglotLocals$" + local;
                config.registerAsInHeap(config.findClassByName(name), "Application layer Truffle local");
                config.registerAsInHeap(config.findClassByName(name + "$Location"), "Application layer Truffle local location");
            }
        }

        /* A layered interpreter has no compiler. Do not attach compiler metadata to base-layer hubs. */
        if (graalGraphObjectReplacer == null && !ImageLayerBuildingSupport.buildingImageLayer()) {
            SubstrateWordTypes wordTypes = new SubstrateWordTypes(config.getMetaAccess(), SubstrateTarget.getWordKind());
            SubstrateRuntimeProviders substrateProviders = ImageSingletons.lookup(SubstrateGraalCompilerSetup.class).getSubstrateProviders(metaAccess, wordTypes);
            graalGraphObjectReplacer = new GraalGraphObjectReplacer(config.getUniverse(), substrateProviders, new SubstrateUniverseFactory());
            graalGraphObjectReplacer.setAnalysisAccess(config);
        }

        if (!ImageInfo.inImageRuntimeCode() && !GuestAccess.get().isFullyIsolated()) {
            TruffleHostEnvironment.overrideLookup(new SubstrateTruffleHostEnvironmentLookup());
        }

        StaticObjectSupport.beforeAnalysis(access);
        markAsUnsafeAccessed = config::registerAsUnsafeAccessed;

        config.registerHierarchyForReflectiveInstantiation(DefaultExportProvider.class, guestTypes);
        config.registerHierarchyForReflectiveInstantiation(TruffleInstrument.class, guestTypes);

        registerDynamicObjectFields(config);

        config.registerSubtypeReachabilityHandler(TruffleBaseFeature::registerTruffleLibrariesAsInHeap,
                        GuestAccess.get().lookupType(LibraryFactory.class));
        config.registerSubtypeReachabilityHandler(TruffleBaseFeature::registerTruffleLibrariesAsInHeap,
                        GuestAccess.get().lookupType(LibraryExport.class));

        ResolvedJavaType frameClass = GuestAccess.get().lookupType("com.oracle.truffle.api.impl.FrameWithoutBoxing");
        config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(frameClass, "ASSERTIONS_ENABLED"),
                        (_, _) -> JavaConstant.forBoolean(AssertionsSupport.singleton().desiredAssertionStatus(frameClass)));
        registerInternalResourceFieldValueTransformers(config);
    }

    private void registerInternalResourceFieldValueTransformers(BeforeAnalysisAccessImpl config) {
        GuestAccess guest = GuestAccess.get();
        var cache = guest.lookupType("com.oracle.truffle.polyglot.InternalResourceCache");
        var cacheRoot = JVMCIReflectionUtil.getUniqueDeclaredField(true, cache, "cacheRoot");
        if (cacheRoot != null) {
            // GraalVM 23.1 stores the root in a separate resettable cache.
            var resettable = guest.lookupType("com.oracle.truffle.polyglot.InternalResourceCache$ResettableCachedRoot");
            config.registerFieldValueTransformer(cacheRoot, (_, _) -> JavaConstant.NULL_POINTER);
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(resettable, "resourceCacheRoot"), (_, _) -> JavaConstant.NULL_POINTER);
        } else {
            var roots = guest.lookupType("com.oracle.truffle.polyglot.InternalResourceRoots");
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(cache, "owningRoot"), (_, _) -> JavaConstant.NULL_POINTER);
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(cache, "path"), (_, _) -> JavaConstant.NULL_POINTER);
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(roots, "roots"), (_, _) -> JavaConstant.NULL_POINTER);
        }
        if (!copyLanguageResources && !includeLanguageResources) {
            config.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(cache, "useInternalResources"), (_, _) -> JavaConstant.forBoolean(false));
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        markAsUnsafeAccessed = null;
    }

    public static void preInitializeEngine() {
        invokeStaticMethod("org.graalvm.polyglot.Engine$ImplHolder", "preInitializeEngine",
                        Collections.emptyList());
    }

    /**
     * Reachable libraries and receivers are instantiated during initialization.
     *
     * @see #initializeTruffleLibrariesAtBuildTime
     */
    private static void registerTruffleLibrariesAsInHeap(JVMCIFeatureAccess.DuringAnalysisAccess access, ResolvedJavaType type) {
        if (!type.isAbstract()) {
            access.registerAsInHeap(type);
        }
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;

        StaticObjectSupport.StaticObjectArrayBasedSupport.duringAnalysis(access, registeredFactories);

        if (GuestAccess.get().isFullyIsolated()) {
            registerGuestNodes(access);
        } else {
            for (Class<?> clazz : access.reachableSubtypes(com.oracle.truffle.api.nodes.Node.class)) {
                registerUnsafeAccess(access, clazz.asSubclass(com.oracle.truffle.api.nodes.Node.class));

                AnalysisType type = access.getMetaAccess().lookupJavaType(clazz);
                if (graalGraphObjectReplacer != null && type.isInstantiated()) {
                    graalGraphObjectReplacer.createType(type);
                }
            }
        }

        for (AnalysisType type : access.getBigBang().getUniverse().getTypes()) {
            if (!access.isReachable(type)) {
                continue;
            }
            initializeTruffleLibrariesAtBuildTime(access, type);
            initializeDynamicObjectLayouts(type);
        }
        /* Resolve reachable export subclasses once they are known to be instantiated. */
        for (ResolvedJavaType receiverClass : pendingExportLibraryReceiverClasses) {
            AnalysisType type = access.getUniverse().lookup(receiverClass);
            if (type.isInstantiated() && pendingExportLibraryReceiverClasses.remove(receiverClass)) {
                initializeTruffleLibraryReceiverAtBuildTime(receiverClass);
                a.requireAnalysisIteration();
            }
        }
        if (imageLayoutsField != null) {
            prepareImageCache(imageLayoutsField, "prepareImageLayouts");
            access.rescanRoot(imageLayoutsField, scanReason);
        } else {
            access.rescanRoot(layoutInfoMapField, scanReason);
            access.rescanRoot(layoutMapField, scanReason);
        }
        if (imageDispatchesField != null) {
            prepareImageCache(imageDispatchesField, "prepareImageDispatches");
            access.rescanRoot(imageDispatchesField, scanReason);
        } else {
            // Older Truffle APIs retain the entire cache.
            access.rescanRoot(libraryFactoryCacheField, scanReason);
        }
        // A new invalid factory can be encountered after the validation cache has been scanned.
        access.rescanRoot(staticShapeExceptionCacheField, scanReason);
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        FeatureImpl.AfterCompilationAccessImpl config = (FeatureImpl.AfterCompilationAccessImpl) access;

        if (graalGraphObjectReplacer != null) {
            graalGraphObjectReplacer.updateSubstrateDataAfterCompilation(config.getUniverse(), config.getProviders());
        }
    }

    @Override
    public void beforeHeapLayout(BeforeHeapLayoutAccess access) {
        if (graalGraphObjectReplacer != null) {
            graalGraphObjectReplacer.registerImmutableObjects(access);
        }
    }

    private void registerGuestNodes(DuringAnalysisAccessImpl access) {
        GuestAccess guest = GuestAccess.get();
        var reflection = guest.getProviders().getConstantReflection();
        var nodeClass = guest.lookupType(NodeClass.class);
        var get = guest.lookupMethod(nodeClass, "get", Class.class);
        var accessedFields = guest.lookupMethod(nodeClass, "getAccessedFields");
        for (var subtype : access.reachableSubtypes(guest.lookupType(Node.class))) {
            // Instantiation can follow reachability in a later iteration. The compiler caches
            // these types separately from the NodeClass descriptors used by the interpreter.
            if (guestCompilation != null && ((AnalysisType) subtype).isInstantiated()) {
                guestCompilation.guestType(subtype);
            }
            var type = OriginalClassProvider.getOriginalType(subtype);
            if (guestNodes.add(type)) {
                // Populate NodeClass's ClassValue in the application VM. ClassValueFeature
                // retains the computed entries for reachable types.
                JavaConstant descriptor = guest.invokeStatic(get, reflection.asJavaClass(type));
                for (var field : guest.asResolvedJavaFields(guest.invoke(accessedFields, descriptor))) {
                    access.registerAsAccessed(field);
                    if (GuestAnnotationAccess.isAnnotationPresent(field, Child.class)) {
                        access.registerAsUnsafeAccessed(field);
                    }
                }
                access.requireAnalysisIteration();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void registerUnsafeAccess(DuringAnalysisAccess access,
                    Class<? extends com.oracle.truffle.api.nodes.Node> clazz) {
        if (registeredClasses.contains(clazz)) {
            return;
        }
        registeredClasses.add(clazz);

        NodeClass nodeClass = NodeClass.get(clazz);
        NodeClassSupport.singleton().nodeClasses.put(clazz, nodeClass);

        Field[] fields;
        try {
            fields = (Field[]) NODE_CLASS_getAccesssedFields.invoke(nodeClass);
        } catch (IllegalAccessException | IllegalArgumentException | InvocationTargetException e) {
            throw shouldNotReachHere(e);
        }
        for (Field field : fields) {
            /*
             * All node fields are at least read with unsafe. All reference fields are also written
             * but only with exactly the same type, so no need to register as unsafe accessed. If it
             * is always the same type we are writing then the type flow analysis is not impacted
             * and it is therefore enough to just register these child fields as accessed instead of
             * unsafe accessed.
             */
            access.registerAsAccessed(field);

            if (field.getAnnotation(Child.class) != null) {
                /*
                 * Values of fields annotated with @Child may be replaced unsafely with any
                 * replaceable subtype.
                 *
                 * If a field is registered for unsafe access and there is more than one
                 * implementation for a value of a field, then any inlining could get prevented
                 * unnecessarily. As an optimization we try to avoid registering for unsafe access
                 * whenever possible to leverage the result of the type flow analysis.
                 */
                Class<?> type = field.getType();
                if (Modifier.isFinal(type.getModifiers())) {
                    // optimization: there is only one possible value for fields with final types
                    // -> registering as accessed is enough
                } else if (type == Node.class || type == NodeInterface.class) {
                    // optimization: there are always more than one node subclasses
                    // -> we need to register as unsafe accessed eagerly
                    access.registerAsUnsafeAccessed(field);
                } else {
                    /*
                     * For any other type we count the non abstract subclasses that are not
                     * annotated with @DenyReplace. If we see more than one of such types we need to
                     * register the field as unsafely accessed, as replace might introduce types
                     * there, that the type flow analysis would not see. But if it is just a single
                     * or no subtype then registerAsAccessed is again enough.
                     */
                    PossibleReplaceCandidatesSubtypeHandler detector = subtypeChecks.get(type);
                    if (detector == null) {
                        detector = new PossibleReplaceCandidatesSubtypeHandler(type);
                        access.registerSubtypeReachabilityHandler(detector, type);
                        subtypeChecks.put(type, detector);
                    }
                    detector.addField(access, field);
                }
            }
        }

        access.requireAnalysisIteration();
    }

    /**
     * Counts the number of subclasses that could be possible candidates for a {@link Child} field
     * through replaces. Registers all added fields as unsafe accessed in case more then one
     * replaceable subtype is used.
     */
    static class PossibleReplaceCandidatesSubtypeHandler implements BiConsumer<DuringAnalysisAccess, Class<?>> {

        /**
         * The fields are added serially, from the duringAnalysis phase which is run when the
         * analysis reaches a local fix point, so no need for synchronization.
         */
        List<Field> fields = new ArrayList<>();
        final Class<?> fieldType;
        /**
         * The candidates are counted from a reachability handler, which is run in parallel with the
         * analysis.
         */
        final AtomicInteger candidateCount = new AtomicInteger(0);

        PossibleReplaceCandidatesSubtypeHandler(Class<?> fieldType) {
            this.fieldType = fieldType;
        }

        void addField(DuringAnalysisAccess access, Field field) {
            assert field.getType() == fieldType;
            if (candidateCount.get() > 1) {
                /*
                 * Limit already reached no need to remember fields anymore we can directly register
                 * them as unsafe accessed.
                 */
                access.registerAsUnsafeAccessed(field);
            } else {
                fields.add(field);
            }
        }

        @Override
        public void accept(DuringAnalysisAccess t, Class<?> u) {
            /*
             * Never replaceable classes do not count as candidates. They are checked to never be
             * used for replacing.
             */
            if (AnnotationAccess.getAnnotation(u, DenyReplace.class) != null) {
                return;
            }

            /*
             * Abstract classes do not account to the number of possible child field candidates.
             * They cannot be instantiated so are also not possible values for a child field.
             */
            if (Modifier.isAbstract(u.getModifiers())) {
                return;
            }

            /* Limit reached, register the fields and clear the list. */
            if (candidateCount.incrementAndGet() == 2) {
                for (Field field : fields) {
                    t.registerAsUnsafeAccessed(field);
                }
                fields = null;
            }
        }

    }

    /**
     * Ensure that the necessary generated classes are properly initialized and registered, which
     * will eventually make them reachable.
     *
     * @see #registerTruffleLibrariesAsInHeap
     */
    private void initializeTruffleLibrariesAtBuildTime(DuringAnalysisAccessImpl access, AnalysisType type) {
        if (GuestAnnotationAccess.isAnnotationPresent(type, GenerateLibrary.class)) {
            /* Eagerly resolve library type. */
            GuestAccess guest = GuestAccess.get();
            var factoryType = guest.lookupType(LibraryFactory.class);
            JavaConstant factory = guest.invokeStatic(guest.lookupMethod(factoryType, "resolve", Class.class), guestClass(type));
            guest.invoke(guest.lookupMethod(factoryType, "getUncached"), factory);
            access.getUniverse().getHeapScanner().rescanFieldConstant(factory, uncachedDispatchField, scanReason);
        }
        if (GuestAnnotationAccess.isAnnotationPresent(type, ExportLibrary.class) || GuestAnnotationAccess.isAnnotationPresent(type, ExportLibrary.Repeat.class)) {
            ResolvedJavaType receiverClass = OriginalClassProvider.getOriginalType(type);
            if (registeredExportLibraryClasses.add(receiverClass)) {
                if (registeredExportLibraryReceiverClasses.add(receiverClass)) {
                    access.registerSubtypeReachabilityHandler(this::registerConcreteTruffleLibraryReceiver, receiverClass);
                }
                if (hasExplicitReceiverExport(type)) {
                    /*
                     * Initialize the export class first so its generated code registers the
                     * explicit receiver types. Resolve only instantiated concrete receiver types.
                     */
                    initializeTruffleLibraryReceiverAtBuildTime(receiverClass);
                    for (var annotationValue : GuestAnnotationAccess.getAnnotationValuesByType(type, ExportLibrary.class, ExportLibrary.Repeat.class)) {
                        ResolvedJavaType receiverType = ExportLibraryGuestValue.from(annotationValue).receiverType();
                        if (!receiverType.equals(GuestAccess.elements().java_lang_Void)) {
                            ResolvedJavaType explicitReceiverClass = OriginalClassProvider.getOriginalType(receiverType);
                            if (registeredExportLibraryReceiverClasses.add(explicitReceiverClass)) {
                                access.registerSubtypeReachabilityHandler(this::registerConcreteTruffleLibraryReceiver, explicitReceiverClass);
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean hasExplicitReceiverExport(AnalysisType type) {
        for (var annotationValue : GuestAnnotationAccess.getAnnotationValuesByType(type, ExportLibrary.class, ExportLibrary.Repeat.class)) {
            ExportLibraryGuestValue export = ExportLibraryGuestValue.from(annotationValue);
            if (!export.receiverType().equals(GuestAccess.elements().java_lang_Void)) {
                return true;
            }
        }
        return false;
    }

    private void registerConcreteTruffleLibraryReceiver(@SuppressWarnings("unused") JVMCIFeatureAccess.DuringAnalysisAccess access, ResolvedJavaType type) {
        if (!type.isAbstract() || type.isArray()) {
            pendingExportLibraryReceiverClasses.add(OriginalClassProvider.getOriginalType(type));
        }
    }

    private static void prepareImageCache(ResolvedJavaField field, String method) {
        GuestAccess guest = GuestAccess.get();
        guest.invokeStatic(guest.lookupMethod(field.getDeclaringClass(), method));
    }

    private static JavaConstant guestClass(ResolvedJavaType type) {
        return GuestAccess.get().getProviders().getConstantReflection().asJavaClass(OriginalClassProvider.getOriginalType(type));
    }

    private static void initializeTruffleLibraryReceiverAtBuildTime(ResolvedJavaType receiverClass) {
        GuestAccess guest = GuestAccess.get();
        var dispatch = guest.lookupType("com.oracle.truffle.api.library.LibraryFactory$ResolvedDispatch");
        guest.invokeStatic(guest.lookupMethod(dispatch, "lookup", Class.class), guestClass(receiverClass));
    }

    private final EconomicSet<ResolvedJavaType> dynamicObjectClasses = EconomicSet.create();

    private void initializeDynamicObjectLayouts(AnalysisType type) {
        if (!type.isInstantiated()) {
            return;
        }
        GuestAccess guest = GuestAccess.get();
        var original = OriginalClassProvider.getOriginalType(type);
        if (guest.lookupType(DynamicObject.class).isAssignableFrom(original) && dynamicObjectClasses.add(original)) {
            var lookup = guest.lookupType(MethodHandles.Lookup.class);
            var privateLookup = guest.lookupMethod(guest.lookupType(MethodHandles.class), "privateLookupIn", Class.class, MethodHandles.Lookup.class);
            JavaConstant clazz = guestClass(original);
            JavaConstant targetLookup = guest.invokeStatic(privateLookup, clazz, JVMCIReflectionUtil.readStaticField(lookup, "IMPL_LOOKUP"));
            var layout = guest.lookupType("com.oracle.truffle.api.object.LayoutImpl");
            guest.invokeStatic(guest.lookupMethod(layout, "initializeDynamicObjectLayout", Class.class, MethodHandles.Lookup.class), clazz, targetLookup);
        }
    }

    private static void registerDynamicObjectFields(BeforeAnalysisAccessImpl config) {
        var dynamicFieldClass = GuestAccess.get().lookupType("com.oracle.truffle.api.object.DynamicObject$DynamicField");
        for (ResolvedJavaField field : config.getImageClassLoader().guestTypes.findAnnotatedFields(dynamicFieldClass)) {
            config.registerAsUnsafeAccessed(field);
        }
    }

    private static Class<? extends ClassLoader> generatedLoaderType(String name) {
        Class<?> type = Class.forName(Truffle.class.getModule(), name);
        VMError.guarantee(type != null, "Missing Truffle loader %s", name);
        return type.asSubclass(ClassLoader.class);
    }

    static final class StaticObjectSupport {
        static void duringSetup(DuringSetupAccess access) {
            StaticObjectArrayBasedSupport.duringSetup(access);
        }

        static void beforeAnalysis(BeforeAnalysisAccess access) {
            StaticObjectArrayBasedSupport.beforeAnalysis(access);
        }

        static void registerInvocationPlugins(Plugins plugins, ParsingReason reason) {
            if (reason.duringAnalysis()) {
                InvocationPlugins.Registration r = new InvocationPlugins.Registration(plugins.getInvocationPlugins(), StaticShape.Builder.class);
                Map<ResolvedJavaType, JavaConstant> loaders = new ConcurrentHashMap<>();
                r.register(new RequiredInlineOnlyInvocationPlugin("build", InvocationPlugin.Receiver.class, Class.class, Class.class) {
                    @Override
                    public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver, ValueNode arg1, ValueNode arg2) {
                        var storageSuperClass = getArgumentClass(b, targetMethod, 1, arg1);
                        var factoryInterface = getArgumentClass(b, targetMethod, 2, arg2);
                        if (validateClasses(storageSuperClass, factoryInterface)) {
                            StaticObjectArrayBasedSupport.onBuildInvocation(loaders, storageSuperClass, factoryInterface);
                            if (PodSupport.isPresent()) {
                                PodSupport.singleton().registerSuperclass(storageSuperClass, factoryInterface);
                            }
                        }
                        return false;
                    }
                });
            }
        }

        private static ResolvedJavaType getArgumentClass(GraphBuilderContext b, ResolvedJavaMethod targetMethod, int parameterIndex, ValueNode arg) {
            SubstrateGraphBuilderPlugins.checkParameterUsage(arg.isConstant(), b, targetMethod, parameterIndex, "parameter is not a compile time constant");
            return OriginalClassProvider.getOriginalType(b.getConstantReflection().asJavaType(arg.asJavaConstant()));
        }

        private static boolean validateClasses(ResolvedJavaType storageSuperClass, ResolvedJavaType factoryInterface) {
            GuestAccess guest = GuestAccess.get();
            var validate = guest.lookupMethod(guest.lookupType(StaticShape.Builder.class), "validateClasses", Class.class, Class.class);
            try {
                guest.invokeStatic(validate, guestClass(storageSuperClass), guestClass(factoryInterface));
                return true;
            } catch (InvocationException e) {
                if (!guest.lookupType(IllegalArgumentException.class).isInstance(e.getExceptionObject())) {
                    throw e;
                }
                var cache = guest.lookupType(Target_com_oracle_truffle_api_staticobject_StaticShape_Builder.ExceptionCache.class);
                var save = guest.lookupMethod(cache, "set", Class.class, Class.class, IllegalArgumentException.class);
                guest.invokeStatic(save, guestClass(storageSuperClass), guestClass(factoryInterface), e.getExceptionObject());
                return false;
            }
        }

        static final class StaticObjectArrayBasedSupport {
            private static final Class<?> ARRAY_BASED_STATIC_SHAPE = loadClass("com.oracle.truffle.api.staticobject.ArrayBasedStaticShape");
            private static final int ALIGNMENT_CORRECTION;

            static volatile ConcurrentHashMap<Object, Object> replacements;
            private static final Class<?> FACTORY_CLASS_LOADER;

            static {
                // ArrayBasedShapeGenerator$ArrayBasedPropertyLayout makes sure that primitives are
                // stored in a byte[] at offsets that are long-aligned. When using the Static Object
                // Model during context pre-init, these offsets are computed using values that are
                // correct for the base JDK but might differ from those of Native Image. When this
                // happens, we allocate a larger byte[] and copy over the contents of the original
                // one at a base offset that keeps the other offsets long-aligned.
                int longIndexScale = ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), JavaKind.Long);
                int misalignment = ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), JavaKind.Byte) % longIndexScale;
                ALIGNMENT_CORRECTION = misalignment == 0 ? 0 : longIndexScale - misalignment;

                if (ALIGNMENT_CORRECTION != 0) {
                    // Can be an equality-based map because factory classes do not override
                    // `hashCode()` and `equals()`.
                    replacements = new ConcurrentHashMap<>();
                    // `ArrayBasedStaticShape.replacements` must be initialized only when there is
                    // an alignment correction, else some factories will not be replaced and will
                    // continue to register replacement candidates.
                    ReflectionUtil.writeStaticField(ARRAY_BASED_STATIC_SHAPE, "replacements", replacements);
                    FACTORY_CLASS_LOADER = loadClass("com.oracle.truffle.api.staticobject.GeneratorClassLoaders$FactoryClassLoader");
                } else {
                    replacements = null;
                    FACTORY_CLASS_LOADER = null;
                }
            }

            static void duringSetup(DuringSetupAccess access) {
                if (ALIGNMENT_CORRECTION != 0) {
                    access.registerObjectReplacer(obj -> {
                        if (!replacements.isEmpty()) {
                            boolean isByteArray = obj instanceof byte[];
                            if (isByteArray || FACTORY_CLASS_LOADER.isInstance(obj.getClass().getClassLoader())) {
                                Object replacement = replacements.get(obj);
                                if (replacement != null) {
                                    // The `replacements` map is populated by the generated
                                    // factories. The keys of this map are the primitive byte arrays
                                    // and the factory instances that must be replaced, and the
                                    // values are their replacements. Before a replacement is
                                    // computed, the value is identical to the key.
                                    if (replacement == obj) {
                                        // on first access: generate the replacement and register it
                                        if (isByteArray) {
                                            // primitive storage array
                                            byte[] oldArray = (byte[]) obj;
                                            byte[] newArray = new byte[oldArray.length + ALIGNMENT_CORRECTION];
                                            System.arraycopy(oldArray, 0, newArray, ALIGNMENT_CORRECTION, oldArray.length);
                                            replacement = newArray;
                                        } else {
                                            // factory instance
                                            Class<?> factoryClass = obj.getClass();
                                            StaticShape<?> shape = ReflectionUtil.readField(factoryClass, "shape", obj);
                                            int primitiveArraySize = ReflectionUtil.readField(factoryClass, "primitiveArraySize", obj);
                                            int objectArraySize = ReflectionUtil.readField(factoryClass, "objectArraySize", obj);

                                            Constructor<?> constructor = ReflectionUtil.lookupConstructor(factoryClass,
                                                            shape.getClass(),
                                                            int.class,
                                                            int.class,
                                                            boolean.class);

                                            Object newFactory = ReflectionUtil.newInstance(constructor,
                                                            shape,
                                                            primitiveArraySize + ALIGNMENT_CORRECTION,
                                                            objectArraySize,
                                                            // do not register patched factories,
                                                            // else we end up patching them again
                                                            false);

                                            replacement = newFactory;
                                        }
                                        if (!replacements.replace(obj, obj, replacement)) {
                                            // another thread already registered a replacement in
                                            // the meanwhile. Use that one.
                                            replacement = replacements.get(obj);
                                        }
                                    }
                                    return replacement;
                                }
                            }
                        }
                        return obj;
                    });
                }
            }

            static void beforeAnalysis(BeforeAnalysisAccess access) {
                BeforeAnalysisAccessImpl accessImpl = (BeforeAnalysisAccessImpl) access;
                ResolvedJavaType shapeGenerator = GuestAccess.get().lookupAppClassLoaderType("com.oracle.truffle.api.staticobject.ArrayBasedShapeGenerator");
                accessImpl.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(shapeGenerator, "byteArrayOffset"),
                                new ArrayBasedShapeGeneratorOffsetTransformer(shapeGenerator, "primitive"));
                accessImpl.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(shapeGenerator, "objectArrayOffset"),
                                new ArrayBasedShapeGeneratorOffsetTransformer(shapeGenerator, "object"));
                accessImpl.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(shapeGenerator, "shapeOffset"),
                                new ArrayBasedShapeGeneratorOffsetTransformer(shapeGenerator, "shape"));

                accessImpl.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupType(StaticProperty.class), "offset"),
                                new StaticPropertyOffsetTransformer(ALIGNMENT_CORRECTION));
            }

            static void onBuildInvocation(Map<ResolvedJavaType, JavaConstant> loaders, ResolvedJavaType storageSuperClass, ResolvedJavaType factoryInterface) {
                /*
                 * Populate the same cache as context pre-initialization, including shapes first
                 * seen during parsing. Both the generated classes and their loaders must belong
                 * to the application VM.
                 */
                GuestAccess guest = GuestAccess.get();
                var loaderType = guest.lookupType("com.oracle.truffle.api.staticobject.GeneratorClassLoaders");
                var classType = guest.elements.java_lang_Class;
                JavaConstant loader = loaders.computeIfAbsent(factoryInterface, type -> guest.invoke(JVMCIReflectionUtil.getDeclaredConstructor(loaderType, classType), null, guestClass(type)));
                var generator = guest.lookupType("com.oracle.truffle.api.staticobject.ArrayBasedShapeGenerator");
                var generate = JVMCIReflectionUtil.getUniqueDeclaredMethod(generator, "getShapeGenerator", guest.lookupType(TruffleLanguage.class), loaderType, classType, classType,
                                guest.elements.java_lang_String);
                JavaConstant name = guest.invokeStatic(guest.lookupMethod(guest.lookupType(StaticShape.Builder.class), "storageClassName"));
                guest.invokeStatic(generate, JavaConstant.NULL_POINTER, loader, guestClass(storageSuperClass), guestClass(factoryInterface), name);
            }

            static void duringAnalysis(DuringAnalysisAccessImpl access, EconomicSet<ResolvedJavaType> registeredFactories) {
                boolean requiresIteration = false;
                /*
                 * We need to register as unsafe-accessed the primitive, object, and shape fields of
                 * generated storage classes. However, these classes do not share a common super
                 * type, and their fields are not annotated. Plus, the invocation plugin does not
                 * intercept calls to `StaticShape.Builder.build()` that happen during the analysis,
                 * for example because of context pre-initialization. Therefore, we inspect the
                 * generator cache in ArrayBasedShapeGenerator, which contains references to all
                 * generated storage classes.
                 */
                // Espresso also generates storage classes for its own objects. Only traverse the
                // target VM's cache and keep the generated types in their original loader.
                GuestAccess guest = GuestAccess.get();
                var generator = guest.lookupType("com.oracle.truffle.api.staticobject.ArrayBasedShapeGenerator");
                if (!generator.isInitialized()) {
                    return;
                }
                JavaConstant cache = JVMCIReflectionUtil.readStaticField(generator, "generatorCache");
                if (cache.isNull()) {
                    return;
                }
                JavaConstant values = guest.invoke(guest.lookupMethod(guest.lookupType(Map.class), "values"), cache);
                JavaConstant snapshot = guest.invoke(guest.lookupMethod(guest.lookupType(Collection.class), "toArray"), values);
                var reflection = guest.getProviders().getConstantReflection();
                for (JavaConstant shape : guest.asGuestArrayElements(snapshot, guest.lookupType(Object.class)).toList()) {
                    var factory = reflection.asJavaType(JVMCIReflectionUtil.readInstanceField(shape, generator, "generatedFactoryClass"));
                    if (registeredFactories.add(factory)) {
                        requiresIteration = true;
                        JVMCIRuntimeReflection.register(factory.getDeclaredConstructors());
                        var storage = reflection.asJavaType(JVMCIReflectionUtil.readInstanceField(shape, generator, "generatedStorageClass"));
                        for (String fieldName : List.of("primitive", "object", "shape")) {
                            access.registerAsUnsafeAccessed(JVMCIReflectionUtil.getUniqueDeclaredField(storage, fieldName));
                        }
                    }
                }
                if (requiresIteration) {
                    access.requireAnalysisIteration();
                }
            }

            private static Class<?> loadClass(String name) {
                try {
                    return Class.forName(name);
                } catch (ClassNotFoundException e) {
                    throw VMError.shouldNotReachHere(e);
                }
            }
        }
    }

    private static JavaConstant guestPath(GuestAccess guest, Path path) {
        var pathOf = guest.lookupMethod(guest.lookupType(Path.class), "of", String.class, String[].class);
        return guest.invokeStatic(pathOf, guest.asGuestString(path.toString()), guest.asGuestStringArray(new String[0]));
    }

    private void prepareGuestLanguageHomes(GuestAccess guest) {
        JavaConstant finder = invokeGuest(HomeFinder.class.getName(), "getInstance");
        var home = guest.lookupType(DefaultHomeFinder.class.getName());
        VMError.guarantee(home.isInstance(finder), "CopyLanguageResources requires DefaultHomeFinder in the application VM");
        JavaConstant homes = guest.invoke(guest.lookupMethod(home, "getLanguageHomes"), finder);
        JavaConstant languages = invokeGuest("com.oracle.truffle.polyglot.LanguageCache", "collectLanguages");
        JavaConstant ids = guest.invoke(guest.lookupMethod(guest.lookupType(Collection.class), "toArray"), languages);
        var getHome = guest.lookupMethod(guest.lookupType(Map.class), "get", Object.class);
        for (JavaConstant id : guest.asGuestArrayElements(ids, guest.elements.java_lang_Object).toList()) {
            JavaConstant path = guest.invoke(getHome, homes, id);
            if (!path.isNull()) {
                // Only file names cross into the builder. The application owns the home finder.
                String source = guest.asHostString(guest.invoke(guest.elements.java_lang_Object_toString, path));
                prepareLanguageHome(guest, guest.asHostString(id), Path.of(source));
            }
        }
    }

    private void prepareLanguageHome(GuestAccess guest, String languageId, Path languageHome) {
        Path fileListFile = languageHome.resolve(NATIVE_IMAGE_FILELIST_FILE_NAME);
        try {
            if (!Files.exists(fileListFile) || Files.size(fileListFile) == 0) {
                return;
            }
        } catch (IOException ioe) {
            throw VMError.shouldNotReachHere(String.format("Cannot read the %s file for language %s.", NATIVE_IMAGE_FILELIST_FILE_NAME, languageId), ioe);
        }
        Path relative = Paths.get("resources", "languages", languageId);
        boolean relativeHomeSet;
        if (guest.isFullyIsolated()) {
            var setHome = guest.lookupMethod(guest.lookupType(DefaultHomeFinder.class.getName()), "setRelativeLanguageHomeIfNotAlreadySet", String.class, Path.class);
            relativeHomeSet = guest.invokeStatic(setHome, guest.asGuestString(languageId), guestPath(guest, relative)).asBoolean();
        } else {
            relativeHomeSet = invokeStaticMethod(DefaultHomeFinder.class.getName(), "setRelativeLanguageHomeIfNotAlreadySet", List.of(String.class, Path.class), languageId, relative);
        }
        if (relativeHomeSet) {
            languageHomesToCopy.put(languageId, new LanguageHome(languageHome, relative));
        }
    }

    @Override
    public void afterImageWrite(AfterImageWriteAccess access) {
        if (copyLanguageResources) {
            Path buildDir = access.getImagePath();
            if (buildDir != null) {
                Path parent = buildDir.getParent();
                if (parent != null) {
                    copyResources(parent);
                }
            }
        }
    }

    private void copyResources(Path buildDir) {
        Path resourcesDir = buildDir.resolve("resources");
        if (!languageHomesToCopy.isEmpty()) {
            Path languagesDir = resourcesDir.resolve("languages");
            if (Files.exists(languagesDir)) {
                try (Stream<Path> filesToDelete = Files.walk(languagesDir)) {
                    filesToDelete.sorted(Comparator.reverseOrder()).forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException ioe) {
                            throw VMError.shouldNotReachHere("Deletion of previous language resources directory failed.", ioe);
                        }
                    });
                } catch (IOException ioe) {
                    throw VMError.shouldNotReachHere("Deletion of previous language resources directory failed.", ioe);
                }
            }
            languageHomesToCopy.forEach((s, home) -> {
                Path copyTo = buildDir.resolve(home.relativePath());
                Path copyFrom = home.source();
                Path fileListFile = copyFrom.resolve(NATIVE_IMAGE_FILELIST_FILE_NAME);
                try (Stream<String> files = Files.lines(fileListFile)) {
                    files.forEach(fileName -> {
                        copy(s, copyFrom.resolve(fileName), copyTo.resolve(fileName));
                    });
                } catch (IOException ioe) {
                    throw VMError.shouldNotReachHere(String.format("Copying of language resources failed for language %s.", s), ioe);
                }
                BuildArtifacts.singleton().add(BuildArtifacts.ArtifactType.LANGUAGE_HOME, copyTo);
            });
        }
        try {
            GuestAccess guest = GuestAccess.get();
            boolean copied;
            if (guest.isFullyIsolated()) {
                var copy = guest.lookupMethod(guest.lookupType(Engine.class.getName()), "copyResources", Path.class, String[].class);
                copied = guest.invokeStatic(copy, guestPath(guest, resourcesDir), guest.asGuestStringArray(new String[0])).asBoolean();
            } else {
                copied = Engine.copyResources(resourcesDir);
            }
            if (copied) {
                BuildArtifacts.singleton().add(BuildArtifacts.ArtifactType.LANGUAGE_INTERNAL_RESOURCES, resourcesDir);
            }
        } catch (IOException ioe) {
            throw VMError.shouldNotReachHere("Copying of internal resources failed.", ioe);
        }
    }

    private static void copy(String language, Path source, Path dest) {
        try {
            if (!Files.isDirectory(source) || !Files.exists(dest)) {
                if (!Files.isDirectory(source)) {
                    Path dir = dest.getParent();
                    assert dir != null;
                    Files.createDirectories(dir);
                }
                Files.copy(source, dest, REPLACE_EXISTING);
            }
        } catch (IOException ioe) {
            throw VMError.shouldNotReachHere(String.format("Copying of language resources failed for language %s.", language), ioe);
        }
    }
}

/*
 * Cache validation exceptions triggered at build time and throw them at run time.
 */
@TargetClass(className = "com.oracle.truffle.api.staticobject.StaticShape", innerClass = "Builder", onlyWith = TruffleStaticObjectsEnabled.class)
final class Target_com_oracle_truffle_api_staticobject_StaticShape_Builder {
    static final class ExceptionCache {
        private static final ConcurrentHashMap<Pair<Class<?>, Class<?>>, IllegalArgumentException> cache = new ConcurrentHashMap<>();

        static IllegalArgumentException get(Class<?> storageSuperClass, Class<?> storageFactoryInterface) {
            return cache.get(Pair.create(storageSuperClass, storageFactoryInterface));
        }

        static void set(Class<?> storageSuperClass, Class<?> storageFactoryInterface, IllegalArgumentException e) {
            cache.putIfAbsent(Pair.create(storageSuperClass, storageFactoryInterface), e);
        }
    }

    @Substitute
    static void validateClasses(Class<?> storageSuperClass, Class<?> storageFactoryInterface) {
        IllegalArgumentException exception = ExceptionCache.get(storageSuperClass, storageFactoryInterface);
        if (exception != null) {
            // To have both the run-time and the build-time stack traces, throw a new exception
            // caused by the build-time exception
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
    }
}

@TargetClass(className = "com.oracle.truffle.api.staticobject.PodBasedShapeGenerator", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_staticobject_PodBasedShapeGenerator<T> {
    @Alias //
    Class<?> storageSuperClass;

    @Alias //
    Class<T> storageFactoryInterface;

    @Substitute
    @SuppressWarnings("unchecked")
    StaticShape<T> generateShape(Target_com_oracle_truffle_api_staticobject_PodBasedStaticShape<T> parentShape,
                    Map<String, Target_com_oracle_truffle_api_staticobject_StaticProperty> staticProperties, boolean safetyChecks) {
        // Fold before constructing the shape. Layered images have no Pod factories, and
        // the code following a failed builder allocation would pull in the Pod implementation.
        if (!Pod.RuntimeSupport.isPresent()) {
            throw new UnsupportedOperationException("Pods are not available in this native image.");
        }
        Pod.Builder<T> builder;
        if (parentShape == null) {
            builder = Pod.Builder.createExtending(storageSuperClass, storageFactoryInterface);
        } else {
            Object pod = parentShape.pod;
            if (pod instanceof Pod) {
                builder = Pod.Builder.createExtending((Pod<T>) pod);
            } else {
                throw new IllegalArgumentException("Expected pod of type: '" + Pod.class.getName() + "'; got: " + pod);
            }
        }
        ArrayList<Pair<Target_com_oracle_truffle_api_staticobject_StaticProperty, Pod.Field>> propertyFields = new ArrayList<>(staticProperties.size());
        for (var staticProperty : staticProperties.values()) {
            Pod.Field f = builder.addField(staticProperty.getPropertyType());
            propertyFields.add(Pair.create(staticProperty, f));
        }
        Pod<T> pod = builder.build();
        for (var entry : propertyFields) {
            entry.getLeft().initOffset(entry.getRight().getOffset());
        }
        return SubstrateUtil.cast(Target_com_oracle_truffle_api_staticobject_PodBasedStaticShape.create(storageSuperClass, pod.getFactory(), safetyChecks, pod), StaticShape.class);
    }
}

@TargetClass(className = "com.oracle.truffle.api.staticobject.PodBasedStaticShape", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_staticobject_PodBasedStaticShape<T> {
    @Alias //
    Object pod;

    @Alias
    static native <T> Target_com_oracle_truffle_api_staticobject_PodBasedStaticShape<T> create(Class<?> generatedStorageClass, T factory, boolean safetyChecks, Object pod);
}

@TargetClass(className = "com.oracle.truffle.api.staticobject.ArrayBasedStaticShape", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_staticobject_ArrayBasedStaticShape {
    @Alias @RecomputeFieldValue(kind = Kind.Custom, declClass = MapCleaner.class, isFinal = true) //
    static ConcurrentHashMap<Object, Object> replacements;

    private static final class MapCleaner implements FieldValueTransformerWithAvailability {
        // JVMCI migration blocked by GR-71999: Prepare Truffle for Terminus.
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isCompilationFinished();
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object transform(Object receiver, Object originalValue) {
            if (originalValue != null) {
                ConcurrentHashMap<Object, Object> originalMap = (ConcurrentHashMap<Object, Object>) originalValue;
                // Copied so that the object replacer can continue replacing references, even after
                // compilation.
                TruffleBaseFeature.StaticObjectSupport.StaticObjectArrayBasedSupport.replacements = new ConcurrentHashMap<>(originalMap);
                // Cleared so that factory instances that hold a reference to it do not leak
                // objects.
                originalMap.clear();
                // Return null so that new factory instances do not register replacements. See
                // `ArrayBasedStaticShape.create()`.
            }
            return null;
        }
    }
}

@TargetClass(className = "com.oracle.truffle.api.staticobject.StaticProperty", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_staticobject_StaticProperty {
    @Alias //
    native Class<?> getPropertyType();

    @Alias
    native void initOffset(int o);
}

final class StaticPropertyOffsetTransformer implements JVMCIFieldValueTransformerWithAvailability {
    private final int primitiveAlignmentCorrection;

    StaticPropertyOffsetTransformer(int primitiveAlignmentCorrection) {
        this.primitiveAlignmentCorrection = primitiveAlignmentCorrection;
    }

    @Override
    public boolean isAvailable() {
        return BuildPhaseProvider.isHostedUniverseBuilt();
    }

    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        int offset = originalValue.asInt();
        if (offset == 0) {
            // No shape has been built for this property.
            return originalValue;
        }

        GuestAccess guest = GuestAccess.get();
        var getPropertyType = guest.lookupMethod(guest.lookupType(StaticProperty.class), "getPropertyType");
        var propertyType = guest.getProviders().getConstantReflection().asJavaType(guest.invoke(getPropertyType, receiver));
        boolean primitive = propertyType.isPrimitive();
        JavaKind javaKind = primitive ? JavaKind.Byte : JavaKind.Object;
        int svmAlignmentCorrection = primitive ? primitiveAlignmentCorrection : 0;

        // The original offset belongs to the VM that created the shape, even when the
        // generator itself was compiled with a different array layout.
        var unsafe = guest.lookupType("jdk.internal.misc.Unsafe");
        String prefix = primitive ? "ARRAY_BYTE_" : "ARRAY_OBJECT_";
        long baseOffset = JVMCIReflectionUtil.readStaticField(unsafe, prefix + "BASE_OFFSET").asInt();
        int indexScale = JVMCIReflectionUtil.readStaticField(unsafe, prefix + "INDEX_SCALE").asInt();

        assert offset >= baseOffset && (offset - baseOffset) % indexScale == 0;

        /*
         * Reverse the offset computation to find the index
         */
        long index = (offset - baseOffset) / indexScale;

        /*
         * Find SVM array base offset and array index scale for this JavaKind
         */
        long svmArrayBaseOffset = ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), javaKind);
        long svmArrayIndexScaleOffset = ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), javaKind);

        /*
         * Redo the offset computation with the SVM array base offset and array index scale
         */
        return JavaConstant.forInt(Math.toIntExact(svmArrayBaseOffset + svmAlignmentCorrection + svmArrayIndexScaleOffset * index));
    }

}

final class ArrayBasedShapeGeneratorOffsetTransformer implements JVMCIFieldValueTransformerWithAvailability {
    private final ResolvedJavaType shapeGenerator;

    private final String storageClassFieldName;

    ArrayBasedShapeGeneratorOffsetTransformer(ResolvedJavaType shapeGenerator, String storageClassFieldName) {
        this.shapeGenerator = shapeGenerator;
        this.storageClassFieldName = storageClassFieldName;
    }

    @Override
    public boolean isAvailable() {
        return BuildPhaseProvider.isHostedUniverseBuilt();
    }

    @Override
    public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
        ResolvedJavaType generatedStorageClass = GuestAccess.get().getProviders().getConstantReflection().asJavaType(
                        JVMCIReflectionUtil.readInstanceField(receiver, shapeGenerator, "generatedStorageClass"));
        ResolvedJavaField field = JVMCIReflectionUtil.getUniqueDeclaredField(generatedStorageClass, storageClassFieldName);
        int offset = ReflectionSubstitutionSupport.singleton().getFieldOffset(field, false);
        if (offset <= 0) {
            throw VMError.shouldNotReachHere("Field is not marked as accessed: " + field);
        }
        return JavaConstant.forInt(offset);
    }
}

/*
 * If allowProcess() is disabled at build time, then we ensure that ProcessBuilder is not reachable.
 * The main purpose of this is to test that ProcessBuilder is not part of the image when building
 * language images with allowProcess() disabled, which we interpret as
 * "forbid shelling out to external processes" (GR-14041).
 */
@Delete
@TargetClass(className = "java.lang.ProcessBuilder", onlyWith = {TruffleBaseFeature.IsEnabled.class,
                TruffleBaseFeature.IsCreateProcessDisabled.class})
final class Target_java_lang_ProcessBuilder {
}

/*
 * Ensure ProcessBuilder is not reachable through the enclosing class of Redirect.
 */
@Delete
@TargetClass(className = "java.lang.ProcessBuilder", innerClass = "Redirect", onlyWith = {TruffleBaseFeature.IsEnabled.class,
                TruffleBaseFeature.IsCreateProcessDisabled.class})
final class Target_java_lang_ProcessBuilder_Redirect {
}

/*
 * If allowProcess() is disabled at build time, then we ensure ObjdumpDisassemblerProvider does not
 * try to invoke the nonexistent ProcessBuilder.
 */
@TargetClass(className = "jdk.graal.compiler.code.ObjdumpDisassemblerProvider", onlyWith = {
                TruffleBaseFeature.IsEnabled.class, TruffleBaseFeature.IsCreateProcessDisabled.class})
final class Target_jdk_graal_compiler_code_ObjdumpDisassemblerProvider {

    @Substitute
    @SuppressWarnings("unused")
    static Process createProcess(String[] cmd) {
        return null;
    }
}

@TargetClass(className = "com.oracle.truffle.polyglot.LanguageCache", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_polyglot_LanguageCache {

    /*
     * The field is also reset explicitly in LanguageCache.resetNativeImageCacheLanguageHomes.
     * However, the explicit reset comes too late for the String-must-not-contain-the-home-directory
     * verification in DisallowedImageHeapObjectFeature, so we also do the implicit reset using a
     * substitution.
     */
    @Alias @RecomputeFieldValue(kind = Kind.Reset) //
    private String languageHome;
}

@TargetClass(className = "com.oracle.truffle.polyglot.PolyglotImpl", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_polyglot_PolyglotImpl {

    /*
     * Pre-initialization parses and clears the registered sources, but an image that does not
     * pre-initialize would otherwise keep them. Sources cannot be registered at image run time.
     * The field must stay non-null: pre-initialization at image run time (tests) reads it.
     */
    @Alias @RecomputeFieldValue(kind = Kind.NewInstance, declClass = ArrayList.class) //
    private List<?> registeredPreinitializedSources;
}

@TargetClass(className = "com.oracle.truffle.polyglot.PolyglotEngineImpl", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_polyglot_PolyglotEngineImpl {
    @Substitute
    static void logFallback(String message) {
        Log.log().string(message.getBytes(StandardCharsets.UTF_8));
        Log.log().flush();
    }

    @Substitute
    static boolean nativeImageBacksVirtualThreadsWithPlatformThreads() {
        return !ContinuationSupport.isSupported();
    }
}

@TargetClass(className = "com.oracle.truffle.api.object.FieldInfo", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_object_FieldInfo {
    @Alias @RecomputeFieldValue(kind = Kind.AtomicFieldUpdaterOffset) //
    private long offset;
}

@TargetClass(className = "com.oracle.truffle.api.nodes.NodeClass", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_nodes_NodeClass {
    @Substitute
    public static NodeClass get(Class<?> clazz) {
        CompilerAsserts.neverPartOfCompilation();

        NodeClass nodeClass = NodeClassSupport.singleton().nodeClasses.get(clazz);
        if (nodeClass == null) {
            throw shouldNotReachHere("Unknown node class: " + clazz.getName());
        }
        return nodeClass;
    }
}

@TargetClass(className = "com.oracle.truffle.api.nodes.Node", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_nodes_Node {
    @AnnotateOriginal
    @NeverInline("")
    public native void adoptChildren();
}

@TargetClass(className = "com.oracle.truffle.api.nodes.NodeClassImpl", innerClass = "NodeFieldData", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_nodes_NodeClassImpl_NodeFieldData {
    @Alias @RecomputeFieldValue(kind = Kind.Custom, declClass = OffsetComputer.class, isFinal = true) //
    private long offset;

    private static final class OffsetComputer implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            ResolvedJavaType receiverType = GuestAccess.get().getProviders().getMetaAccess().lookupJavaType(receiver);
            ResolvedJavaType declaringClass = GuestAccess.get().getProviders().getConstantReflection().asJavaType(
                            JVMCIReflectionUtil.readInstanceField(receiver, receiverType, "declaringClass"));
            String name = GuestAccess.get().asHostString(JVMCIReflectionUtil.readInstanceField(receiver, receiverType, "name"));
            ResolvedJavaField field = JVMCIReflectionUtil.getUniqueDeclaredField(declaringClass, name);
            int offset = ReflectionSubstitutionSupport.singleton().getFieldOffset(field, false);
            if (offset <= 0) {
                throw VMError.shouldNotReachHere("Field is not marked as accessed: " + field);
            }
            return JavaConstant.forLong(offset);
        }
    }
}

@TargetClass(className = "com.oracle.truffle.api.dsl.InlineSupport$UnsafeField", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_dsl_InlineSupport_UnsafeField {

    @Alias @RecomputeFieldValue(kind = Kind.Custom, declClass = OffsetComputer.class, isFinal = true) //
    private long offset;

    /*
     * These fields are not needed at runtime in a native image. The offset is enough.
     */
    @Delete private Class<?> declaringClass;
    @Delete private String name;

    private static final class OffsetComputer implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }

        @Override
        public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
            ResolvedJavaType unsafeFieldType = GuestAccess.get().lookupType(InlinableField.class).getSuperclass();
            ResolvedJavaType declaringClass = GuestAccess.get().getProviders().getConstantReflection().asJavaType(
                            JVMCIReflectionUtil.readInstanceField(receiver, unsafeFieldType, "declaringClass"));
            String name = GuestAccess.get().asHostString(JVMCIReflectionUtil.readInstanceField(receiver, unsafeFieldType, "name"));
            ResolvedJavaField field = JVMCIReflectionUtil.getUniqueDeclaredField(declaringClass, name);
            int offset = ReflectionSubstitutionSupport.singleton().getFieldOffset(field, false);
            if (offset == -1) {
                throw VMError.shouldNotReachHere("Field is not marked as accessed: " + field);
            }
            return JavaConstant.forLong(offset);
        }
    }

}

@TargetClass(className = "com.oracle.truffle.api.impl.DefaultTruffleRuntime", onlyWith = TruffleBaseFeature.IsEnabled.class)
final class Target_com_oracle_truffle_api_impl_DefaultTruffleRuntime {

    @Substitute
    static <T> ThreadLocal<T> createTerminatingThreadLocal(Supplier<T> initialValue, Consumer<T> onThreadTermination) {
        return new TerminatingThreadLocal<>() {

            @Override
            protected T initialValue() {
                return initialValue.get();
            }

            @Override
            protected void threadTerminated(T value) {
                onThreadTermination.accept(value);
            }
        };
    }

    @Substitute
    static long getStackOverflowLimit() {
        return ImageSingletons.lookup(StackOverflowCheck.class).getStackOverflowBoundary().rawValue();
    }
}
