/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2020, 2020, Alibaba Group Holding Limited. All rights reserved.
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
package com.oracle.svm.hosted.reflect.serialize;

import static com.oracle.svm.hosted.lambda.LambdaParser.createMethodGraph;
import static com.oracle.svm.hosted.lambda.LambdaParser.getLambdaClassFromConstantNode;
import static org.graalvm.nativeimage.dynamicaccess.AccessCondition.unconditional;

import java.io.Externalizable;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.ObjectStreamField;
import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;
import org.graalvm.nativeimage.impl.RuntimeSerializationSupport;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.configure.ConfigurationFile;
import com.oracle.svm.configure.ConfigurationParserOption;
import com.oracle.svm.configure.SerializationConfigurationParser;
import com.oracle.svm.configure.config.conditional.AccessConditionResolver;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.configure.ConfigurationFiles;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.hub.PredefinedClassesSupport;
import com.oracle.svm.guest.staging.reflect.SubstrateConstructorAccessor;
import com.oracle.svm.guest.staging.reflect.serialize.SerializationRegistry;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.reflect.target.ReflectionSubstitutionSupport;
import com.oracle.svm.hosted.ConditionalConfigurationRegistry;
import com.oracle.svm.hosted.ConfigurationTypeResolver;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.config.ConfigurationParserUtils;
import com.oracle.svm.hosted.lambda.LambdaParser;
import com.oracle.svm.hosted.reflect.NativeImageConditionResolver;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.hosted.reflect.RecordUtils;
import com.oracle.svm.hosted.reflect.ReflectionFeature;
import com.oracle.svm.hosted.reflect.proxy.DynamicProxyFeature;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.graph.iterators.NodeIterable;
import jdk.graal.compiler.java.LambdaUtils;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.internal.reflect.ReflectionFactory;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredFeature
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public class SerializationFeature implements InternalFeature {
    final Set<ResolvedJavaType> capturingClasses = ConcurrentHashMap.newKeySet();
    private SerializationBuilder serializationBuilder;
    private SerializationDenyRegistry serializationDenyRegistry;

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(ReflectionFeature.class, DynamicProxyFeature.class);
    }

    @Override
    public void onRegistration(OnRegistrationAccess access) {
        ImageSingletons.add(SerializationFeature.class, this);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess a) {
        FeatureImpl.AfterRegistrationAccessImpl access = (FeatureImpl.AfterRegistrationAccessImpl) a;
        ImageClassLoader imageClassLoader = access.getImageClassLoader();
        ConfigurationTypeResolver typeResolver = new ConfigurationTypeResolver("serialization configuration", imageClassLoader);
        serializationDenyRegistry = new SerializationDenyRegistry(typeResolver);
        serializationBuilder = new SerializationBuilder(serializationDenyRegistry, access, typeResolver, ImageSingletons.lookup(ProxyRegistry.class));
        /*
         * The serialization builder registration has to happen after registration so the
         * ReflectionFeature can access it when creating parsers during setup.
         */
        ImageSingletons.add(RuntimeSerializationSupport.class, serializationBuilder);
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        FeatureImpl.DuringSetupAccessImpl access = (FeatureImpl.DuringSetupAccessImpl) a;
        ImageClassLoader imageClassLoader = access.getImageClassLoader();
        AccessConditionResolver<AccessCondition> conditionResolver = new NativeImageConditionResolver(imageClassLoader, ClassInitializationSupport.singleton());
        EnumSet<ConfigurationParserOption> parserOptions = ConfigurationFiles.Options.getConfigurationParserOptions();
        SerializationConfigurationParser<AccessCondition> parser = SerializationConfigurationParser.create(true, conditionResolver, serializationBuilder, parserOptions);
        ConfigurationParserUtils.parseAndRegisterConfigurationsFromCombinedFile(parser, imageClassLoader, "serialization");

        SerializationConfigurationParser<AccessCondition> denyCollectorParser = SerializationConfigurationParser.create(false, conditionResolver, serializationDenyRegistry, parserOptions);
        ConfigurationParserUtils.parseAndRegisterConfigurations(denyCollectorParser, imageClassLoader, "serialization",
                        ConfigurationFiles.Options.SerializationDenyConfigurationFiles, ConfigurationFiles.Options.SerializationDenyConfigurationResources,
                        ConfigurationFile.SERIALIZATION_DENY.getFileName());

        SerializationConfigurationParser<AccessCondition> legacyParser = SerializationConfigurationParser.create(false, conditionResolver, serializationBuilder, parserOptions);
        ConfigurationParserUtils.parseAndRegisterConfigurations(legacyParser, imageClassLoader, "serialization",
                        ConfigurationFiles.Options.SerializationConfigurationFiles, ConfigurationFiles.Options.SerializationConfigurationResources,
                        ConfigurationFile.SERIALIZATION.getFileName());
    }

    private static void registerLambdasFromConstantNodesInGraph(StructuredGraph graph, SerializationBuilder serializationBuilder) {
        NodeIterable<ConstantNode> constantNodes = ConstantNode.getConstantNodes(graph);

        for (ConstantNode cNode : constantNodes) {
            ResolvedJavaType lambdaClass = getLambdaClassFromConstantNode(cNode);

            if (lambdaClass != null && GuestAccess.get().lookupType(Serializable.class).isAssignableFrom(lambdaClass)) {
                JVMCIRuntimeReflection.register(JVMCIReflectionUtil.getUniqueDeclaredMethod(false, lambdaClass, "writeReplace"));
                SerializationBuilder.registerSerializationUIDElements(lambdaClass, false, false);
                serializationBuilder.registerSerializationTargetClass(unconditional(), lambdaClass, false);
            }
        }
    }

    private static void registerLambdasFromMethod(ResolvedJavaMethod method, SerializationBuilder serializationBuilder, OptionValues options) {
        StructuredGraph graph = createMethodGraph(method, options);
        registerLambdasFromConstantNodesInGraph(graph, serializationBuilder);
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        serializationBuilder.beforeAnalysis(access);
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess access) {
        FeatureImpl.DuringAnalysisAccessImpl impl = (FeatureImpl.DuringAnalysisAccessImpl) access;
        OptionValues options = impl.getBigBang().getOptions();

        /*
         * In order to serialize lambda classes we need to register proper methods for reflection.
         * We register all the lambdas from capturing classes written in the serialization
         * configuration file for serialization. In order to find all the lambdas from a class, we
         * parse all the methods of the given class and find all the lambdas in them.
         */
        capturingClasses.parallelStream()
                        .flatMap(LambdaParser::allExecutablesDeclaredInClass)
                        .filter(m -> m.getCode() != null)
                        .forEach(m -> registerLambdasFromMethod(m, serializationBuilder, options));

        capturingClasses.clear();
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        serializationBuilder.afterAnalysis();
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        serializationBuilder.sealRegistry();
    }

    public static void installGuestRuntimeSupport() {
        GuestAccess guest = GuestAccess.get();
        var key = guest.lookupType(RuntimeSerializationSupport.class);
        // Keep the SDK's default Class[] overload in the guest. It converts the classes to names.
        var byName = guest.lookupMethod(key, "registerProxyClass", Object.class, List.class);
        GuestImageSingletonSupport.add(key, guest.createHostProxy(new GuestSerializationSupport(), key, Map.of(byName, "registerProxyClassNames")));
    }

    /** Adapter for static RuntimeSerialization calls from user features in the guest. */
    public static final class GuestSerializationSupport {
        private static SerializationBuilder builder() {
            return ImageSingletons.lookup(SerializationFeature.class).serializationBuilder;
        }

        @GuestInvoked
        public void register(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type) {
            builder().register(JVMCIAccessCondition.guestAccessCondition(condition), preserved, type);
        }

        @GuestInvoked
        public void register(@GuestType(AccessCondition.class) JavaConstant condition, String name) {
            builder().register(JVMCIAccessCondition.guestAccessCondition(condition), name);
        }

        @GuestInvoked
        public void registerIncludingAssociatedClasses(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type) {
            builder().registerIncludingAssociatedClasses(JVMCIAccessCondition.guestAccessCondition(condition), preserved, type);
        }

        @GuestInvoked
        public void registerLambdaCapturingClass(@GuestType(AccessCondition.class) JavaConstant condition, String name) {
            builder().registerLambdaCapturingClass(JVMCIAccessCondition.guestAccessCondition(condition), name);
        }

        @GuestInvoked
        public void registerProxyClassNames(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(List.class) JavaConstant interfaces) {
            List<String> names = new ArrayList<>();
            GuestCollectionHelper.forEachCollectionElement(interfaces, name -> names.add(GuestAccess.get().asHostString(name)));
            builder().registerProxyClass(JVMCIAccessCondition.guestAccessCondition(condition), names);
        }
    }

    /** Entry point for the guest feature and JVMCI configuration adapters. */
    public static void register(AccessCondition condition, ResolvedJavaType type) {
        ImageSingletons.lookup(SerializationFeature.class).serializationBuilder.register(condition, false, type);
    }

    public static void registerPreservedType(AccessCondition condition, ResolvedJavaType type) {
        ImageSingletons.lookup(SerializationFeature.class).serializationBuilder.register(condition, true, type);
    }

    public static void registerPreservedLambda(AccessCondition condition, ResolvedJavaType type, String capturingClass) {
        SerializationBuilder builder = ImageSingletons.lookup(SerializationFeature.class).serializationBuilder;
        builder.registerIncludingAssociatedClasses(condition, true, type);
        builder.register(condition, true, GuestAccess.get().lookupType(SerializedLambda.class));
        builder.registerLambdaCapturingClass(condition, capturingClass);
    }

    /** Reflection metadata also describes the capture site and serialized state of a lambda. */
    public static void registerConfiguredType(AccessCondition condition, ResolvedJavaType type) {
        GuestAccess guest = GuestAccess.get();
        if (LambdaUtils.isLambdaType(type) && guest.lookupType(Serializable.class).isAssignableFrom(type)) {
            var reflection = JVMCIRegistrationSupport.forReflection();
            ResolvedJavaType capturing = LambdaParser.capturingType(type);
            ResolvedJavaType serialized = guest.lookupType(SerializedLambda.class);
            reflection.register(condition, false, capturing);
            reflection.register(condition, false, JVMCIReflectionUtil.getUniqueDeclaredMethod(false, capturing, "$deserializeLambda$", serialized));
            reflection.register(condition, false, JVMCIReflectionUtil.getUniqueDeclaredMethod(false, type, "writeReplace"));
            register(condition, serialized);
            SerializationBuilder.streamFieldTypes(SerializationBuilder.streamDescriptor(serialized)).forEach(fieldType -> registerFieldType(condition, fieldType));
            for (var field : GuestClassQueries.fields(type, true)) {
                if (!field.isStatic()) {
                    registerFieldType(condition, field.getType().resolve(type));
                }
            }
        }
        register(condition, type);
    }

    private static void registerFieldType(AccessCondition condition, ResolvedJavaType type) {
        register(condition, type.isPrimitive() ? GuestAccess.get().lookupType(type.getJavaKind().toBoxedJavaClass()) : type);
    }

    public static Object getConstructorAccessor(Constructor<?> constructor) {
        // Restoring a builder-side constructor from an image layer still uses core reflection.
        return ReflectionUtil.invokeMethod(ReflectionUtil.lookupMethod(Constructor.class, "getConstructorAccessor"), constructor);
    }
}

