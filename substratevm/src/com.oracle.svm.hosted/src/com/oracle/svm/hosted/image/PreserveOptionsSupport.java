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
package com.oracle.svm.hosted.image;

import static com.oracle.graal.pointsto.api.PointstoOptions.UseConservativeUnsafeAccess;
import static com.oracle.svm.core.SubstrateOptions.EnableURLProtocols;
import static com.oracle.svm.core.SubstrateOptions.Preserve;
import static com.oracle.svm.core.jdk.JRTSupport.Options.AllowJRTFileSystem;
import static com.oracle.svm.core.metadata.MetadataTracer.Options.MetadataTracingSupport;
import static com.oracle.svm.hosted.SecurityServicesFeature.Options.AdditionalSecurityProviders;
import static com.oracle.svm.hosted.jdk.localization.LocalizationFeature.Options.AddAllCharsets;
import static com.oracle.svm.hosted.jdk.localization.LocalizationFeature.Options.IncludeAllLocales;
import static com.oracle.svm.hosted.reflect.ReflectionFeature.hasCallerSensitiveAdapter;

import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.security.Provider;
import java.security.Security;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Stream;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;
import org.graalvm.nativeimage.impl.RuntimeResourceSupport;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.ClassInclusionPolicy;
import com.oracle.graal.pointsto.ClassInclusionPolicy.DefaultAllInclusionPolicy;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.jdk.localization.BundleContentSubstitutedLocalizationSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.GuestTypes;
import com.oracle.svm.hosted.NativeImageClassLoaderSupport;
import com.oracle.svm.hosted.driver.IncludeOptionsSupport;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.hosted.reflect.serialize.SerializationFeature;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.LayerOptionsSupport.ExtendedOption;
import com.oracle.svm.shared.option.LocatableMultiOptionValue;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.graal.compiler.java.LambdaUtils;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionValues;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

public class PreserveOptionsSupport extends IncludeOptionsSupport {

    public static final String PRESERVE_ALL = "all";
    public static final String PRESERVE_NONE = "none";

    /**
     * All Java modules, except:
     * <ul>
     * <li><code>jdk.localedata</code> that pulls in 250 MB of code into the image.</li>
     * <li>All internal modules.</li>
     * <li>All tooling modules such as the java.compiler.</li>
     * <li>Modules that are currently not supported with Native Image (e.g.,
     * <code>java.management</code>).</li>
     * </ul>
     */
    public static final Set<String> JDK_MODULES_TO_PRESERVE = Set.of(
                    "java.base",
                    "java.desktop",
                    "java.xml",
                    "java.xml.crypto",
                    "jdk.xml.dom",
                    "java.rmi",
                    "jdk.net",
                    "java.smartcardio",
                    "jdk.charsets",
                    "java.sql",
                    "java.sql.rowset",
                    "java.transaction.xa",
                    "java.datatransfer",
                    "java.security.sasl",
                    "jdk.security.jgss",
                    "jdk.security.auth",
                    "jdk.crypto.cryptoki",
                    "java.logging",
                    "jdk.management",
                    "java.management",
                    "java.naming",
                    "jdk.naming.dns",
                    "jdk.httpserver",
                    "jdk.zipfs",
                    "jdk.nio.mapmode",
                    "java.instrument",
                    "java.prefs",
                    "jdk.unsupported",
                    "jdk.unsupported.desktop",
                    "jdk.accessibility");

    private static String preservePossibleOptions() {
        return String.format("[%s, %s, %s]",
                        PRESERVE_ALL, PRESERVE_NONE, IncludeOptionsSupport.possibleExtendedOptions());

    }

