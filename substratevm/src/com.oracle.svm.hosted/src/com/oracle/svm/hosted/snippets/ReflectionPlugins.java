/*
 * Copyright (c) 2018, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.snippets;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.core.MissingRegistrationUtils;
import com.oracle.svm.core.ParsingReason;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.hub.PredefinedClassesSupport;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.StackTraceUtils;
import com.oracle.svm.hosted.ExceptionSynthesizer;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.NativeImageGenerator;
import com.oracle.svm.hosted.NativeImageSystemClassLoader;
import com.oracle.svm.hosted.ReachabilityCallbackNode;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.dynamicaccessinference.DynamicAccessInferenceLog;
import com.oracle.svm.hosted.dynamicaccessinference.StrictDynamicAccessInferenceFeature;
import com.oracle.svm.hosted.phases.GuestFoldInvocationPlugin;
import com.oracle.svm.hosted.substitute.AnnotationSubstitutionProcessor;
import com.oracle.svm.hosted.substitute.SubstitutionReflectivityFilter;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.ClassInitializationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.Receiver;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInlineOnlyInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin.RequiredInvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins.Registration;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Performs constant folding of methods that perform reflection lookups when all arguments are
 * compile-time constants, e.g., for {@link Method}, {@link MethodHandle}, or {@code VarHandle}
 * instances. This avoids manual registration of these elements using a reflection configuration
 * file.
 *
 * One important assumption made in this class is that the return types of all folded methods do not
 * have object identity, i.e., it is allowed to return a cached object instead of creating a new
 * object at every invocation. While the types {@link #ALLOWED_CONSTANT_CLASSES we allow} are not
 * explicitly specified in the JDK to have no object identity, there are enough caches also in the
 * JDK so that any code that would rely on object identity is error-prone on any JVM.
 */
public final class ReflectionPlugins {
    static class Options {
        @Option(help = "Enable trace logging for reflection plugins.")//
        static final HostedOptionKey<Boolean> ReflectionPluginTracing = new HostedOptionKey<>(false);
    }

    private final ImageClassLoader imageClassLoader;
    private final AnnotationSubstitutionProcessor annotationSubstitutions;
    private final ClassInitializationPlugin classInitializationPlugin;
    private final AnalysisUniverse aUniverse;
    private final ParsingReason reason;
    private final ClassInitializationSupport classInitializationSupport;
    private final DynamicAccessInferenceLog inferenceLog;
    private final SubstitutionReflectivityFilter reflectivityFilter;

    private ReflectionPlugins(ImageClassLoader imageClassLoader, AnnotationSubstitutionProcessor annotationSubstitutions,
                    ClassInitializationPlugin classInitializationPlugin, AnalysisUniverse aUniverse, ParsingReason reason) {
        this.imageClassLoader = imageClassLoader;
        this.annotationSubstitutions = annotationSubstitutions;
        this.classInitializationPlugin = classInitializationPlugin;
        this.aUniverse = aUniverse;
        this.reason = reason;

        this.classInitializationSupport = ClassInitializationSupport.singleton();

        this.inferenceLog = DynamicAccessInferenceLog.singletonOrNull();

        this.reflectivityFilter = SubstitutionReflectivityFilter.singleton();
    }

    public static void registerInvocationPlugins(ImageClassLoader imageClassLoader, AnnotationSubstitutionProcessor annotationSubstitutions,
                    ClassInitializationPlugin classInitializationPlugin, InvocationPlugins plugins, AnalysisUniverse aUniverse, ParsingReason reason) {
        ReflectionPlugins rp = new ReflectionPlugins(imageClassLoader, annotationSubstitutions, classInitializationPlugin, aUniverse, reason);
        rp.registerMethodHandlesPlugins(plugins);
        rp.registerClassPlugins(plugins);
    }

    /**
     * Guards plugin registrations that should be active *only* when the inference strategy for
     * dynamic access invocations is non-strict, i.e., the success of plugin applications may depend
     * on graph optimizations that can uncover more optimization potential. Since the non-strict
     * inference can lead to unstable results, i.e., a change in optimization level may lead to less
     * statically folded dynamic access invocations and subsequently to missing registration errors,
     * the intention is to transition all the reflection plugins to a strict invocation inference.
     * In the meantime, we only enforce the strict inference for the subset of the plugins that can
     * be handled by {@link StrictDynamicAccessInferenceFeature}.
     *
     * @return {@code true} if the inference should be unrestricted.
     */
    private boolean nonStrictDynamicAccessInference() {
        return !(StrictDynamicAccessInferenceFeature.isEnforced() && reason == ParsingReason.PointsToAnalysis);
    }

    private static final Object[] EMPTY_ARGUMENTS = {};