@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
final class SerializationDenyRegistry implements RuntimeSerializationSupport<AccessCondition> {

    private final Map<ResolvedJavaType, Boolean> deniedClasses = new HashMap<>();
    private final ConfigurationTypeResolver typeResolver;

    SerializationDenyRegistry(ConfigurationTypeResolver typeResolver) {
        this.typeResolver = typeResolver;
    }

    /**
     * No need to deny all associated classes, only the specified class itself is registered as
     * denied.
     */
    @Override
    public void registerIncludingAssociatedClasses(AccessCondition condition, boolean preserved, Class<?> clazz) {
        register(condition, preserved, clazz);
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, Class<?> clazz) {
        if (clazz != null) {
            deniedClasses.put(GuestAccess.get().lookupType(clazz), true);
        }
    }

    @Override
    public void register(AccessCondition condition, String className) {
        ResolvedJavaType type = typeResolver.resolveType(className);
        if (type != null) {
            deniedClasses.put(type, true);
        }
    }

    @Override
    public void registerLambdaCapturingClass(AccessCondition condition, String lambdaCapturingClassName) {
        ResolvedJavaType lambdaCapturingClass = typeResolver.resolveType(lambdaCapturingClassName);
        if (lambdaCapturingClass != null) {
            deniedClasses.put(lambdaCapturingClass, true);
        }
    }

