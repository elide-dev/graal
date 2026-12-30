/*
 * Copyright (c) 2017, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.reflect;

import static com.oracle.svm.configure.config.ConfigurationMemberInfo.ConfigurationMemberAccessibility.ACCESSED;
import static com.oracle.svm.configure.config.ConfigurationMemberInfo.ConfigurationMemberAccessibility.NONE;
import static com.oracle.svm.configure.config.ConfigurationMemberInfo.ConfigurationMemberAccessibility.QUERIED;
import static com.oracle.svm.core.MissingRegistrationUtils.throwMissingRegistrationErrors;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_CLASSES_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_CONSTRUCTORS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_DECLARED_CLASSES_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_DECLARED_CONSTRUCTORS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_DECLARED_FIELDS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_DECLARED_METHODS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_FIELDS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_METHODS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_NEST_MEMBERS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_PERMITTED_SUBCLASSES_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_RECORD_COMPONENTS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_SIGNERS_FLAG;
import static org.graalvm.nativeimage.dynamicaccess.AccessCondition.unconditional;

import java.lang.annotation.AnnotationFormatError;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.constraints.UnsupportedFeatureException;
import com.oracle.graal.pointsto.meta.AnalysisElement;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.configure.config.ConfigurationMemberInfo.ConfigurationMemberAccessibility;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.configure.ConditionalRuntimeValue;
import com.oracle.svm.guest.staging.configure.RuntimeDynamicAccessMetadata;
import com.oracle.svm.core.hub.PredefinedClassesSupport;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.imagelayer.BuildingImageLayerPredicate;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.reflect.target.ReflectionSubstitutionSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.ConditionalConfigurationRegistry;
import com.oracle.svm.hosted.DeadlockWatchdog;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.LinkAtBuildTimeSupport;
import com.oracle.svm.hosted.SVMHost;
import com.oracle.svm.hosted.classloading.ClassRegistryFeature;
import com.oracle.svm.hosted.reflect.GuestClassQueries.GuestLinkageError;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.hosted.substitute.SubstitutionReflectivityFilter;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.ImageSingletonLoader;
import com.oracle.svm.shared.singletons.ImageSingletonWriter;
import com.oracle.svm.shared.singletons.LayeredPersistFlags;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.LayeredCallbacksSingletonTrait;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacksSupplier;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestAnnotationAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.OriginalFieldProvider;
import com.oracle.svm.util.OriginalMethodProvider;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.graal.compiler.annotation.AnnotationValue;
import jdk.graal.compiler.annotation.ElementTypeMismatch;
import jdk.graal.compiler.annotation.EnumElement;
import jdk.graal.compiler.annotation.MissingType;
import jdk.graal.compiler.annotation.TypeAnnotationValue;
import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaRecordComponent;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.annotation.Annotated;
import sun.reflect.annotation.ExceptionProxy;
import sun.reflect.annotation.TypeNotPresentExceptionProxy;

/// [ReflectionDataBuilder] manages reflection registrations in Native Image. It makes sure that classes, methods and
/// fields registered through the Feature API or JSON metadata files are available through reflective queries at run-
/// time. To do so, [ReflectionDataBuilder] operates in four phases:
/// 1. Elements are registered for reflection through one of the entry points defined in [RuntimeReflectionSupport] or
///    [ReflectionHostedSupport] (for elements found on the heap). These entry points take core reflection types as
///    arguments, as they are expected to be called from user features.
/// 2. The `register...` methods
///    ([#registerClass(AccessCondition, ConfigurationMemberAccessibility, ResolvedJavaType, boolean)], etc.) then
///    accept JVMCI types and perform their conversion to [AnalysisType] as needed. They encapsulate the registration
///    code into analysis tasks, and check whether to include the registered elements using the
///    [ReflectionDataBuilder#reflectivityFilter]. They also fill the metadata maps ([#types], [#methods] and [#fields])
///    with the necessary information.
/// 3. Private `registerTypesFor...` methods then perform the necessary registrations for the registered elements to
///    be accessible at runtime. This can include making elements reachable, rescanning objects on the heap, etc. In
///    particular, [#registerTypesForTypeQuery(AccessCondition, AnalysisType, TypeData, boolean, boolean)] registers the complete metadata for a
///    given type, including fields, methods, inner types, etc. The fields and methods are not registered for reflective
///    access themselves.
/// 4. The contents of the metadata maps are queried from NativeImageCodeCache using the [ReflectionHostedSupport]
///    API. Temporary code is currently used to match the existing [ReflectionHostedSupport] API, which will eventually
///    be replaced by an interface matching the structure of [ReflectionDataBuilder] (GR-72062)
///
/// Elements can be registered on the following levels (stored in [ElementData#accessibility]):
/// * `NONE`: The element was found on the heap. In this case, we have to register types for its generic signature and
///   annotations, which are lazily created at runtime using reflection.
/// * `QUERIED`: The element can be reflectively queried at runtime, for example through [Class#forName(String)] for
///   types, [Class#getDeclaredMethod(String, Class\[\])] for methods and [Class#getDeclaredField(String)] for fields.
///   In this case, we have to be able to reconstruct the queried object at run-time, and therefore need to make sure
///   that every field value of the element is seen as reachable by the analysis.
/// * `ACCESSED`: The element can be reflectively accessed at runtime, through [Field#get(Object)],
///   [Field#set(Object, Object)], [Method#invoke(Object, Object...)] or [java.lang.reflect.Constructor#newInstance(Object...)]. For
///   types, this means that class queries such as [Class#getMethods()] are allowed. In this case, we need to register
///   the actual field or method represented by the element as reachable, and trigger the creation of the necessary
///   accessors (e.g. SubstrateMethodAccessor).
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public class ReflectionDataBuilder extends ConditionalConfigurationRegistry implements RuntimeReflectionSupport, ReflectionHostedSupport, JVMCIRegistrationSupport.Reflection {
    private AnalysisMetaAccess metaAccess;
    private BeforeAnalysisAccessImpl analysisAccess;
    private LayeredReflectionDataBuilder layeredReflectionDataBuilder;
    private SubstitutionReflectivityFilter reflectivityFilter;

    // Metadata maps
    private Map<AnalysisType, TypeData> types = new ConcurrentHashMap<>();
    private Map<AnalysisField, ElementData> fields = new ConcurrentHashMap<>();
    private Map<AnalysisMethod, ElementData> methods = new ConcurrentHashMap<>();
    private Set<String> negativeClassLookups = ConcurrentHashMap.newKeySet();

    private JavaConstant genericSignatureTypes;
    private ResolvedJavaMethod collectGenericSignatureTypes;

    // Annotations handling
    private Map<Annotated, AnnotationValue[]> filteredAnnotations = new ConcurrentHashMap<>();
    private Map<AnalysisMethod, AnnotationValue[][]> filteredParameterAnnotations = new ConcurrentHashMap<>();
    private Map<Annotated, TypeAnnotationValue[]> filteredTypeAnnotations = new ConcurrentHashMap<>();

    private boolean runtimeMetadataEncodingComplete = false;
    private boolean retainReflectionFieldsAfterRuntimeMetadataEncoding = false;
    private LayeredReflectionDataSnapshot layeredReflectionDataSnapshot = null;
    private Map<AnalysisType, Map<AnalysisField, ConditionalRuntimeValue<ResolvedJavaField>>> reflectionFieldsAfterRuntimeMetadataEncoding = null;

    // Reason tracking for manually triggered rescans
    private final ScanReason scanReason = new OtherReason("Manual rescan triggered from " + ReflectionDataBuilder.class);

    private void guaranteeRuntimeMetadataEncodingNotComplete() {
        VMError.guarantee(!runtimeMetadataEncodingComplete, "Reflection metadata was queried or updated after runtime metadata encoding completed.");
    }

    private void guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete() {
        VMError.guarantee(isSealed() || BuildPhaseProvider.isAnalysisFinished(), "Reflection metadata cannot be queried before analysis is complete.");
        guaranteeRuntimeMetadataEncodingNotComplete();
    }

    private void guaranteeSealedAndRuntimeMetadataEncodingNotComplete() {
        VMError.guarantee(isSealed(), "Reflection metadata cannot be cleared before it is sealed.");
        guaranteeRuntimeMetadataEncodingNotComplete();
    }

    @Override
    public void abortIfSealed() {
        guaranteeRuntimeMetadataEncodingNotComplete();
        super.abortIfSealed();
    }

    /* This data is only available at the duringSetup stage */
    void init(AnalysisMetaAccess analysisMetaAccess, AnalysisUniverse analysisUniverse) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        this.metaAccess = analysisMetaAccess;
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType collector = guest.lookupType("com.oracle.svm.guest.hosted.reflect.GenericSignatureTypes");
        genericSignatureTypes = JVMCIReflectionUtil.newInstance(collector);
        collectGenericSignatureTypes = guest.lookupMethod(collector, "collect", AnnotatedElement.class);
        setUniverse(analysisUniverse);
        setHostVM((SVMHost) analysisUniverse.hostVM());
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            layeredReflectionDataBuilder = LayeredReflectionDataBuilder.singleton();
        }
        reflectivityFilter = SubstitutionReflectivityFilter.singleton();
    }

    void setAnalysisAccess(BeforeAnalysisAccessImpl beforeAnalysisAccess) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        this.analysisAccess = beforeAnalysisAccess;
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, Class<?> clazz) {
        abortIfSealed();
        Objects.requireNonNull(clazz, () -> nullErrorMessage("class", "reflection"));
        register(condition, preserved, GuestAccess.get().lookupType(clazz));
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, ResolvedJavaType type) {
        abortIfSealed();
        registerClass(condition, ACCESSED, Objects.requireNonNull(type), preserved);
    }

    private void registerAllClasses(AnalysisType type) {
        forAllSuperclasses(type, t -> {
            try {
                for (var innerType : t.getDeclaredTypes()) {
                    if (innerType.isPublic()) {
                        innerType.registerAsReachable("Is inner class of class registered for reflection.");
                        if (!throwMissingRegistrationErrors() && !shouldExcludeClass(innerType, ACCESSED)) {
                            registerClass(unconditional(), QUERIED, innerType, true);
                        }
                    }
                }
            } catch (LinkageError e) {
                // LinkageError will be handled by registerAllDeclaredClasses
            }
        });
    }

    private void registerAllDeclaredClasses(AnalysisType type, TypeData activeTypeData) {
        try {
            for (var innerType : type.getDeclaredTypes()) {
                innerType.registerAsReachable("Is inner class of class registered for reflection.");
                if (!throwMissingRegistrationErrors() && !shouldExcludeClass(innerType, ACCESSED)) {
                    registerClass(unconditional(), QUERIED, innerType, true);
                }
            }
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerClassLookupError);
        }
    }

    @Override
    public void registerUnsafeAllocation(AccessCondition condition, boolean preserved, Class<?> clazz) {
        abortIfSealed();
        Objects.requireNonNull(clazz, () -> nullErrorMessage("class", "unsafe allocation"));
        registerUnsafeAllocation(condition, preserved, GuestAccess.get().lookupType(clazz));
    }

    @Override
    public void registerUnsafeAllocation(AccessCondition condition, boolean preserved, ResolvedJavaType type) {
        abortIfSealed();
        guaranteeRuntimeMetadataEncodingNotComplete();
        if (type.isArray() || type.isInterface() || type.isAbstract()) {
            return;
        }
        runConditionalTask(condition, cnd -> {
            AnalysisType analysisType = reflectivityFilter.getFilteredAnalysisType(type);
            if (analysisType == null) {
                return;
            }
            if (layeredReflectionDataBuilder != null && layeredReflectionDataBuilder.isTypeUnsafeAllocated(analysisType)) {
                /* GR-66387: The runtime condition should be combined across layers. */
                return;
            }
            types.compute(analysisType, (_, td) -> {
                TypeData data = td != null ? td : new TypeData();
                if (data.unsafeAllocatedDynamicAccess == null) {
                    analysisType.registerAsReachable("Is registered for unsafe allocation.");
                    analysisType.registerAsUnsafeAllocated("Is registered through ReflectionDataBuilder");
                }
                data.updateUnsafeAllocatedDynamicAccessMetadata(cnd, preserved);
                return data;
            });
        });
    }

    private void registerClass(AccessCondition condition, ConfigurationMemberAccessibility accessibility, ResolvedJavaType type, boolean preserved) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        runConditionalTask(condition, cnd -> {
            AnalysisType analysisType = reflectivityFilter.getFilteredAnalysisType(type);
            if (analysisType == null || shouldExcludeClass(analysisType, accessibility)) {
                return;
            }
            if (layeredReflectionDataBuilder != null && layeredReflectionDataBuilder.isTypeRegistered(analysisType, accessibility)) {
                /* GR-66387: The runtime condition should be combined across layers. */
                return;
            }
            types.compute(analysisType, (_, td) -> {
                TypeData typeData = td == null ? new TypeData() : td;

                /* A new condition on an already registered type also widens its member queries. */
                RuntimeDynamicAccessMetadata previousMetadata = typeData.dynamicAccess;
                ConfigurationMemberAccessibility previous = typeData.registerAs(accessibility);
                if (previous == null) {
                    registerTypesForHeapType(analysisType);
                    typeData.registerLinkageError(linkType(analysisType));
                }

                if (accessibility == NONE) {
                    typeData.inHeap = true;
                }
                if (accessibility.includes(QUERIED)) {
                    if (previous == null || !previous.includes(QUERIED)) {
                        registerTypeForRuntimeAccess(analysisType);
                    }
                    typeData.updateDynamicAccessMetadata(cnd, preserved, accessibility);
                }
                if (accessibility == ACCESSED) {
                    if (previous == null || !previous.includes(ACCESSED) || previousMetadata != typeData.dynamicAccess || !preserved && typeData.dynamicAccess.isPreserved()) {
                        registerTypesForTypeQuery(cnd, analysisType, typeData, preserved, typeData.hasLinkageError());
                    }
                }
                return typeData;
            });
        });
    }

    private void registerTypesForTypeQuery(AccessCondition condition, AnalysisType type, TypeData typeData, boolean preserved, boolean linkageError) {
        type.registerAsReachable("Is registered for reflection.");
        runConditionalTask(unconditional(), _ -> {
            registerTypeForRuntimeAccess(type);
            if (!linkageError) {
                registerAllDeclaredFieldsQuery(condition, type, typeData, preserved, QUERIED);
                registerAllFieldsQuery(condition, type, typeData, preserved, QUERIED);
                registerAllDeclaredMethodsQuery(condition, type, typeData, preserved);
                registerAllMethodsQuery(condition, type, typeData, preserved);
                registerAllDeclaredConstructorsQuery(condition, type, typeData, preserved);
                registerAllConstructorsQuery(condition, type, typeData, preserved);
                registerRecordComponents(type, typeData);
            }
            registerAllDeclaredClasses(type, typeData);
            registerAllClasses(type);
            registerPermittedSubclasses(type);
            registerNestMembers(type);
            registerSigners(type);
        });
    }

    private static void registerTypeForRuntimeAccess(AnalysisType type) {
        if (PredefinedClassesSupport.isPredefined(type)) {
            return; // must be defined at runtime before it can be looked up
        }
        ClassRegistryFeature.addAOTClass(type);
    }

    /**
     * The JVM links types in a lazy way, which means that a different linkage error may be thrown
     * when calling {@link Class#getDeclaredMethods()} and {@link Class#getDeclaredFields()}, for
     * example. The JVM specification however allows implementations to perform eager linking
     * (https://docs.oracle.com/javase/specs/jvms/se8/html/jvms-5.html), which we do to limit the
     * size of the runtime metadata.
     */
    private static LinkageError linkType(AnalysisType type) {
        LinkageError error;
        try {
            GuestAccess.get().link(type);
            return null;
        } catch (InvocationException e) {
            error = GuestLinkageError.fromInvocation(e);
        } catch (LinkageError e) {
            error = e;
        }
        checkLinkAtBuildTime(type, error);
        return error;
    }

    private static void checkLinkAtBuildTime(AnalysisType type, LinkageError error) {
        LinkAtBuildTimeSupport support = LinkAtBuildTimeSupport.singleton();
        if (support.linkAtBuildTime(type)) {
            throw UserError.abort(error, "Failed to link %s for reflection. %s. %s", type.toClassName(), error.getMessage(), support.errorMessageFor(type));
        }
    }

    private void registerLinkageError(AnalysisType type, AnalysisType activeType, TypeData activeTypeData, LinkageError error, BiConsumer<TypeData, LinkageError> register) {
        checkLinkAtBuildTime(type, error);
        TypeData data = activeTypeData != null && type.equals(activeType) ? activeTypeData : types.computeIfAbsent(type, _ -> new TypeData());
        register.accept(data, error);
    }

    @Override
    public void registerClassLookupException(AccessCondition condition, String typeName, Throwable t) {
        abortIfSealed();
        Objects.requireNonNull(typeName, () -> nullErrorMessage("class name", "reflection lookup exception"));
        runConditionalTask(condition, (cnd) -> {
            registerClassLookupException(cnd, typeName, t, false);
        });
    }

    @Override
    public void registerClassLookup(AccessCondition condition, boolean preserved, String typeName) {
        abortIfSealed();
        Objects.requireNonNull(typeName, () -> nullErrorMessage("class name", "reflection lookup"));
        runConditionalTask(condition, (cnd) -> {
            TypeResult<ResolvedJavaType> type = GuestClassQueries.typeForName(typeName);
            if (type.isPresent()) {
                registerClass(cnd, ACCESSED, type.get(), preserved);
            } else {
                Throwable exception = type.getException();
                if (exception instanceof ClassNotFoundException) {
                    exception = null;
                }
                registerClassLookupException(cnd, typeName, exception, preserved);
            }
        });
    }

    private void registerClassLookupException(AccessCondition condition, String typeName, Throwable t, boolean preserved) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        if (RuntimeClassLoading.isSupported() && t != null) {
            /*
             * Linkage errors don't need to be stored in the image when runtime class loading is
             * enabled as they can be recreated when trying to load the class at run-time.
             */
            return;
        }
        if (layeredReflectionDataBuilder != null && layeredReflectionDataBuilder.isTypeNameRegistered(typeName)) {
            return;
        }
        negativeClassLookups.add(typeName);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            // Negative lookups are part of the runtime registry, just like successful lookups.
            JavaConstant exception = switch (t) {
                case null -> JavaConstant.NULL_POINTER;
                case GuestLinkageError error -> error.getException();
                case InvocationException error -> error.getExceptionObject();
                default -> throw VMError.shouldNotReachHere("Missing guest exception for lookup of " + typeName, t);
            };
            var add = guest.lookupMethod(guest.lookupType(ClassRegistries.class), "addKnownClassName", AccessCondition.class, String.class, Throwable.class, boolean.class);
            guest.invokeStatic(add, JVMCIAccessCondition.asGuestCondition(condition), guest.asGuestString(typeName), exception, JavaConstant.forBoolean(preserved));
        } else {
            ClassRegistries.addKnownClassName(condition, typeName, t, preserved);
        }
    }

    private static void registerPermittedSubclasses(AnalysisType type) {
        if (type.isSealed()) {
            type.getPermittedSubclasses().forEach(permittedSubtype -> permittedSubtype.registerAsReachable("Is permitted subclass of class registered for reflection."));
        }
    }

    private void registerNestMembers(AnalysisType type) {
        getNestMembers(type).forEach(nestMemberType -> nestMemberType.registerAsReachable("Is nest member of class registered for reflection."));
    }

    private void registerSigners(AnalysisType type) {
        JavaConstant[] signers = JVMCIReflectionUtil.getSigners(type);
        if (signers != null) {
            for (JavaConstant signer : signers) {
                universe.getHeapScanner().rescanConstant(signer, scanReason);
            }
        }
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, Executable reflectExecutable) {
        abortIfSealed();
        Objects.requireNonNull(reflectExecutable, () -> nullErrorMessage("executable", "reflection"));
        register(condition, preserved, GuestAccess.get().lookupMethod(reflectExecutable));
    }

    @Override
    public void register(AccessCondition condition, boolean preserved, ResolvedJavaMethod method) {
        abortIfSealed();
        Objects.requireNonNull(method);
        /*
         * Without hiding methods, the declaring class of the method has to be registered to allow
         * individual queries at run-time.
         */
        if (throwMissingRegistrationErrors()) {
            registerMethodDeclaringType(condition, method.getDeclaringClass(), method.isConstructor(), preserved);
        }
        registerMethod(condition, ACCESSED, preserved, method);
    }

    private void registerMethodDeclaringType(AccessCondition condition, ResolvedJavaType declaringType, boolean isConstructor, boolean preserved) {
        runConditionalTask(condition, cnd -> {
            AnalysisType analysisType = reflectivityFilter.getFilteredAnalysisType(declaringType);
            if (analysisType != null) {
                types.compute(analysisType, (_, td) -> {
                    TypeData data = td == null ? new TypeData() : td;
                    if (isConstructor) {
                        data.constructorsRegistered = true;
                    } else {
                        data.methodsRegistered = true;
                    }
                    return data;
                });
                if (isConstructor) {
                    registerAllDeclaredConstructorsQuery(cnd, analysisType, preserved);
                } else {
                    registerAllDeclaredMethodsQuery(cnd, analysisType, preserved);
                }
            }
        });
    }

    /**
     * Visits {@code type}, its superclasses, and each distinct interface of those types with its
     * superinterfaces. These are the types whose public members {@link Class#getFields()} and
     * {@link Class#getMethods()} return.
     */
    private static void forAllSuperTypes(AnalysisType type, Consumer<AnalysisType> callback) {
        forAllSuperTypes(type, callback, new HashSet<>());
    }

    private static void forAllSuperTypes(AnalysisType type, Consumer<AnalysisType> callback, Set<AnalysisType> visitedInterfaces) {
        for (AnalysisType current = type; current != null; current = current.getSuperclass()) {
            callback.accept(current);
            for (AnalysisType intf : current.getInterfaces()) {
                if (visitedInterfaces.add(intf)) {
                    forAllSuperTypes(intf, callback, visitedInterfaces);
                }
            }
        }
    }

    /**
     * Visits {@code type} and its superclasses, but no interfaces: the types whose public member
     * classes {@link Class#getClasses()} returns.
     */
    private static void forAllSuperclasses(AnalysisType type, Consumer<AnalysisType> callback) {
        for (AnalysisType current = type; current != null; current = current.getSuperclass()) {
            callback.accept(current);
        }
    }

    private void registerAllMethodsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved) {
        forAllSuperTypes(type, t -> {
            try {
                GuestClassQueries.query(t, "getMethods");
                for (var method : t.getDeclaredMethods(false)) {
                    if (method.isPublic() && (t.equals(type) || !t.isInterface() || !method.isStatic())) {
                        checkMethodSignature(method);
                        registerMethod(condition, QUERIED, preserved, method);
                    }
                }
            } catch (LinkageError e) {
                registerLinkageError(t, type, activeTypeData, e, TypeData::registerPublicMethodLookupError);
            }
        });
    }

    private void registerAllDeclaredMethodsQuery(AccessCondition condition, AnalysisType type, boolean preserved) {
        registerAllDeclaredMethodsQuery(condition, type, null, preserved);
    }

    private void registerAllDeclaredMethodsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved) {
        try {
            GuestClassQueries.query(type, "getDeclaredMethods");
            for (var method : type.getDeclaredMethods(false)) {
                checkMethodSignature(method);
                registerMethod(condition, QUERIED, preserved, method);
            }
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerDeclaredMethodLookupError);
        }
    }

    private void registerAllConstructorsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved) {
        try {
            GuestClassQueries.query(type, "getConstructors");
            for (var constructor : type.getDeclaredConstructors(false)) {
                if (constructor.isPublic()) {
                    checkMethodSignature(constructor);
                    registerMethod(condition, QUERIED, preserved, constructor);
                }
            }
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerPublicConstructorLookupError);
        }
    }

    private void registerAllDeclaredConstructorsQuery(AccessCondition condition, AnalysisType type, boolean preserved) {
        registerAllDeclaredConstructorsQuery(condition, type, null, preserved);
    }

    private void registerAllDeclaredConstructorsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved) {
        try {
            GuestClassQueries.query(type, "getDeclaredConstructors");
            for (var constructor : type.getDeclaredConstructors(false)) {
                checkMethodSignature(constructor);
                registerMethod(condition, QUERIED, preserved, constructor);
            }
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerDeclaredConstructorLookupError);
        }
    }

    private void registerMethod(AccessCondition condition, ConfigurationMemberAccessibility accessibility, boolean preserved, ResolvedJavaMethod method) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        runConditionalTask(condition, cnd -> {
            AnalysisMethod analysisMethod = reflectivityFilter.getFilteredAnalysisMethod(method);
            if (analysisMethod == null) {
                return;
            }
            if (layeredReflectionDataBuilder != null && layeredReflectionDataBuilder.isMethodRegistered(analysisMethod, accessibility)) {
                /* GR-66387: The runtime condition should be combined across layers. */
                return;
            }
            boolean[] firstQuery = new boolean[1];
            methods.compute(analysisMethod, (aMethod, md) -> {
                ElementData data = md != null ? md : new ElementData();

                ConfigurationMemberAccessibility previous = data.registerAs(accessibility);
                if (previous == null) {
                    registerTypesForMethod(aMethod);
                }
                if (accessibility == NONE) {
                    data.inHeap = true;
                }
                if (accessibility.includes(QUERIED) && !aMethod.isConstructor() && aMethod.getDeclaringClass().isAnnotation()) {
                    /*
                     * Mirror every registration onto the proxy method, not only the first one: a
                     * later registration can raise the access level or add the preserved bit.
                     */
                    processAnnotationMethod(cnd, accessibility, preserved, aMethod);
                }
                firstQuery[0] = accessibility.includes(QUERIED) && (previous == null || !previous.includes(QUERIED));
                if (accessibility.includes(QUERIED)) {
                    data.updateDynamicAccessMetadata(cnd, preserved, accessibility);
                }
                if (accessibility.includes(ACCESSED)) {
                    if ((previous == null || !previous.includes(ACCESSED))) {
                        registerMethodAccessor(aMethod);
                    }
                }

                return data;
            });
            // Subtype tasks read the registration from the map, so publish it before scheduling them.
            if (firstQuery[0] && !throwMissingRegistrationErrors()) {
                checkHidingMethods(analysisMethod);
            }
        });
    }

    private void checkHidingMethods(AnalysisMethod analysisMethod) {
        AnalysisType declaringType = analysisMethod.getDeclaringClass();
        if (!registerHidingElementsReachabilityHandler(declaringType)) {
            for (AnalysisType subtype : AnalysisUniverse.reachableSubtypes(declaringType)) {
                runConditionalTask(unconditional(), _ -> checkSubtypeForOverridingMethod(analysisMethod, subtype));
            }
        }
    }

    private void checkSubtypeForOverridingMethod(AnalysisMethod supertypeMethod, AnalysisType subtype) {
        if (methods.containsKey(supertypeMethod) && methods.get(supertypeMethod).isRegisteredAs(QUERIED)) {
            for (AnalysisMethod subtypeMethod : subtype.getDeclaredMethods(false)) {
                if (supertypeMethod.getName().equals(subtypeMethod.getName()) &&
                                supertypeMethod.getSignature().equals(subtypeMethod.getSignature())) {
                    methods.compute(subtypeMethod, (_, td) -> {
                        ElementData data = td == null ? new TypeData() : td;
                        data.hiding = true;
                        return data;
                    });
                }
            }
        }
    }

    @Override
    public void register(AccessCondition condition, boolean finalIsWritable, boolean preserved, Field reflectField) {
        abortIfSealed();
        Objects.requireNonNull(reflectField, () -> nullErrorMessage("field", "reflection"));
        register(condition, finalIsWritable, preserved, GuestAccess.get().lookupField(reflectField));
    }

    @Override
    public void register(AccessCondition condition, boolean finalIsWritable, boolean preserved, ResolvedJavaField field) {
        abortIfSealed();
        Objects.requireNonNull(field);
        /*
         * Without hiding fields, the declaring class of the field has to be registered to allow
         * individual queries at run-time.
         */
        if (throwMissingRegistrationErrors()) {
            registerFieldDeclaringType(condition, field.getDeclaringClass(), preserved);
        }
        registerField(condition, ACCESSED, preserved, field);
    }

    private void registerFieldDeclaringType(AccessCondition condition, ResolvedJavaType declaringType, boolean preserved) {
        runConditionalTask(condition, cnd -> {
            AnalysisType analysisType = reflectivityFilter.getFilteredAnalysisType(declaringType);
            if (analysisType != null) {
                types.compute(analysisType, (_, td) -> {
                    TypeData data = td == null ? new TypeData() : td;
                    data.fieldsRegistered = true;
                    return data;
                });
                registerAllDeclaredFieldsQuery(cnd, analysisType, preserved, QUERIED);
            }
        });
    }

    @Override
    public void registerAllFields(AccessCondition condition, boolean preserved, Class<?> clazz) {
        registerAllFields(condition, preserved, GuestAccess.get().lookupType(Objects.requireNonNull(clazz, () -> nullErrorMessage("class", "reflection"))), false);
    }

    @Override
    public void registerAllDeclaredFields(AccessCondition condition, boolean preserved, Class<?> clazz) {
        registerAllFields(condition, preserved, GuestAccess.get().lookupType(Objects.requireNonNull(clazz, () -> nullErrorMessage("class", "reflection"))), true);
    }

    @Override
    public void registerAllFields(AccessCondition condition, boolean preserved, ResolvedJavaType type, boolean declaredOnly) {
        abortIfSealed();
        runConditionalTask(condition, cnd -> {
            AnalysisType analysisType = reflectivityFilter.getFilteredAnalysisType(type);
            if (analysisType != null) {
                if (declaredOnly) {
                    registerAllDeclaredFieldsQuery(cnd, analysisType, preserved, ACCESSED);
                } else {
                    registerAllFieldsQuery(cnd, analysisType, preserved, ACCESSED);
                }
            }
        });
    }

    private void registerAllFieldsQuery(AccessCondition condition, AnalysisType type, boolean preserved, ConfigurationMemberAccessibility accessibility) {
        registerAllFieldsQuery(condition, type, null, preserved, accessibility);
    }

    private void registerAllFieldsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved, ConfigurationMemberAccessibility accessibility) {
        forAllSuperTypes(type, t -> {
            try {
                GuestClassQueries.query(t, "getFields");
                JVMCIReflectionUtil.getAllFields(t).forEach(field -> {
                    if (field.isPublic()) {
                        checkFieldType(field);
                        registerField(condition, accessibility, preserved, field);
                    }
                });
            } catch (LinkageError e) {
                registerLinkageError(t, type, activeTypeData, e, TypeData::registerPublicFieldLookupError);
            }
        });
    }

    private void registerAllDeclaredFieldsQuery(AccessCondition condition, AnalysisType type, boolean preserved, ConfigurationMemberAccessibility accessibility) {
        registerAllDeclaredFieldsQuery(condition, type, null, preserved, accessibility);
    }

    private void registerAllDeclaredFieldsQuery(AccessCondition condition, AnalysisType type, TypeData activeTypeData, boolean preserved, ConfigurationMemberAccessibility accessibility) {
        try {
            GuestClassQueries.query(type, "getDeclaredFields");
            JVMCIReflectionUtil.getAllFields(type).forEach(field -> {
                checkFieldType(field);
                registerField(condition, accessibility, preserved, field);
            });
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerDeclaredFieldLookupError);
        }
    }

    private static void checkFieldType(ResolvedJavaField field) {
        ResolvedJavaField resolvedField = field;
        if (field instanceof AnalysisField analysisField) {
            resolvedField = analysisField.getWrapped();
        }
        ResolvedJavaType accessingClass = OriginalClassProvider.getOriginalType(resolvedField.getDeclaringClass());
        resolvedField.getType().resolve(accessingClass);
    }

    private void checkMethodSignature(ResolvedJavaMethod method) {
        ResolvedJavaMethod resolvedMethod = method;
        if (method instanceof AnalysisMethod analysisMethod) {
            getExceptionTypes(analysisMethod);
            resolvedMethod = analysisMethod.getWrapped();
        }
        ResolvedJavaType accessingClass = OriginalClassProvider.getOriginalType(resolvedMethod.getDeclaringClass());
        for (JavaType parameterType : resolvedMethod.getSignature().toParameterTypes(null)) {
            parameterType.resolve(accessingClass);
        }
        if (!resolvedMethod.isConstructor()) {
            resolvedMethod.getSignature().getReturnType(accessingClass).resolve(accessingClass);
        }
    }

    private void registerField(AccessCondition condition, ConfigurationMemberAccessibility accessibility, boolean preserved, ResolvedJavaField field) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        runConditionalTask(condition, cnd -> {
            AnalysisField analysisField = reflectivityFilter.getFilteredAnalysisField(field);
            if (analysisField == null) {
                return;
            }
            if (layeredReflectionDataBuilder != null && layeredReflectionDataBuilder.isFieldRegistered(analysisField, accessibility)) {
                /* GR-66387: The runtime condition should be combined across layers. */
                return;
            }
            boolean[] firstQuery = new boolean[1];
            fields.compute(analysisField, (_, fd) -> {
                abortIfSealed();
                ElementData data = fd != null ? fd : new ElementData();

                ConfigurationMemberAccessibility previous = data.registerAs(accessibility);
                if (previous == null) {
                    registerTypesForField(analysisField);
                }
                if (accessibility == NONE) {
                    data.inHeap = true;
                    analysisField.registerAsUnsafeAccessed("is registered for reflection.");
                }
                if (accessibility.includes(QUERIED) && analysisField.getDeclaringClass().isAnnotation()) {
                    processAnnotationField(cnd, accessibility, analysisField);
                }
                firstQuery[0] = accessibility.includes(QUERIED) && (previous == null || !previous.includes(QUERIED));
                if (accessibility.includes(QUERIED)) {
                    data.updateDynamicAccessMetadata(cnd, preserved, accessibility);
                }
                if (accessibility.includes(ACCESSED)) {
                    if (previous == null || !previous.includes(ACCESSED)) {
                        /*
                         * Reflection accessors use Unsafe, so ensure that all reflectively
                         * accessible fields are registered as unsafe-accessible.
                         */
                        analysisField.registerAsUnsafeAccessed("is registered for reflection.");
                    }
                }

                return data;
            });
            // Subtype tasks read the registration from the map, so publish it before scheduling them.
            if (firstQuery[0] && !throwMissingRegistrationErrors()) {
                checkHidingFields(analysisField);
            }
        });
    }

    private void checkHidingFields(AnalysisField analysisField) {
        AnalysisType declaringType = analysisField.getDeclaringClass();
        if (!registerHidingElementsReachabilityHandler(declaringType)) {
            for (AnalysisType subtype : AnalysisUniverse.reachableSubtypes(declaringType)) {
                runConditionalTask(unconditional(), _ -> checkSubtypeForOverridingField(analysisField, subtype));
            }
        }
    }

    private void checkSubtypeForOverridingField(AnalysisField supertypeField, AnalysisType subtype) {
        if (fields.containsKey(supertypeField) && fields.get(supertypeField).isRegisteredAs(QUERIED)) {
            for (ResolvedJavaField javaField : JVMCIReflectionUtil.getAllFields(subtype)) {
                AnalysisField subtypeField = (AnalysisField) javaField;
                if (subtypeField.getName().equals(supertypeField.getName())) {
                    fields.compute(subtypeField, (_, td) -> {
                        ElementData data = td == null ? new TypeData() : td;
                        data.hiding = true;
                        return data;
                    });
                    subtypeField.getType().registerAsReachable("Is the declared type of a hiding Field used by reflection");
                }
            }
        }
    }

    @Override
    public void registerFieldLookup(AccessCondition condition, boolean preserved, Class<?> declaringClass, String fieldName) {
        registerFieldLookup(condition, preserved, GuestAccess.get().lookupType(declaringClass), fieldName);
    }

    @Override
    public void registerFieldLookup(AccessCondition condition, boolean preserved, ResolvedJavaType declaringType, String fieldName) {
        runConditionalTask(condition, (cnd) -> {
            try {
                ResolvedJavaField field = JVMCIReflectionUtil.getUniqueDeclaredField(true, declaringType, fieldName);
                if (field != null) {
                    ConfigurationMemberAccessibility accessibility = throwMissingRegistrationErrors() ? QUERIED : ACCESSED;
                    registerField(cnd, accessibility, preserved, field);
                }
            } catch (LinkageError ignored) {
                // Field lookup errors will be handled by the declaring class registration
            }
        });
    }

    private boolean registerHidingElementsReachabilityHandler(AnalysisType type) {
        TypeData data = types.computeIfAbsent(type, _ -> new TypeData());
        if (!data.reachabilityHandlerRegistered) {
            data.reachabilityHandlerRegistered = true;
            analysisAccess.registerSubtypeReachabilityHandler((_, subtype) -> {
                AnalysisType analysisSubtype = subtype instanceof AnalysisType aType ? aType : universe.lookup(subtype);
                runConditionalTask(unconditional(), _ -> checkSubtypeForOverridingElements(type, analysisSubtype));
            }, type);
            return true;
        } else {
            return false;
        }
    }

    private void checkSubtypeForOverridingElements(AnalysisType declaringType, AnalysisType subtype) {
        /* All fields and methods are already registered, no need for hiding elements */
        if (!types.containsKey(subtype) || !types.get(subtype).isRegisteredAs(ACCESSED)) {
            DeadlockWatchdog.singleton().recordActivity();
            try {
                for (AnalysisMethod supertypeMethod : declaringType.getDeclaredMethods(false)) {
                    checkSubtypeForOverridingMethod(supertypeMethod, subtype);
                }
            } catch (UnsupportedFeatureException | LinkageError e) {
                /*
                 * A method that is not supposed to end up in the image is considered as being
                 * absent for reflection purposes.
                 */
            }
            try {
                for (ResolvedJavaField supertypeField : JVMCIReflectionUtil.getAllFields(declaringType)) {
                    checkSubtypeForOverridingField((AnalysisField) supertypeField, subtype);
                }
            } catch (UnsupportedFeatureException | LinkageError e) {
                /*
                 * A field that is not supposed to end up in the image is considered as being absent
                 * for reflection purposes.
                 */
            }
        }
    }

    /*
     * Proxy classes for annotations present the annotation default methods and fields as their own.
     */
    private void processAnnotationMethod(AccessCondition condition, ConfigurationMemberAccessibility accessibility, boolean preserved, AnalysisMethod method) {
        AnalysisType annotationType = method.getDeclaringClass();
        AnalysisType proxyType = getProxyType(annotationType);
        AnalysisMethod proxyMethod = proxyType != null ? proxyType.findMethod(method.getName(), method.getSignature()) : null;
        if (proxyMethod != null) {
            registerMethod(condition, accessibility, preserved, proxyMethod);
        }
    }

    private void processAnnotationField(AccessCondition condition, ConfigurationMemberAccessibility accessibility, AnalysisField field) {
        AnalysisType annotationType = field.getDeclaringClass();
        AnalysisType proxyType = getProxyType(annotationType);
        AnalysisField proxyField = proxyType != null ? universe.lookup(JVMCIReflectionUtil.getUniqueDeclaredField(true, proxyType, field.getName())) : null;
        if (proxyField != null) {
            registerField(condition, accessibility, false, proxyField);
        }
    }

    private void registerTypesForHeapType(AnalysisType analysisType) {
        /*
         * The generic signature is parsed at run time, so we need to make all the types necessary
         * for parsing also available at run time.
         */
        registerTypesForGenericSignature(analysisType);

        registerTypesForEnclosingMethodInfo(analysisType);
        registerTypesForAnnotations(analysisType);
        registerTypesForTypeAnnotations(analysisType);
    }

    private void registerRecordComponents(AnalysisType type, TypeData activeTypeData) {
        try {
            GuestClassQueries.query(type, "getRecordComponents");
            List<? extends ResolvedJavaRecordComponent> recordComponents = type.getRecordComponents();
            if (recordComponents != null) {
                for (ResolvedJavaRecordComponent recordComponent : recordComponents) {
                    registerTypesForRecordComponent(recordComponent);
                }
            }
        } catch (LinkageError e) {
            registerLinkageError(type, type, activeTypeData, e, TypeData::registerRecordComponentLookupError);
        }
    }

    private void registerTypesForEnclosingMethodInfo(AnalysisType type) {
        try {
            AnalysisType enclosingType = type.getEnclosingType();
            if (enclosingType != null) {
                enclosingType.registerAsReachable("Enclosing class of a type registered for reflection");
            }
            AnalysisMethod enclosingMethod;
            try {
                enclosingMethod = type.getEnclosingMethod();
            } catch (UnsupportedFeatureException | TypeNotPresentException | LinkageError | InternalError e) {
                enclosingMethod = null;
            }
            if (enclosingMethod != null) {
                /* Enclosing method lookup searches the declared methods of the enclosing class */
                registerMethod(unconditional(), QUERIED, false, enclosingMethod);
            }
        } catch (LinkageError e) {
            /*
             * Linkage error will be processed when querying the method through its declaring class
             */
        }
    }

    private void registerTypesForField(AnalysisField analysisField) {
        /*
         * In some rare cases, the type of the field can be absent from its generic signature.
         */
        analysisField.getType().registerAsReachable("Is present in a Field object reconstructed by reflection");

        /*
         * The generic signature is parsed at run time, so we need to make all the types necessary
         * for parsing also available at run time.
         */
        registerTypesForGenericSignature(getGenericSignatureDeclaration(analysisField));

        /*
         * Enable runtime instantiation of annotations
         */
        registerTypesForAnnotations(analysisField);
        registerTypesForTypeAnnotations(analysisField);
    }

    private void registerTypesForMethod(AnalysisMethod analysisMethod) {
        /*
         * In some rare cases, the parameter, exception or return types of the method can be absent
         * from their generic signature.
         */
        analysisMethod.getSignature().toParameterList(null).forEach(type -> type.registerAsReachable("Is present in an Executable object reconstructed by reflection"));
        getExceptionTypes(analysisMethod).forEach(type -> type.registerAsReachable("Is present in an Executable object reconstructed by reflection"));
        if (!analysisMethod.isConstructor()) {
            analysisMethod.getSignature().getReturnType().registerAsReachable("Is present in a Method object reconstructed by reflection");
        }

        /*
         * The generic signature is parsed at run time, so we need to make all the types necessary
         * for parsing also available at run time.
         */
        registerTypesForGenericSignature(analysisMethod);

        /*
         * Enable runtime instantiation of annotations
         */
        registerTypesForAnnotations(analysisMethod);
        registerTypesForParameterAnnotations(analysisMethod);
        registerTypesForTypeAnnotations(analysisMethod);
        if (!analysisMethod.isConstructor()) {
            registerTypesForAnnotationDefault(analysisMethod);
        }
    }

    private void registerMethodAccessor(AnalysisMethod method) {
        JavaConstant accessor = ImageSingletons.lookup(ReflectionFeature.class).getOrCreateAccessor(method);
        universe.getHeapScanner().rescanConstant(accessor, scanReason);
    }

    private void registerTypesForGenericSignature(Annotated declaration) {
        if (declaration == null) {
            return;
        }
        GuestAccess guest = GuestAccess.get();
        JavaConstant mirror = JVMCIReflectionUtil.asReflectionConstant(guest, declaration);
        if (mirror == null || mirror.isNull()) {
            return;
        }
        JavaConstant types = guest.invoke(collectGenericSignatureTypes, genericSignatureTypes, mirror);
        int dimension = 0;
        for (JavaConstant row : guest.asGuestArrayElements(types, guest.lookupType(Class[].class)).toList()) {
            for (ResolvedJavaType type : guest.asResolvedJavaTypes(row)) {
                AnalysisType analysisType = universe.lookup(type);
                if (analysisType == null || shouldExcludeClass(analysisType, ACCESSED)) {
                    continue;
                }
                if (dimension > 0) {
                    /* Only the array type is stored in the heap. */
                    analysisType.getArrayClass(dimension).registerAsReachable("Is used by generic signature of element registered for reflection.");
                }
                /* Reflection signature parsing looks up the component class via Class.forName(). */
                // GR-68706: use a scoped condition once supported to avoid clobbering preserved metadata.
                registerClass(unconditional(), QUERIED, analysisType, true);
            }
            dimension++;
        }
    }

    private void registerTypesForRecordComponent(ResolvedJavaRecordComponent recordComponent) {
        ResolvedJavaType componentType = recordComponent.getType().resolve(recordComponent.getDeclaringRecord());
        universe.lookup(componentType).registerAsReachable("Type of a record component registered for reflection");
        registerTypesForAnnotations(recordComponent);
        registerTypesForTypeAnnotations(recordComponent);
    }

    private void registerTypesForAnnotations(Annotated annotated) {
        if (annotated != null) {
            filteredAnnotations.computeIfAbsent(annotated, (element) -> {
                List<AnnotationValue> includedAnnotations = new ArrayList<>();
                for (AnnotationValue annotation : GuestAnnotationAccess.getDeclaredAnnotationValues(element).values()) {
                    if (includeAnnotation(annotation)) {
                        includedAnnotations.add(annotation);
                        registerTypesForAnnotation(annotation);
                    }
                }
                return includedAnnotations.toArray(NO_ANNOTATIONS);
            });
        }
    }

    private void registerTypesForParameterAnnotations(AnalysisMethod analysisMethod) {
        if (analysisMethod != null) {
            filteredParameterAnnotations.computeIfAbsent(analysisMethod, (method) -> {
                List<List<AnnotationValue>> parameterAnnotations = GuestAnnotationAccess.getParameterAnnotationValues(method);
                AnnotationValue[][] includedParameterAnnotations = NO_PARAMETER_ANNOTATIONS;
                if (parameterAnnotations != null) {
                    includedParameterAnnotations = new AnnotationValue[parameterAnnotations.size()][];
                    for (int i = 0; i < includedParameterAnnotations.length; ++i) {
                        List<AnnotationValue> annotations = parameterAnnotations.get(i);
                        List<AnnotationValue> includedAnnotations = new ArrayList<>();
                        for (AnnotationValue annotation : annotations) {
                            if (includeAnnotation(annotation)) {
                                includedAnnotations.add(annotation);
                                registerTypesForAnnotation(annotation);
                            }
                        }
                        includedParameterAnnotations[i] = includedAnnotations.toArray(NO_ANNOTATIONS);
                    }
                }
                return includedParameterAnnotations;
            });
        }
    }

    private void registerTypesForTypeAnnotations(Annotated annotated) {
        if (annotated != null) {
            filteredTypeAnnotations.computeIfAbsent(annotated, (element) -> {
                List<TypeAnnotationValue> includedTypeAnnotations = new ArrayList<>();
                for (TypeAnnotationValue typeAnnotation : GuestAnnotationAccess.getTypeAnnotationValues(element)) {
                    if (includeAnnotation(typeAnnotation.getAnnotation())) {
                        includedTypeAnnotations.add(typeAnnotation);
                        registerTypesForAnnotation(typeAnnotation.getAnnotation());
                    }
                }
                return includedTypeAnnotations.toArray(NO_TYPE_ANNOTATIONS);
            });
        }
    }

    private void registerTypesForAnnotationDefault(AnalysisMethod method) {
        Object annotationDefault = GuestAnnotationAccess.getAnnotationDefaultValue(method);
        if (annotationDefault != null) {
            registerTypesForMemberValue(annotationDefault);
        }
    }

    class IncludeAnnotation implements Consumer<ResolvedJavaType> {
        boolean answer = true;

        @Override
        public void accept(ResolvedJavaType type) {
            if (type == null || reflectivityFilter.shouldExclude(type)) {
                answer = false;
            }
        }
    }

    private boolean includeAnnotation(AnnotationValue annotationValue) {
        if (annotationValue == null) {
            return false;
        }
        IncludeAnnotation visitor = new IncludeAnnotation();
        visitTypesForAnnotation(annotationValue, visitor);
        return visitor.answer;
    }

    private void visitTypesForAnnotation(AnnotationValue annotationValue, Consumer<ResolvedJavaType> typeConsumer) {
        if (!annotationValue.isError()) {
            typeConsumer.accept(annotationValue.getAnnotationType());
            for (Object memberValue : annotationValue.getElements().values()) {
                visitTypesForMemberValue(memberValue, typeConsumer);
            }
        }
    }

    private static final ResolvedJavaType AnnotationTypeMismatchExceptionProxy;

    static {
        Class<?> cls = ReflectionUtil.lookupClass("sun.reflect.annotation.AnnotationTypeMismatchExceptionProxy");
        AnnotationTypeMismatchExceptionProxy = GuestAccess.get().lookupType(cls);
    }

    private void visitTypesForMemberValue(Object memberValue, Consumer<ResolvedJavaType> typeConsumer) {
        switch (memberValue) {
            case AnnotationValue av -> {
                typeConsumer.accept(av.getAnnotationType());
                visitTypesForAnnotation(av, typeConsumer);
            }
            case ResolvedJavaType type -> typeConsumer.accept(type);
            case EnumElement el -> typeConsumer.accept(el.enumType);
            case String _ -> typeConsumer.accept(GuestAccess.get().elements.java_lang_String);
            case List<?> list -> {
                for (Object element : list) {
                    visitTypesForMemberValue(element, typeConsumer);
                }
            }
            case MissingType _ -> typeConsumer.accept(GuestAccess.get().lookupType(TypeNotPresentExceptionProxy.class));
            case ElementTypeMismatch _ -> typeConsumer.accept(AnnotationTypeMismatchExceptionProxy);
            // Up to at least Eclipse 4.36, there is no preference for spaces after commas between switch type patterns
            // @formatter:off
            case AnnotationFormatError _, Number _, Boolean _, Character _ -> {
            }
            // @formatter:on
            default -> throw GraalError.shouldNotReachHere("Invalid annotation member type: " + memberValue.getClass()); // ExcludeFromJacocoGeneratedReport
        }
    }

    private void registerTypesForMemberValue(Object memberValue) {
        visitTypesForMemberValue(memberValue, this::registerType);
    }

    private void registerTypesForAnnotation(AnnotationValue annotationValue) {
        visitTypesForAnnotation(annotationValue, this::registerType);
    }

    private void registerType(ResolvedJavaType type) {
        AnalysisType analysisType = universe.lookup(type);
        analysisType.registerAsReachable("Is used by annotation of element registered for reflection.");
        /*
         * Annotations require their proxy class and themselves to be reflectively accessible to
         * build their AnnotationType
         */
        if (type.isAnnotation()) {
            ImageSingletons.lookup(ProxyRegistry.class).registerAnnotationProxy(type);
            registerClass(unconditional(), ACCESSED, analysisType, false);
        }
        if (GuestAccess.get().lookupType(ExceptionProxy.class).isAssignableFrom(type)) {
            /*
             * Annotation metadata represents proxy values without exposing their instances to heap
             * scanning. Summarize their fields for compiled readers.
             */
            analysisType.registerAsInstantiated("Is used by annotation of element registered for reflection.");
            for (var f : analysisType.getInstanceFields(true)) {
                var aField = (AnalysisField) f;
                aField.injectConservativeFieldValues();
            }
        }
    }

    private boolean shouldExcludeClass(AnalysisType type, ConfigurationMemberAccessibility accessibility) {
        if (type.isPrimitive() && accessibility.includes(QUERIED)) {
            return true; // primitives cannot be looked up by name and have no methods or fields
        }
        return reflectivityFilter.shouldExclude(type);
    }

    void afterAnalysis() {
        guaranteeRuntimeMetadataEncodingNotComplete();
        seal();
        genericSignatureTypes = null;
        collectGenericSignatureTypes = null;
    }

    @Override
    public void afterRuntimeMetadataEncoding() {
        guaranteeSealedAndRuntimeMetadataEncodingNotComplete();
        if (ImageLayerBuildingSupport.buildingSharedLayer()) {
            layeredReflectionDataSnapshot = LayeredReflectionDataSnapshot.create(types, methods, fields, negativeClassLookups);
        }
        if (retainReflectionFieldsAfterRuntimeMetadataEncoding) {
            reflectionFieldsAfterRuntimeMetadataEncoding = createReflectionFields();
        }

        metaAccess = null;
        analysisAccess = null;
        clearAnalysisAccess();
        layeredReflectionDataBuilder = null;
        reflectivityFilter = null;

        types = null;
        fields = null;
        methods = null;
        negativeClassLookups = null;
        genericSignatureTypes = null;
        collectGenericSignatureTypes = null;
        filteredAnnotations = null;
        filteredParameterAnnotations = null;
        filteredTypeAnnotations = null;

        universe = null;
        setHostVM(null);

        runtimeMetadataEncodingComplete = true;
    }

    private LayeredReflectionDataSnapshot getLayeredReflectionDataSnapshot() {
        if (layeredReflectionDataSnapshot != null) {
            return layeredReflectionDataSnapshot;
        }
        guaranteeRuntimeMetadataEncodingNotComplete();
        return LayeredReflectionDataSnapshot.create(types, methods, fields, negativeClassLookups);
    }

    @Override
    public Map<ResolvedJavaType, Set<ResolvedJavaType>> getReflectionInnerClasses() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<ResolvedJavaType, Set<ResolvedJavaType>> innerClasses = new HashMap<>();
        types.forEach((type, typeData) -> {
            if (typeData.isRegisteredAs(ACCESSED)) {
                try {
                    var innerTypes = innerClasses.computeIfAbsent(OriginalClassProvider.getOriginalType(type), _ -> new HashSet<>());
                    for (var innerType : type.getDeclaredTypes()) {
                        innerTypes.add(OriginalClassProvider.getOriginalType(innerType));
                    }
                    forAllSuperclasses(type, t -> {
                        var superTypeInnerTypes = innerClasses.computeIfAbsent(OriginalClassProvider.getOriginalType(t), _ -> new HashSet<>());
                        for (var innerType : t.getDeclaredTypes()) {
                            if (innerType.isPublic()) {
                                superTypeInnerTypes.add(OriginalClassProvider.getOriginalType(innerType));
                            }
                        }
                    });
                    if (!throwMissingRegistrationErrors()) {
                        AnalysisType enclosingType = type.getEnclosingType();
                        if (enclosingType != null) {
                            innerClasses.computeIfAbsent(OriginalClassProvider.getOriginalType(enclosingType), _ -> new HashSet<>()).add(OriginalClassProvider.getOriginalType(type));
                        }
                    }
                } catch (LinkageError ignored) {
                    // The linkage error is handled in registerAllDeclaredClasses
                }
            }
        });
        return Collections.unmodifiableMap(innerClasses);
    }

    public int getEnabledReflectionQueries(AnalysisType type) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        /*
         * Primitives and arrays are registered by default since they provide reflective access to
         * no members.
         */
        if (type.isPrimitive() || type.isArray() || types.get(type).isRegisteredAs(ACCESSED)) {
            return ALL_DECLARED_CLASSES_FLAG | ALL_CLASSES_FLAG | ALL_DECLARED_CONSTRUCTORS_FLAG | ALL_CONSTRUCTORS_FLAG | ALL_DECLARED_METHODS_FLAG | ALL_METHODS_FLAG |
                            ALL_DECLARED_FIELDS_FLAG | ALL_FIELDS_FLAG | ALL_RECORD_COMPONENTS_FLAG | ALL_PERMITTED_SUBCLASSES_FLAG | ALL_NEST_MEMBERS_FLAG | ALL_SIGNERS_FLAG;
        } else {
            int flags = 0;
            if (types.get(type).methodsRegistered) {
                flags |= ALL_DECLARED_METHODS_FLAG | ALL_METHODS_FLAG;
            }
            if (types.get(type).constructorsRegistered) {
                flags |= ALL_DECLARED_CONSTRUCTORS_FLAG | ALL_CONSTRUCTORS_FLAG;
            }
            if (types.get(type).fieldsRegistered) {
                flags |= ALL_DECLARED_FIELDS_FLAG | ALL_FIELDS_FLAG;
            }
            return flags;
        }
    }

    @Override
    public Map<AnalysisType, Map<AnalysisField, ConditionalRuntimeValue<ResolvedJavaField>>> getReflectionFields() {
        if (runtimeMetadataEncodingComplete) {
            VMError.guarantee(reflectionFieldsAfterRuntimeMetadataEncoding != null,
                            "Reflection field metadata cannot be queried after runtime metadata encoding unless retention was requested before encoding.");
            return reflectionFieldsAfterRuntimeMetadataEncoding;
        }
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return createReflectionFields();
    }

    @Override
    public void retainReflectionFieldsAfterRuntimeMetadataEncoding() {
        guaranteeRuntimeMetadataEncodingNotComplete();
        retainReflectionFieldsAfterRuntimeMetadataEncoding = true;
    }

    private Map<AnalysisType, Map<AnalysisField, ConditionalRuntimeValue<ResolvedJavaField>>> createReflectionFields() {
        Map<AnalysisType, Map<AnalysisField, ConditionalRuntimeValue<ResolvedJavaField>>> registeredFields = new HashMap<>();
        fields.forEach((field, data) -> {
            if (data.isRegisteredAs(QUERIED)) {
                ResolvedJavaField original = OriginalFieldProvider.getOriginalField(field);
                if (original != null) {
                    registeredFields.computeIfAbsent(field.getDeclaringClass(), _ -> new HashMap<>()).put(field,
                                    new ConditionalRuntimeValue<>(data.getDynamicAccessMetadata(), original));
                }
            }
        });
        return Collections.unmodifiableMap(registeredFields);
    }

    @Override
    public Map<AnalysisType, Map<AnalysisMethod, ConditionalRuntimeValue<ResolvedJavaMethod>>> getReflectionExecutables() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisType, Map<AnalysisMethod, ConditionalRuntimeValue<ResolvedJavaMethod>>> registeredMethods = new HashMap<>();
        methods.forEach((method, data) -> {
            if (data.isRegisteredAs(QUERIED)) {
                ResolvedJavaMethod original = OriginalMethodProvider.getOriginalMethod(method);
                if (original != null) {
                    registeredMethods.computeIfAbsent(method.getDeclaringClass(), _ -> new HashMap<>()).put(method,
                                    new ConditionalRuntimeValue<>(data.getDynamicAccessMetadata(), original));
                }
            }
        });
        return Collections.unmodifiableMap(registeredMethods);
    }

    @Override
    public JavaConstant getAccessor(AnalysisMethod method) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        if (!methods.containsKey(method) || !methods.get(method).isRegisteredAs(ACCESSED)) {
            return JavaConstant.NULL_POINTER;
        }
        return ImageSingletons.lookup(ReflectionFeature.class).getOrCreateAccessor(method);
    }

    @Override
    public Set<ResolvedJavaField> getHidingReflectionFields() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Set<ResolvedJavaField> hidingFields = new HashSet<>();
        fields.forEach((field, data) -> {
            if (data.hiding) {
                hidingFields.add(field);
            }
        });
        return Collections.unmodifiableSet(hidingFields);
    }

    @Override
    public Set<ResolvedJavaMethod> getHidingReflectionMethods() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Set<ResolvedJavaMethod> hidingMethods = new HashSet<>();
        methods.forEach((method, data) -> {
            if (data.hiding) {
                hidingMethods.add(method);
            }
        });
        return Collections.unmodifiableSet(hidingMethods);
    }

    @Override
    public List<? extends ResolvedJavaRecordComponent> getRecordComponents(AnalysisType type) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        TypeData data = types.get(type);
        if (data == null || !data.isRegisteredAs(ACCESSED) || data.getRecordComponentLookupError() != null) {
            return null;
        }
        return type.getRecordComponents();
    }

    public RuntimeDynamicAccessMetadata getTypeMetadata(AnalysisType type) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return types.get(type).dynamicAccess;
    }

    public RuntimeDynamicAccessMetadata getUnsafeAllocationMetadata(AnalysisType type) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return types.get(type).unsafeAllocatedDynamicAccess;
    }

    @Override
    public void registerHeapDynamicHub(ResolvedJavaType type, ScanReason reason) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        registerClass(unconditional(), NONE, type, false);
    }

    @Override
    public boolean hasHeapDynamicHub(AnalysisType type) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        TypeData data = types.get(type);
        return data != null && data.inHeap;
    }

    @Override
    public void registerHeapReflectionField(JavaConstant reflectField, ScanReason reason) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        registerField(unconditional(), NONE, false, GuestAccess.get().asResolvedJavaField(reflectField));
    }

    @Override
    public void registerHeapReflectionExecutable(JavaConstant reflectExecutable, ScanReason reason) {
        guaranteeRuntimeMetadataEncodingNotComplete();
        ResolvedJavaMethod method = GuestAccess.get().asResolvedJavaMethod(reflectExecutable);
        if (method.isConstructor() &&
                        ReflectionSubstitutionSupport.singleton().isCustomSerializationConstructor(reflectExecutable)) {
            /*
             * Constructors created by Constructor.newWithAccessor are indistinguishable from an
             * equivalent constructor with a "correct" accessor, and as such could hide this
             * constructor from reflection queries. We therefore exclude such constructors from the
             * internal reflection metadata.
             */
            return;
        }
        registerMethod(unconditional(), NONE, false, method);
    }

    @Override
    public Map<AnalysisField, ResolvedJavaField> getHeapReflectionFields() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisField, ResolvedJavaField> heapFields = new HashMap<>();
        fields.forEach((field, data) -> {
            if (data.inHeap) {
                heapFields.put(field, OriginalFieldProvider.getOriginalField(field));
            }
        });
        return Collections.unmodifiableMap(heapFields);
    }

    @Override
    public Map<AnalysisMethod, ResolvedJavaMethod> getHeapReflectionExecutables() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisMethod, ResolvedJavaMethod> heapMethods = new HashMap<>();
        methods.forEach((method, data) -> {
            if (data.inHeap) {
                heapMethods.put(method, OriginalMethodProvider.getOriginalMethod(method));
            }
        });
        return Collections.unmodifiableMap(heapMethods);
    }

    @Override
    public Map<AnalysisType, Set<String>> getNegativeFieldQueries() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return Collections.emptyMap();
    }

    @Override
    public Map<AnalysisType, Set<AnalysisMethod.Signature>> getNegativeMethodQueries() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return Collections.emptyMap();
    }

    @Override
    public Map<AnalysisType, Set<AnalysisType[]>> getNegativeConstructorQueries() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return Collections.emptyMap();
    }

    @Override
    public Map<AnalysisType, Throwable> getClassLookupErrors() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisType, Throwable> classLookupExceptions = new HashMap<>();
        types.forEach((type, data) -> {
            LinkageError error = data.getClassLookupError();
            if (error != null) {
                classLookupExceptions.put(type, error);
            }
        });
        return Collections.unmodifiableMap(classLookupExceptions);
    }

    @Override
    public Map<AnalysisType, Throwable> getDeclaredFieldLookupErrors() {
        return getLookupErrors(TypeData::getDeclaredFieldLookupError);
    }

    @Override
    public Map<AnalysisType, Throwable> getPublicFieldLookupErrors() {
        return getLookupErrors(TypeData::getPublicFieldLookupError);
    }

    @Override
    public Map<AnalysisType, Throwable> getDeclaredMethodLookupErrors() {
        return getLookupErrors(TypeData::getDeclaredMethodLookupError);
    }

    @Override
    public Map<AnalysisType, Throwable> getPublicMethodLookupErrors() {
        return getLookupErrors(TypeData::getPublicMethodLookupError);
    }

    @Override
    public Map<AnalysisType, Throwable> getDeclaredConstructorLookupErrors() {
        return getLookupErrors(TypeData::getDeclaredConstructorLookupError);
    }

    @Override
    public Map<AnalysisType, Throwable> getPublicConstructorLookupErrors() {
        return getLookupErrors(TypeData::getPublicConstructorLookupError);
    }

    private Map<AnalysisType, Throwable> getLookupErrors(Function<TypeData, LinkageError> errorGetter) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisType, Throwable> lookupExceptions = new HashMap<>();
        types.forEach((type, data) -> {
            LinkageError error = errorGetter.apply(data);
            if (error != null) {
                lookupExceptions.put(type, error);
            }
        });
        return Collections.unmodifiableMap(lookupExceptions);
    }

    @Override
    public Map<AnalysisType, Throwable> getRecordComponentLookupErrors() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        Map<AnalysisType, Throwable> recordComponentLookupExceptions = new HashMap<>();
        types.forEach((type, data) -> {
            LinkageError error = data.getRecordComponentLookupError();
            if (error != null) {
                recordComponentLookupExceptions.put(type, error);
            }
        });
        return Collections.unmodifiableMap(recordComponentLookupExceptions);
    }

    private static final AnnotationValue[] NO_ANNOTATIONS = new AnnotationValue[0];

    public AnnotationValue[] getAnnotationData(Annotated element) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return filteredAnnotations.getOrDefault(element, NO_ANNOTATIONS);
    }

    private static final AnnotationValue[][] NO_PARAMETER_ANNOTATIONS = new AnnotationValue[0][0];

    public AnnotationValue[][] getParameterAnnotationData(AnalysisMethod element) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return filteredParameterAnnotations.getOrDefault(element, NO_PARAMETER_ANNOTATIONS);
    }

    private static final TypeAnnotationValue[] NO_TYPE_ANNOTATIONS = new TypeAnnotationValue[0];

    public TypeAnnotationValue[] getTypeAnnotationData(Annotated element) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return filteredTypeAnnotations.getOrDefault(element, NO_TYPE_ANNOTATIONS);
    }

    public Object getAnnotationDefaultData(AnalysisMethod element) {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return GuestAnnotationAccess.getAnnotationDefaultValue(element);
    }

    @Override
    public Set<String> getKnownClassNames() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        var knownClassNames = filterElements(types).stream()
                        .map(AnalysisType::toClassName)
                        .collect(Collectors.toSet());
        knownClassNames.addAll(negativeClassLookups);
        return knownClassNames;
    }

    @Override
    public int getReflectionClassesCount() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return countElements(types);
    }

    @Override
    public int getReflectionMethodsCount() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return countElements(methods);
    }

    @Override
    public int getReflectionFieldsCount() {
        guaranteeAnalysisFinishedAndRuntimeMetadataEncodingNotComplete();
        return countElements(fields);
    }

    private static <T extends AnalysisElement> Set<T> filterElements(Map<T, ? extends ElementData> elements) {
        return elements.entrySet().stream()
                        .filter(e -> e.getValue().isRegisteredAs(ACCESSED))
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toUnmodifiableSet());
    }

    private static int countElements(Map<? extends AnalysisElement, ? extends ElementData> elements) {
        return filterElements(elements).size();
    }

    private record LayeredReflectionDataSnapshot(Map<Integer, ConfigurationMemberAccessibility> registeredTypes,
                    Map<Integer, ConfigurationMemberAccessibility> registeredMethods,
                    Map<Integer, ConfigurationMemberAccessibility> registeredFields, Set<String> registeredTypeNames,
                    Set<Integer> unsafeAllocatedTypes) {
        static LayeredReflectionDataSnapshot create(Map<AnalysisType, TypeData> types, Map<AnalysisMethod, ElementData> methods, Map<AnalysisField, ElementData> fields,
                        Set<String> negativeClassLookups) {
            return new LayeredReflectionDataSnapshot(
                            getRegisteredElementsMap(types, AnalysisType::getId, d -> d.isRegisteredAs(QUERIED)),
                            getRegisteredElementsMap(methods, AnalysisMethod::getId, d -> d.isRegisteredAs(QUERIED)),
                            getRegisteredElementsMap(fields, AnalysisField::getId, d -> d.isRegisteredAs(QUERIED)),
                            Set.copyOf(negativeClassLookups),
                            getRegisteredElementIds(types, AnalysisType::getId, d -> d.unsafeAllocatedDynamicAccess != null));
        }

        private static <T, D extends ElementData> Map<Integer, ConfigurationMemberAccessibility> getRegisteredElementsMap(Map<T, D> elements, Function<T, Integer> getId, Predicate<D> filter) {
            return elements.entrySet().stream()
                            .filter(e -> filter.test(e.getValue()))
                            .collect(Collectors.toUnmodifiableMap(e -> getId.apply(e.getKey()), e -> e.getValue().getAccessibility()));
        }

        private static <T, D extends ElementData> Set<Integer> getRegisteredElementIds(Map<T, D> elements, Function<T, Integer> getId, Predicate<D> filter) {
            return elements.entrySet().stream()
                            .filter(e -> filter.test(e.getValue()))
                            .map(e -> getId.apply(e.getKey()))
                            .collect(Collectors.toUnmodifiableSet());
        }
    }

    public static class TestBackdoor {
        public static void registerField(ReflectionDataBuilder reflectionDataBuilder, ConfigurationMemberAccessibility accessibility, Field field) {
            reflectionDataBuilder.registerField(unconditional(), accessibility, false, GuestAccess.get().lookupField(field));
        }
    }

    private static final class TypeData extends ElementData {
        RuntimeDynamicAccessMetadata unsafeAllocatedDynamicAccess = null;
        /*
         * These flags are set to true when a class is not registered for reflection, but its
         * methods or fields are, to ensure that individual queries on the type return the correct
         * answer.
         */
        private boolean methodsRegistered = false;
        private boolean constructorsRegistered = false;
        private boolean fieldsRegistered = false;
        private boolean reachabilityHandlerRegistered = false;
        /*
         * Linkage errors caught when registering class metadata need to be stored in the image and
         * rethrown at runtime.
         */
        private LookupErrors lookupErrors = null;

        private synchronized LookupErrors lookupErrors() {
            if (lookupErrors == null) {
                lookupErrors = new LookupErrors();
            }
            return lookupErrors;
        }

        void registerLinkageError(LinkageError error) {
            if (error != null) {
                lookupErrors().linkageError = error;
            }
        }

        boolean hasLinkageError() {
            return lookupErrors != null && lookupErrors.linkageError != null;
        }

        void registerClassLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().classLookupLinkageError = error;
            }
        }

        void registerDeclaredFieldLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().declaredFieldLookupLinkageError = error;
            }
        }

        void registerPublicFieldLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().publicFieldLookupLinkageError = error;
            }
        }

        void registerDeclaredMethodLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().declaredMethodLookupLinkageError = error;
            }
        }

        void registerPublicMethodLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().publicMethodLookupLinkageError = error;
            }
        }

        void registerDeclaredConstructorLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().declaredConstructorLookupLinkageError = error;
            }
        }

        void registerPublicConstructorLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().publicConstructorLookupLinkageError = error;
            }
        }

        void registerRecordComponentLookupError(LinkageError error) {
            if (error != null) {
                lookupErrors().recordComponentLookupLinkageError = error;
            }
        }

        LinkageError getClassLookupError() {
            return lookupErrors != null ? lookupErrors.classLookupLinkageError : null;
        }

        LinkageError getDeclaredFieldLookupError() {
            return lookupErrors != null ? lookupErrors.getDeclaredFieldLookupError() : null;
        }

        LinkageError getPublicFieldLookupError() {
            return lookupErrors != null ? lookupErrors.getPublicFieldLookupError() : null;
        }

        LinkageError getDeclaredMethodLookupError() {
            return lookupErrors != null ? lookupErrors.getDeclaredMethodLookupError() : null;
        }

        LinkageError getPublicMethodLookupError() {
            return lookupErrors != null ? lookupErrors.getPublicMethodLookupError() : null;
        }

        LinkageError getDeclaredConstructorLookupError() {
            return lookupErrors != null ? lookupErrors.getDeclaredConstructorLookupError() : null;
        }

        LinkageError getPublicConstructorLookupError() {
            return lookupErrors != null ? lookupErrors.getPublicConstructorLookupError() : null;
        }

        LinkageError getRecordComponentLookupError() {
            return lookupErrors != null ? lookupErrors.getRecordComponentLookupError() : null;
        }

        void updateUnsafeAllocatedDynamicAccessMetadata(AccessCondition condition, boolean preserved) {
            boolean newPreserved = preserved || unsafeAllocatedDynamicAccess != null && unsafeAllocatedDynamicAccess.isPreserved();
            unsafeAllocatedDynamicAccess = RuntimeDynamicAccessMetadata.addCondition(unsafeAllocatedDynamicAccess, condition, true).withPreserved(newPreserved);
        }

        private static final class LookupErrors {
            private LinkageError linkageError;
            private LinkageError classLookupLinkageError;
            private LinkageError declaredFieldLookupLinkageError;
            private LinkageError publicFieldLookupLinkageError;
            private LinkageError declaredMethodLookupLinkageError;
            private LinkageError publicMethodLookupLinkageError;
            private LinkageError declaredConstructorLookupLinkageError;
            private LinkageError publicConstructorLookupLinkageError;
            private LinkageError recordComponentLookupLinkageError;

            LinkageError getDeclaredFieldLookupError() {
                return declaredFieldLookupLinkageError != null ? declaredFieldLookupLinkageError : linkageError;
            }

            LinkageError getPublicFieldLookupError() {
                return publicFieldLookupLinkageError != null ? publicFieldLookupLinkageError : linkageError;
            }

            LinkageError getDeclaredMethodLookupError() {
                return declaredMethodLookupLinkageError != null ? declaredMethodLookupLinkageError : linkageError;
            }

            LinkageError getPublicMethodLookupError() {
                return publicMethodLookupLinkageError != null ? publicMethodLookupLinkageError : linkageError;
            }

            LinkageError getDeclaredConstructorLookupError() {
                return declaredConstructorLookupLinkageError != null ? declaredConstructorLookupLinkageError : linkageError;
            }

            LinkageError getPublicConstructorLookupError() {
                return publicConstructorLookupLinkageError != null ? publicConstructorLookupLinkageError : linkageError;
            }

            LinkageError getRecordComponentLookupError() {
                return recordComponentLookupLinkageError != null ? recordComponentLookupLinkageError : linkageError;
            }
        }
    }

    private static class ElementData {
        private ConfigurationMemberAccessibility accessibility = null;
        RuntimeDynamicAccessMetadata dynamicAccess = null;
        boolean inHeap = false;
        boolean hiding = false;
        /* Preserve must stay visible to native tracing even with explicit metadata for the same
         * element. */
        /* Query metadata keeps members discoverable but must not satisfy guarded access. */
        boolean accessMetadata = false;
        private RuntimeDynamicAccessMetadata queryMetadata;

        ConfigurationMemberAccessibility registerAs(ConfigurationMemberAccessibility newAccessibility) {
            ConfigurationMemberAccessibility previous = accessibility;
            if (previous == null || !previous.includes(newAccessibility)) {
                accessibility = newAccessibility;
            }
            return previous;
        }

        boolean isRegisteredAs(ConfigurationMemberAccessibility target) {
            return accessibility != null && accessibility.includes(target);
        }

        ConfigurationMemberAccessibility getAccessibility() {
            return accessibility;
        }

        void updateDynamicAccessMetadata(AccessCondition condition, boolean preserved, ConfigurationMemberAccessibility newAccessibility) {
            queryMetadata = RuntimeDynamicAccessMetadata.addCondition(queryMetadata, condition, true);
            boolean accessRegistration = newAccessibility.includes(ACCESSED);
            if (dynamicAccess == null || accessRegistration && !accessMetadata) {
                dynamicAccess = null;
            }
            if (!accessRegistration && accessMetadata) {
                return;
            }
            boolean metadataPreserved = preserved || dynamicAccess != null && dynamicAccess.isPreserved();
            if (accessRegistration) {
                accessMetadata = true;
            }
            dynamicAccess = RuntimeDynamicAccessMetadata.addCondition(dynamicAccess, condition, true).withPreserved(metadataPreserved);
        }

        RuntimeDynamicAccessMetadata getDynamicAccessMetadata() {
            VMError.guarantee((dynamicAccess != null) == isRegisteredAs(QUERIED), "Dynamic access metadata should be present on queried elements");
            return dynamicAccess != null ? dynamicAccess.withQueryConditions(queryMetadata) : RuntimeDynamicAccessMetadata.alwaysAvailable(false);
        }
    }

    private Collection<AnalysisType> filterClasses(ResolvedJavaType[] classes) {
        Set<AnalysisType> analysisTypes = new HashSet<>();
        for (ResolvedJavaType clazz : classes) {
            try {
                AnalysisType type = metaAccess.getUniverse().lookup(clazz);
                if (type != null) {
                    analysisTypes.add(type);
                }
            } catch (UnsupportedFeatureException e) {
                // ignore
            }
        }
        return analysisTypes;
    }

    private Collection<AnalysisType> getNestMembers(AnalysisType type) {
        return OriginalClassProvider.getOriginalType(type) != null ? filterClasses(GuestAccess.get().getNestMembers(type)) : Collections.singleton(type);
    }

    private Collection<AnalysisType> getExceptionTypes(AnalysisMethod method) {
        return filterClasses(JVMCIReflectionUtil.getExceptionTypes(method));
    }

    private AnalysisType getProxyType(AnalysisType intf) {
        try {
            return metaAccess.getUniverse().lookup(ProxyRegistry.getProxyType(intf));
        } catch (LinkageError e) {
            return null;
        }
    }

    /**
     * Returns the field whose generic signature describes {@code field} at run time, or null if
     * there is no reflective representation.
     *
     * Implementation-side fields of a substituted class unwrap to the field declared in the
     * substitution class. That declaration's generic signature can reference substitution types or
     * type variables that have no runtime identity, while the declaring class reported at run time
     * is the original class. Deriving the signature from the original declaration keeps the encoded
     * signature resolvable against the runtime declaring class.
     */
    public static ResolvedJavaField getGenericSignatureDeclaration(AnalysisField field) {
        if (GuestAnnotationAccess.isAnnotationPresent(field.getDeclaringClass(), TargetClass.class)) {
            ResolvedJavaType originalDeclaringType = OriginalClassProvider.getOriginalType(field.getDeclaringClass());
            ResolvedJavaField originalField = originalDeclaringType == null ? null
                            : JVMCIReflectionUtil.getUniqueDeclaredField(true, originalDeclaringType, field.getName());
            if (originalField != null) {
                return originalField;
            }
        }
        return OriginalFieldProvider.getOriginalField(field);
    }

    @AutomaticallyRegisteredImageSingleton(onlyWith = BuildingImageLayerPredicate.class)
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = LayeredReflectionDataBuilder.LayeredCallbacks.class)
    public static class LayeredReflectionDataBuilder {
        public static final String TYPES = "types";
        public static final String METHODS = "methods";
        public static final String FIELDS = "fields";
        public static final String TYPE_NAMES = "type names";
        public static final String UNSAFE_ALLOCATED_TYPES = "unsafe allocated types";
        public static final String REFLECTION_DATA_BUILDER = "reflection data builder";
        /**
         * The types registered for reflection in the previous layers. The map contains type ids
         * and their registration metadata.
         */
        private final Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredTypes;
        /**
         * The methods registered for reflection in the previous layers. The map contains method ids
         * and their registration metadata.
         */
        private final Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredMethods;
        /**
         * The fields registered for reflection in the previous layers. The map contains field ids
         * and their registration metadata.
         */
        private final Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredFields;
        /**
         * The class names registered in previous layers.
         */
        private final Set<String> previousLayerRegisteredTypeNames;
        /**
         * The types registered for unsafe allocation in previous layers. The set contains the type
         * ids.
         */
        private final Set<Integer> previousLayerUnsafe;

        public LayeredReflectionDataBuilder() {
            this(Map.of(), Map.of(), Map.of(), Set.of(), Set.of());
        }

        private LayeredReflectionDataBuilder(Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredTypes,
                        Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredMethods,
                        Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredFields,
                        Set<String> previousLayerRegisteredTypeNames,
                        Set<Integer> previousLayerUnsafe) {
            this.previousLayerRegisteredTypes = previousLayerRegisteredTypes;
            this.previousLayerRegisteredMethods = previousLayerRegisteredMethods;
            this.previousLayerRegisteredFields = previousLayerRegisteredFields;
            this.previousLayerRegisteredTypeNames = previousLayerRegisteredTypeNames;
            this.previousLayerUnsafe = previousLayerUnsafe;
        }

        public static LayeredReflectionDataBuilder singleton() {
            return ImageSingletons.lookup(LayeredReflectionDataBuilder.class);
        }

        public boolean isTypeRegistered(AnalysisType analysisType, ConfigurationMemberAccessibility accessibility) {
            return isElementRegistered(previousLayerRegisteredTypes, analysisType, analysisType.getId(), accessibility);
        }

        public boolean isMethodRegistered(AnalysisMethod analysisMethod, ConfigurationMemberAccessibility accessibility) {
            return isElementRegistered(previousLayerRegisteredMethods, analysisMethod.getDeclaringClass(), analysisMethod.getId(), accessibility);
        }

        public boolean isFieldRegistered(AnalysisField analysisField, ConfigurationMemberAccessibility accessibility) {
            return isElementRegistered(previousLayerRegisteredFields, analysisField.getDeclaringClass(), analysisField.getId(), accessibility);
        }

        private static boolean isElementRegistered(Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredElements, AnalysisType declaringClass, int elementId,
                        ConfigurationMemberAccessibility accessibility) {
            /* NONE records that an element is in the current layer's heap, so it cannot be deduplicated across layers. */
            if (accessibility == NONE) {
                return false;
            }
            if (declaringClass.isInSharedLayer() && previousLayerRegisteredElements.containsKey(elementId)) {
                ConfigurationMemberAccessibility previousAccessibility = previousLayerRegisteredElements.get(elementId);
                return previousAccessibility.includes(accessibility);
            }
            return false;
        }

        public boolean isTypeNameRegistered(String name) {
            return previousLayerRegisteredTypeNames.contains(name);
        }

        public boolean isTypeUnsafeAllocated(AnalysisType analysisType) {
            return previousLayerUnsafe.contains(analysisType.getId());
        }

        private static String getElementKeyName(String element) {
            return REFLECTION_DATA_BUILDER + " " + element;
        }

        static class LayeredCallbacks extends SingletonLayeredCallbacksSupplier {

            @Override
            public LayeredCallbacksSingletonTrait getLayeredCallbacksTrait() {
                return new LayeredCallbacksSingletonTrait(new SingletonLayeredCallbacks<LayeredReflectionDataBuilder>() {
                    private static void persistRegisteredElements(Map<Integer, ConfigurationMemberAccessibility> registeredElements, ImageSingletonWriter writer, String element) {
                        List<Map.Entry<Integer, ConfigurationMemberAccessibility>> entries = registeredElements.entrySet().stream().toList();
                        writer.writeIntList(getElementKeyName(element), entries.stream().map(Map.Entry::getKey).toList());
                        writer.writeIntList(getElementKeyName(element + " accessibility"), entries.stream().map(e -> e.getValue().ordinal()).toList());
                    }

                    @Override
                    public LayeredPersistFlags doPersist(ImageSingletonWriter writer, LayeredReflectionDataBuilder singleton) {
                        ReflectionDataBuilder reflectionDataBuilder = (ReflectionDataBuilder) ImageSingletons.lookup(RuntimeReflectionSupport.class);
                        LayeredReflectionDataSnapshot snapshot = reflectionDataBuilder.getLayeredReflectionDataSnapshot();
                        persistRegisteredElements(snapshot.registeredTypes, writer, TYPES);
                        persistRegisteredElements(snapshot.registeredMethods, writer, METHODS);
                        persistRegisteredElements(snapshot.registeredFields, writer, FIELDS);
                        writer.writeStringList(getElementKeyName(TYPE_NAMES), snapshot.registeredTypeNames.stream().toList());
                        writer.writeIntList(getElementKeyName(UNSAFE_ALLOCATED_TYPES), snapshot.unsafeAllocatedTypes.stream().toList());
                        return LayeredPersistFlags.CREATE;
                    }

                    @Override
                    public Class<? extends LayeredSingletonInstantiator<?>> getSingletonInstantiator() {
                        return SingletonInstantiator.class;
                    }
                });
            }

            static class SingletonInstantiator implements SingletonLayeredCallbacks.LayeredSingletonInstantiator<LayeredReflectionDataBuilder> {

                private static <T> Set<T> loadRegisteredElementsSet(String element, Function<String, List<T>> reader) {
                    Set<T> previousLayerRegisteredElements = new HashSet<>(reader.apply(getElementKeyName(element)));
                    return Collections.unmodifiableSet(previousLayerRegisteredElements);
                }

                private static Map<Integer, ConfigurationMemberAccessibility> loadRegisteredElementsMap(String element, ImageSingletonLoader loader) {
                    List<Integer> elementIds = loader.readIntList(getElementKeyName(element));
                    List<Integer> accessibilityOrdinals = loader.readIntList(getElementKeyName(element + " accessibility"));
                    VMError.guarantee(elementIds.size() == accessibilityOrdinals.size(),
                                    "Mismatched layered reflection %s metadata: ids=%s accessibilities=%s", element, elementIds.size(), accessibilityOrdinals.size());

                    Map<Integer, ConfigurationMemberAccessibility> previousLayerRegisteredElements = new HashMap<>();
                    for (int i = 0; i < elementIds.size(); i++) {
                        int accessibilityOrdinal = accessibilityOrdinals.get(i);
                        VMError.guarantee(accessibilityOrdinal >= 0 && accessibilityOrdinal < ConfigurationMemberAccessibility.values().length,
                                        "Invalid layered reflection %s accessibility ordinal: %s", element, accessibilityOrdinal);
                        previousLayerRegisteredElements.put(elementIds.get(i), ConfigurationMemberAccessibility.values()[accessibilityOrdinal]);
                    }
                    return Collections.unmodifiableMap(previousLayerRegisteredElements);
                }

                @Override
                public LayeredReflectionDataBuilder createFromLoader(ImageSingletonLoader loader) {
                    var previousLayerRegisteredTypes = loadRegisteredElementsMap(TYPES, loader);
                    var previousLayerRegisteredMethods = loadRegisteredElementsMap(METHODS, loader);
                    var previousLayerRegisteredFields = loadRegisteredElementsMap(FIELDS, loader);
                    var previousLayerRegisteredTypeNames = loadRegisteredElementsSet(TYPE_NAMES, loader::readStringList);
                    var previousLayerUnsafe = loadRegisteredElementsSet(UNSAFE_ALLOCATED_TYPES, loader::readIntList);
                    return new LayeredReflectionDataBuilder(previousLayerRegisteredTypes, previousLayerRegisteredMethods, previousLayerRegisteredFields, previousLayerRegisteredTypeNames,
                                    previousLayerUnsafe);
                }
            }
        }
    }
}
