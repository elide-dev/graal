/*
 * Copyright (c) 2021, 2021, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.code;

import com.oracle.svm.core.compress.CompressedBlob;
import com.oracle.svm.core.compress.HeapBlobProfile;
import static com.oracle.svm.core.code.RuntimeMetadataDecoderImpl.FIRST_ERROR_INDEX;
import static com.oracle.svm.core.code.RuntimeMetadataDecoderImpl.NULL_OBJECT;
import static com.oracle.svm.core.code.RuntimeMetadataDecoderImpl.encodeModifiersWord;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_FLAGS_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_NEST_MEMBERS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_PERMITTED_SUBCLASSES_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.ALL_SIGNERS_FLAG;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.CLASS_ACCESS_FLAGS_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.COMPLETE_FLAG_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.HIDING_FLAG_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.IN_HEAP_FLAG_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.NEGATIVE_FLAG_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.NO_DATA;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.PRESERVED_FLAG_MASK;
import static com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder.SEPARATE_QUERY_CONDITIONS;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.AccessibleObjectMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.ClassMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.ConstructorMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.ExecutableMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.FieldMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.MethodMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.RecordComponentMetadata;
import static com.oracle.svm.hosted.code.ReflectionRuntimeMetadata.ReflectParameterMetadata;

import java.lang.annotation.Inherited;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import org.graalvm.collections.EconomicSet;
import org.graalvm.collections.Pair;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.graal.pointsto.infrastructure.WrappedElement;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.graal.pointsto.meta.BaseLayerType;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.code.CodeInfoEncoder;
import com.oracle.svm.core.code.RuntimeMetadataDecoderImpl;
import com.oracle.svm.core.code.RuntimeMetadataEncoding;
import com.oracle.svm.core.configure.ConditionalRuntimeValue;
import com.oracle.svm.core.encoder.SymbolEncoder;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.hosted.compress.BlobCompressor;
import com.oracle.svm.core.util.ByteArrayReader;
import com.oracle.svm.guest.staging.configure.RuntimeDynamicAccessMetadata;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.guest.staging.reflect.target.EncodedRuntimeMetadataSupplier;
import com.oracle.svm.hosted.DeleteGuestValue;
import com.oracle.svm.hosted.DynamicAccessSupport;
import com.oracle.svm.hosted.image.NativeImageCodeCache.ReflectionMetadataEncoderFactory;
import com.oracle.svm.hosted.image.NativeImageCodeCache.RuntimeMetadataEncoder;
import com.oracle.svm.hosted.imagelayer.SVMImageLayerSingletonLoader;
import com.oracle.svm.hosted.imagelayer.SVMImageSingletonWriter;
import com.oracle.svm.hosted.imagelayer.SnapshotWriters;
import com.oracle.svm.hosted.meta.HostedClass;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.reflect.GuestClassQueries.GuestLinkageError;
import com.oracle.svm.hosted.reflect.ReflectionDataBuilder;
import com.oracle.svm.hosted.snapshot.util.SnapshotPrimitiveList.Bool;
import com.oracle.svm.hosted.snapshot.util.SnapshotPrimitiveList.Int;
import com.oracle.svm.hosted.substitute.DeletedElementException;
import com.oracle.svm.hosted.substitute.SubstitutionReflectivityFilter;
import com.oracle.svm.jvmci.shared.meta.SharedField;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.ImageSingletonLoader;
import com.oracle.svm.shared.singletons.ImageSingletonWriter;
import com.oracle.svm.shared.singletons.LayeredPersistFlags;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.LayeredCallbacksSingletonTrait;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacksSupplier;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.annotation.AnnotationValue;
import jdk.graal.compiler.annotation.TypeAnnotationValue;
import jdk.graal.compiler.api.replacements.SnippetReflectionProvider;
import jdk.graal.compiler.core.common.util.TypeConversion;
import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.internal.reflect.Reflection;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaRecordComponent;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.annotation.Annotated;

/**
 * The runtime metadata encoder creates metadata for reflection objects (classes, fields, methods
 * and constructors), as well as for annotations and other objects queried from the VM to enable
 * their creation at runtime. The metadata related to classes is encoded in a single byte array (see
 * {@link RuntimeMetadataEncoding}), with the index into this array saved in the corresponding
 * {@link DynamicHub}. The metadata for reflection objects already present in the image heap is
 * encoded directly as byte arrays into the corresponding object through field recomputations.
 *
 * Method, field and constructor metadata can be complete, meaning it can be used to recreate a
 * working object of the corresponding type, or not, meaning it only holds the element's signature.
 * The incomplete form is used to implement hiding methods, which are methods that are not
 * registered for reflection but override a registered method, and as such should be seen by the JDK
 * code determining which superclass methods to include in a certain class (see
 * {@link Class#getMethods()}).
 *
 * Emitting the metadata happens in two phases. In the first phase, the string and class encoders
 * are filled with the necessary values (in the {@code #add*Metadata} functions). In a second phase,
 * the values are encoded into their intended byte arrays (see
 * {@link RuntimeMetadataEncoder#encodeAllAndInstall()}).
 *
 * The metadata encoding format is detailed in {@link RuntimeMetadataDecoderImpl}.
 */
public class RuntimeMetadataEncoderImpl implements RuntimeMetadataEncoder {

    private static final ScanReason RUNTIME_METADATA_CONSTANT = new OtherReason("Object referenced from runtime metadata");

    @AutomaticallyRegisteredImageSingleton(ReflectionMetadataEncoderFactory.class)
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    static class Factory implements ReflectionMetadataEncoderFactory {
        @Override
        public RuntimeMetadataEncoder create(SnippetReflectionProvider snippetReflection, CodeInfoEncoder.Encoders encoders, HostedMetaAccess metaAccess) {
            return new RuntimeMetadataEncoderImpl(snippetReflection, encoders, metaAccess);
        }
    }

    private final GuestAccess guest = GuestAccess.get();
    private final AnalysisUniverse analysisUniverse;
    private final SnippetReflectionProvider snippetReflection;
    private final CodeInfoEncoder.Encoders encoders;
    private final HostedMetaAccess metaAccess;
    private final ImageHeapScanner heapScanner;
    private final ReflectionDataAccessors accessors;
    private ReflectionDataBuilder dataBuilder;
    private final SymbolEncoder symbolEncoder = SymbolEncoder.singleton();
    private final LayeredRuntimeMetadataSingleton layeredRuntimeMetadataSingleton;
    private TreeSet<HostedType> sortedTypes = new TreeSet<>(Comparator.comparingInt(HostedType::getTypeID));
    private Map<HostedType, ClassMetadata> classData = new HashMap<>();
    private Map<HostedType, Map<Object, FieldMetadata>> fieldData = new HashMap<>();
    private Map<HostedType, Map<Object, MethodMetadata>> methodData = new HashMap<>();
    private Map<HostedType, Map<Object, ConstructorMetadata>> constructorData = new HashMap<>();

    private Map<HostedType, Throwable> classLookupErrors = new HashMap<>();
    private Map<HostedType, MemberLookupErrors> fieldLookupErrors = new HashMap<>();
    private Map<HostedType, MemberLookupErrors> methodLookupErrors = new HashMap<>();
    private Map<HostedType, MemberLookupErrors> constructorLookupErrors = new HashMap<>();
    private Map<HostedType, Throwable> recordComponentLookupErrors = new HashMap<>();

    private EconomicSet<AccessibleObjectMetadata> heapData = EconomicSet.create();

    public RuntimeMetadataEncoderImpl(SnippetReflectionProvider snippetReflection, CodeInfoEncoder.Encoders encoders, HostedMetaAccess metaAccess) {
        this.snippetReflection = snippetReflection;
        this.encoders = encoders;
        this.metaAccess = metaAccess;
        this.analysisUniverse = ((AnalysisMetaAccess) metaAccess.getWrapped()).getUniverse();
        this.heapScanner = analysisUniverse.getHeapScanner();
        this.accessors = new ReflectionDataAccessors();
        this.dataBuilder = (ReflectionDataBuilder) ImageSingletons.lookup(RuntimeReflectionSupport.class);

        if (ImageLayerBuildingSupport.buildingInitialLayer()) {
            ImageSingletons.add(LayeredRuntimeMetadataSingleton.class, new LayeredRuntimeMetadataSingleton());
        }
        this.layeredRuntimeMetadataSingleton = ImageLayerBuildingSupport.buildingImageLayer() ? LayeredRuntimeMetadataSingleton.singleton() : null;
    }

    private void addType(HostedType type) {
        if (type.getWrapped().isReachable() && sortedTypes.add(type)) {
            encoders.addClass(type);
        }
    }

    private void registerClass(HostedType type, ClassMetadata metadata) {
        addType(type);
        classData.put(type, metadata);
    }

    private boolean buildingImageLayer() {
        return layeredRuntimeMetadataSingleton != null;
    }

    private void registerField(HostedType declaringType, Object field, FieldMetadata metadata) {
        if (buildingImageLayer() && !layeredRuntimeMetadataSingleton.shouldRegisterField(field, (AnalysisMetaAccess) metaAccess.getWrapped(), metadata)) {
            return;
        }
        addType(declaringType);
        FieldMetadata oldData = fieldData.computeIfAbsent(declaringType, _ -> new LinkedHashMap<>()).put(field, metadata);
        assert oldData == null;
    }

    private FieldMetadata[] getFields(HostedType declaringType) {
        Map<Object, FieldMetadata> metadata = fieldData.getOrDefault(declaringType, Collections.emptyMap());
        if (metadata.isEmpty()) {
            return new FieldMetadata[0];
        }
        ResolvedJavaField[] members = accessors.getDeclaredFields(declaringType);
        return sortElements(members, metadata).toArray(new FieldMetadata[0]);
    }