    @Override
    public void registerProxyClass(AccessCondition condition, List<String> implementedInterfaces) {
    }

    public boolean isAllowed(ResolvedJavaType clazz) {
        boolean denied = deniedClasses.containsKey(clazz);
        if (denied && deniedClasses.get(clazz)) {
            deniedClasses.put(clazz, false); /* Warn only once */
            LogUtils.warning("Serialization deny list contains %s. Image will not support serialization/deserialization of this class.", clazz.toClassName());
        }
        return !denied;
    }
}

@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
final class SerializationBuilder extends ConditionalConfigurationRegistry implements RuntimeSerializationSupport<AccessCondition> {

    private record SerializationConstructor(ResolvedJavaType declaringClass, @GuestType(SubstrateConstructorAccessor.class) JavaConstant accessor) {
    }

    private SerializationConstructor stubConstructor;

    private final ResolvedJavaType registryType;
    private final @GuestType(SerializationRegistry.class) JavaConstant registry;
    private final SerializationDenyRegistry denyRegistry;
    private final ConfigurationTypeResolver typeResolver;
    private final FeatureImpl.AfterRegistrationAccessImpl access;
    private final GuestAccess guest;
    private final ResolvedJavaType serializable;
    private final ResolvedJavaMethod disableSerialConstructorChecks;
    private final ResolvedJavaMethod superHasAccessibleConstructor;
    private final ResolvedJavaMethod packageEquals;
    private final JavaConstant reflectionFactory;
    private final ProxyRegistry proxyRegistry;
    private List<Runnable> pendingConstructorRegistrations;