    private static final Class<?> VAR_FORM_CLASS = ReflectionUtil.lookupClass(false, "java.lang.invoke.VarForm");
    private static final Class<?> MEMBER_NAME_CLASS = ReflectionUtil.lookupClass(false, "java.lang.invoke.MemberName");

    /**
     * Classes that are allowed to be constant folded for Object parameters. We must be careful and
     * return only objects of classes that are "immutable enough", i.e., cannot change their
     * meaning. Otherwise, the object could be modified between the intrinsification at image build
     * time and the actual method invocation at run time.
     *
     * Note that many of the classes are not completely immutable because they have lazily
     * initialized caches, or the "accessible" flag of reflection objects. That is OK, because these
     * mutable fields do not affect the outcome of any of the methods that we register for constant
     * folding.
     *
     * Adding an array type of a Java collection class to this list is always wrong, because those
     * are never immutable.
     */
    private static final Set<Class<?>> ALLOWED_CONSTANT_CLASSES = Set.of(
                    Class.class, String.class, ClassLoader.class,
                    Method.class, Constructor.class, Field.class,
                    MethodHandle.class, MethodHandles.Lookup.class, MethodType.class,
                    VarHandle.class, VAR_FORM_CLASS, MEMBER_NAME_CLASS,
                    ByteOrder.class);

    private void registerMethodHandlesPlugins(InvocationPlugins plugins) {
        for (Class<?> clazz : List.of(Boolean.class, Byte.class, Short.class, Character.class, Integer.class, Long.class, Float.class, Double.class)) {
            registerFoldInvocationPlugins(plugins, false, clazz, "toString", "toBinaryString", "toOctalString", "toHexString");
        }
        registerFoldInvocationPlugins(plugins, false, String.class, "valueOf");

        registerFoldInvocationPlugins(plugins, false, MethodHandles.class,
                        "publicLookup", "privateLookupIn",
                        "arrayConstructor", "arrayLength", "arrayElementGetter", "arrayElementSetter", "arrayElementVarHandle",
                        "byteArrayViewVarHandle", "byteBufferViewVarHandle");

        registerFoldInvocationPlugins(plugins, false, MethodHandles.Lookup.class,
                        "in", "accessClass",
                        "unreflect", "unreflectSpecial", "unreflectConstructor",
                        "unreflectGetter", "unreflectSetter");

        if (nonStrictDynamicAccessInference()) {
            registerFoldInvocationPlugins(plugins, true, MethodHandles.Lookup.class,
                            "findStatic", "findVirtual", "findConstructor", "findClass", "findSpecial",
                            "findGetter", "findSetter", "findVarHandle", "findStaticGetter", "findStaticSetter");
        }

        registerFoldInvocationPlugins(plugins, false, MethodType.class,
                        "methodType", "genericMethodType",
                        "changeParameterType", "insertParameterTypes", "appendParameterTypes", "replaceParameterTypes", "dropParameterTypes",
                        "changeReturnType", "erase", "generic", "wrap", "unwrap",
                        "parameterType", "parameterCount", "returnType", "lastParameterType");

        registerFoldInvocationPlugins(plugins, false, MethodHandle.class, "asType");

        registerFoldInvocationPlugins(plugins, false, VAR_FORM_CLASS, "resolveMemberName");

        registerConditionalFoldInvocationPlugins(plugins);

        Registration mh = new Registration(plugins, MethodHandles.class);
        mh.register(new RequiredInlineOnlyInvocationPlugin("lookup") {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                return processMethodHandlesLookup(b, targetMethod);
            }
        });