    /* Reflection keys preserve declaration order, while analysis methods identify substituted executables across layers. */
    private void registerMethod(HostedType declaringType, Object method, AnalysisMethod analysisMethod, MethodMetadata metadata) {
        if (buildingImageLayer() && !layeredRuntimeMetadataSingleton.shouldRegisterMethod(analysisMethod, metadata)) {
            return;
        }
        addType(declaringType);
        MethodMetadata oldData = methodData.computeIfAbsent(declaringType, _ -> new LinkedHashMap<>()).put(method, metadata);
        assert oldData == null;
    }

    /*
     * HotSpot can enumerate executables in different orders across builds. Sort a private
     * copy because the arrays from Class are shared with other reflection clients. The
     * existing bridge partition in sortElements still applies after ordering.
     */
    private static int compareExecutables(ResolvedJavaMethod left, ResolvedJavaMethod right) {
        int result = left.getName().compareTo(right.getName());
        return result != 0 ? result : left.getSignature().toMethodDescriptor().compareTo(right.getSignature().toMethodDescriptor());
    }

    private MethodMetadata[] getMethods(HostedType declaringType) {
        Map<Object, MethodMetadata> metadata = methodData.getOrDefault(declaringType, Collections.emptyMap());
        if (metadata.isEmpty()) {
            return new MethodMetadata[0];
        }
        ResolvedJavaMethod[] members = accessors.getDeclaredMethods(declaringType);
        if (metadata.size() > 1) {
            members = members.clone();
            Arrays.sort(members, RuntimeMetadataEncoderImpl::compareExecutables);
        }
        return sortElements(members, metadata).toArray(new MethodMetadata[0]);
    }

    private void registerConstructor(HostedType declaringType, Object constructor, AnalysisMethod analysisMethod, ConstructorMetadata metadata) {
        if (buildingImageLayer() && !layeredRuntimeMetadataSingleton.shouldRegisterMethod(analysisMethod, metadata)) {
            return;
        }
        addType(declaringType);
        ConstructorMetadata oldData = constructorData.computeIfAbsent(declaringType, _ -> new LinkedHashMap<>()).put(constructor, metadata);
        assert oldData == null;
    }

    private ConstructorMetadata[] getConstructors(HostedType declaringType) {
        Map<Object, ConstructorMetadata> metadata = constructorData.getOrDefault(declaringType, Collections.emptyMap());
        if (metadata.isEmpty()) {
            return new ConstructorMetadata[0];
        }
        ResolvedJavaMethod[] members = accessors.getDeclaredConstructors(declaringType);
        if (metadata.size() > 1) {
            members = members.clone();
            Arrays.sort(members, RuntimeMetadataEncoderImpl::compareExecutables);
        }
        return sortElements(members, metadata).toArray(new ConstructorMetadata[0]);
    }

    /* Sort elements in the same order as the JCK */
    private static <T, M> List<M> sortElements(T[] jdkElements, Map<T, M> metadata) {
        List<M> orderedElements = new ArrayList<>();
        List<M> trailingElements = new ArrayList<>();
        for (T element : jdkElements) {
            if (metadata.containsKey(element)) {
                M elementMetadata = metadata.remove(element);
                if (element instanceof ResolvedJavaMethod method && method.isBridge()) {
                    trailingElements.add(elementMetadata);
                } else {
                    orderedElements.add(elementMetadata);
                }
            }
        }
        /* Keep registration order for non-reflection entries, which have no JDK declaration order. */
        orderedElements.addAll(metadata.values());
        orderedElements.addAll(trailingElements);
        return orderedElements;
    }

    private record ClassQueries(JavaConstant javaClass, int enabledQueries, ResolvedJavaType[] nestMembers, int accessFlags, InvocationException failure) {
    }

    private ClassQueries queryClass(HostedType type) {
        JavaConstant javaClass = JVMCIReflectionUtil.asReflectionConstant(guest, type);
        int enabled = dataBuilder.getEnabledReflectionQueries(type.getWrapped());
        try {
            ResolvedJavaType[] members = (enabled & ALL_NEST_MEMBERS_FLAG) != 0 ? guest.getNestMembers(type) : null;
            int flags = guest.invokeStatic(accessors.getClassAccessFlags, javaClass).asInt();
            return new ClassQueries(javaClass, enabled, members, flags, null);
        } catch (InvocationException failure) {
            // Propagate guest failures in hosted type order, regardless of worker completion order.
            return new ClassQueries(javaClass, enabled, null, 0, failure);
        }
    }

    @Override
    public void addClassesMetadata(List<HostedType> types, Function<HostedType, ResolvedJavaType[]> innerClasses) {
        if (!guest.isFullyIsolated()) {
            RuntimeMetadataEncoder.super.addClassesMetadata(types, innerClasses);
            return;
        }
        // Only read guest data in parallel. Filtering can resolve analysis types, and the encoders
        // assign indexes on first use. Keep both on the publishing thread in hosted type order.
        final int batchSize = 1024;
        final int chunkSize = 32;
        for (int start = 0; start < types.size(); start += batchSize) {
            List<HostedType> batch = types.subList(start, Math.min(start + batchSize, types.size()));
            ClassQueries[] queries = new ClassQueries[batch.size()];
            IntStream.range(0, Math.ceilDiv(batch.size(), chunkSize)).parallel().forEach(chunk -> {
                try (var _ = guest.enterGuestScope()) {
                    int end = Math.min((chunk + 1) * chunkSize, batch.size());
                    for (int i = chunk * chunkSize; i < end; i++) {
                        queries[i] = queryClass(batch.get(i));
                    }
                }
            });
            for (int i = 0; i < batch.size(); i++) {
                HostedType type = batch.get(i);
                addClassMetadata(type, innerClasses.apply(type), queries[i]);
            }
        }
    }

    @Override
    public void addClassMetadata(HostedType type, ResolvedJavaType[] innerClasses) {
        addClassMetadata(type, innerClasses, null);
    }

    private void addClassMetadata(HostedType type, ResolvedJavaType[] innerClasses, ClassQueries queries) {
        AnalysisType analysisType = type.getWrapped();
        JavaConstant javaClass = queries == null ? JVMCIReflectionUtil.asReflectionConstant(guest, type) : queries.javaClass();
        Object enclosingMethodInfo = getEnclosingMethodInfo(javaClass, type);
        RecordComponentMetadata[] recordComponents = getRecordComponents(type);
        int enabledQueries = queries == null ? dataBuilder.getEnabledReflectionQueries(analysisType) : queries.enabledQueries();
        ResolvedJavaType[] permittedSubclasses = getPermittedSubclasses(type, enabledQueries);
        if (queries != null && queries.failure() != null) {
            throw queries.failure();
        }
        ResolvedJavaType[] nestMembers = queries == null ? getNestMembers(type, enabledQueries) : filterDeletedTypes(queries.nestMembers());
        JavaConstant[] signerConstants = getSigners(javaClass, enabledQueries);
        int classAccessFlags = (queries == null ? guest.invokeStatic(accessors.getClassAccessFlags, javaClass).asInt() : queries.accessFlags()) & CLASS_ACCESS_FLAGS_MASK;
        VMError.guarantee((classAccessFlags & enabledQueries) == 0);
        int flags = classAccessFlags | enabledQueries;
        RuntimeDynamicAccessMetadata dynamicAccess = dataBuilder.getTypeMetadata(analysisType);
        RuntimeDynamicAccessMetadata unsafeAllocation = dataBuilder.getUnsafeAllocationMetadata(analysisType);

        /* Register string and class values in annotations */
        encoders.addClass(type);
        if (enclosingMethodInfo instanceof Throwable) {
            registerError((Throwable) enclosingMethodInfo);
        } else {
            registerEnclosingMethodInfo((Object[]) enclosingMethodInfo);
        }
        HostedType[] innerTypes = registerClassValues(innerClasses);
        HostedType[] permittedSubtypes = (permittedSubclasses != null) ? registerClassValues(permittedSubclasses) : null;
        HostedType[] nestMemberTypes = (nestMembers != null) ? registerClassValues(nestMembers) : null;
        if (dynamicAccess != null) {
            for (ResolvedJavaType conditionType : DynamicAccessSupport.getTypesForEncoding(dynamicAccess)) {
                encoders.addClass(conditionType);
            }
        }
        if (unsafeAllocation != null) {
            for (ResolvedJavaType conditionType : DynamicAccessSupport.getTypesForEncoding(unsafeAllocation)) {
                encoders.addClass(conditionType);
            }
        }
        AnnotationValue[] annotations = registerAnnotationValues(analysisType);
        TypeAnnotationValue[] typeAnnotations = registerTypeAnnotationValues(analysisType);

        registerClass(type, new ClassMetadata(innerTypes, enclosingMethodInfo, recordComponents, permittedSubtypes, nestMemberTypes, signerConstants, flags, dynamicAccess, unsafeAllocation,
                        annotations, typeAnnotations));
    }

    private void addConstantObject(JavaConstant constant) {
        /* Adding an object to runtime metadata commits it to the final image heap. */
        encoders.objectConstants.addObject(heapScanner.markReachable(constant, RUNTIME_METADATA_CONSTANT));
    }

    private JavaConstant errorConstant(Throwable error) {
        if (error instanceof GuestLinkageError guestError) {
            return analysisUniverse.lookup(guestError.getException());
        } else if (error instanceof InvocationException guestError) {
            return analysisUniverse.lookup(guestError.getExceptionObject());
        }
        return snippetReflection.forObject(error);
    }