    SerializationBuilder(SerializationDenyRegistry serializationDenyRegistry, FeatureImpl.AfterRegistrationAccessImpl access, ConfigurationTypeResolver typeResolver, ProxyRegistry proxyRegistry) {
        this.access = access;
        guest = GuestAccess.get();
        serializable = guest.lookupType(Serializable.class);
        var factory = guest.lookupType(ReflectionFactory.class);
        reflectionFactory = guest.invokeStatic(guest.lookupMethod(factory, "getReflectionFactory"));
        disableSerialConstructorChecks = JVMCIReflectionUtil.getUniqueDeclaredMethod(true, factory, "disableSerialConstructorChecks");
        superHasAccessibleConstructor = guest.lookupMethod(factory, "superHasAccessibleConstructor", Class.class);
        packageEquals = guest.lookupMethod(factory, "packageEquals", Class.class, Class.class);
        this.pendingConstructorRegistrations = new ArrayList<>();

        this.denyRegistry = serializationDenyRegistry;
        this.typeResolver = typeResolver;
        this.proxyRegistry = proxyRegistry;

        registryType = guest.lookupType(SerializationRegistry.class);
        registry = JVMCIReflectionUtil.newInstance(registryType);
        GuestImageSingletonSupport.add(registryType, registry);
    }

    @Override
    public void registerIncludingAssociatedClasses(AccessCondition condition, boolean preserved, Class<?> clazz) {
        abortIfSealed();
        Objects.requireNonNull(clazz, () -> nullErrorMessage("class", "serialization"));
        registerIncludingAssociatedClasses(condition, preserved, guest.lookupType(clazz));
    }

    void registerIncludingAssociatedClasses(AccessCondition condition, boolean preserved, ResolvedJavaType type) {
        abortIfSealed();
        registerIncludingAssociatedClasses(condition, preserved, type, EconomicSet.create());
    }

    private void registerIncludingAssociatedClasses(AccessCondition condition, boolean preserved, ResolvedJavaType type, EconomicSet<ResolvedJavaType> alreadyVisited) {
        if (!alreadyVisited.add(type)) {
            return;
        }
        if (type.isPrimitive()) {
            // The serialization target is always an object.
            ResolvedJavaType boxedType = guest.lookupType(type.getJavaKind().toBoxedJavaClass());
            registerIncludingAssociatedClasses(condition, preserved, boxedType, alreadyVisited);
            return;
        } else if (!serializable.isAssignableFrom(type)) {
            return;
        } else if (hasSubclasses(type)) {
            LogUtils.warning("Class %s has subclasses. No classes were registered for object serialization.", type.toClassName());
            return;
        }
        if (GuestClassQueries.declaredMethod(type, "writeObject", guest.lookupType(ObjectOutputStream.class)) != null) {
            LogUtils.warning("Class %s implements its own writeObject method for object serialization. Any serialization types it uses need to be explicitly registered.", type.toClassName());
            return;
        }
        register(condition, preserved, type);
        if (type.isArray()) {
            registerIncludingAssociatedClasses(condition, preserved, type.getComponentType(), alreadyVisited);
            return;
        }

        JavaConstant descriptor = streamDescriptor(type);
        ResolvedJavaType streamClass = guest.lookupType(ObjectStreamClass.class);
        JavaConstant layout = guest.invoke(guest.lookupMethod(streamClass, "getClassDataLayout"), descriptor);
        ResolvedJavaType slotClass = guest.lookupType("java.io.ObjectStreamClass$ClassDataSlot");
        ResolvedJavaMethod forClass = guest.lookupMethod(streamClass, "forClass");
        guest.asGuestArrayElements(layout, slotClass).forEach(slot -> {
            JavaConstant associated = JVMCIReflectionUtil.readInstanceField(slot, slotClass, "desc");
            if (!associated.equals(descriptor)) {
                ResolvedJavaType associatedType = guest.getProviders().getConstantReflection().asJavaType(guest.invoke(forClass, associated));
                registerIncludingAssociatedClasses(condition, preserved, associatedType, alreadyVisited);
            }
        });
        streamFieldTypes(descriptor).forEach(fieldType -> registerIncludingAssociatedClasses(condition, preserved, fieldType, alreadyVisited));
    }

    static JavaConstant streamDescriptor(ResolvedJavaType type) {
        GuestAccess guest = GuestAccess.get();
        var lookup = guest.lookupMethod(guest.lookupType(ObjectStreamClass.class), "lookup", Class.class);
        return guest.invokeStatic(lookup, JVMCIReflectionUtil.asReflectionConstant(guest, type));
    }

    /** Use the serialized field list, which may differ from the fields declared on the class. */
    static Stream<ResolvedJavaType> streamFieldTypes(JavaConstant descriptor) {
        GuestAccess guest = GuestAccess.get();
        var fields = guest.lookupMethod(guest.lookupType(ObjectStreamClass.class), "getFields");
        var streamField = guest.lookupType(ObjectStreamField.class);
        var getType = guest.lookupMethod(streamField, "getType");
        return guest.asGuestArrayElements(guest.invoke(fields, descriptor), streamField)
                        .map(field -> guest.getProviders().getConstantReflection().asJavaType(guest.invoke(getType, field)));
    }