    public static void parsePreserveOption(EconomicMap<OptionKey<?>, Object> hostedValues, NativeImageClassLoaderSupport classLoaderSupport) {
        OptionValues optionValues = new OptionValues(hostedValues);
        AccumulatingLocatableMultiOptionValue.Strings preserve = SubstrateOptions.Preserve.getValue(optionValues);
        Stream<LocatableMultiOptionValue.ValueWithOrigin<String>> valuesWithOrigins = preserve.getValuesWithOrigins();
        valuesWithOrigins.forEach(valueWithOrigin -> {
            String optionArgument = SubstrateOptionsParser.commandArgument(SubstrateOptions.Preserve, valueWithOrigin.value(), true, false);
            if (!valueWithOrigin.origin().commandLineLike()) {
                throw UserError.abort("Using %s is only allowed on command line. The option was used from %s", optionArgument, valueWithOrigin.origin());
            }

            var options = Arrays.stream(valueWithOrigin.value().split(",")).toList();
            for (String option : options) {
                UserError.guarantee(!option.isEmpty(), "Option %s from %s cannot be passed an empty string. The possible options are: %s",
                                optionArgument, valueWithOrigin.origin(), preservePossibleOptions());
                switch (option) {
                    case PRESERVE_ALL -> classLoaderSupport.setPreserveAll(valueWithOrigin);
                    case PRESERVE_NONE -> classLoaderSupport.clearPreserveSelectors();
                    default -> parseIncludeSelector(optionArgument, valueWithOrigin, classLoaderSupport.getPreserveSelectors(), ExtendedOption.parse(option), preservePossibleOptions());
                }
            }
        });
        if (classLoaderSupport.isPreserveMode()) {
            /* Significantly speeds up analysis */
            if (UseConservativeUnsafeAccess.hasBeenSet(optionValues)) {
                UserError.guarantee(UseConservativeUnsafeAccess.getValue(optionValues), "%s can not be used together with %s. Please unset %s.",
                                SubstrateOptionsParser.commandArgument(UseConservativeUnsafeAccess, "-"),
                                SubstrateOptionsParser.commandArgument(Preserve, "<value>"),
                                SubstrateOptionsParser.commandArgument(UseConservativeUnsafeAccess, "-"));
            }
            UseConservativeUnsafeAccess.update(hostedValues, true);
        }

        if (classLoaderSupport.isPreserveAll()) {
            enableAllJDKFeatures(hostedValues);

            /* Allow metadata tracing in preserve all images */
            MetadataTracingSupport.update(hostedValues, true);
        }
    }

    public static void enableAllJDKFeatures(EconomicMap<OptionKey<?>, Object> hostedValues) {
        /* Include all parts of native image that are stripped */
        AddAllCharsets.update(hostedValues, true);
        IncludeAllLocales.update(hostedValues, true);
        AllowJRTFileSystem.update(hostedValues, true);

        EnableURLProtocols.update(hostedValues, "all");
        AdditionalSecurityProviders.update(hostedValues, getSecurityProvidersCSV());
    }

    private static String getSecurityProvidersCSV() {
        StringJoiner joiner = new StringJoiner(",");
        for (Provider provider : Security.getProviders()) {
            Class<? extends Provider> aClass = provider.getClass();
            String typeName = aClass.getTypeName();
            joiner.add(typeName);
        }
        return joiner.toString();
    }

    /**
     * Sorts types such that subclasses precede superclasses and classes of the same class hierarchy
     * depth are sorted alphabetically by name. This sort order avoids complexity related to field
     * registration.
     */
    private static final Comparator<ResolvedJavaType> PRESERVED_CLASSES_COMPARATOR = (t1, t2) -> {
        int t1Depth = JVMCIReflectionUtil.countSuperclasses(t1);
        int t2Depth = JVMCIReflectionUtil.countSuperclasses(t2);
        if (t1Depth == t2Depth) {
            return t1.toClassName().compareTo(t2.toClassName());
        }
        return t2Depth - t1Depth;
    };

    public static void registerPreservedClasses(BigBang bb, GuestTypes guestTypes) {
        Set<String> classesOrPackagesToIgnore = SubstrateOptions.IgnorePreserveForClasses.getValue().valuesAsSet();
        ClassInclusionPolicy classInclusionPolicy = new DefaultAllInclusionPolicy("included by " + SubstrateOptionsParser.commandArgument(Preserve, ""));
        classInclusionPolicy.setBigBang(bb);
        var classesToPreserve = guestTypes.getTypesToPreserve()
                        .filter(classInclusionPolicy::isOriginalTypeIncluded)
                        .filter(t -> !(classesOrPackagesToIgnore.contains(JVMCIReflectionUtil.getPackageName(t)) || classesOrPackagesToIgnore.contains(t.toClassName())))
                        .sorted(PRESERVED_CLASSES_COMPARATOR)
                        .toList();

        var reflection = JVMCIRegistrationSupport.forReflection();
        var always = AccessCondition.unconditional();
        Set<String> preservedClassNames = new HashSet<>();
        classesToPreserve.forEach(type -> {
            preservedClassNames.add(type.toClassName());
            registerPreservedClass(bb, reflection, always, type);
        });

        if (SubstrateOptions.JNI.getValue() && SubstrateOptions.PreserveIncludesJNI.getValue()) {
            var jni = JVMCIRegistrationSupport.forJNI();
            for (Class<?> primitive : new Class<?>[]{boolean.class, byte.class, char.class, short.class, int.class, long.class, float.class, double.class}) {
                var arrayType = GuestAccess.get().lookupType(primitive).getArrayClass();
                jni.register(always, true, arrayType);
                jni.register(always, true, arrayType.getArrayClass());
            }
        }

        bb.getHostVM().registerTypeReachabilityListener((access, type) -> {
            if (type != null && LambdaUtils.isLambdaType(type)) {
                String capturingClass = LambdaUtils.capturingClass(type.toClassName());
                if (!preservedClassNames.contains(capturingClass)) {
                    return;
                }
                registerPreservedClass(bb, reflection, always, type);
                registerPreservedClassHierarchyMetadata(reflection, always, type);
                if (GuestAccess.get().lookupType(Serializable.class).isAssignableFrom(type)) {
                    SerializationFeature.registerPreservedLambda(always, type, capturingClass);
                }
                access.requireAnalysisIteration();
            }
        });

        // Register inherited members only after all subtypes have been registered.
        classesToPreserve.reversed().forEach(type -> registerPreservedClassHierarchyMetadata(reflection, always, type));
        for (String className : guestTypes.getClassNamesToPreserve()) {
            if (!classesOrPackagesToIgnore.contains(className)) {
                reflection.registerClassLookup(always, true, className);
            }
        }
    }

