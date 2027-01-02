/*
 * Copyright (c) 2020, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.methodhandles;

import static com.oracle.svm.core.invoke.MethodHandleUtils.JLI_PACKAGE;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.ref.SoftReference;
import java.lang.reflect.Member;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.ObjectScanner;
import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.heap.ImageHeapScanner;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.fieldvaluetransformer.JVMCIFieldValueTransformerWithAvailability;
import com.oracle.svm.core.fieldvaluetransformer.NewEmptyArrayFieldValueTransformer;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.invoke.MethodHandleIntrinsic;
import com.oracle.svm.core.methodhandles.MethodTypeInternTable;
import com.oracle.svm.guest.staging.core.invoke.MethodHandleCaches;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.shared.BuildPhaseProvider;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.vmaccess.VMAccess;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import sun.invoke.util.ValueConversions;
import sun.invoke.util.Wrapper;

/**
 * Method handles are implemented in Native Image through reflection. A method handle can have one
 * of two forms:
 *
 * <ul>
 * <li>DirectMethodHandle: a method handle that is bound to an actual method. This type of handle
 * contains a MemberName field which links to the Reflection API representation of the method, and
 * is used to invoke it.
 * <li>BoundMethodHandle: a method handle that links to other method handles. It contains a
 * LambdaForm, which is a tree of method handle invocations. These invocations can take three types
 * of arguments: the arguments to the BoundMethodHandle invocation, the results of previous
 * invocations in the tree, or cached parameters stored in the BoundMethodHandle. The return value
 * of the handle is usually the result of the last invocation in the tree.
 * </ul>
 *
 * Both types of method handles are created through the API defined in the {@link java.lang.invoke}
 * package. We mostly reuse the JDK implementation for those, with some exceptions which are
 * detailed in the substitution methods in this package, notably to avoid the runtime compilation of
 * method handle trees into optimized invokers.
 *
 * Some direct method handles with particular semantics (defined in {@link MethodHandleIntrinsic})
 * are directly executed without going through the reflection API. We also substitute the native
 * calls into the JDK internals with equivalent implementations (see
 * {@code Target_java_lang_invoke_MethodHandleNatives}).
 */
@AutomaticallyRegisteredFeature
@SuppressWarnings("unused")
public class MethodHandleFeature implements InternalFeature {

    private ResolvedJavaMethod memberNameIsMethod;
    private ResolvedJavaMethod memberNameIsConstructor;
    private ResolvedJavaMethod memberNameIsField;
    private ResolvedJavaMethod memberNameGetMethodType;
    private ResolvedJavaMethod lookupMember;
    private ResolvedJavaField typedAccessors;
    private ResolvedJavaField typedCollectors;

    /**
     * Deduplicate {@link MethodType} instances reached from code and persisted layers before adding
     * them to the sorted image list. We cannot start with an empty runtime table because the
     * method handle code uses reference comparisons on {@link MethodType} objects and assumes that
     * unidentical objects are not equal. This breaks if an object is created at runtime because an
     * equivalent image heap object is not part of the table and subsequently fails a comparison.
     * Only the application layer collects the types for the runtime table.
     */
    private final EconomicSet<JavaConstant> registeredMethodTypes = EconomicSet.create();
    private JavaConstant initialTypes;
    private ResolvedJavaMethod addInitialType;

    private final Object heapSpeciesDataLock = new Object();
    private EconomicSet<JavaConstant> heapSpeciesData = EconomicSet.create();

    @Override
    public void duringSetup(DuringSetupAccess access) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType memberNameClass = guest.lookupBootClassLoaderType("java.lang.invoke.MemberName");
        memberNameIsMethod = guest.lookupMethod(memberNameClass, "isMethod");
        memberNameIsConstructor = guest.lookupMethod(memberNameClass, "isConstructor");
        memberNameIsField = guest.lookupMethod(memberNameClass, "isField");
        memberNameGetMethodType = guest.lookupMethod(memberNameClass, "getMethodType");
        ResolvedJavaType caches = guest.lookupType(MethodHandleCaches.class);
        lookupMember = guest.lookupMethod(caches, "lookupMember", Member.class, MethodType.class, boolean.class);

        typedAccessors = field("java.lang.invoke.MethodHandleImpl$ArrayAccessor", "TYPED_ACCESSORS");
        typedCollectors = field("java.lang.invoke.MethodHandleImpl$Makers", "TYPED_COLLECTORS");