    private void registerError(Throwable error) {
        addConstantObject(errorConstant(error));
    }

    private Object getEnclosingMethodInfo(JavaConstant clazz, ResolvedJavaType type) {
        try {
            JavaConstant enclosing = guest.invoke(accessors.getEnclosingMethod, clazz);
            if (enclosing.isNull()) {
                return null;
            }
            var reflection = guest.getProviders().getConstantReflection();
            ResolvedJavaType owner = reflection.asJavaType(reflection.readArrayElement(enclosing, 0));
            String name = guest.asHostString(reflection.readArrayElement(enclosing, 1));
            String signature = guest.asHostString(reflection.readArrayElement(enclosing, 2));
            return new Object[]{owner, name == null ? null : symbolEncoder.encodeMethod(name, type), signature};
        } catch (InvocationException e) {
            if (guest.lookupType(LinkageError.class).isInstance(e.getExceptionObject())) {
                return e; /* Preserve the guest exception for rethrow at run time. */
            }
            throw e;
        }
    }

    private void registerEnclosingMethodInfo(Object[] enclosingMethodInfo) {
        if (enclosingMethodInfo == null) {
            return;
        }
        encoders.addClass((ResolvedJavaType) enclosingMethodInfo[0]);
        encoders.memberNames.addObject((String) enclosingMethodInfo[1]);
        encoders.otherStrings.addObject((String) enclosingMethodInfo[2]);
    }

    private static ResolvedJavaType[] getPermittedSubclasses(HostedType type, int enabledQueries) {
        if ((enabledQueries & ALL_PERMITTED_SUBCLASSES_FLAG) == 0) {
            return null;
        }
        List<? extends HostedType> permittedSubclasses = type.getPermittedSubclasses();
        if (permittedSubclasses == null) {
            return null;
        }
        ResolvedJavaType[] resolvedPermittedSubclasses = permittedSubclasses.stream().map(OriginalClassProvider::getOriginalType).toArray(ResolvedJavaType[]::new);
        return filterDeletedTypes(resolvedPermittedSubclasses);
    }

    private static ResolvedJavaType[] getNestMembers(HostedType type, int enabledQueries) {
        if ((enabledQueries & ALL_NEST_MEMBERS_FLAG) == 0) {
            return null;
        }
        return filterDeletedTypes(GuestAccess.get().getNestMembers(type));
    }

    private JavaConstant[] getSigners(JavaConstant clazz, int enabledQueries) {
        if ((enabledQueries & ALL_SIGNERS_FLAG) == 0) {
            return null;
        }
        JavaConstant signers = guest.invoke(accessors.getSigners, clazz);
        if (signers.isNull()) {
            return null;
        }
        return guest.asGuestArrayElements(signers, guest.lookupType(Object.class)).map(analysisUniverse::lookup).peek(this::addConstantObject).toArray(JavaConstant[]::new);
    }

    private static ResolvedJavaType[] filterDeletedTypes(ResolvedJavaType[] types) {
        if (types == null) {
            return null;
        }
        SubstitutionReflectivityFilter reflectivityFilter = SubstitutionReflectivityFilter.singleton();
        // Keep the class file order of nest members and permitted subclasses through filtering.
        Set<ResolvedJavaType> reachableTypes = new LinkedHashSet<>(); // noEconomicSet(temp)
        for (ResolvedJavaType type : types) {
            try {
                if (!reflectivityFilter.shouldExclude(type)) {
                    reachableTypes.add(type);
                }
            } catch (DeletedElementException | AnalysisError.TypeNotFoundError e) {
                // class has been deleted or otherwise deemed unreachable by the analysis -> ignore
            }
        }
        return reachableTypes.toArray(new ResolvedJavaType[0]);
    }

    @Override
    public void addReflectionFieldMetadata(HostedField hostedField, ConditionalRuntimeValue<ResolvedJavaField> conditionalReflectField) {
        ResolvedJavaField reflectField = conditionalReflectField.getValueUnconditionally();
        HostedType declaringType = hostedField.getDeclaringClass();
        String name = hostedField.getName();
        HostedType type = hostedField.getType();
        /* Reflect method because substitution of Object.hashCode() is private */
        int modifiers = reflectField.getModifiers();
        boolean trustedFinal = guest.invoke(accessors.isTrustedFinal, guest.asFieldConstant(reflectField)).asBoolean();
        AnalysisField analysisField = hostedField.getWrapped();
        /*
         * The generic signature must describe the original declaration, because that is the
         * declaring class reported at run time.
         */
        ResolvedJavaField signatureField = ReflectionDataBuilder.getGenericSignatureDeclaration(analysisField);
        String signature = JVMCIReflectionUtil.getGenericSignature(signatureField != null ? signatureField : reflectField);
        int offset = hostedField.wrapped.isUnsafeAccessed() ? hostedField.getOffset() : SharedField.LOC_UNINITIALIZED;
        DeleteGuestValue deleteAnnotation = DeleteGuestValue.get(hostedField);
        String deletedReason = (deleteAnnotation != null) ? deleteAnnotation.value() : null;
        RuntimeDynamicAccessMetadata dynamicAccessMetadata = conditionalReflectField.getDynamicAccessMetadata();
        /* Fill encoders with the necessary values. */
        registerMemberConditionTypes(dynamicAccessMetadata);
        encoders.memberNames.addObject(name);
        encoders.addClass(type);
        encoders.otherStrings.addObject(signature);
        encoders.otherStrings.addObject(deletedReason);
        /* Register string and class values in annotations */
        AnnotationValue[] annotations = registerAnnotationValues(analysisField);
        TypeAnnotationValue[] typeAnnotations = registerTypeAnnotationValues(analysisField);
        int installedLayerNumber = Modifier.isStatic(modifiers) && hostedField.hasInstalledLayerNum() ? hostedField.getInstalledLayerNum()
                        : MultiLayeredImageSingleton.UNUSED_LAYER_NUMBER;

        registerField(declaringType, reflectField, new FieldMetadata(dynamicAccessMetadata, declaringType, name, type, modifiers, trustedFinal, signature, annotations,
                        typeAnnotations, offset, installedLayerNumber, deletedReason));
    }

    @Override
    public void addReflectionExecutableMetadata(HostedMethod hostedMethod, ConditionalRuntimeValue<ResolvedJavaMethod> conditionalMethod, JavaConstant accessor) {
        boolean isMethod = !hostedMethod.isConstructor();
        HostedType declaringType = hostedMethod.getDeclaringClass();
        String name = isMethod ? hostedMethod.getReflectionName() : null;
        HostedType[] parameterTypes = getParameterTypes(hostedMethod);
        /* Reflect method because substitution of Object.hashCode() is private */
        ResolvedJavaMethod reflectMethod = conditionalMethod.getValueUnconditionally();
        RuntimeDynamicAccessMetadata dynamicAccessMetadata = conditionalMethod.getDynamicAccessMetadata();
        int modifiers = reflectMethod.getModifiers();
        HostedType returnType = hostedMethod.getSignature().getReturnType();
        HostedType[] exceptionTypes = getExceptionTypes(reflectMethod);
        String signature = JVMCIReflectionUtil.getGenericSignature(reflectMethod);

        /* Fill encoders with the necessary values. */
        registerMemberConditionTypes(dynamicAccessMetadata);
        if (isMethod) {
            encoders.memberNames.addObject(name);
            encoders.addClass(returnType);
        }
        for (HostedType parameterType : parameterTypes) {
            encoders.addClass(parameterType);
        }
        for (HostedType exceptionType : exceptionTypes) {
            encoders.addClass(exceptionType);
        }
        encoders.otherStrings.addObject(signature);
        /* Register string and class values in annotations */
        AnalysisMethod analysisMethod = hostedMethod.getWrapped();
        AnnotationValue[] annotations = registerAnnotationValues(analysisMethod);
        AnnotationValue[][] parameterAnnotations = registerParameterAnnotationValues(analysisMethod);
        Object annotationDefault = isMethod ? registerAnnotationDefaultValues(analysisMethod) : null;
        TypeAnnotationValue[] typeAnnotations = registerTypeAnnotationValues(analysisMethod);
        Object reflectParameters = registerReflectParameters(reflectMethod);
        JavaConstant accessorConstant = null;
        if (accessor.isNonNull()) {
            accessorConstant = analysisUniverse.lookup(accessor);
            addConstantObject(accessorConstant);
        }

        if (isMethod) {
            registerMethod(declaringType, reflectMethod, analysisMethod,
                            new MethodMetadata(dynamicAccessMetadata, declaringType, name, parameterTypes, modifiers, returnType, exceptionTypes, signature, annotations, parameterAnnotations,
                                            annotationDefault, typeAnnotations, reflectParameters, accessorConstant));
        } else {
            registerConstructor(declaringType, reflectMethod, analysisMethod,
                            new ConstructorMetadata(dynamicAccessMetadata, declaringType, parameterTypes, modifiers, exceptionTypes, signature, annotations, parameterAnnotations,
                                            typeAnnotations, reflectParameters, accessorConstant));
        }
    }