    private boolean hasSubclasses(ResolvedJavaType type) {
        // The classes returned from findSubtypes include the type itself.
        return access.getImageClassLoader().guestTypes.findSubtypes(type, false).size() > 1;
    }

    @Override
    public void registerLambdaCapturingClass(AccessCondition condition, String lambdaCapturingClassName) {
        abortIfSealed();
        Objects.requireNonNull(lambdaCapturingClassName, () -> nullErrorMessage("lambda capturing class", "serialization"));
        ResolvedJavaType lambdaCapturingClass = typeResolver.resolveType(lambdaCapturingClassName);
        if (lambdaCapturingClass == null || lambdaCapturingClass.isPrimitive() || lambdaCapturingClass.isArray()) {
            return;
        }

        ResolvedJavaMethod deserialize = GuestClassQueries.declaredMethod(lambdaCapturingClass, "$deserializeLambda$", guest.lookupType(SerializedLambda.class));
        if (deserialize == null) {
            LogUtils.warning("Could not register %s for lambda serialization as it does not capture any serializable lambda.", lambdaCapturingClass);
            return;
        }

        registerConditionalConfiguration(condition, (cnd) -> {
            ImageSingletons.lookup(SerializationFeature.class).capturingClasses.add(lambdaCapturingClass);
            JVMCIRuntimeReflection.register(lambdaCapturingClass);
            JVMCIRuntimeReflection.register(deserialize);
            var register = guest.lookupMethod(registryType, "registerLambdaCapturingClass", AccessCondition.class, String.class);
            guest.invoke(register, registry, JVMCIAccessCondition.asGuestCondition(cnd), guest.asGuestString(lambdaCapturingClassName));
            PredefinedClassesSupport.registerSerializableLambdasForCapturingClass(lambdaCapturingClassName);
        });
    }

    @Override
    public void registerProxyClass(AccessCondition condition, List<String> implementedInterfaces) {
        abortIfSealed();
        registerConditionalConfiguration(condition, (cnd) -> {
            ResolvedJavaType proxyClass = proxyRegistry.createProxyClassForSerialization(implementedInterfaces);
            if (proxyClass != null) {
                register(cnd, false, proxyClass);
            }
        });
    }

    @Override
    public void register(AccessCondition condition, String targetClassName) {
        abortIfSealed();
        ResolvedJavaType serializationTargetClass = typeResolver.resolveType(targetClassName);
        /* With invalid streams we have to register the class for lookup */
        ImageSingletons.lookup(RuntimeReflectionSupport.class).registerClassLookup(condition, false, targetClassName);
        if (serializationTargetClass == null) {
            return;
        }
        register(condition, false, serializationTargetClass);
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, Class<?> serializationTargetClass) {
        abortIfSealed();
        Objects.requireNonNull(serializationTargetClass, () -> nullErrorMessage("class", "serialization"));
        register(condition, preserved, guest.lookupType(serializationTargetClass));
    }

    void register(AccessCondition condition, boolean preserved, ResolvedJavaType serializationTargetClass) {
        abortIfSealed();
        registerConditionalConfiguration(condition, (cnd) -> {
            /*
             * Register class for reflection as it is needed when the class-value itself is
             * serialized.
             */
            JVMCIRegistrationSupport.forReflection().register(cnd, preserved, serializationTargetClass);

            if (!serializable.isAssignableFrom(serializationTargetClass)) {
                return;
            }
            /*
             * Making this class reachable as it will end up in the image heap without the analysis
             * knowing.
             */
            JVMCIRegistrationSupport.forReflection().register(cnd, preserved, guest.lookupType(ObjectOutputStream.class));

            if (denyRegistry.isAllowed(serializationTargetClass)) {
                addOrQueueConstructorAccessors(cnd, serializationTargetClass, preserved);

                ResolvedJavaType superclass = serializationTargetClass.getSuperclass();
                if (superclass != null) {
                    JVMCIRegistrationSupport.forReflection().register(unconditional(), preserved, superclass);
                }

                registerForSerialization(cnd, preserved, serializationTargetClass);
                registerForDeserialization(cnd, preserved, serializationTargetClass);

            }
        });
    }

    private void addOrQueueConstructorAccessors(AccessCondition cnd, ResolvedJavaType serializationTargetClass, boolean preserved) {
        if (pendingConstructorRegistrations != null) {
            // cannot yet create constructor accessor -> add to pending
            pendingConstructorRegistrations.add(() -> registerConstructorAccessors(cnd, serializationTargetClass, preserved));
        } else {
            // can already run the registration
            registerConstructorAccessors(cnd, serializationTargetClass, preserved);
        }
    }