        var accessImpl = (DuringSetupAccessImpl) access;
        if (ImageLayerBuildingSupport.lastImageBuild()) {
            initialTypes = guest.invokeStatic(guest.lookupMethod(caches, "initialMethodTypes"));
            addInitialType = guest.lookupMethod(guest.lookupType(List.class), "add", Object.class);
            accessImpl.registerObjectReachabilityHandler(this::registerHeapMethodType, guest.lookupType(MethodType.class));
        }

        MethodHandleInvokerRenamingSubstitutionProcessor substitutionProcessor = new MethodHandleInvokerRenamingSubstitutionProcessor(accessImpl.getBigBang());
        ImageSingletons.add(MethodHandleInvokerRenamingSubstitutionProcessor.class, substitutionProcessor);
        accessImpl.registerSubstitutionProcessor(substitutionProcessor);

        accessImpl.registerObjectReachabilityHandler(this::registerHeapMemberName, memberNameClass);
        accessImpl.registerObjectReachabilityHandler(this::registerHeapSpeciesData, guest.lookupBootClassLoaderType("java.lang.invoke.BoundMethodHandle$SpeciesData"));
    }

    private static ResolvedJavaField field(String className, String fieldName) {
        return JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupBootClassLoaderType(className), fieldName);
    }

    private abstract static class CacheTransformer implements JVMCIFieldValueTransformerWithAvailability {
        @Override
        public boolean isAvailable() {
            return BuildPhaseProvider.isHostedUniverseBuilt();
        }
    }

    /** Copy only the cache entries selected by analysis. Leave both keys and values in the guest. */
    private static JavaConstant filterCache(JavaConstant original, JavaConstant result, Predicate<JavaConstant> include) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaMethod entries = guest.lookupMethod(guest.lookupType(MethodHandleCaches.class), "entries", Map.class);
        ResolvedJavaMethod getKey = guest.lookupMethod(guest.lookupType(Map.Entry.class), "getKey");
        ResolvedJavaMethod getValue = guest.lookupMethod(guest.lookupType(Map.Entry.class), "getValue");
        ResolvedJavaMethod put = guest.lookupMethod(guest.lookupType(Map.class), "put", Object.class, Object.class);
        guest.asGuestArrayElements(guest.invokeStatic(entries, original), guest.lookupType(Object.class)).forEach(entry -> {
            JavaConstant value = guest.invoke(getValue, entry);
            if (include.test(value)) {
                guest.invoke(put, result, guest.invoke(getKey, entry), value);
            }
        });
        return result;
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        var access = (BeforeAnalysisAccessImpl) a;

        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            /*
             * MethodType can share its immutable parameter array when changing the return type.
             * Whether this happened in the builder depends on which method type was interned first.
             * Canonicalize the image field only, keeping class identity and parameter order intact.
             */
            var parameterArrays = new ConcurrentHashMap<List<Class<?>>, Class<?>[]>();
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(MethodType.class, "ptypes"), (_, original) -> {
                Class<?>[] types = (Class<?>[]) original;
                return types.length == 0 ? types : parameterArrays.computeIfAbsent(Arrays.asList(types), _ -> types.clone());
            });
        }
        ResolvedJavaType methodHandleImpl = guest.lookupBootClassLoaderType("java.lang.invoke.MethodHandleImpl");
        eagerlyInitializeFunctions(methodHandleImpl, "NFS", "getFunction", byte.class);
        eagerlyInitializeFunctions(methodHandleImpl, "HANDLES", "getConstantHandle", int.class);
        eagerlyInitializeFunctions(guest.lookupBootClassLoaderType("java.lang.invoke.Invokers"), "NFS", "getFunction", byte.class);
        eagerlyInitializeValueConversionsCaches();
        eagerlyInitializeCallSite();
        eagerlyInitializeLazyInitializingVarHandle();

        access.registerSubtypeReachabilityHandler(MethodHandleFeature::registerVarHandleMethodsForReflection, guest.lookupType(VarHandle.class));
        access.registerSubtypeReachabilityHandler(MethodHandleFeature::scanBoundMethodHandle, guest.lookupBootClassLoaderType("java.lang.invoke.BoundMethodHandle"));

        AnalysisMetaAccess metaAccess = access.getMetaAccess();
        ImageHeapScanner heapScanner = access.getUniverse().getHeapScanner();
        /*
         * The cache is not seen by analysis until the hosted universe is built. This still relies
         * on ConcurrentHashMap having been reached and fully analysed through other uses (GR-46027).
         */
        access.registerFieldValueTransformer(field("java.lang.invoke.ClassSpecializer", "cache"), new CacheTransformer() {
            @Override
            public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                JavaConstant filtered = JVMCIReflectionUtil.newInstance(guest.lookupType(ConcurrentHashMap.class));
                return filterCache(originalValue, filtered, takeReachableSpeciesData()::contains);
            }
        });
        access.registerFieldValueTransformer(field("java.lang.invoke.DirectMethodHandle", "ACCESSOR_FORMS"), NewEmptyArrayFieldValueTransformer.INSTANCE);
        if (ImageLayerBuildingSupport.lastImageBuild()) {
            ResolvedJavaField types = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(MethodTypeInternTable.class), "initialTypes");
            access.registerFieldValueTransformer(types, (receiver, originalValue) -> initialTypes);
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                /*
                 * Shared layer code can use MethodTypes that are never visited by this layer's
                 * reachability callbacks. Keep them in the runtime intern table so that runtime
                 * lookups return the same objects as those embedded in shared layer code.
                 */
                HostedImageLayerBuildingSupport.singleton().getLoader().forEachPersistedMethodType(type -> registerHeapMethodType(guest.getSnippetReflection().forObject(type)));
            }
        }

        // We initialize most of method-handle-related classes eagerly.
        access.allowStableFieldFoldingBeforeAnalysis(field("java.lang.invoke.MethodHandleImpl", "ARRAYS"));
        access.allowStableFieldFoldingBeforeAnalysis(field("java.lang.invoke.ClassSpecializer$SpeciesData", "factories"));
        access.allowStableFieldFoldingBeforeAnalysis(field("java.lang.invoke.ClassSpecializer$SpeciesData", "nominalGetters"));
        access.allowStableFieldFoldingBeforeAnalysis(field("java.lang.invoke.MethodType", "form"));
        access.allowStableFieldFoldingBeforeAnalysis(field("java.lang.invoke.SimpleMethodHandle", "BMH_SPECIES"));
        access.allowStableFieldFoldingBeforeAnalysis(field("jdk.internal.reflect.ReflectionFactory", "config"));

        CacheTransformer methodHandleArrayTransformer = new CacheTransformer() {
            @Override
            public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                var reflection = guest.getProviders().getConstantReflection();
                int length = reflection.readArrayLength(originalValue);
                JavaConstant filtered = JVMCIReflectionUtil.newArrayInstance(guest.lookupType(MethodHandle.class), length);
                for (int i = 0; i < length; i++) {
                    JavaConstant handle = reflection.readArrayElement(originalValue, i);
                    if (!handle.isNull() && heapScanner.isObjectReachable(handle)) {
                        guest.writeArrayElement(filtered, i, handle);
                    }
                }
                return filtered;
            }
        };

        /*
         * SpeciesData.transformHelpers and MethodHandleImpl.ARRAYS are lazily initialized caches of
         * MethodHandle objects. We do not want to make a MethodHandle reachable just because the
         * image builder initialized a cache, so we filter out unreachable objects. This also solves
         * the problem when late image heap re-scanning after static analysis would see a method
         * handle that was not yet cached during static analysis, in which case image building would
         * fail because new types would be made reachable after analysis.
         */
        access.registerFieldValueTransformer(field("java.lang.invoke.ClassSpecializer$SpeciesData", "transformHelpers"), methodHandleArrayTransformer);
        access.registerFieldValueTransformer(field("java.lang.invoke.MethodHandleImpl", "ARRAYS"), methodHandleArrayTransformer);

        /* Only retain string concatenation pairs for which both handles are already reachable. */
        String strategy = "java.lang.invoke.StringConcatFactory$InlineHiddenClassStrategy";
        ResolvedJavaType referencedKeyMap = guest.lookupBootClassLoaderType("jdk.internal.util.ReferencedKeyMap");
        ResolvedJavaMethod create = guest.lookupMethod(referencedKeyMap, "create", boolean.class, Supplier.class);
        ResolvedJavaMethod supplier = guest.lookupMethod(referencedKeyMap, "concurrentHashMapSupplier");
        ResolvedJavaType pair = guest.lookupBootClassLoaderType(strategy + "$MethodHandlePair");
        ResolvedJavaMethod constructorGetter = guest.lookupMethod(pair, "constructor");
        ResolvedJavaMethod concatenatorGetter = guest.lookupMethod(pair, "concatenator");
        ResolvedJavaMethod get = guest.lookupMethod(guest.lookupType(SoftReference.class), "get");
        access.registerFieldValueTransformer(field(strategy, "CACHE"), new CacheTransformer() {
            @Override
            public JavaConstant transform(JavaConstant receiver, JavaConstant originalValue) {
                JavaConstant result = guest.invokeStatic(create, JavaConstant.forBoolean(true), guest.invokeStatic(supplier));
                return filterCache(originalValue, result, value -> {
                    JavaConstant object = guest.invoke(get, value);
                    if (object.isNull()) {
                        return false;
                    }
                    JavaConstant constructor = guest.invoke(constructorGetter, object);
                    JavaConstant concatenator = guest.invoke(concatenatorGetter, object);
                    return !constructor.isNull() && !concatenator.isNull() && heapScanner.isObjectReachable(constructor) && heapScanner.isObjectReachable(concatenator);
                });
            }
        });

        /*
         * Retrieve all six basic types from the java.lang.invoke.LambdaForm$BasicType class (void,
         * int, long, float, double, Object) and invoke the
         * java.lang.invoke.LambdaForm.createFormsFor method to ensure that the analysis tracks
         * these types. This addresses an issue that arises when these types are created after
         * analysis as a side effect of using reflection in the image builder (for example in a
         * method Feature.beforeCompilation()), thereby registering new elements into the image heap
         * (elements that were not tracked in the analysis).
         */
        ResolvedJavaType lambdaFormClass = guest.lookupBootClassLoaderType("java.lang.invoke.LambdaForm");
        ResolvedJavaType basicTypeClass = guest.lookupBootClassLoaderType("java.lang.invoke.LambdaForm$BasicType");
        ResolvedJavaMethod createIdentityForm = JVMCIReflectionUtil.getUniqueDeclaredMethod(lambdaFormClass, "createIdentityForm", basicTypeClass);
        basicTypeClass.initialize();
        guest.asGuestArrayElements(JVMCIReflectionUtil.readStaticField(basicTypeClass, "ALL_TYPES"), basicTypeClass).forEach(type -> guest.invokeStatic(createIdentityForm, type));

        /*
         * Allocating PerfCounter objects at run-time is not supported. For more details see the
         * Target_jdk_internal_perf_PerfCounter substitutions. Here we ensure that the @Stable field
         * java.lang.invoke.LambdaForm.LF_FAILED is initialized and is allowed to be folded before
         * analysis to eliminate any code paths that would try initializing it.
         */
        guest.invokeStatic(guest.lookupMethod(lambdaFormClass, "failedCompilationCounter"));
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(lambdaFormClass, "LF_FAILED"));

        // Generate BoundMethodHandle species referenced by LambdaForm$Holder.
        ResolvedJavaMethod constant = guest.lookupMethod(guest.lookupType(MethodHandles.class), "constant", Class.class, Object.class);
        var reflection = guest.getProviders().getConstantReflection();
        JavaConstant zeroLong = guest.boxPrimitive(JavaConstant.forLong(0));
        JavaConstant zeroFloat = guest.boxPrimitive(JavaConstant.forFloat(0));
        guest.invokeStatic(constant, reflection.asJavaClass(guest.lookupType(long.class)), zeroLong);
        guest.invokeStatic(constant, reflection.asJavaClass(guest.lookupType(float.class)), zeroFloat);

        if (RuntimeClassLoading.isSupported()) {
            /*
             * When crema is enabled, the standard, class-generating, method handle code paths are
             * used. This requires some methods to always be available to be called by such
             * generated code.
             */
            // MethodHandles.classData(Class)
            AnalysisType methodHandlesType = metaAccess.lookupJavaType(MethodHandles.class);
            AnalysisMethod classDataMethod = (AnalysisMethod) JVMCIReflectionUtil.getUniqueDeclaredMethod(metaAccess, methodHandlesType, "classData", Class.class);
            access.registerAsRoot(classDataMethod, true, "This can be accessed by generated code when crema is enabled");

            // BoundMethodHandle(MethodType, LambdaForm)
            VMAccess vmAccess = GuestAccess.get();
            AnalysisType boundMHType = metaAccess.getUniverse().lookup(vmAccess.lookupBootClassLoaderType("java.lang.invoke.BoundMethodHandle"));
            AnalysisType methodTypeType = metaAccess.getUniverse().lookup(vmAccess.lookupBootClassLoaderType("java.lang.invoke.MethodType"));
            AnalysisType lambdaFormType = metaAccess.getUniverse().lookup(vmAccess.lookupBootClassLoaderType("java.lang.invoke.LambdaForm"));
            AnalysisMethod bmhCtor = (AnalysisMethod) JVMCIReflectionUtil.getDeclaredConstructor(boundMHType, methodTypeType, lambdaFormType);
            access.registerAsRoot(bmhCtor, true, "This can be accessed by generated code when crema is enabled");

            // DirectMethodHandle$Holder helpers
            for (AnalysisMethod method : access.findTypeByName("java.lang.invoke.DirectMethodHandle$Holder").getDeclaredMethods(false)) {
                access.registerAsRoot(method, true, "This can be accessed by generated code when crema is enabled");
            }
        }
    }

    private static void eagerlyInitializeFunctions(ResolvedJavaType holder, String arrayField, String getter, Class<?> indexType) {
        GuestAccess guest = GuestAccess.get();
        holder.initialize();
        int count = guest.getProviders().getConstantReflection().readArrayLength(JVMCIReflectionUtil.readStaticField(holder, arrayField));
        ResolvedJavaMethod method = guest.lookupMethod(holder, getter, indexType);
        for (int i = 0; i < count; i++) {
            guest.invokeStatic(method, indexType == byte.class ? JavaConstant.forByte((byte) i) : JavaConstant.forInt(i));
        }
    }

    /**
     * Eagerly initialize method handle caches in {@link ValueConversions} so that 1) we avoid
     * reflection registration for conversion methods, and 2) the static analysis already sees a
     * consistent snapshot that does not change after analysis when the JDK needs more conversions.
     */
    private static void eagerlyInitializeValueConversionsCaches() {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType conversions = guest.lookupType(ValueConversions.class);
        ResolvedJavaType wrapper = guest.lookupType(Wrapper.class);
        wrapper.initialize();
        guest.invokeStatic(guest.lookupMethod(conversions, "ignore"));
        ResolvedJavaMethod box = guest.lookupMethod(conversions, "boxExact", Wrapper.class);
        ResolvedJavaMethod unbox = guest.lookupMethod(conversions, "unboxExact", Wrapper.class, boolean.class);
        ResolvedJavaMethod widen = guest.lookupMethod(conversions, "unboxWiden", Wrapper.class);
        ResolvedJavaMethod cast = guest.lookupMethod(conversions, "unboxCast", Wrapper.class);
        ResolvedJavaMethod convert = guest.lookupMethod(conversions, "convertPrimitive", Wrapper.class, Wrapper.class);
        for (Wrapper src : Wrapper.values()) {
            if (src == Wrapper.VOID) {
                continue;
            }
            JavaConstant source = JVMCIReflectionUtil.readStaticField(wrapper, src.name());
            if (src.primitiveType().isPrimitive()) {
                guest.invokeStatic(box, source);
                guest.invokeStatic(unbox, source, JavaConstant.forBoolean(false));
                guest.invokeStatic(unbox, source, JavaConstant.forBoolean(true));
                guest.invokeStatic(widen, source);
                guest.invokeStatic(cast, source);
            }
            for (Wrapper dst : Wrapper.values()) {
                if (dst != Wrapper.VOID && (src == dst || (src.primitiveType().isPrimitive() && dst.primitiveType().isPrimitive()))) {
                    guest.invokeStatic(convert, source, JVMCIReflectionUtil.readStaticField(wrapper, dst.name()));
                }
            }
        }
    }

    private static void eagerlyInitializeCallSite() {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType callSite = guest.lookupType(CallSite.class);
        guest.invokeStatic(guest.lookupMethod(callSite, "getTargetHandle"));
        guest.invokeStatic(guest.lookupMethod(callSite, "uninitializedCallSiteHandle"));
    }

    /**
     * Eagerly initializes a JDK method-handle cache that would otherwise trigger reflection
     * registration after analysis.
     */
    private static void eagerlyInitializeLazyInitializingVarHandle() {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType lazy = guest.lookupBootClassLoaderType("java.lang.invoke.LazyInitializingVarHandle");
        if (lazy != null) {
            guest.invokeStatic(guest.lookupMethod(lazy, "ensureInitializedMh"));
        }
    }

    private static void registerVarHandleMethodsForReflection(JVMCIFeatureAccess.DuringAnalysisAccess access, ResolvedJavaType subtype) {
        ResolvedJavaType original = OriginalClassProvider.getOriginalType(subtype);
        if (JVMCIReflectionUtil.getPackageName(original).equals(JLI_PACKAGE) && !original.equals(GuestAccess.get().lookupType(VarHandle.class))) {
            JVMCIRuntimeReflection.register(original.getDeclaredMethods(false));
        }
    }

    private void registerHeapMethodType(JavaConstant methodType) {
        assert ImageLayerBuildingSupport.lastImageBuild();
        synchronized (registeredMethodTypes) {
            if (registeredMethodTypes.add(methodType)) {
                GuestAccess.get().invoke(addInitialType, initialTypes, methodType);
            }
        }
    }

    private void registerHeapMemberName(JavaConstant memberName) {
        /*
         * Optimizations can eliminate the MethodHandle and leave a MemberName which is still used
         * for a call or a field access. Resolve it in the same VM as its declaring class.
         */
        GuestAccess guest = GuestAccess.get();
        boolean constructor = guest.invoke(memberNameIsConstructor, memberName).asBoolean();
        boolean method = guest.invoke(memberNameIsMethod, memberName).asBoolean();
        if (!method && !constructor && !guest.invoke(memberNameIsField, memberName).asBoolean()) {
            return;
        }
        JavaConstant methodType = method || constructor ? guest.invoke(memberNameGetMethodType, memberName) : JavaConstant.NULL_POINTER;
        JavaConstant member = guest.invokeStatic(lookupMember, memberName, methodType, JavaConstant.forBoolean(constructor));
        if (!member.isNull()) {
            if (method || constructor) {
                JVMCIRuntimeReflection.register(guest.asResolvedJavaMethod(member));
            } else {
                JVMCIRuntimeReflection.register(guest.asResolvedJavaField(member));
            }
        }
    }

    private void registerHeapSpeciesData(JavaConstant speciesData) {
        synchronized (heapSpeciesDataLock) {
            VMError.guarantee(heapSpeciesData != null, "The collected SpeciesData objects have already been processed.");
            heapSpeciesData.add(speciesData);
        }
    }

    private EconomicSet<JavaConstant> takeReachableSpeciesData() {
        synchronized (heapSpeciesDataLock) {
            VMError.guarantee(heapSpeciesData != null, "The collected SpeciesData objects have already been processed.");
            EconomicSet<JavaConstant> result = heapSpeciesData;
            /*
             * No uses of heapSpeciesData should be needed after this point. Setting it to null while
             * holding the lock prevents concurrent object-reachable callbacks from silently adding
             * SpeciesData objects after filtering has started.
             */
            heapSpeciesData = null;
            return result;
        }
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        int numTypes = access.getUniverse().getTypes().size();
        ScanReason reason = new ObjectScanner.OtherReason("Manual rescan triggered during analysis from " + MethodHandleFeature.class);
        access.rescanRoot(typedAccessors, reason);
        access.rescanRoot(typedCollectors, reason);
        if (numTypes != access.getUniverse().getTypes().size()) {
            access.requireAnalysisIteration();
        }
    }

    private static void scanBoundMethodHandle(JVMCIFeatureAccess.DuringAnalysisAccess a, ResolvedJavaType subtype) {
        ResolvedJavaType bmhSubtype = OriginalClassProvider.getOriginalType(subtype);
        /* Allow access to species class args at runtime. */
        for (ResolvedJavaField arg : bmhSubtype.getInstanceFields(false)) {
            if (arg.getName().startsWith("arg")) {
                JVMCIRuntimeReflection.register(arg);
            }
        }

        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        access.getBigBang().postTask(unused -> {
            ResolvedJavaField bmhSpeciesField = JVMCIReflectionUtil.getUniqueDeclaredField(true, bmhSubtype, "BMH_SPECIES");
            if (bmhSpeciesField != null) {
                if (RuntimeClassLoading.isSupported()) {
                    /*
                     * When crema is enabled, the method handle code will read this field
                     * "reflectively" through a member name. It is not enough to preserve
                     * java.lang.invoke since the BoundMethodHandle subclasses can be dynamically
                     * generated at build time.
                     */
                    access.registerAsAccessed(bmhSpeciesField);
                }
                access.rescanRoot(bmhSpeciesField, new ObjectScanner.OtherReason("Manual rescan triggered from a subtype reachability handler in " + MethodHandleFeature.class));
            }
        });

        if (!access.getBigBang().executorIsStarted()) {
            access.requireAnalysisIteration();
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        assert MethodHandleInvokerRenamingSubstitutionProcessor.singleton().checkAllTypeNames();
    }
}