    @Override
    public void addHeapAccessibleObjectMetadata(WrappedElement hostedObject, Annotated object, boolean registered) {
        boolean isExecutable = object instanceof ResolvedJavaMethod;
        boolean isMethod = isExecutable && !((ResolvedJavaMethod) object).isConstructor();

        /* Register string and class values in annotations */
        Annotated analysisObject = hostedObject.getWrapped();
        AnnotationValue[] annotations = registerAnnotationValues(analysisObject);
        AnnotationValue[][] parameterAnnotations = isExecutable ? registerParameterAnnotationValues((AnalysisMethod) analysisObject) : null;
        TypeAnnotationValue[] typeAnnotations = registerTypeAnnotationValues(analysisObject);
        Object annotationDefault = isMethod ? registerAnnotationDefaultValues((AnalysisMethod) analysisObject) : null;
        Object reflectParameters = isExecutable ? registerReflectParameters((ResolvedJavaMethod) object) : null;
        JavaConstant mirror = JVMCIReflectionUtil.asReflectionConstant(guest, object);
        JavaConstant root = guest.invoke(accessors.getRoot, mirror);
        JavaConstant heapObjectConstant = analysisUniverse.lookup(root.isNull() ? mirror : root);
        addConstantObject(heapObjectConstant);

        AccessibleObjectMetadata metadata;
        /* In-heap objects have an always satisfied condition */
        RuntimeDynamicAccessMetadata alwaysSatisfied = RuntimeDynamicAccessMetadata.unmodifiableEmptyMetadata();
        if (isMethod) {
            metadata = new MethodMetadata(alwaysSatisfied, registered, heapObjectConstant, annotations, parameterAnnotations, annotationDefault, typeAnnotations, reflectParameters);
            registerMethod(((HostedMethod) hostedObject).getDeclaringClass(), object, (AnalysisMethod) analysisObject, (MethodMetadata) metadata);
        } else if (isExecutable) {
            metadata = new ConstructorMetadata(alwaysSatisfied, registered, heapObjectConstant, annotations, parameterAnnotations, typeAnnotations, reflectParameters);
            registerConstructor(((HostedMethod) hostedObject).getDeclaringClass(), object, (AnalysisMethod) analysisObject, (ConstructorMetadata) metadata);
        } else {
            metadata = new FieldMetadata(alwaysSatisfied, registered, heapObjectConstant, annotations, typeAnnotations);
            registerField(((HostedField) hostedObject).getDeclaringClass(), object, (FieldMetadata) metadata);
        }
        heapData.add(metadata);
    }

    private HostedType[] registerClassValues(ResolvedJavaType[] types) {
        // Different source types may resolve to the same hosted type. Keep the first occurrence.
        Set<HostedType> includedTypes = new LinkedHashSet<>(); // noEconomicSet(temp)
        AnalysisUniverse analysisUniverse = ((AnalysisMetaAccess) metaAccess.getWrapped()).getUniverse();
        for (ResolvedJavaType type : types) {
            AnalysisType analysisType = analysisUniverse.optionalLookup(type);
            HostedType hostedType = analysisType == null ? null : metaAccess.getUniverse().optionalLookup(analysisType);
            if (hostedType != null && hostedType.getWrapped().isReachable()) {
                encoders.addClass(hostedType);
                includedTypes.add(hostedType);
            }
        }
        return includedTypes.toArray(HostedType.EMPTY_ARRAY);
    }

    private AnnotationValue[] registerAnnotationValues(Annotated element) {
        AnnotationValue[] annotations = dataBuilder.getAnnotationData(element);
        for (AnnotationValue annotation : annotations) {
            registerValues(annotation);
        }
        return annotations;
    }

    private AnnotationValue[][] registerParameterAnnotationValues(AnalysisMethod element) {
        AnnotationValue[][] parameterAnnotations = dataBuilder.getParameterAnnotationData(element);
        for (AnnotationValue[] annotations : parameterAnnotations) {
            for (AnnotationValue annotation : annotations) {
                registerValues(annotation);
            }
        }
        return parameterAnnotations;
    }

    private Object registerAnnotationDefaultValues(AnalysisMethod method) {
        Object annotationDefault = dataBuilder.getAnnotationDefaultData(method);
        if (annotationDefault != null) {
            registerValues(annotationDefault);
        }
        return annotationDefault;
    }

    private TypeAnnotationValue[] registerTypeAnnotationValues(Annotated element) {
        TypeAnnotationValue[] typeAnnotations = dataBuilder.getTypeAnnotationData(element);
        for (TypeAnnotationValue typeAnnotation : typeAnnotations) {
            AnnotationMetadataEncoder.registerTypeAnnotation(typeAnnotation, encoders);
        }
        return typeAnnotations;
    }

    private void registerValues(Object annotationValue) {
        AnnotationMetadataEncoder.registerAnnotationMember(annotationValue, encoders);
    }

    private Object registerReflectParameters(ResolvedJavaMethod executable) {
        Object reflectParameters = getReflectParameters(executable);
        if (reflectParameters != null) {
            if (reflectParameters instanceof Throwable paramError) {
                registerError(paramError);
            } else {
                for (ReflectParameterMetadata parameter : (ReflectParameterMetadata[]) reflectParameters) {
                    encoders.otherStrings.addObject(parameter.name);
                }
            }
        }
        return reflectParameters;
    }