    void registerSerializationTargetClass(AccessCondition cnd, ResolvedJavaType clazz, boolean preserved) {
        var register = JVMCIReflectionUtil.getUniqueDeclaredMethod(registryType, "registerSerializationTargetClass", guest.lookupType(AccessCondition.class), DynamicHubUtils.guestType(), guest
                        .lookupType(boolean.class));
        JavaConstant hub = getHostVM().dynamicHubConstant(universe.lookup(clazz));
        guest.invoke(register, registry, JVMCIAccessCondition.asGuestCondition(cnd), hub, JavaConstant.forBoolean(preserved));
    }

    void sealRegistry() {
        guest.invoke(guest.lookupMethod(registryType, "replaceHubKeyWithTypeID"), registry);
    }

    private void registerConstructorAccessors(AccessCondition cnd, ResolvedJavaType serializationTargetClass, boolean preserved) {
        registerSerializationTargetClass(cnd, serializationTargetClass, preserved);
        registerConstructorAccessor(cnd, serializationTargetClass, null, preserved);
        for (ResolvedJavaType superclass = serializationTargetClass; superclass != null; superclass = superclass.getSuperclass()) {
            registerConstructorAccessor(cnd, serializationTargetClass, superclass, preserved);
        }
    }

    private void registerConstructorAccessor(AccessCondition cnd, ResolvedJavaType serializationTargetClass, ResolvedJavaType targetConstructorClass, boolean preserved) {
        ResolvedJavaType declaringType = addConstructorAccessor(serializationTargetClass, targetConstructorClass);
        if (declaringType != null) {
            JVMCIRegistrationSupport.forReflection().register(cnd, preserved, JVMCIReflectionUtil.getDeclaredConstructor(declaringType));
        }
    }

    void beforeAnalysis(Feature.BeforeAnalysisAccess beforeAnalysisAccess) {
        setAnalysisAccess(beforeAnalysisAccess);
        BeforeAnalysisAccessImpl accessImpl = (BeforeAnalysisAccessImpl) beforeAnalysisAccess;
        universe = accessImpl.getUniverse();
        stubConstructor = newConstructorForSerialization(guest.lookupType(SerializationRegistry.StubForAbstractClass.class), null);
        pendingConstructorRegistrations.forEach(Runnable::run);
        pendingConstructorRegistrations = null;
        AnalysisMetaAccess metaAccess = accessImpl.getMetaAccess();
        SVMHost hostVM = accessImpl.getHostVM();
        guest.invoke(JVMCIReflectionUtil.getUniqueDeclaredMethod(registryType, "setStubConstructor", DynamicHubUtils.guestType()), registry, hostVM.dynamicHubConstant(universe.lookup(stubConstructor
                        .declaringClass())));
        guest.invoke(JVMCIReflectionUtil.getUniqueDeclaredMethod(registryType, "setSerializedLambdaClass", DynamicHubUtils.guestType()), registry, hostVM.dynamicHubConstant(metaAccess.lookupJavaType(
                        SerializedLambda.class)));
    }

    private static void registerQueriesForInheritableMethod(boolean preserved, ResolvedJavaType type, String name) {
        for (ResolvedJavaType current = type; current != null; current = current.getSuperclass()) {
            registerType(preserved, current);
            ResolvedJavaMethod method = GuestClassQueries.declaredMethod(current, name);
            if (method != null) {
                JVMCIRegistrationSupport.forReflection().register(unconditional(), preserved, method);
                break;
            }
        }
    }

    private static void registerMethod(AccessCondition cnd, boolean preserved, ResolvedJavaType type, String name, ResolvedJavaType... parameters) {
        registerType(preserved, type);
        ResolvedJavaMethod method = GuestClassQueries.declaredMethod(type, name, parameters);
        if (method != null) {
            JVMCIRegistrationSupport.forReflection().register(cnd, preserved, method);
        }
    }

    private void registerForSerialization(AccessCondition cnd, boolean preserved, ResolvedJavaType serializationTargetClass) {

        if (serializable.isAssignableFrom(serializationTargetClass)) {
            /*
             * ObjectStreamClass.computeDefaultSUID is always called at runtime to verify
             * serialization class consistency, so need to register all constructors, methods and
             * fields.
             */
            registerSerializationUIDElements(serializationTargetClass, true, preserved); // if MRE

            /*
             * Required by jdk.internal.reflect.ReflectionFactory.newConstructorForSerialization
             */
            ResolvedJavaType initCl = serializationTargetClass;
            boolean initClValid = true;
            while (serializable.isAssignableFrom(initCl)) {
                ResolvedJavaType prev = initCl;
                registerType(preserved, initCl);
                if ((initCl = initCl.getSuperclass()) == null || (!disableSerialConstructorChecks() &&
                                !prev.isArray() && !superHasAccessibleConstructor(prev))) {
                    initClValid = false;
                    break;
                }
            }

            if (initClValid) {
                registerType(preserved, initCl);
            }

            ResolvedJavaType iter = serializationTargetClass;
            while (iter != null) {
                registerType(preserved, iter);
                registerAllDeclaredFields(preserved, iter);
                try {
                    for (var field : GuestClassQueries.fields(iter, true)) {
                        registerType(preserved, field.getType().resolve(iter));
                    }
                } catch (LinkageError l) {
                    /* Handled with registration above */
                }
                iter = iter.getSuperclass();
            }
        }

        registerQueriesForInheritableMethod(preserved, serializationTargetClass, "writeReplace");
        registerQueriesForInheritableMethod(preserved, serializationTargetClass, "readResolve");
        registerMethod(cnd, preserved, serializationTargetClass, "writeObject", guest.lookupType(ObjectOutputStream.class));
        registerMethod(cnd, preserved, serializationTargetClass, "readObjectNoData");
        registerMethod(cnd, preserved, serializationTargetClass, "readObject", guest.lookupType(ObjectInputStream.class));
    }