        Registration dmh = new Registration(plugins, "java.lang.invoke.MemberName");
        dmh.register(new RequiredInvocationPlugin("getDeclaringClass", Receiver.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                JavaConstant constReceiver = receiver.get(false).asJavaConstant();
                if (constReceiver == null || constReceiver.isNull()) {
                    return false;
                }
                /*
                 * The clazz field of MemberName qualifies as stable except when an object is cloned
                 * and the new object's field is nulled. We should not observe it in that state.
                 */
                ResolvedJavaField clazzField = findField(targetMethod.getDeclaringClass(), "clazz");
                JavaConstant clazz = b.getConstantReflection().readFieldValue(clazzField, constReceiver);
                if (clazz == null || clazz.isNull()) {
                    return false;
                }
                b.push(JavaKind.Object, ConstantNode.forConstant(clazz, b.getMetaAccess(), b.getGraph()));
                return true;
            }
        });
    }

    private static ResolvedJavaField findField(ResolvedJavaType type, String name) {
        for (ResolvedJavaField field : type.getInstanceFields(false)) {
            if (field.getName().equals(name)) {
                return field;
            }
        }
        throw GraalError.shouldNotReachHere("Required field " + name + " not found in " + type); // ExcludeFromJacocoGeneratedReport
    }

    /**
     * For some methods check if folding an invocation using reflection, i.e., by executing the
     * target method and capturing the result, has undesired side effects, such as triggering
     * initialization of classes that should be initialized at run time. This is based on knowledge
     * about the reflection API methods implementation.
     */
    private void registerConditionalFoldInvocationPlugins(InvocationPlugins plugins) {
        if (nonStrictDynamicAccessInference()) {
            Method methodHandlesLookupFindStaticVarHandle = ReflectionUtil.lookupMethod(MethodHandles.Lookup.class, "findStaticVarHandle", Class.class, String.class, Class.class);
            registerFoldInvocationPlugin(plugins, methodHandlesLookupFindStaticVarHandle, (args) -> {
                /* VarHandles.makeFieldHandle() triggers init of receiver class (JDK-8291065). */
                GuestAccess guest = GuestAccess.get();
                ResolvedJavaType type = guest.getProviders().getConstantReflection().asJavaType(args[0]);
                if (type != null && !classInitializationSupport.maybeInitializeAtBuildTime(type)) {
                    /* Skip the folding and register the field for run time reflection. */
                    if (reason.duringAnalysis() && !args[1].isNull()) {
                        ResolvedJavaField field = JVMCIReflectionUtil.getUniqueDeclaredField(true, type, guest.asHostString(args[1]));
                        if (field != null) {
                            JVMCIRuntimeReflection.register(field);
                        }
                    }
                    return false;
                }
                return true;
            }, true);
        }

        Method methodHandlesLookupUnreflectVarHandle = ReflectionUtil.lookupMethod(MethodHandles.Lookup.class, "unreflectVarHandle", Field.class);
        registerFoldInvocationPlugin(plugins, methodHandlesLookupUnreflectVarHandle, (args) -> {
            /*
             * VarHandles.makeFieldHandle() triggers init of static field's declaring class
             * (JDK-8291065).
             */
            ResolvedJavaField field = args[0].isNull() ? null : GuestAccess.get().asResolvedJavaField(args[0]);
            if (field != null && field.isStatic() && !classInitializationSupport.maybeInitializeAtBuildTime(field.getDeclaringClass())) {
                /* Skip the folding and register the field for run time reflection. */
                if (reason.duringAnalysis()) {
                    JVMCIRuntimeReflection.register(field);
                }
                return false;
            }
            return true;
        }, false);
    }

    private void registerClassPlugins(InvocationPlugins plugins) {
        if (nonStrictDynamicAccessInference()) {
            registerFoldInvocationPlugins(plugins, true, Class.class,
                            "getField", "getMethod", "getConstructor",
                            "getDeclaredField", "getDeclaredMethod", "getDeclaredConstructor");
        }

        /*
         * The class sun.nio.ch.Reflect contains various reflection lookup methods that then pass
         * parameters through to the actual methods in java.lang.Class. But they do additional
         * things like calling setAccessible(true), so method inlining before analysis cannot
         * constant-fold them automatically. So we register them manually here for folding too.
         */
        registerFoldInvocationPlugins(plugins, false, ReflectionUtil.lookupClass(false, "sun.nio.ch.Reflect"),
                        "lookupConstructor", "lookupMethod", "lookupField");

        if (nonStrictDynamicAccessInference() && MissingRegistrationUtils.throwMissingRegistrationErrors() && reason.duringAnalysis() && reason != ParsingReason.JITCompilation) {
            registerBulkInvocationPlugin(plugins, "getClasses", JVMCIRuntimeReflection::registerAllClasses);
            registerBulkInvocationPlugin(plugins, "getDeclaredClasses", JVMCIRuntimeReflection::registerAllDeclaredClasses);
            registerBulkInvocationPlugin(plugins, "getConstructors", JVMCIRuntimeReflection::registerAllConstructors);
            registerBulkInvocationPlugin(plugins, "getDeclaredConstructors", JVMCIRuntimeReflection::registerAllDeclaredConstructors);
            registerBulkInvocationPlugin(plugins, "getFields", JVMCIRuntimeReflection::registerAllFields);
            registerBulkInvocationPlugin(plugins, "getDeclaredFields", JVMCIRuntimeReflection::registerAllDeclaredFields);
            registerBulkInvocationPlugin(plugins, "getMethods", JVMCIRuntimeReflection::registerAllMethods);
            registerBulkInvocationPlugin(plugins, "getDeclaredMethods", JVMCIRuntimeReflection::registerAllDeclaredMethods);
            registerBulkInvocationPlugin(plugins, "getNestMembers", JVMCIRuntimeReflection::registerAllNestMembers);
            registerBulkInvocationPlugin(plugins, "getPermittedSubclasses", JVMCIRuntimeReflection::registerAllPermittedSubclasses);
            registerBulkInvocationPlugin(plugins, "getRecordComponents", JVMCIRuntimeReflection::registerAllRecordComponents);
            registerBulkInvocationPlugin(plugins, "getSigners", JVMCIRuntimeReflection::registerAllSigners);
        }

        Registration r = new Registration(plugins, Class.class);
        if (nonStrictDynamicAccessInference()) {
            r.register(new RequiredInlineOnlyInvocationPlugin("forName", String.class) {
                @Override
                public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver, ValueNode nameNode) {
                    JavaConstant loader = ClassRegistries.respectClassLoader() ? JVMCIReflectionUtil.getClassLoader(b.getMethod().getDeclaringClass()) : null;
                    return processClassForName(b, targetMethod, nameNode, ConstantNode.forBoolean(true), loader, nameNode);
                }
            });
            r.register(new RequiredInlineOnlyInvocationPlugin("forName", String.class, boolean.class, ClassLoader.class) {
                @Override
                public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver, ValueNode nameNode, ValueNode initializeNode, ValueNode classLoaderNode) {
                    JavaConstant loader = null;
                    if (ClassRegistries.respectClassLoader()) {
                        if (!classLoaderNode.isJavaConstant()) {
                            return false;
                        }
                        loader = GuestFoldInvocationPlugin.asGuestConstant(b.getConstantReflection(), classLoaderNode.asJavaConstant());
                        if (loader == null) {
                            return false;
                        }
                    }
                    return processClassForName(b, targetMethod, nameNode, initializeNode, loader, nameNode, initializeNode, classLoaderNode);
                }
            });
        }
        r.register(new RequiredInlineOnlyInvocationPlugin("getClassLoader", Receiver.class) {
            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                return processClassGetClassLoader(b, targetMethod, receiver);
            }
        });
    }

    private static final Constructor<MethodHandles.Lookup> LOOKUP_CONSTRUCTOR = ReflectionUtil.lookupConstructor(MethodHandles.Lookup.class, Class.class);

    /**
     * We cannot invoke MethodHandles.lookup() directly via reflection because it is a
     * caller-sensitive method, i.e., it uses Reflection.getCallerClass(), and we need to use the
     * caller class based on our {@link GraphBuilderContext#getMethod parsing context}. So we
     * simulate what it is doing: allocating a new Lookup instance and passing the caller class as
     * the constructor parameter.
     */
    private boolean processMethodHandlesLookup(GraphBuilderContext b, ResolvedJavaMethod targetMethod) {
        if (StackTraceUtils.ignoredBySecurityStackWalk(b.getMetaAccess(), b.getMetaAccessExtensionProvider(), b.getMethod())) {
            /*
             * If our immediate caller (which is the only method available at the time the
             * invocation plugin is running) is not the method returned by
             * Reflection.getCallerClass(), we cannot intrinsify.
             */
            return false;
        }
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType caller = OriginalClassProvider.getOriginalType(b.getMethod().getDeclaringClass());
        JavaConstant callerClass = guest.getProviders().getConstantReflection().asJavaClass(caller);
        JavaConstant lookup;
        try {
            lookup = guest.invoke(guest.lookupMethod(LOOKUP_CONSTRUCTOR), null, callerClass);
        } catch (InvocationException ex) {
            /* Let the original invocation report the exception at run time. */
            return false;
        }
        b.addPush(JavaKind.Object, ConstantNode.forConstant(getIntrinsicConstant(lookup), b.getMetaAccess()));
        traceConstant(b, targetMethod, null, EMPTY_ARGUMENTS, lookup, false);
        return true;
    }

    /**
     * A null loader reference requests the application loader. A guest null constant requests the
     * bootstrap loader. Resolve without initialization so the graph retains the initialization
     * check at the call site.
     */
    private TypeResult<ResolvedJavaType> findClass(String className, JavaConstant loader) {
        if (loader == null) {
            return imageClassLoader.guestTypes.findType(className, false);
        }
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            ClassLoader hostLoader = guest.asHostObject(ClassLoader.class, loader);
            if (hostLoader == NativeImageSystemClassLoader.singleton().defaultSystemClassLoader) {
                hostLoader = imageClassLoader.getClassLoader();
            }
            TypeResult<Class<?>> result = ImageClassLoader.findClass(className, false, hostLoader);
            return result.isPresent() ? TypeResult.forType(className, guest.lookupType(result.get())) : TypeResult.forException(className, result.getException());
        }
        try {
            JavaConstant mirror = guest.invokeStatic(guest.elements.java_lang_Class_forName, guest.asGuestString(className), JavaConstant.FALSE, loader);
            return TypeResult.forType(className, guest.getProviders().getConstantReflection().asJavaType(mirror));
        } catch (InvocationException ex) {
            JavaConstant failure = ex.getExceptionObject();
            if (failure != null && guest.lookupType(ClassNotFoundException.class).isInstance(failure)) {
                String message = guest.asHostString(guest.invoke(guest.elements.java_lang_Throwable_getMessage, failure));
                return TypeResult.forException(className, new ClassNotFoundException(message));
            }
            /* Keep the original invocation when the guest loader throws a different error. */
            return null;
        }
    }

    private boolean processClassForName(GraphBuilderContext b, ResolvedJavaMethod targetMethod, ValueNode nameNode, ValueNode initializeNode, JavaConstant loader, ValueNode... invokeArguments) {
        JavaConstant name = foldArgument(b, nameNode, JavaKind.Object);
        if (name == null || name.isNull() || !initializeNode.isJavaConstant()) {
            return false;
        }
        String className = GuestAccess.get().asHostString(name);
        boolean initialize = initializeNode.asJavaConstant().asInt() != 0;

        Object[] arguments = invokeArguments.length == 1
                        ? new Object[]{className}
                        : new Object[]{className, initialize, ClassRegistries.respectClassLoader() ? loader : DynamicAccessInferenceLog.ignoreArgument()};

        TypeResult<ResolvedJavaType> typeResult = findClass(className, loader);
        if (typeResult == null) {
            return false;
        }
        if (!typeResult.isPresent()) {
            if (RuntimeClassLoading.isSupported()) {
                return false;
            } else if (ImageLayerBuildingSupport.buildingSharedLayer()) {
                /*
                 * A later layer can provide the class. Keep the invoke and register its name so
                 * an absent class still throws ClassNotFoundException with exact metadata.
                 */
                if (reason == ParsingReason.PointsToAnalysis) {
                    b.add(ReachabilityCallbackNode.create(() -> RuntimeReflection.registerClassLookup(className), reason));
                    if (inferenceLog != null) {
                        inferenceLog.logRegistration(b, reason, targetMethod, null, arguments);
                    }
                    var callTarget = b.add(new MethodCallTargetNode(b.getInvokeKind(), targetMethod, invokeArguments, b.getInvokeReturnStamp(b.getAssumptions()), null));
                    b.handleReplacedInvoke(callTarget, JavaKind.Object);
                    return true;
                }
                return false;
            }
            Throwable e = typeResult.getException();
            return throwException(b, targetMethod, null, arguments, e.getClass(), e.getMessage(), true);
        }
        ResolvedJavaType type = typeResult.get();
        if (PredefinedClassesSupport.isPredefined(type) || (reason != ParsingReason.AutomaticUnsafeTransformation && reflectivityFilter.shouldExclude(type))) {
            return false;
        }

        ResolvedJavaType graphType = b.getMetaAccess() instanceof UniverseMetaAccess meta ? meta.getUniverse().lookup(type) : type;
        JavaConstant result = b.getConstantReflection().asJavaClass(graphType);
        b.addPush(JavaKind.Object, ConstantNode.forConstant(result, b.getMetaAccess()));
        traceConstant(b, targetMethod, null, arguments, result, true);
        if (initialize) {
            classInitializationPlugin.apply(b, graphType, () -> null);
        }
        return true;
    }

    /**
     * For {@link PredefinedClassesSupport predefined classes}, the class loader is not known yet at
     * image build time. So we must not constant fold Class.getClassLoader for such classes. But for
     * "normal" classes, it is important to fold it because it unlocks further constant folding of,
     * e.g., Class.forName calls.
     */
    private boolean processClassGetClassLoader(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
        ValueNode object = receiver.get(false);
        if (!object.isJavaConstant()) {
            return false;
        }
        ResolvedJavaType type = b.getConstantReflection().asJavaType(object.asJavaConstant());
        if (type == null || PredefinedClassesSupport.isPredefined(type)) {
            return false;
        }
        JavaConstant loader;
        if (reason == ParsingReason.AutomaticUnsafeTransformation) {
            /* No hubs are available yet. These graphs are used only before analysis. */
            loader = JVMCIReflectionUtil.getClassLoader(type);
        } else {
            /* The loader reported by a DynamicHub can differ from the original class loader. */
            GuestAccess guest = GuestAccess.get();
            JavaConstant hub = ((SVMHost) aUniverse.hostVM()).dynamicHubConstant(type);
            loader = guest.invoke(guest.lookupMethod(DynamicHubUtils.guestType(), "getClassLoader"), hub);
        }
        JavaConstant result = loader.isNull() ? loader : getIntrinsicConstant(loader);
        b.addPush(JavaKind.Object, ConstantNode.forConstant(result, b.getMetaAccess()));
        traceConstant(b, targetMethod, type, EMPTY_ARGUMENTS, result, false);
        return true;
    }

    /**
     * Helper to register all declared methods by name only, to avoid listing all the complete
     * parameter types. It also simplifies handling of different JDK versions, because methods not
     * yet available in JDK 8 (like VarHandle methods) are silently ignored.
     */
    private void registerFoldInvocationPlugins(InvocationPlugins plugins, boolean subjectToStrictDynamicAccessInference, Class<?> declaringClass, String... methodNames) {
        EconomicSet<String> methodNamesSet = EconomicSet.create(Arrays.asList(methodNames));
        ModuleSupport.accessModuleByClass(ModuleSupport.Access.OPEN, ReflectionPlugins.class, declaringClass);
        for (Method method : declaringClass.getDeclaredMethods()) {
            if (methodNamesSet.contains(method.getName()) && !method.isSynthetic()) {
                registerFoldInvocationPlugin(plugins, method, subjectToStrictDynamicAccessInference);
            }
        }
    }

    private static final Predicate<JavaConstant[]> alwaysAllowConstantFolding = _ -> true;

    private void registerFoldInvocationPlugin(InvocationPlugins plugins, Method reflectionMethod, boolean subjectToStrictDynamicAccessInference) {
        registerFoldInvocationPlugin(plugins, reflectionMethod, alwaysAllowConstantFolding, subjectToStrictDynamicAccessInference);
    }

    private void registerFoldInvocationPlugin(InvocationPlugins plugins, Method reflectionMethod, Predicate<JavaConstant[]> allowConstantFolding, boolean subjectToStrictDynamicAccessInference) {
        if (reason == ParsingReason.AutomaticUnsafeTransformation && NativeImageGenerator.BuilderFeature.enabled()) {
            // The executable enumerates the same JDK signatures to install these plugins. The
            // actual calls use guest JVMCI, so only reflection queries are needed in the builder.
            RuntimeReflection.registerAsQueried(reflectionMethod);
        }
        if (!isAllowedReturnType(reflectionMethod.getReturnType())) {
            throw VMError.shouldNotReachHere("Return type of method " + reflectionMethod + " is not on the allow-list for types that are immutable");
        }

        List<Class<?>> parameterTypes = new ArrayList<>();
        if (!Modifier.isStatic(reflectionMethod.getModifiers())) {
            parameterTypes.add(Receiver.class);
        }
        parameterTypes.addAll(Arrays.asList(reflectionMethod.getParameterTypes()));

        plugins.register(reflectionMethod.getDeclaringClass(), new RequiredInvocationPlugin(reflectionMethod.getName(), parameterTypes.toArray(new Class<?>[0])) {
            @Override
            public boolean defaultHandler(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver, ValueNode... args) {
                return foldInvocationUsingReflection(b, targetMethod, reflectionMethod, receiver, args, allowConstantFolding, subjectToStrictDynamicAccessInference);
            }
        });
    }

    private static boolean isAllowedReturnType(Class<?> returnType) {
        return ALLOWED_CONSTANT_CLASSES.contains(returnType) || returnType.isPrimitive();
    }

    private boolean foldInvocationUsingReflection(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Method reflectionMethod, Receiver receiver, ValueNode[] args,
                    Predicate<JavaConstant[]> allowConstantFolding, boolean subjectToStrictDynamicAccessInference) {
        assert b.getMetaAccess().lookupJavaMethod(reflectionMethod).equals(targetMethod) : "Fold method mismatch: " + reflectionMethod + " != " + targetMethod;

        GuestAccess guest = GuestAccess.get();
        /* receiver.get(true) would modify the graph even if we decline to fold. */
        JavaConstant receiverValue = null;
        if (!targetMethod.isStatic()) {
            receiverValue = foldArgument(b, receiver.get(false), JavaKind.Object);
            if (receiverValue == null || receiverValue.isNull()) {
                return false;
            }
        }

        JavaConstant[] argValues = new JavaConstant[args.length];
        for (int i = 0; i < args.length; i++) {
            argValues[i] = foldArgument(b, args[i], targetMethod.getSignature().getParameterKind(i));
            if (argValues[i] == null) {
                return false;
            }
        }
        if (!allowConstantFolding.test(argValues)) {
            return false;
        }

        JavaConstant result;
        try {
            result = guest.invoke(guest.lookupMethod(reflectionMethod), receiverValue, argValues);
        } catch (InvocationException ex) {
            JavaConstant exception = ex.getExceptionObject();
            if (exception == null) {
                throw ex;
            }
            Class<? extends Throwable> exceptionClass = ExceptionSynthesizer.exceptionClass(guest.getProviders().getMetaAccess().lookupJavaType(exception));
            if (exceptionClass == null) {
                return false;
            }
            String message = guest.asHostString(guest.invoke(guest.elements.java_lang_Throwable_getMessage, exception));
            return throwException(b, targetMethod, receiverValue, argValues, exceptionClass, message, subjectToStrictDynamicAccessInference);
        }

        JavaKind returnKind = targetMethod.getSignature().getReturnKind();
        if (returnKind == JavaKind.Void) {
            traceConstant(b, targetMethod, receiverValue, argValues, JavaKind.Void, subjectToStrictDynamicAccessInference);
            return true;
        }

        if (returnKind.isObject()) {
            if (result.isNull() || excludedResult(result)) {
                return false;
            }
            result = getIntrinsicConstant(result);
        }
        b.addPush(returnKind, ConstantNode.forConstant(result, b.getMetaAccess()));
        traceConstant(b, targetMethod, receiverValue, argValues, result, subjectToStrictDynamicAccessInference);
        return true;
    }

    /** Read an immutable argument in the VM that will execute the reflective lookup. */
    private JavaConstant foldArgument(GraphBuilderContext b, ValueNode arg, JavaKind kind) {
        GuestAccess guest = GuestAccess.get();
        if (!arg.isJavaConstant()) {
            ResolvedJavaType[] types = SubstrateGraphBuilderPlugins.extractClassTypes(b, annotationSubstitutions, arg, true);
            if (types == null) {
                return null;
            }
            JavaConstant[] classes = new JavaConstant[types.length];
            for (int i = 0; i < types.length; i++) {
                classes[i] = types[i] == null ? JavaConstant.NULL_POINTER : guest.getProviders().getConstantReflection().asJavaClass(types[i]);
            }
            return guest.asArrayConstant(guest.elements.java_lang_Class, classes);
        }
        JavaConstant constant = arg.asJavaConstant();
        if (kind.isPrimitive()) {
            /* The graph uses the JVM stack kind even for narrow primitive arguments. */
            return switch (kind) {
                case Boolean -> JavaConstant.forBoolean(constant.asInt() != 0);
                case Byte -> JavaConstant.forByte((byte) constant.asInt());
                case Short -> JavaConstant.forShort((short) constant.asInt());
                case Char -> JavaConstant.forChar((char) constant.asInt());
                default -> constant;
            };
        }
        if (constant.isNull()) {
            return constant;
        }
        JavaConstant value = GuestFoldInvocationPlugin.asGuestConstant(b.getConstantReflection(), constant);
        if (value != null) {
            ResolvedJavaType valueType = guest.getProviders().getMetaAccess().lookupJavaType(value);
            for (Class<?> allowed : ALLOWED_CONSTANT_CLASSES) {
                if (guest.lookupType(allowed).isAssignableFrom(valueType)) {
                    return value;
                }
            }
        }
        return null;
    }

    private boolean excludedResult(JavaConstant result) {
        if (reason == ParsingReason.AutomaticUnsafeTransformation) {
            return false;
        }
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(result);
        if (type.equals(guest.elements.java_lang_Class)) {
            return reflectivityFilter.shouldExclude(guest.getProviders().getConstantReflection().asJavaType(result));
        }
        if (type.equals(guest.elements.java_lang_reflect_Field)) {
            return reflectivityFilter.shouldExclude(guest.asResolvedJavaField(result));
        }
        if (guest.elements.java_lang_reflect_Executable.isAssignableFrom(type)) {
            return reflectivityFilter.shouldExclude(guest.asResolvedJavaMethod(result));
        }
        return false;
    }

    private void registerBulkInvocationPlugin(InvocationPlugins plugins, String methodName, Consumer<ResolvedJavaType> registrationCallback) {
        plugins.register(Class.class, new RequiredInvocationPlugin(methodName, new Class<?>[]{Receiver.class}) {
            @Override
            public boolean isDecorator() {
                return true;
            }

            @Override
            public boolean apply(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Receiver receiver) {
                VMError.guarantee(!targetMethod.isStatic(), "Bulk reflection queries are not static");
                return registerConstantBulkReflectionQuery(b, receiver, registrationCallback);
            }
        });
    }

    private boolean registerConstantBulkReflectionQuery(GraphBuilderContext b, Receiver receiver, Consumer<ResolvedJavaType> registrationCallback) {
        /* Avoid adding a null check to the graph when declining the plugin. */
        ValueNode object = receiver.get(false);
        if (!object.isJavaConstant()) {
            return false;
        }
        ResolvedJavaType type = b.getConstantReflection().asJavaType(object.asJavaConstant());
        if (type == null) {
            return false;
        }
        ResolvedJavaType original = OriginalClassProvider.getOriginalType(type);
        if (original == null) {
            return false;
        }
        b.add(ReachabilityCallbackNode.create(() -> {
            try {
                registrationCallback.accept(original);
            } catch (LinkageError e) {
                // The call should be registered manually.
            }
        }, reason));
        return true;
    }

    private JavaConstant getIntrinsicConstant(JavaConstant constant) {
        if (reason == ParsingReason.AutomaticUnsafeTransformation) {
            return constant;
        }
        JavaConstant replacedConstant = aUniverse.replaceConstantWithAllReplacers(constant);
        if (replacedConstant instanceof ImageHeapConstant) {
            return replacedConstant;
        }
        // Make sure the result is always an ImageHeapConstant
        return aUniverse.getHeapScanner().createImageHeapConstant(replacedConstant, OtherReason.UNKNOWN);
    }

    private boolean throwException(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Object receiver, Object[] arguments, Class<? extends Throwable> exceptionClass, String originalMessage,
                    boolean subjectToStrictDynamicAccessInference) {
        /* Get the exception throwing method that has a message parameter. */
        Method exceptionMethod = ExceptionSynthesizer.throwExceptionMethodOrNull(exceptionClass, String.class);
        if (exceptionMethod == null) {
            return false;
        }
        if (reason != ParsingReason.AutomaticUnsafeTransformation && reflectivityFilter.shouldExclude(GuestAccess.get().lookupMethod(exceptionMethod))) {
            return false;
        }

        /*
         * Because tracing can add a ReachabilityRegistrationNode to the graph, it has to happen
         * before exception synthesis.
         */
        traceException(b, targetMethod, receiver, arguments, exceptionClass, subjectToStrictDynamicAccessInference);

        String message = originalMessage + ". This exception was synthesized during native image building from a call to " + targetMethod.format("%H.%n(%p)") +
                        " with constant arguments.";
        ExceptionSynthesizer.throwException(b, exceptionMethod, message);
        return true;
    }

    /**
     * Log successful constant folding of an invocation.
     *
     * @param subjectToStrictDynamicAccessInference if {@code true} log successful folding
     *            information via {@link DynamicAccessInferenceLog} for {@code targetMethod}
     *            invocations that are also handled by {@link StrictDynamicAccessInferenceFeature}.
     *            In that case the reflection plugin registration is also guarded by
     *            {@link ReflectionPlugins#nonStrictDynamicAccessInference()}. In other words: this
     *            produces a report with all dynamic invocations that would be handled by
     *            {@link StrictDynamicAccessInferenceFeature} if it was enabled. Additionally, it
     *            avoids logging and warning for non-strict folding of invocations which are not
     *            reflective, such as {@link Integer#toString()}.
     */
    private void traceConstant(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Object receiver, Object[] arguments, Object value, boolean subjectToStrictDynamicAccessInference) {
        if (subjectToStrictDynamicAccessInference && inferenceLog != null) {
            inferenceLog.logFolding(b, reason, targetMethod, receiver, arguments, value);
        }
        if (Options.ReflectionPluginTracing.getValue()) {
            String receiverAndArguments = buildReceiverAndArgumentsString(receiver, arguments);
            System.out.printf("Call to %s reached in %s with %s was reduced to the constant %s%n",
                            targetMethod.format("%H.%n(%p)"), b.getMethod().format("%H.%n(%p)"), receiverAndArguments, value);
        }
    }

    /**
     * Log constant folding of an invocation which was inferred to throw an exception at run-time.
     */
    private void traceException(GraphBuilderContext b, ResolvedJavaMethod targetMethod, Object receiver, Object[] arguments, Class<? extends Throwable> exceptionClass,
                    boolean subjectToStrictDynamicAccessInference) {
        if (subjectToStrictDynamicAccessInference && inferenceLog != null) {
            inferenceLog.logException(b, reason, targetMethod, receiver, arguments, exceptionClass);
        }
        if (Options.ReflectionPluginTracing.getValue()) {
            String receiverAndArguments = buildReceiverAndArgumentsString(receiver, arguments);
            System.out.printf("Call to %s reached in %s with %s was reduced to a \"throw new %s(...)\"%n",
                            targetMethod.format("%H.%n(%p)"), b.getMethod().format("%H.%n(%p)"), receiverAndArguments, exceptionClass.getName());
        }
    }

    private static String buildReceiverAndArgumentsString(Object receiver, Object[] arguments) {
        String argumentListString = Stream.of(arguments)
                        .map(arg -> arg instanceof Object[] array ? Arrays.toString(array) : Objects.toString(arg))
                        .collect(Collectors.joining(", "));
        return receiver != null
                        ? String.format("receiver \"%s\" and arguments (%s)", receiver, argumentListString)
                        : String.format("arguments (%s)", argumentListString);
    }
}
