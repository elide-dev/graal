/*
 * Copyright (c) 2013, 2017, Oracle and/or its affiliates. All rights reserved.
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

import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.svm.core.ClassLoaderSupport;
import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.AutomaticallyRegisteredFeatureServiceRegistration;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.InterruptImageBuilding;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.core.util.UserError.UserException;
import com.oracle.svm.guest.staging.feature.FeatureHandlerBase;
import com.oracle.svm.hosted.FeatureImpl.IsInConfigurationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.OnRegistrationAccessImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.APIOption;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.ReflectionUtil.ReflectionUtilError;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.shared.util.VMError.HostedError;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.vmaccess.guest.HostProxyException;
import jdk.vm.ci.meta.MetaAccessProvider;

/**
 * Handles the registration and iterations of {@link Feature features}.
 */
public class FeatureHandler extends FeatureHandlerBase {
    private GuestFeatureDispatchFeature guestFeatureDispatch;

    // Only the bootstrap VM has the builder module path. Preserve discovery order and the
    // entire hierarchy. The application build must still evaluate each feature's configuration.
    private static Class<?>[] builderCandidates;
    private static Class<?> builderTruffleBase;
    private static Class<?> builderTruffleJit;

    // These explicit features ship in the builder module path. Never resolve arbitrary feature
    // names against the builder loader, even when a class of the same name exists in both VMs.
    private static final String TRUFFLE_BASE = "com.oracle.svm.truffle.TruffleBaseFeature";
    private static final String TRUFFLE_JIT = "com.oracle.svm.truffle.TruffleFeature";
    private static final String ISOLATED_TRUFFLE_JIT = "com.oracle.svm.truffle.IsolatedTruffleFeature";
    private static final String TRUFFLE_JFR = "com.oracle.svm.truffle.TruffleJFRFeature";

    private static LinkedHashSet<Class<?>> discover(ImageClassLoader loader) {
        AutomaticallyRegisteredFeatureLoader featureLoader = new AutomaticallyRegisteredFeatureLoader(loader);
        LinkedHashSet<Class<?>> candidates = featureLoader.loadRegisteredClasses();
        featureLoader.verifyGeneratedRegistrations(candidates);
        return candidates;
    }