    @Override
    public void addHidingFieldMetadata(AnalysisField analysisField, HostedType declaringType, String name, HostedType type, int modifiers) {
        /* Fill encoders with the necessary values. */
        encoders.memberNames.addObject(name);
        encoders.addClass(type);

        addType(declaringType);
        registerField(declaringType, analysisField, new FieldMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringType, name, type, modifiers));
    }

    @Override
    public void addHidingMethodMetadata(AnalysisMethod analysisMethod, HostedType declaringType, String name, HostedType[] parameterTypes, int modifiers, HostedType returnType) {
        /* Fill encoders with the necessary values. */
        encoders.memberNames.addObject(name);
        for (HostedType parameterType : parameterTypes) {
            encoders.addClass(parameterType);
        }
        encoders.addClass(returnType);

        addType(declaringType);
        registerMethod(declaringType, analysisMethod, analysisMethod, new MethodMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringType, name, parameterTypes, modifiers,
                        returnType));
    }

    @Override
    public void addReachableFieldMetadata(HostedField field) {
        HostedType declaringType = field.getDeclaringClass();
        String name = field.getName();

        /* Fill encoders with the necessary values. */
        encoders.memberNames.addObject(name);

        registerField(declaringType, field, new FieldMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringType, name, false));
    }

    @Override
    public void addReachableExecutableMetadata(HostedMethod executable) {
        boolean isMethod = !executable.isConstructor();
        HostedType declaringType = executable.getDeclaringClass();
        String name = isMethod ? executable.getReflectionName() : null;
        String[] parameterTypeNames = getParameterTypeNames(executable);

        /* Fill encoders with the necessary values. */
        if (isMethod) {
            encoders.memberNames.addObject(name);
        }
        for (String parameterTypeName : parameterTypeNames) {
            encoders.otherStrings.addObject(parameterTypeName);
        }

        if (isMethod) {
            registerMethod(declaringType, executable, executable.getWrapped(), new MethodMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringType, name, parameterTypeNames));
        } else {
            registerConstructor(declaringType, executable, executable.getWrapped(), new ConstructorMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringType, parameterTypeNames));
        }
    }

    @Override
    public void addNegativeFieldQueryMetadata(HostedType declaringClass, String fieldName) {
        encoders.memberNames.addObject(fieldName);
        registerField(declaringClass, fieldName, new FieldMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringClass, fieldName, true));
    }

    @Override
    public void addNegativeMethodQueryMetadata(HostedType declaringClass, String methodName, HostedType[] parameterTypes) {
        encoders.memberNames.addObject(methodName);
        for (HostedType parameterType : parameterTypes) {
            encoders.addClass(parameterType);
        }
        registerMethod(declaringClass, Pair.create(methodName, parameterTypes), null, new MethodMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringClass, methodName,
                        parameterTypes));
    }

    @Override
    public void addNegativeConstructorQueryMetadata(HostedType declaringClass, HostedType[] parameterTypes) {
        for (HostedType parameterType : parameterTypes) {
            encoders.addClass(parameterType);
        }
        registerConstructor(declaringClass, parameterTypes, null, new ConstructorMetadata(RuntimeDynamicAccessMetadata.alwaysAvailable(false), declaringClass, parameterTypes));
    }

    @Override
    public void addClassLookupError(HostedType declaringClass, Throwable exception) {
        addType(declaringClass);
        registerError(exception);
        classLookupErrors.put(declaringClass, exception);
    }

    @Override
    public void addFieldLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException) {
        addType(declaringClass);
        registerLookupErrors(declaredException, publicException);
        fieldLookupErrors.put(declaringClass, new MemberLookupErrors(declaredException, publicException));
    }

    @Override
    public void addMethodLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException) {
        addType(declaringClass);
        registerLookupErrors(declaredException, publicException);
        methodLookupErrors.put(declaringClass, new MemberLookupErrors(declaredException, publicException));
    }

    @Override
    public void addConstructorLookupErrors(HostedType declaringClass, Throwable declaredException, Throwable publicException) {
        addType(declaringClass);
        registerLookupErrors(declaredException, publicException);
        constructorLookupErrors.put(declaringClass, new MemberLookupErrors(declaredException, publicException));
    }

    @Override
    public void addRecordComponentsLookupError(HostedType declaringClass, Throwable exception) {
        addType(declaringClass);
        registerError(exception);
        recordComponentLookupErrors.put(declaringClass, exception);
    }

    private void registerLookupErrors(Throwable declaredException, Throwable publicException) {
        if (declaredException != null) {
            registerError(declaredException);
        }
        if (publicException != null && publicException != declaredException) {
            registerError(publicException);
        }
    }

    private static HostedType[] getParameterTypes(HostedMethod method) {
        int len = method.getSignature().getParameterCount(false);
        HostedType[] parameterTypes = len == 0 ? HostedType.EMPTY_ARRAY : new HostedType[len];
        for (int i = 0; i < parameterTypes.length; ++i) {
            parameterTypes[i] = method.getSignature().getParameterType(i);
        }
        return parameterTypes;
    }

    private static String[] getParameterTypeNames(HostedMethod method) {
        String[] parameterTypeNames = new String[method.getSignature().getParameterCount(false)];
        for (int i = 0; i < parameterTypeNames.length; ++i) {
            parameterTypeNames[i] = method.getSignature().getParameterType(i).toJavaName();
        }
        return parameterTypeNames;
    }

    private HostedType[] getExceptionTypes(ResolvedJavaMethod reflectMethod) {
        ResolvedJavaType[] exceptionClasses = JVMCIReflectionUtil.getExceptionTypes(reflectMethod);
        HostedType[] exceptionTypes = exceptionClasses.length == 0 ? HostedType.EMPTY_ARRAY : new HostedType[exceptionClasses.length];
        for (int i = 0; i < exceptionClasses.length; ++i) {
            exceptionTypes[i] = metaAccess.getUniverse().lookup(analysisUniverse.lookup(exceptionClasses[i]));
        }
        return exceptionTypes;
    }

    private Object getReflectParameters(ResolvedJavaMethod reflectMethod) {
        JavaConstant rawParameters;
        try {
            rawParameters = guest.invoke(accessors.getParameters, guest.asExecutableConstant(reflectMethod));
        } catch (InvocationException e) {
            if (guest.lookupType(IllegalArgumentException.class).isInstance(e.getExceptionObject())) {
                /* Executable.parameterData reports this exception as a class format error. */
                return e;
            }
            throw e;
        }
        if (rawParameters.isNull()) {
            return null;
        }
        return guest.asGuestArrayElements(rawParameters, guest.lookupType(Parameter.class))
                        .map(parameter -> new ReflectParameterMetadata(guest.asHostString(guest.invoke(accessors.getParameterName, parameter)),
                                        guest.invoke(accessors.getParameterModifiers, parameter).asInt()))
                        .toArray(ReflectParameterMetadata[]::new);
    }

    private RecordComponentMetadata[] getRecordComponents(HostedType declaringType) {
        List<? extends ResolvedJavaRecordComponent> recordComponents = dataBuilder.getRecordComponents(declaringType.getWrapped());
        if (recordComponents == null) {
            return null;
        }
        RecordComponentMetadata[] metadata = new RecordComponentMetadata[recordComponents.size()];
        for (int i = 0; i < recordComponents.size(); ++i) {
            ResolvedJavaRecordComponent recordComponent = recordComponents.get(i);
            String name = recordComponent.getName();
            ResolvedJavaType componentType = recordComponent.getType().resolve(recordComponent.getDeclaringRecord());
            HostedType type = metaAccess.getUniverse().lookup(analysisUniverse.lookup(componentType));
            String signature = JVMCIReflectionUtil.getGenericSignature(recordComponent);

            /* Fill encoders with the necessary values. */
            encoders.memberNames.addObject(name);
            encoders.addClass(type);
            encoders.otherStrings.addObject(signature);
            /* Register string and class values in annotations */
            AnnotationValue[] annotations = registerAnnotationValues(recordComponent);
            TypeAnnotationValue[] typeAnnotations = registerTypeAnnotationValues(recordComponent);

            metadata[i] = new RecordComponentMetadata(declaringType, name, type, signature, annotations, typeAnnotations);
        }
        return metadata;
    }

    /**
     * See {@link RuntimeMetadataDecoderImpl} for the encoding format description.
     */
    @Override
    public void encodeAllAndInstall() {
        // A later layer could add annotations and invalidate our installed AnnotationData.
        boolean assignEmptyAnnotationData = ImageLayerBuildingSupport.lastImageBuild();
        Map<HostedType, Boolean> cachedNoInheritableAnnotations = new HashMap<>();
        ResolvedJavaType inheritedAnnotationType = GuestAccess.get().lookupType(Inherited.class);

        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess());
        int typesIndex = encodeAndAddCollection(buf, sortedTypes.toArray(HostedType.EMPTY_ARRAY), this::encodeType, false);
        assert typesIndex == 0;
        var installer = new DynamicHubUtils.MetadataInstaller();
        for (HostedType declaringType : sortedTypes) {
            JavaConstant hub = declaringType.getHubConstant();
            ClassMetadata classMetadata = classData.get(declaringType);

            if (declaringType.getWrapped().getWrapped() instanceof BaseLayerType) {
                /*
                 * No need to register reflection metadata for BaseLayerTypes. If an element from a
                 * BaseLayerType is registered for reflection, the original type will exist too and
                 * the reflection metadata will be properly written.
                 */
                continue;
            }
            if (!declaringType.getWrapped().isInSharedLayer()) {
                int enclosingMethodInfoIndex = classMetadata.enclosingMethodInfo instanceof Throwable
                                ? encodeErrorIndex((Throwable) classMetadata.enclosingMethodInfo)
                                : encodeAndAddElement(buf, b -> encodeEnclosingMethodInfo(b, (Object[]) classMetadata.enclosingMethodInfo));
                int annotationsIndex = addEncodedElement(buf, encodeAnnotations(classMetadata.annotations));
                int typeAnnotationsIndex = addEncodedElement(buf, encodeTypeAnnotations(classMetadata.typeAnnotations));
                int classesEncodingIndex = encodeAndAddCollection(buf, classMetadata.classes, classLookupErrors.get(declaringType), this::encodeType, false);
                int permittedSubclassesIndex = encodeAndAddCollection(buf, classMetadata.permittedSubclasses, this::encodeType, true);
                int nestMembersEncodingIndex = encodeAndAddCollection(buf, classMetadata.nestMembers, this::encodeType, true);
                int signersEncodingIndex = encodeAndAddCollection(buf, classMetadata.signers, this::encodeObject, true);
                if (anySet(enclosingMethodInfoIndex, annotationsIndex, typeAnnotationsIndex, classesEncodingIndex, permittedSubclassesIndex, nestMembersEncodingIndex, signersEncodingIndex)) {
                    installer.setHubMetadata(hub, enclosingMethodInfoIndex, annotationsIndex, typeAnnotationsIndex, classesEncodingIndex, permittedSubclassesIndex, nestMembersEncodingIndex,
                                    signersEncodingIndex);
                }
                if (assignEmptyAnnotationData && classMetadata.annotations.length == 0) {
                    HostedClass superclass = declaringType.getSuperclass();
                    if (superclass == null || hasNoInheritableAnnotations(superclass, inheritedAnnotationType, cachedNoInheritableAnnotations)) {
                        installer.setEmptyAnnotationData(hub);
                    }
                }
            }

            int fieldsIndex = encodeAndAddMemberCollection(buf, getFields(declaringType), fieldLookupErrors.get(declaringType), this::encodeField, false);
            int methodsIndex = encodeAndAddMemberCollection(buf, getMethods(declaringType), methodLookupErrors.get(declaringType), this::encodeExecutable, false);
            int constructorsIndex = encodeAndAddMemberCollection(buf, getConstructors(declaringType), constructorLookupErrors.get(declaringType), this::encodeExecutable, false);
            int recordComponentsIndex = encodeAndAddCollection(buf, classMetadata != null ? classMetadata.recordComponents : null, recordComponentLookupErrors.get(declaringType),
                            this::encodeRecordComponent, true);
            int dynamicAccessIndex = encodeAndAddElement(buf, b -> encodeDynamicAccess(b, classMetadata != null ? classMetadata.dynamicAccess : null));
            int unsafeAllocationIndex = encodeAndAddElement(buf, b -> encodeDynamicAccess(b, classMetadata != null ? classMetadata.unsafeAllocation : null));
            int modifiers = installer.getModifiers(hub);
            int classFlags = classMetadata != null ? classMetadata.flags : modifiers;
            if (anySet(fieldsIndex, methodsIndex, constructorsIndex, recordComponentsIndex, dynamicAccessIndex, unsafeAllocationIndex) || classFlags != modifiers) {
                installer.setReflectionMetadata(hub, fieldsIndex, methodsIndex, constructorsIndex, recordComponentsIndex, dynamicAccessIndex, unsafeAllocationIndex, classFlags, modifiers);
            }
        }

        ResolvedJavaType supplierType = guest.lookupType(EncodedRuntimeMetadataSupplier.class);
        JavaConstant encodings = JVMCIReflectionUtil.newInstance(supplierType);
        ResolvedJavaMethod put = guest.lookupMethod(supplierType, "put", AccessibleObject.class, byte[].class, byte[].class, byte[].class, byte[].class, byte[].class);
        for (AccessibleObjectMetadata metadata : heapData) {
            JavaConstant member = ((ImageHeapConstant) metadata.heapObject).getHostedObject();
            ExecutableMetadata executable = metadata instanceof ExecutableMetadata em ? em : null;
            guest.invoke(put, encodings, member, guestBytes(encodeAnnotations(metadata.annotations)), guestBytes(encodeTypeAnnotations(metadata.typeAnnotations)),
                            executable == null ? JavaConstant.NULL_POINTER : guestBytes(encodeParameterAnnotations(executable.parameterAnnotations)),
                            executable == null ? JavaConstant.NULL_POINTER : guestBytes(encodeReflectParameters(executable.reflectParameters)),
                            metadata instanceof MethodMetadata method ? guestBytes(encodeAnnotationDefault(method.annotationDefault)) : JavaConstant.NULL_POINTER);
        }
        install(buf);
        RuntimeMetadataEncoding encoding = RuntimeMetadataEncoding.currentLayer();
        encoding.trimReflectionMetadataEncoding();
        if (guest.isFullyIsolated()) {
            /* Only the finished encodings belong to the runtime VM. */
            var type = guest.lookupType(RuntimeMetadataEncoding.class);
            var install = guest.lookupMethod(type, "install", byte[].class, CompressedBlob.class, byte[].class);
            JavaConstant currentLayer = guest.invokeStatic(guest.lookupMethod(type, "currentLayer"));
            CompressedBlob compressed = encoding.getCompressedEncoding();
            JavaConstant data = compressed == null ? guest.getSnippetReflection().forObject(encoding.getEncoding()) : JavaConstant.NULL_POINTER;
            guest.invoke(install, currentLayer, data, new CompressedBlob.GuestCopies().copy(compressed),
                            guest.getSnippetReflection().forObject(encoding.getReflectionMetadataEncoding()));
        }
        /* Enable field recomputers in reflection objects to see the computed values */
        GuestImageSingletonSupport.add(supplierType, encodings);
        dataBuilder.afterRuntimeMetadataEncoding();
        clearDataAfterEncoding();
    }

    private JavaConstant guestBytes(byte[] bytes) {
        return bytes == null ? JavaConstant.NULL_POINTER : guest.getSnippetReflection().forObject(bytes);
    }

    /**
     * After the buffer has been created and installed, all other data can be cleaned.
     */
    private void clearDataAfterEncoding() {
        this.sortedTypes = null;
        this.classData = null;
        this.fieldData = null;
        this.methodData = null;
        this.constructorData = null;

        this.classLookupErrors = null;
        this.fieldLookupErrors = null;
        this.methodLookupErrors = null;
        this.constructorLookupErrors = null;
        this.recordComponentLookupErrors = null;

        this.heapData = null;
        this.dataBuilder = null;
    }

    private int encodeErrorIndex(Throwable error) {
        int index = encoders.objectConstants.getIndex(errorConstant(error));
        int encodedIndex = FIRST_ERROR_INDEX - index;
        VMError.guarantee(RuntimeMetadataDecoderImpl.isErrorIndex(encodedIndex));
        return encodedIndex;
    }

    private int encodeOptionalErrorIndex(Throwable error) {
        return error == null ? NO_DATA : encodeErrorIndex(error);
    }

    private <T> int encodeAndAddCollection(UnsafeArrayTypeWriter buf, T[] data, BiConsumer<UnsafeArrayTypeWriter, T> encodeCallback, boolean canBeNull) {
        return encodeAndAddCollection(buf, data, null, encodeCallback, canBeNull);
    }

    private <T> int encodeAndAddCollection(UnsafeArrayTypeWriter buf, T[] data, Throwable lookupError, BiConsumer<UnsafeArrayTypeWriter, T> encodeCallback, boolean canBeNull) {
        int offset = TypeConversion.asS4(buf.getBytesWritten());
        if (lookupError != null) {
            buf.putSV(encodeErrorIndex(lookupError));
        } else if (data == null || (!canBeNull && data.length == 0)) {
            /*
             * We must encode a zero-length array if it does not have the same meaning as a null
             * array (e.g. for permitted classes)
             */
            return NO_DATA;
        } else {
            encodeArray(buf, data, element -> encodeCallback.accept(buf, element));
        }
        return offset;
    }

    private <T> int encodeAndAddMemberCollection(UnsafeArrayTypeWriter buf, T[] data, MemberLookupErrors lookupErrors, BiConsumer<UnsafeArrayTypeWriter, T> encodeCallback, boolean canBeNull) {
        if (lookupErrors == null) {
            return encodeAndAddCollection(buf, data, encodeCallback, canBeNull);
        }
        int offset = TypeConversion.asS4(buf.getBytesWritten());
        buf.putSV(NO_DATA);
        buf.putSV(encodeOptionalErrorIndex(lookupErrors.declaredError()));
        buf.putSV(encodeOptionalErrorIndex(lookupErrors.publicError()));
        if (data == null || (!canBeNull && data.length == 0)) {
            buf.putSV(0);
        } else {
            encodeArray(buf, data, element -> encodeCallback.accept(buf, element));
        }
        return offset;
    }

    private record MemberLookupErrors(Throwable declaredError, Throwable publicError) {
    }

    private static int encodeAndAddElement(UnsafeArrayTypeWriter buf, Consumer<UnsafeArrayTypeWriter> encoder) {
        int offset = TypeConversion.asS4(buf.getBytesWritten());
        UnsafeArrayTypeWriter elementBuf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess());
        encoder.accept(elementBuf);
        byte[] encoding = elementBuf.toArray();
        if (encoding.length == 0) {
            return NO_DATA;
        }
        encodeBytes(buf, encoding);
        return offset;
    }

    private static int addEncodedElement(UnsafeArrayTypeWriter buf, byte[] encoding) {
        if (encoding == null) {
            return NO_DATA;
        }
        int offset = TypeConversion.asS4(buf.getBytesWritten());
        encodeByteArray(buf, encoding);
        return offset;
    }

    private static void install(UnsafeArrayTypeWriter encodingBuffer) {
        int encodingSize = TypeConversion.asS4(encodingBuffer.getBytesWritten());
        byte[] dataEncoding = encodingBuffer.toArray(new byte[encodingSize]);
        String kind = HeapBlobProfile.REFLECTION_METADATA;
        CompressedBlob compressed = BlobCompressor.shouldCompressBlob(encodingSize, kind) ? BlobCompressor.compressWholeBlob(dataEncoding, kind) : null;
        if (compressed != null) {
            RuntimeMetadataEncoding.currentLayer().setCompressedEncoding(compressed);
        } else {
            RuntimeMetadataEncoding.currentLayer().setEncoding(dataEncoding);
        }
    }

    private static boolean anySet(int... indices) {
        for (int index : indices) {
            if (index != NO_DATA) {
                return true;
            }
        }
        return false;
    }

    private void encodeField(UnsafeArrayTypeWriter buf, FieldMetadata field) {
        /* Make sure we do not overwrite actual modifiers with our flags */
        assert (field.modifiers & ALL_FLAGS_MASK) == 0;
        int modifiers = field.modifiers;
        modifiers |= field.complete ? COMPLETE_FLAG_MASK : 0;
        modifiers |= field.heapObject != null ? IN_HEAP_FLAG_MASK : 0;
        modifiers |= field.hiding ? HIDING_FLAG_MASK : 0;
        modifiers |= field.negative ? NEGATIVE_FLAG_MASK : 0;
        modifiers |= field.dynamicAccessMetadata.isPreserved() ? PRESERVED_FLAG_MASK : 0;
        buf.putUV(encodeModifiersWord(modifiers));
        encodeMemberConditions(buf, field.dynamicAccessMetadata);

        if (field.heapObject != null) {
            encodeObject(buf, field.heapObject);
        } else {
            encodeMemberName(buf, field.name);
            if (field.complete || field.hiding) {
                encodeType(buf, field.type);
            }
            if (field.complete) {
                buf.putU1(field.trustedFinal ? 1 : 0);
                encodeOtherString(buf, field.signature);
                encodeByteArray(buf, encodeAnnotations(field.annotations));
                encodeByteArray(buf, encodeTypeAnnotations(field.typeAnnotations));
                buf.putSV(field.offset);
                if (Modifier.isStatic(field.modifiers)) {
                    buf.putSV(field.installedLayerNumber);
                }
                encodeOtherString(buf, field.deletedReason);
            }
        }
    }

    private void encodeDynamicAccess(UnsafeArrayTypeWriter buf, RuntimeDynamicAccessMetadata dynamicAccessMetadata) {
        if (dynamicAccessMetadata == null) {
            return;
        }
        buf.putU1(dynamicAccessMetadata.isPreserved() ? 1 : 0);
        encodeConditions(buf, dynamicAccessMetadata);
    }

    private void registerMemberConditionTypes(RuntimeDynamicAccessMetadata metadata) {
        for (ResolvedJavaType type : DynamicAccessSupport.getTypesForEncoding(metadata)) {
            encoders.addClass(type);
        }
        if (metadata.queryConditions() != metadata) {
            for (ResolvedJavaType type : DynamicAccessSupport.getTypesForEncoding(metadata.queryConditions())) {
                encoders.addClass(type);
            }
        }
    }

    private void encodeMemberConditions(UnsafeArrayTypeWriter buf, RuntimeDynamicAccessMetadata metadata) {
        if (metadata.queryConditions() != metadata) {
            buf.putSV(SEPARATE_QUERY_CONDITIONS);
            encodeConditions(buf, metadata.queryConditions());
        }
        encodeConditions(buf, metadata);
    }

    private void encodeConditions(UnsafeArrayTypeWriter buf, RuntimeDynamicAccessMetadata dynamicAccessMetadata) {
        EconomicSet<ResolvedJavaType> typesForEncoding = DynamicAccessSupport.getTypesForEncoding(dynamicAccessMetadata);
        encodeArray(buf, typesForEncoding.toArray(new ResolvedJavaType[typesForEncoding.size()]), t -> encodeType(buf, t));
    }

    private boolean hasNoInheritableAnnotations(HostedType type, ResolvedJavaType inheritedAnnotationType, Map<HostedType, Boolean> cachedResults) {
        Boolean cached = cachedResults.get(type);
        if (cached != null) {
            return cached;
        }
        boolean result = true;
        ClassMetadata metadata = classData.get(type);
        if (metadata == null) {
            result = false;
        }
        if (result && type.getSuperclass() != null) {
            result = hasNoInheritableAnnotations(type.getSuperclass(), inheritedAnnotationType, cachedResults);
        }
        if (result) {
            for (AnnotationValue annotation : metadata.annotations) {
                if (annotation.isError()) {
                    result = false;
                    break;
                }
                ResolvedJavaType originalType = OriginalClassProvider.getOriginalType(annotation.getAnnotationType());
                AnalysisUniverse aUniverse = ((AnalysisMetaAccess) metaAccess.getWrapped()).getUniverse();
                AnalysisType aType = aUniverse.lookup(originalType);
                HostedType hType = metaAccess.getUniverse().lookup(aType);
                ClassMetadata annotationMetadata = classData.get(hType);
                if (annotationMetadata == null || !hasNoDeclaredAnnotation(annotationMetadata, inheritedAnnotationType)) {
                    result = false;
                    break;
                }
            }
        }
        cachedResults.put(type, result);
        return result;
    }

    private static boolean hasNoDeclaredAnnotation(ClassMetadata metadata, ResolvedJavaType annotationType) {
        for (AnnotationValue annotation : metadata.annotations) {
            if (annotation.isError() || OriginalClassProvider.getOriginalType(annotation.getAnnotationType()).equals(annotationType)) {
                return false;
            }
        }
        return true;
    }

    private void encodeExecutable(UnsafeArrayTypeWriter buf, ExecutableMetadata executable) {
        boolean isMethod = executable instanceof MethodMetadata;
        boolean isHiding = isMethod && ((MethodMetadata) executable).hiding;
        /* Make sure we do not overwrite actual modifiers with our flags */
        assert (executable.modifiers & ALL_FLAGS_MASK) == 0;
        int modifiers = executable.modifiers;
        modifiers |= executable.complete ? COMPLETE_FLAG_MASK : 0;
        modifiers |= executable.heapObject != null ? IN_HEAP_FLAG_MASK : 0;
        modifiers |= isHiding ? HIDING_FLAG_MASK : 0;
        modifiers |= executable.negative ? NEGATIVE_FLAG_MASK : 0;
        modifiers |= executable.dynamicAccessMetadata.isPreserved() ? PRESERVED_FLAG_MASK : 0;
        buf.putUV(encodeModifiersWord(modifiers));

        encodeMemberConditions(buf, executable.dynamicAccessMetadata);

        if (executable.heapObject != null) {
            encodeObject(buf, executable.heapObject);
        } else {
            if (isMethod) {
                encodeMemberName(buf, ((MethodMetadata) executable).name);
            }
            if (executable.complete || isHiding || executable.negative) {
                encodeArray(buf, (HostedType[]) executable.parameterTypes, parameterType -> encodeType(buf, parameterType));
            } else {
                encodeArray(buf, (String[]) executable.parameterTypes, parameterTypeName -> encodeOtherString(buf, parameterTypeName));
            }
            if (isMethod && (executable.complete || isHiding)) {
                encodeType(buf, ((MethodMetadata) executable).returnType);
            }
            if (executable.complete) {
                encodeArray(buf, executable.exceptionTypes, exceptionType -> encodeType(buf, exceptionType));
                encodeOtherString(buf, executable.signature);
                encodeByteArray(buf, encodeAnnotations(executable.annotations));
                encodeByteArray(buf, encodeParameterAnnotations(executable.parameterAnnotations));
                if (isMethod && executable.declaringType.isAnnotation()) {
                    encodeByteArray(buf, encodeAnnotationDefault(((MethodMetadata) executable).annotationDefault));
                }
                encodeByteArray(buf, encodeTypeAnnotations(executable.typeAnnotations));
                encodeByteArray(buf, encodeReflectParameters(executable.reflectParameters));
                encodeObject(buf, executable.accessor);
            }
        }
    }

    private void encodeType(UnsafeArrayTypeWriter buf, ResolvedJavaType type) {
        buf.putSV(encoders.classIndex(type));
    }

    private void encodeMemberName(UnsafeArrayTypeWriter buf, String name) {
        buf.putSV(encoders.memberNames.getIndex(name));
    }

    private void encodeOtherString(UnsafeArrayTypeWriter buf, String str) {
        buf.putSV(encoders.otherStrings.getIndex(str));
    }

    private void encodeObject(UnsafeArrayTypeWriter buf, JavaConstant object) {
        if (object == null) {
            buf.putSV(NULL_OBJECT);
        } else {
            buf.putSV(encoders.objectConstants.getIndex(object));
        }
    }

    private <T> void encodeArrayOrError(UnsafeArrayTypeWriter buf, Object arrayOrError, Consumer<T> elementEncoder) {
        if (arrayOrError instanceof Throwable error) {
            buf.putSV(encodeErrorIndex(error));
        } else {
            @SuppressWarnings("unchecked")
            T[] array = (T[]) arrayOrError;
            encodeArray(buf, array, elementEncoder);
        }
    }

    private static <T> void encodeArray(UnsafeArrayTypeWriter buf, T[] array, Consumer<T> elementEncoder) {
        buf.putSV(array.length);
        for (T elem : array) {
            elementEncoder.accept(elem);
        }
    }

    private static void encodeByteArray(UnsafeArrayTypeWriter buf, byte[] array) {
        if (array == null) {
            buf.putUV(NO_DATA);
            return;
        }
        buf.putUV(array.length);
        encodeBytes(buf, array);
    }

    private static void encodeBytes(UnsafeArrayTypeWriter buf, byte[] bytes) {
        for (byte b : bytes) {
            buf.putS1(b);
        }
    }

    /**
     * The following methods encode annotations in a format based on the class file format parsed by
     * {@link sun.reflect.annotation.AnnotationParser}. The format we use differs from that one on a
     * few points, based on the fact that the JDK encoding is based on constant pool indices, which
     * are not available in that form at runtime.
     *
     * Class and String values are represented by their index in the source metadata encoders
     * instead of their constant pool indices. Additionally, Class objects are encoded directly
     * instead of through their type signature. Primitive values are written directly into the
     * encoding. This means that our encoding can be of a different length from the JDK one.
     *
     * We use a modified version of the ConstantPool and AnnotationParser classes to decode the
     * data, since those are not used in their original functions at runtime. (see
     * {@link com.oracle.svm.guest.staging.reflect.target.Target_jdk_internal_reflect_ConstantPool} and
     * {@code Target_sun_reflect_annotation_AnnotationParser})
     */
    private byte[] encodeAnnotations(AnnotationValue[] annotations) {
        if (annotations.length == 0) {
            return null;
        }
        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess(), true);
        AnnotationMetadataEncoder.encodeArray(buf, annotations, annotation -> AnnotationMetadataEncoder.encodeAnnotation(buf, annotation, encoders));
        return buf.toArray();
    }

    private byte[] encodeParameterAnnotations(AnnotationValue[][] parameterAnnotations) {
        if (parameterAnnotations.length == 0) {
            return null;
        }
        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess(), true);
        buf.putU1(parameterAnnotations.length);
        for (AnnotationValue[] annotations : parameterAnnotations) {
            AnnotationMetadataEncoder.encodeArray(buf, annotations, annotation -> AnnotationMetadataEncoder.encodeAnnotation(buf, annotation, encoders));
        }
        return buf.toArray();
    }

    private byte[] encodeAnnotationDefault(Object annotationDefault) {
        if (annotationDefault == null) {
            return null;
        }
        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess(), true);
        AnnotationMetadataEncoder.encodeAnnotationMember(buf, annotationDefault, encoders);
        return buf.toArray();
    }

    private byte[] encodeTypeAnnotations(TypeAnnotationValue[] typeAnnotations) {
        if (typeAnnotations.length == 0) {
            return null;
        }
        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess(), true);
        AnnotationMetadataEncoder.encodeArray(buf, typeAnnotations,
                        typeAnnotation -> AnnotationMetadataEncoder.encodeTypeAnnotation(buf, typeAnnotation, encoders));
        return buf.toArray();
    }

    private byte[] encodeReflectParameters(Object reflectParameters) {
        if (reflectParameters == null) {
            return null;
        }
        UnsafeArrayTypeWriter buf = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess());
        encodeArrayOrError(buf, reflectParameters, (ReflectParameterMetadata reflectParameter) -> encodeReflectParameter(buf, reflectParameter));
        return buf.toArray();
    }

    private void encodeReflectParameter(UnsafeArrayTypeWriter buf, ReflectParameterMetadata reflectParameter) {
        encodeOtherString(buf, reflectParameter.name);
        buf.putUV(reflectParameter.modifiers);
    }

    private void encodeRecordComponent(UnsafeArrayTypeWriter buf, RecordComponentMetadata recordComponent) {
        encodeMemberName(buf, recordComponent.name);
        encodeType(buf, recordComponent.type);
        encodeOtherString(buf, recordComponent.signature);
        encodeByteArray(buf, encodeAnnotations(recordComponent.annotations));
        encodeByteArray(buf, encodeTypeAnnotations(recordComponent.typeAnnotations));
    }

    private void encodeEnclosingMethodInfo(UnsafeArrayTypeWriter buf, Object[] enclosingMethodInfo) {
        if (enclosingMethodInfo == null) {
            return;
        }
        assert enclosingMethodInfo.length == 3;
        buf.putSV(encoders.classIndex((ResolvedJavaType) enclosingMethodInfo[0]));
        encodeMemberName(buf, (String) enclosingMethodInfo[1]);
        encodeOtherString(buf, (String) enclosingMethodInfo[2]);
    }

    /** Cache the guest JDK entry points for this encoding pass only. */
    private final class ReflectionDataAccessors {
        private final ResolvedJavaMethod getClassAccessFlags = guest.lookupMethod(guest.lookupType(Reflection.class), "getClassAccessFlags", Class.class);
        private final ResolvedJavaMethod getSigners = guest.lookupMethod(guest.elements.java_lang_Class, "getSigners");
        private final ResolvedJavaMethod getEnclosingMethod = guest.lookupMethod(guest.elements.java_lang_Class, "getEnclosingMethod0");
        private final ResolvedJavaMethod isTrustedFinal = guest.lookupMethod(guest.lookupType(Field.class), "isTrustedFinal");
        private final ResolvedJavaMethod getRoot = guest.lookupMethod(guest.lookupType(AccessibleObject.class), "getRoot");
        private final ResolvedJavaMethod getParameters = guest.lookupMethod(guest.lookupType(Executable.class), "getParameters0");
        private final ResolvedJavaMethod getParameterName = guest.lookupMethod(guest.lookupType(Parameter.class), "getName");
        private final ResolvedJavaMethod getParameterModifiers = guest.lookupMethod(guest.lookupType(Parameter.class), "getModifiers");
        private final ResolvedJavaMethod privateGetDeclaredFields = guest.lookupMethod(guest.elements.java_lang_Class, "privateGetDeclaredFields", boolean.class);
        private final ResolvedJavaMethod privateGetDeclaredMethods = guest.lookupMethod(guest.elements.java_lang_Class, "privateGetDeclaredMethods", boolean.class);
        private final ResolvedJavaMethod privateGetDeclaredConstructors = guest.lookupMethod(guest.elements.java_lang_Class, "privateGetDeclaredConstructors", boolean.class);

        private JavaConstant getDeclared(HostedType type, ResolvedJavaMethod query) {
            JavaConstant mirror = JVMCIReflectionUtil.asReflectionConstant(guest, type);
            if (mirror == null) {
                return null;
            }
            try {
                return guest.invoke(query, mirror, JavaConstant.FALSE);
            } catch (InvocationException e) {
                /* Do not enforce an order if resolving the declarations failed. */
                return null;
            }
        }

        ResolvedJavaField[] getDeclaredFields(HostedType type) {
            JavaConstant members = getDeclared(type, privateGetDeclaredFields);
            return members == null ? new ResolvedJavaField[0] : guest.asResolvedJavaFields(members);
        }

        ResolvedJavaMethod[] getDeclaredMethods(HostedType type) {
            JavaConstant members = getDeclared(type, privateGetDeclaredMethods);
            return members == null ? new ResolvedJavaMethod[0] : guest.asResolvedJavaMethods(members);
        }

        ResolvedJavaMethod[] getDeclaredConstructors(HostedType type) {
            JavaConstant members = getDeclared(type, privateGetDeclaredConstructors);
            return members == null ? new ResolvedJavaMethod[0] : guest.asResolvedJavaMethods(members);
        }
    }

    /**
     * This singleton keeps track of the methods and fields registered for reflection across layers
     * and ensure they are only registered once.
     */
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = LayeredRuntimeMetadataSingleton.LayeredCallbacks.class)
    private static final class LayeredRuntimeMetadataSingleton {
        /**
         * The methods registered in previous layers. The key is the {@link AnalysisMethod} id and
         * the value is {@link AccessibleObjectMetadata#complete} of the corresponding metadata. A
         * complete metadata in the current layer will overwrite an incomplete metadata from
         * previous layers.
         */
        private final Map<Integer, Boolean> previousLayerRegisteredMethods;
        /**
         * The fields registered in previous layers. The key is the {@link AnalysisField} id and the
         * value is {@link AccessibleObjectMetadata#complete} of the corresponding metadata. A
         * complete metadata in the current layer will overwrite an incomplete metadata from
         * previous layers.
         */
        private final Map<Integer, Boolean> previousLayerRegisteredFields;
        /**
         * The methods registered in the current layer.
         */
        private final Map<Integer, Boolean> registeredMethods = new HashMap<>();
        /**
         * The fields registered in the current layer.
         */
        private final Map<Integer, Boolean> registeredFields = new HashMap<>();

        private LayeredRuntimeMetadataSingleton() {
            this(Map.of(), Map.of());
        }

        private LayeredRuntimeMetadataSingleton(Map<Integer, Boolean> previousLayerRegisteredMethods, Map<Integer, Boolean> previousLayerRegisteredFields) {
            this.previousLayerRegisteredMethods = previousLayerRegisteredMethods;
            this.previousLayerRegisteredFields = previousLayerRegisteredFields;
        }

        private static LayeredRuntimeMetadataSingleton singleton() {
            return ImageSingletons.lookup(LayeredRuntimeMetadataSingleton.class);
        }

        public boolean shouldRegisterMethod(AnalysisMethod method, ExecutableMetadata metadata) {
            if (method == null) {
                return true;
            }

            int methodId = method.getId();
            Boolean methodData = previousLayerRegisteredMethods.get(methodId);
            boolean isComplete = metadata.complete && metadata.accessor != null;
            if (methodData == null || (!methodData && isComplete)) {
                registeredMethods.put(methodId, isComplete);
                return true;
            } else {
                return false;
            }
        }

        public boolean shouldRegisterField(Object field, AnalysisMetaAccess metaAccess, FieldMetadata metadata) {
            int fieldId = switch (field) {
                case AnalysisField analysisField -> analysisField.getId();
                case HostedField hostedField -> hostedField.getWrapped().getId();
                case ResolvedJavaField f -> metaAccess.getUniverse().lookup(f).getId();
                case null, default -> -1;
            };
            if (fieldId == -1) {
                return true;
            }

            Boolean fieldData = previousLayerRegisteredFields.get(fieldId);
            boolean isComplete = metadata.complete && metadata.offset >= 0;
            if (fieldData == null || (!fieldData && isComplete)) {
                registeredFields.put(fieldId, isComplete);
                return true;
            } else {
                return false;
            }
        }

        static class LayeredCallbacks extends SingletonLayeredCallbacksSupplier {

            private static void persistRegisteredElements(Map<Integer, Boolean> registeredElements, Map<Integer, Boolean> previousLayerRegisteredElements,
                            IntFunction<Int.Writer> elementBuilderSupplier, IntFunction<Bool.Writer> elementStatesBuilderSupplier) {
                List<Integer> elements = new ArrayList<>();
                List<Boolean> elementStates = new ArrayList<>();

                for (var entry : registeredElements.entrySet()) {
                    elements.add(entry.getKey());
                    elementStates.add(entry.getValue());
                }

                for (var entry : previousLayerRegisteredElements.entrySet()) {
                    if (!elements.contains(entry.getKey())) {
                        /*
                         * If complete metadata overwrites incomplete metadata from a previous
                         * layer, the previous layer map entry needs to be skipped to register the
                         * new entry for extension layers.
                         */
                        elements.add(entry.getKey());
                        elementStates.add(entry.getValue());
                    }
                }

                SnapshotWriters.initInts(elementBuilderSupplier, elements.stream().mapToInt(i -> i));

                Bool.Writer elementStatesBuilder = elementStatesBuilderSupplier.apply(elementStates.size());
                for (int i = 0; i < elementStates.size(); ++i) {
                    elementStatesBuilder.set(i, elementStates.get(i));
                }
            }

            @Override
            public LayeredCallbacksSingletonTrait getLayeredCallbacksTrait() {
                return new LayeredCallbacksSingletonTrait(new SingletonLayeredCallbacks<LayeredRuntimeMetadataSingleton>() {

                    @Override
                    public LayeredPersistFlags doPersist(ImageSingletonWriter writer, LayeredRuntimeMetadataSingleton singleton) {
                        SVMImageSingletonWriter writerImpl = (SVMImageSingletonWriter) writer;
                        var builder = writerImpl.getSnapshotWriter().getLayeredRuntimeMetadataSingleton();

                        persistRegisteredElements(singleton.registeredMethods, singleton.previousLayerRegisteredMethods, builder::initMethods, builder::initMethodStates);
                        persistRegisteredElements(singleton.registeredFields, singleton.previousLayerRegisteredFields, builder::initFields, builder::initFieldStates);

                        return LayeredPersistFlags.CREATE;
                    }

                    @Override
                    public Class<? extends LayeredSingletonInstantiator<?>> getSingletonInstantiator() {
                        return SingletonInstantiator.class;
                    }
                });
            }
        }

        static class SingletonInstantiator implements SingletonLayeredCallbacks.LayeredSingletonInstantiator<LayeredRuntimeMetadataSingleton> {
            private static Map<Integer, Boolean> getPreviousRegisteredElements(Int.Loader elementsReader, Bool.Loader statesReader) {
                Map<Integer, Boolean> registeredElements = new HashMap<>();
                for (int i = 0; i < elementsReader.size(); ++i) {
                    registeredElements.put(elementsReader.get(i), statesReader.get(i));
                }
                return registeredElements;
            }

            @Override
            public LayeredRuntimeMetadataSingleton createFromLoader(ImageSingletonLoader loader) {
                SVMImageLayerSingletonLoader.ImageSingletonLoaderImpl loaderImpl = (SVMImageLayerSingletonLoader.ImageSingletonLoaderImpl) loader;
                var reader = loaderImpl.getSnapshotLoader().getLayeredRuntimeMetadataSingleton();

                Map<Integer, Boolean> previousLayerRegisteredMethods = getPreviousRegisteredElements(reader.getMethods(), reader.getMethodStates());
                Map<Integer, Boolean> previousLayerRegisteredFields = getPreviousRegisteredElements(reader.getFields(), reader.getFieldStates());

                return new LayeredRuntimeMetadataSingleton(previousLayerRegisteredMethods, previousLayerRegisteredFields);
            }
        }
    }
}