    private static void registerPreservedClass(BigBang bb, JVMCIRegistrationSupport.Reflection reflection, AccessCondition always, ResolvedJavaType type) {
        var array = type.getArrayClass();
        registerType(bb, reflection, type);
        registerType(bb, reflection, array);
        registerType(bb, reflection, array.getArrayClass());

        // GR-62293: proxies from named JDK modules are unsupported.
        if (type.isInterface() && !JVMCIReflectionUtil.getModule(type).isNamed()) {
            ImageSingletons.lookup(ProxyRegistry.class).registerResolvedProxy(always, true, type);
        }
        if (SubstrateOptions.JNI.getValue() && SubstrateOptions.PreserveIncludesJNI.getValue()) {
            var jni = JVMCIRegistrationSupport.forJNI();
            jni.register(always, true, type);
            jni.register(always, true, array);
            jni.register(always, true, array.getArrayClass());
            try {
                for (var method : GuestClassQueries.methods(type, true)) {
                    jni.register(always, true, method);
                }
                for (var constructor : GuestClassQueries.constructors(type, true)) {
                    jni.register(always, true, constructor);
                }
                for (var field : GuestClassQueries.fields(type, true)) {
                    jni.register(always, false, true, field);
                }
            } catch (LinkageError e) {
                // Unlinkable member signatures cannot be registered for JNI.
            }
        }

        // Register unsafe allocation last to avoid build-time initialization errors.
        if (!(type.isArray() || type.isInterface() || type.isPrimitive() || Modifier.isAbstract(type.getModifiers()))) {
            reflection.registerUnsafeAllocation(always, true, type);
        }
        if (BundleContentSubstitutedLocalizationSupport.isBundleSupported(type)) {
            RuntimeResourceSupport.singleton().addResourceBundles(always, true, type.toClassName());
        }
    }

    private static void registerPreservedClassHierarchyMetadata(JVMCIRegistrationSupport.Reflection reflection, AccessCondition always, ResolvedJavaType type) {
        try {
            for (var field : GuestClassQueries.fields(type, false)) {
                reflection.register(always, false, true, field);
            }
            for (var method : GuestClassQueries.methods(type, false)) {
                reflection.register(always, true, method);
            }
        } catch (LinkageError e) {
            // Unlinkable member signatures cannot be registered for reflection.
        }
        SerializationFeature.registerPreservedType(always, type);
    }

    public static void registerType(BigBang bb, RuntimeReflectionSupport reflection, Class<?> c) {
        registerType(bb, (JVMCIRegistrationSupport.Reflection) reflection, GuestAccess.get().lookupType(c));
    }

    private static void registerType(BigBang bb, JVMCIRegistrationSupport.Reflection reflection, ResolvedJavaType type) {
        AccessCondition always = AccessCondition.unconditional();
        reflection.register(always, true, type);
        try {
            for (var field : GuestClassQueries.fields(type, true)) {
                reflection.register(always, false, true, field);
            }
            ResolvedJavaMethod[] declaredMethods = GuestClassQueries.methods(type, true);
            for (var method : declaredMethods) {
                reflection.register(always, true, method);
            }
            if (!SubstrateOptions.PreserveIncludesJNI.getValue() && RuntimeClassLoading.isSupported()) {
                for (var method : declaredMethods) {
                    if (hasCallerSensitiveAdapter(method)) {
                        // Reflection only preserves the adapter as an entry point.
                        bb.addRootMethod(bb.getUniverse().lookup(method), false, "Preserved CallerSensitive method for which an adapter exists with Crema enabled and -PreserveIncludesJNI");
                    }
                }
            }
            for (var constructor : GuestClassQueries.constructors(type, true)) {
                reflection.register(always, true, constructor);
            }
        } catch (LinkageError e) {
            // Unlinkable member signatures cannot be registered for reflection.
        }
    }
}