    static void prepareNativeBuilder(ImageClassLoader loader, Feature.BeforeAnalysisAccess access) {
        NativeBuilderFeatures.registerDependencies();
        Class<?> truffleBase = access.findClassByName(TRUFFLE_BASE);
        if (truffleBase != null) {
            RuntimeReflection.registerForReflectiveInstantiation(truffleBase);
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(FeatureHandler.class, "builderTruffleBase"), (receiver, original) -> truffleBase);
        }
        Class<?> truffleJit = access.findClassByName(ISOLATED_TRUFFLE_JIT);
        if (truffleJit != null) {
            RuntimeReflection.registerForReflectiveInstantiation(truffleJit);
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(FeatureHandler.class, "builderTruffleJit"), (receiver, original) -> truffleJit);
        }
        if (SubstrateOptions.useRistretto() || truffleJit != null) {
            ((FeatureImpl.BeforeAnalysisAccessImpl) access).getFeatureHandler().registerCompilerDependencies();
        }
        Class<?>[] candidates = discover(loader).toArray(Class<?>[]::new);
        for (Class<?> candidate : candidates) {
            if (NativeBuilderFeatures.supports(candidate) && !Modifier.isAbstract(GuestAccess.get().lookupType(candidate).getModifiers())) {
                RuntimeReflection.registerForReflectiveInstantiation(candidate);
            }
        }
        access.registerFieldValueTransformer(ReflectionUtil.lookupField(FeatureHandler.class, "builderCandidates"), (receiver, original) -> candidates);
    }

    private void registerCompilerDependencies() {
        // The compiler features required by Ristretto and Truffle are not automatic features. Follow the
        // bootstrap graph in reverse registration order (dependents before dependencies).
        // Only constructors cross into the generator. Each application creates fresh features.
        var required = new LinkedHashSet<Class<?>>();
        for (Feature feature : featureInstances.reversed()) {
            if (feature.getClass().getName().equals(NativeBuilderFeatures.RISTRETTO_FEATURE) || feature.getClass().getName().equals(TRUFFLE_JIT) || required.contains(feature.getClass())) {
                required.addAll(feature.getRequiredFeatures());
            }
        }
        for (Class<?> dependency : required) {
            RuntimeReflection.registerForReflectiveInstantiation(dependency);
        }
    }

    public static class Options {
        @APIOption(name = "features") //
        @Option(help = "A comma-separated list of fully qualified Feature implementation classes")//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> Features = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Strings.buildWithCommaDelimiter());

        static List<String> userEnabledFeatures() {
            return Options.Features.getValue().values();
        }

    }

    public void forEachFeature(Consumer<Feature> consumer) {
        forEachFeature(consumer, feature -> Options.userEnabledFeatures().contains(feature.getClass().getName()));
    }

    public void forEachGraalFeature(Consumer<InternalFeature> consumer) {
        for (Feature feature : featureInstances) {
            if (feature instanceof InternalFeature) {
                consumer.accept((InternalFeature) feature);
            }
        }
    }

    public void registerFeatures(ImageClassLoader loader, MetaAccessProvider originalMetaAccess, DebugContext debug) {
        IsInConfigurationAccessImpl access = new IsInConfigurationAccessImpl(this, loader, originalMetaAccess, debug);
        OnRegistrationAccessImpl onRegistrationAccess = new OnRegistrationAccessImpl(this, loader, originalMetaAccess, debug);

        LinkedHashSet<Class<?>> automaticFeatures = ImageInfo.inImageRuntimeCode() ? new LinkedHashSet<>(List.of(builderCandidates)) : discover(loader);

        Map<Class<?>, Class<?>> specificAutomaticFeatures = new HashMap<>();
        for (Class<?> automaticFeature : automaticFeatures) {
            List<Class<?>> mostSpecificFeatures = AutomaticallyRegisteredClassSupport.findMostSpecificClasses(automaticFeature, automaticFeatures);
            if (mostSpecificFeatures.size() > 1) {
                String candidates = mostSpecificFeatures.stream().map(Class::getName).collect(Collectors.joining(", "));
                throw UserError.abort("Ambiguous @%s extension for %s. Expected one most-specific annotated class, but found %s.",
                                AutomaticallyRegisteredFeature.class.getSimpleName(), automaticFeature.getName(), candidates);
            }
            Class<?> mostSpecificFeature = mostSpecificFeatures.getFirst();
            if (mostSpecificFeature != automaticFeature) {
                specificAutomaticFeatures.put(automaticFeature, mostSpecificFeature);
            }
        }

        /* Remove specific since they get registered via their base */
        for (Class<?> specific : specificAutomaticFeatures.values()) {
            automaticFeatures.remove(specific);
        }
        VMError.guarantee(automaticFeatures.remove(GuestFeatureDispatchFeature.class), "GuestFeatureDispatchFeature must be registered explicitly after all other automatically registered features.");

        Function<Class<?>, Class<?>> specificClassProvider = specificAutomaticFeatures::get;
        boolean printFeatures = NativeImageOptions.PrintFeatures.getValue();
        if (ImageInfo.inImageRuntimeCode()) {
            // Resolve the hierarchy before marking features inactive. Dependency ordering
            // can visit an inactive feature first (for example SIGPROF depends on JFR).
            // This is the same state as a false isInConfiguration result.
            for (Class<?> base : automaticFeatures) {
                if (!NativeBuilderFeatures.supports(specificAutomaticFeatures.getOrDefault(base, base))) {
                    registeredFeatures.add(base);
                }
            }
        }
        for (Class<?> featureClass : automaticFeatures) {
            registerFeature(featureClass, specificClassProvider, access, onRegistrationAccess, false, printFeatures);
        }
        afterAutomaticFeaturesRegistered(specificClassProvider, access, onRegistrationAccess, printFeatures);
        VMError.guarantee(!containsFeature(GuestFeatureDispatchFeature.class), "GuestFeatureDispatchFeature must not be registered transitively.");
        registerFeature(GuestFeatureDispatchFeature.class, specificClassProvider, access, onRegistrationAccess, false, printFeatures);

        if (GuestAccess.get().isFullyIsolated()) {
            for (String featureName : Options.userEnabledFeatures()) {
                if (TRUFFLE_JFR.equals(featureName)) {
                    // The truffle-runtime module requests this even when JFR is disabled.
                    continue;
                }
                if (TRUFFLE_BASE.equals(featureName) || TRUFFLE_JIT.equals(featureName)) {
                    boolean jit = TRUFFLE_JIT.equals(featureName);
                    if (jit) {
                        // The builder may itself be running Espresso with either Truffle runtime.
                        GuestAccess guest = GuestAccess.get();
                        var property = guest.lookupMethod(guest.lookupType(System.class), "getProperty", String.class);
                        var runtime = guest.invokeStatic(property, guest.asGuestString("truffle.TruffleRuntime"));
                        String selected = runtime.isNull() ? null : guest.asHostString(runtime);
                        if ("com.oracle.truffle.api.impl.DefaultTruffleRuntime".equals(selected)) {
                            continue;
                        }
                        UserError.guarantee(selected != null && selected.equals("com.oracle.svm.truffle.api.SubstrateTruffleRuntime"), "Unsupported isolated Truffle runtime: %s", selected);
                    }
                    Class<?> feature = ImageInfo.inImageRuntimeCode() ? (jit ? builderTruffleJit : builderTruffleBase) : ReflectionUtil.lookupClass(true, jit ? ISOLATED_TRUFFLE_JIT : TRUFFLE_BASE);
                    UserError.guarantee(feature != null, "Truffle feature %s requires truffle-runtime-svm on the builder module path.", featureName);
                    registerFeature(feature, specificClassProvider, access, onRegistrationAccess, false, printFeatures);
                    continue;
                }
                if (guestFeatureDispatch == null) {
                    guestFeatureDispatch = ImageSingletons.lookup(GuestFeatureDispatchFeature.class);
                }
                if (!guestFeatureDispatch.registerFeature(featureName, loader, printFeatures)) {
                    throw UserError.abort("User-enabled Feature %s class not found. Ensure that the name is correct and that the class is on the class- or module-path.", featureName);
                }
            }
        } else {
            for (String featureName : Options.userEnabledFeatures()) {
                var featureClassLoaders = loader.classLoaderSupport.getClassLoaders();
                Class<?> featureClass = null;
                for (var featureClassLoaderConstant : featureClassLoaders) {
                    /*
                     * GR-72635: This converts a guest class-loader constant back to a builder-hosted
                     * object. Terminus must load and invoke features in the guest context instead.
                     */
                    ClassLoader featureClassLoader = GuestAccess.get().getSnippetReflection().asObject(ClassLoader.class, featureClassLoaderConstant);
                    try {
                        featureClass = Class.forName(featureName, true, featureClassLoader);
                        break;
                    } catch (ClassNotFoundException e) {
                        /* Ignore */
                    }
                }
                if (featureClass == null) {
                    throw UserError.abort("User-enabled Feature %s class not found. Ensure that the name is correct and that the class is on the class- or module-path.", featureName);
                }
                registerFeature(featureClass, specificClassProvider, access, onRegistrationAccess, true, printFeatures);
            }
        }
        if (printFeatures) {
            reportExplicitFeatureSingletonCompatibility();
            ReportUtils.report("feature information", SubstrateOptions.reportsPath(), "feature_info", "csv", out -> {
                out.println("Feature, Required Features");
                dumpAllFeatures(out);
            });
        }
    }

    /** Hook invoked after automatic feature registration and before guest feature dispatch. */
    @SuppressWarnings("unused")
    protected void afterAutomaticFeaturesRegistered(Function<Class<?>, Class<?>> specificClassProvider, Feature.IsInConfigurationAccess access,
                    Feature.OnRegistrationAccess onRegistrationAccess, boolean printFeatures) {
    }

    @Override
    protected boolean isInternalFeature(Feature feature) {
        return feature instanceof InternalFeature;
    }

    @Override
    protected RuntimeException invalidFeatureClass(Class<?> featureClass) {
        throw UserError.abort("Class does not implement %s: %s", Feature.class.getName(), featureClass.getName());
    }

    @Override
    protected Feature instantiateFeature(Class<?> featureClass) {
        if (ImageInfo.inImageRuntimeCode()) {
            UserError.guarantee(NativeBuilderFeatures.supports(featureClass), "A required feature is unavailable in the native CE builder: %s", featureClass.getName());
        }
        try {
            return (Feature) ReflectionUtil.newInstance(featureClass);
        } catch (ReflectionUtilError ex) {
            throw UserError.abort(ex.getCause(), "Error instantiating Feature class %s. Ensure the class is not abstract and has a no-argument constructor.", featureClass.getTypeName());
        }
    }

    // The reporting helper below combines builder and guest feature state.
    private void reportExplicitFeatureSingletonCompatibility() {
        List<String> featureNames = compatibilityPublishedFeatureSingletons.stream()
                        .map(Class::getName)
                        .collect(Collectors.toCollection(ArrayList::new));
        if (guestFeatureDispatch != null) {
            featureNames.addAll(guestFeatureDispatch.getGuestCompatibilityPublishedFeatureSingletons());
        }
        if (featureNames.isEmpty()) {
            return;
        }
        String featureNamesString = featureNames.stream()
                        .sorted()
                        .collect(Collectors.joining(System.lineSeparator() + "  ", "  ", ""));
        LogUtils.warning("The following feature classes are reached from explicitly requested %s entries and were automatically published as ImageSingletons for compatibility because they did not " +
                        "register themselves. This compatibility behavior is deprecated and will be removed. If code needs to access one of these feature objects with ImageSingletons.lookup, " +
                        "register it explicitly in Feature.onRegistration using ImageSingletons.add(<feature class>, this). Enable %s to stop publishing feature singletons implicitly.%s%s",
                        SubstrateOptionsParser.commandArgument(Options.Features, "<feature class>"),
                        SubstrateOptionsParser.commandArgument(FutureDefaultsOptions.FutureDefaults, FutureDefaultsOptions.EXPLICIT_FEATURE_SINGLETON_REGISTRATION),
                        System.lineSeparator(),
                        featureNamesString);
    }

    public List<Feature> getUserSpecificFeatures() {
        ClassLoaderSupport classLoaderSupport = ImageSingletons.lookup(ClassLoaderSupport.class);
        List<String> userEnabledFeatures = Options.userEnabledFeatures();
        return featureInstances.stream()
                        .filter(f -> (!(f instanceof InternalFeature) || !((InternalFeature) f).isHidden()) &&
                                        (classLoaderSupport.isNativeImageClassLoader(f.getClass().getClassLoader()) || userEnabledFeatures.contains(f.getClass().getName())))
                        .collect(Collectors.toList());
    }

    public void dumpAllFeatures(PrintWriter out) {
        featureInstances.stream().sorted(Comparator.comparing(f -> f.getClass().getTypeName())).forEachOrdered(f -> {
            out.print(f.getClass().getTypeName());
            String requiredFeaturesString = f.getRequiredFeatures().stream()
                            .map(Class::getTypeName)
                            .collect(Collectors.joining(" ", "[", "]"));
            out.print(", ");
            out.println(requiredFeaturesString);
        });
    }

    @Override
    protected UserException handleFeatureError(Feature feature, Throwable throwable) {
        /* Avoid wrapping well-known exceptions. */
        rethrowWellKnownException(throwable);

        /* Not a well-known exception. */
        String featureClassName = feature.getClass().getName();
        String throwableClassName = throwable.getClass().getName();
        if (InternalFeature.class.isAssignableFrom(feature.getClass())) {
            throw VMError.shouldNotReachHere("InternalFeature defined by %s unexpectedly failed with a(n) %s".formatted(featureClassName, throwableClassName), throwable);
        }
        throw UserError.abort(throwable, "Feature defined by %s unexpectedly failed with a(n) %s. Please report this problem to the authors of %s.",
                        featureClassName, throwableClassName, featureClassName);
    }

    private static void rethrowWellKnownException(Throwable t) {
        Throwable throwable = tryUnwrapWellKnownException(t);
        if (throwable instanceof UserException userError) {
            throw userError;
        } else if (throwable instanceof HostedError vmError) {
            throw vmError;
        } else if (throwable instanceof InterruptImageBuilding iib) {
            throw iib;
        } else {
            assert throwable == t : "unwrapping must only happen for exceptions that are rethrown";
        }
    }

    private static Throwable tryUnwrapWellKnownException(Throwable throwable) {
        Throwable cause = null;
        if (throwable instanceof InvocationTargetException || throwable instanceof HostProxyException) {
            cause = throwable.getCause();
        }
        return isWellKnownException(cause) ? cause : throwable;
    }

    private static boolean isWellKnownException(Throwable cause) {
        return cause instanceof UserException || cause instanceof HostedError || cause instanceof InterruptImageBuilding;
    }

    private static final class AutomaticallyRegisteredFeatureLoader extends AutomaticallyRegisteredClassSupport<AutomaticallyRegisteredFeatureServiceRegistration, AutomaticallyRegisteredFeature> {
        private AutomaticallyRegisteredFeatureLoader(ImageClassLoader loader) {
            super(loader);
        }

        @Override
        protected Class<AutomaticallyRegisteredFeatureServiceRegistration> serviceRegistrationClass() {
            return AutomaticallyRegisteredFeatureServiceRegistration.class;
        }

        @Override
        protected Class<AutomaticallyRegisteredFeature> annotationClass() {
            return AutomaticallyRegisteredFeature.class;
        }

        @Override
        protected Error missingClassError(Throwable cause, String className) {
            throw UserError.abort(cause,
                            "Could not load automatically registered feature class %s from generated service metadata. " +
                                            "Either the annotation processor did not run for the project containing the feature, or the class is not on the class path of the image generator. " +
                                            "Applications should register a feature using the option %s.",
                            className, SubstrateOptionsParser.commandArgument(Options.Features, className));
        }

        @Override
        protected Error missingGeneratedRegistrationError(Class<?> annotatedClass) {
            throw UserError.abort("Feature %s annotated with @%s was not properly registered as a service. " +
                            "Either the annotation processor did not run for the project containing the feature, or the class is not on the class path of the image generator. " +
                            "The annotation is only for internal usage. Applications should register a feature using the option %s",
                            annotatedClass, AutomaticallyRegisteredFeature.class.getSimpleName(), SubstrateOptionsParser.commandArgument(Options.Features, annotatedClass.getName()));
        }

        @Override
        protected Error staleGeneratedRegistrationError(Class<?> registeredClass) {
            throw UserError.abort("Class %s was registered as an @%s service but is no longer annotated. Clean and rebuild the affected project to refresh generated annotation-processor outputs.",
                            registeredClass.getName(), AutomaticallyRegisteredFeature.class.getSimpleName());
        }
    }
}