    static void registerSerializationUIDElements(ResolvedJavaType serializationTargetClass, boolean fullyRegister, boolean preserved) {
        registerType(preserved, serializationTargetClass);
        registerAllDeclaredFields(preserved, serializationTargetClass);
        if (fullyRegister) {
            try {
                /* This is here a legacy that we can't remove as it is a breaking change */
                var reflection = JVMCIRegistrationSupport.forReflection();
                for (var constructor : GuestClassQueries.constructors(serializationTargetClass, true)) {
                    reflection.register(unconditional(), preserved, constructor);
                }
                for (var method : GuestClassQueries.methods(serializationTargetClass, true)) {
                    reflection.register(unconditional(), preserved, method);
                }
                for (var field : GuestClassQueries.fields(serializationTargetClass, true)) {
                    reflection.register(unconditional(), false, preserved, field);
                }
            } catch (LinkageError e) {
                /* Handled by registrations above */
            }
        }
    }

    static void registerType(boolean preserved, ResolvedJavaType declaringClass) {
        JVMCIRegistrationSupport.forReflection().register(AccessCondition.unconditional(), preserved, declaringClass);
    }

    static void registerAllDeclaredFields(boolean preserved, ResolvedJavaType declaringClass) {
        JVMCIRegistrationSupport.forReflection().registerAllFields(AccessCondition.unconditional(), preserved, declaringClass, true);
    }

    public void afterAnalysis() {
        seal();
    }

    private void registerForDeserialization(AccessCondition cnd, boolean preserved, ResolvedJavaType serializationTargetClass) {
        JVMCIRegistrationSupport.forReflection().register(cnd, preserved, serializationTargetClass);

        if (JVMCIReflectionUtil.isRecord(serializationTargetClass)) {
            /*
             * Serialization for records invokes Class.getRecordComponents(). Registering all record
             * component accessor methods for reflection ensures that the record components are
             * available at run time.
             */
            try {
                /* Serialization for records uses the canonical record constructor directly. */
                var reflection = JVMCIRegistrationSupport.forReflection();
                reflection.register(cnd, preserved, RecordUtils.getCanonicalRecordConstructor(serializationTargetClass));
                for (ResolvedJavaMethod accessor : RecordUtils.getRecordComponentAccessorMethods(serializationTargetClass)) {
                    reflection.register(cnd, preserved, accessor);
                }
            } catch (LinkageError le) {
                /*
                 * Handled by the record component registration above.
                 */
            }
        }

        registerMethod(cnd, preserved, serializationTargetClass, "readObject", guest.lookupType(ObjectInputStream.class));
        registerMethod(cnd, preserved, serializationTargetClass, "readResolve");
    }

    private SerializationConstructor newConstructorForSerialization(ResolvedJavaType serializationTargetClass, ResolvedJavaMethod customConstructorToCall) {
        ResolvedJavaMethod constructorToCall;
        if (customConstructorToCall == null) {
            constructorToCall = getConstructorForSerialization(serializationTargetClass);
        } else {
            constructorToCall = customConstructorToCall;
        }
        if (constructorToCall == null) {
            return null;
        }
        JavaConstant accessor = ReflectionSubstitutionSupport.singleton().getOrCreateAccessor(serializationTargetClass, constructorToCall);
        return new SerializationConstructor(constructorToCall.getDeclaringClass(), accessor);
    }

    /**
     * Returns a constructor that allocates an instance of cl and that then initializes the instance
     * by calling the no-arg constructor of its first non-serializable superclass. This is specified
     * in the Serialization Specification, section 3.1, in step 11 of the deserialization process.
     * If cl is not serializable, returns cl's no-arg constructor. If no accessible constructor is
     * found, or if the class hierarchy is somehow malformed (e.g., a serializable class has no
     * superclass), null is returned.
     *
     * @param cl the class for which a constructor is to be found
     * @return the generated constructor, or null if none is available
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-24+22/src/java.base/share/classes/jdk/internal/reflect/ReflectionFactory.java#L311-L332")
    private ResolvedJavaMethod getConstructorForSerialization(ResolvedJavaType cl) {
        ResolvedJavaType initCl = cl;
        while (serializable.isAssignableFrom(initCl)) {
            ResolvedJavaType prev = initCl;
            if ((initCl = initCl.getSuperclass()) == null || (!disableSerialConstructorChecks() &&
                            !superHasAccessibleConstructor(prev))) {
                return null;
            }
        }
        ResolvedJavaMethod constructorToCall = GuestClassQueries.declaredConstructor(initCl);
        if (constructorToCall == null || constructorToCall.isPrivate() ||
                        (!constructorToCall.isPublic() && !constructorToCall.isProtected() && !packageEquals(cl, initCl))) {
            return null;
        }
        return constructorToCall;
    }

    private boolean superHasAccessibleConstructor(ResolvedJavaType prev) {
        try {
            return guest.invoke(superHasAccessibleConstructor, reflectionFactory, JVMCIReflectionUtil.asReflectionConstant(guest, prev)).asBoolean();
        } catch (InvocationException e) {
            if (guest.lookupType(LinkageError.class).isInstance(e.getExceptionObject())) {
                return false;
            }
            throw e;
        }
    }

    private boolean disableSerialConstructorChecks() {
        return disableSerialConstructorChecks != null && guest.invokeStatic(disableSerialConstructorChecks).asBoolean();
    }

    private boolean packageEquals(ResolvedJavaType cl1, ResolvedJavaType cl2) {
        return guest.invokeStatic(packageEquals, JVMCIReflectionUtil.asReflectionConstant(guest, cl1), JVMCIReflectionUtil.asReflectionConstant(guest, cl2)).asBoolean();
    }

    private ResolvedJavaMethod getExternalizableConstructor(ResolvedJavaType type) {
        var method = guest.lookupMethod(guest.lookupType(ObjectStreamClass.class), "getExternalizableConstructor", Class.class);
        JavaConstant constructor = guest.invokeStatic(method, JVMCIReflectionUtil.asReflectionConstant(guest, type));
        return constructor.isNull() ? null : guest.asResolvedJavaMethod(constructor);
    }

    private ResolvedJavaType addConstructorAccessor(ResolvedJavaType serializationTargetClass, ResolvedJavaType customTargetConstructorClass) {
        // Don't generate SerializationConstructorAccessor class for Externalizable case
        if (guest.lookupType(Externalizable.class).isAssignableFrom(serializationTargetClass)) {
            try {
                ResolvedJavaMethod externalizableConstructor = getExternalizableConstructor(serializationTargetClass);

                if (externalizableConstructor == null) {
                    externalizableConstructor = getExternalizableConstructor(guest.elements.java_lang_Object);
                }

                return externalizableConstructor.getDeclaringClass();
            } catch (LinkageError e) {
                /* An incomplete optional class cannot be registered for deserialization. */
                return null;
            } catch (Exception e) {
                throw VMError.shouldNotReachHere(e);
            }
        }

        SerializationConstructor targetConstructor;
        if (serializationTargetClass.isAbstract()) {
            VMError.guarantee(stubConstructor != null, "stubConstructor is null, calling this too early");
            targetConstructor = stubConstructor;
        } else {
            ResolvedJavaMethod customConstructorToCall = null;
            if (customTargetConstructorClass != null) {
                customConstructorToCall = GuestClassQueries.declaredConstructor(customTargetConstructorClass);
                if (customConstructorToCall == null) {
                    /* No suitable constructor, no need to register */
                    return null;
                }
                if (customTargetConstructorClass.equals(serializationTargetClass)) {
                    /* No custom constructor needed. Simply use existing no-arg constructor. */
                    return customTargetConstructorClass;
                }
            }
            targetConstructor = newConstructorForSerialization(serializationTargetClass, customConstructorToCall);

            if (targetConstructor == null) {
                targetConstructor = newConstructorForSerialization(guest.elements.java_lang_Object, customConstructorToCall);
            }
        }

        ResolvedJavaType targetConstructorClass = targetConstructor.declaringClass();
        AnalysisType serializationTargetType = universe.lookup(serializationTargetClass);
        AnalysisType targetConstructorType = universe.lookup(targetConstructorClass);
        SVMHost hostVM = (SVMHost) universe.hostVM();
        // The deferred registry is sealed only after analysis. Make the accessor reachable now.
        universe.getHeapScanner().rescanConstant(targetConstructor.accessor(), OtherReason.UNKNOWN);
        var add = JVMCIReflectionUtil.getUniqueDeclaredMethod(registryType, "addConstructorAccessor", DynamicHubUtils.guestType(), DynamicHubUtils.guestType(), guest.lookupType(Object.class));
        guest.invoke(add, registry, hostVM.dynamicHubConstant(serializationTargetType), hostVM.dynamicHubConstant(targetConstructorType), targetConstructor.accessor());
        return targetConstructorClass;
    }
}
