/*
 * Copyright (c) 2018, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.jdk;

import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.ObjectScanner;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.JVMCIObjectReachableCallback;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.svm.core.StaticFieldsSupport;
import com.oracle.svm.guest.staging.core.invoke.VarHandleInitialization;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.jdk.VarHandleSupport;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeCompilationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.internal.vm.annotation.Stable;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * This file together with {@link VarHandleSupport} contains most of the code necessary for
 * supporting VarHandle (and DirectMethodHandle field accessors) in native images. The actual
 * intrinsification of the accessors happens in hosted-only code during inlining before analysis.
 * <p>
 * The VarHandle implementation in the JDK uses some invokedynamic and method handles, but also a
 * lot of explicit Java code (a lot of it automatically generated): The main entry point from the
 * point of view of the user is the class VarHandle, which contains signature-polymorphic method
 * prototypes for the various access modes. The image VM has already bootstrapped the calls when
 * we parse the bytecode, so the bytecode parser sees calls to guard methods defined in
 * VarHandleGuards. Methods of that class are method handle intrinsification roots for inlining
 * before analysis. The intrinsification removes all the method handle invocation logic and reduces
 * the logic to a single call to the actual access logic. This logic is in various automatically
 * generated accessor classes named
 * "VarHandle{Booleans|Bytes|Chars|Doubles|Floats|Ints|Longs|Shorts|Objects}.{Array|FieldInstanceReadOnly|FieldInstanceReadWrite|FieldStaticReadOnly|FieldStaticReadWrite}".
 * The intrinsification might be able to inline these methods and even transform unsafe accesses by
 * offset to field accesses, but we cannot rely on it always being able to do in every case.
 * <p>
 * The accessor classes for field access (both instance and static field access) store the offset of
 * the field that is used for Unsafe memory access. We need to 1) properly register these fields as
 * unsafe accessed so that our static analysis is correct, and 2) recompute the field offsets from
 * the hosted offsets to the runtime offsets. Luckily, we have all information to reconstruct the
 * original {@link java.lang.reflect.Field}. But since there can be VarHandle for fields that are hidden for
 * reflection, we actually do not reconstruct the {@link java.lang.reflect.Field} but the {@link ResolvedJavaField}
 * (see {@link #findVarHandleOriginalField}).
 * <p>
 * The registration for unsafe access happens in {@link #registerReachableHandle} which is called
 * for every relevant object once it becomes reachable and so part of the image heap.
 * <p>
 * The field offset recomputations are registered for all classes manually (a bit of code
 * duplication on our side), but all recomputations use the same custom field value recomputation
 * handler. For static fields, also the base of the Unsafe access needs to be changed to the static
 * field holder arrays defined in {@link StaticFieldsSupport}. VarHandle access to arrays is the
 * simplest case: we only need field value recomputations for the array base offset and array index
 * shift.
 */
@AutomaticallyRegisteredFeature
public class VarHandleFeature implements InternalFeature {

    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    class VarHandleSupportImpl extends VarHandleSupport {
        @Override
        protected ResolvedJavaField findVarHandleField(CoreProviders providers, JavaConstant varHandleConstant, boolean guaranteeUnsafeAccessed) {
            JavaConstant handle = varHandleConstant instanceof ImageHeapConstant imageConstant ? imageConstant.getHostedObject() : varHandleConstant;
            VMError.guarantee(handle != null && !handle.isNull(), "Missing original VarHandle");
            ResolvedJavaField original = findVarHandleOriginalField(handle);
            VMError.guarantee(original != null, "Expected a field handle for %s", handle);
            AnalysisField analysisField = aUniverse.lookup(original);
            ResolvedJavaField result = hUniverse == null ? analysisField : hUniverse.lookup(analysisField);

            if (guaranteeUnsafeAccessed) {
                AnalysisError.guarantee(analysisField.isUnsafeAccessed(), "Field not registered as unsafe accessed %s", analysisField);
            }

            return result;
        }
    }

    private Map<ResolvedJavaType, VarHandleInfo> infos;
    private ResolvedJavaType varFormType;
    private ResolvedJavaMethod parameterType;
    private AnalysisUniverse aUniverse;
    private HostedUniverse hUniverse;

    @Override
    public void duringSetup(DuringSetupAccess a) {
        var access = (DuringSetupAccessImpl) a;
        aUniverse = access.getUniverse();
        GuestAccess guest = GuestAccess.get();
        infos = buildInfos(guest);
        varFormType = guest.lookupBootClassLoaderType("java.lang.invoke.VarForm");
        parameterType = JVMCIReflectionUtil.getDeclaredMethod(guest.lookupType(MethodType.class), "parameterType", guest.elements.java_lang_Class, guest.elements.primitiveInt);
        ImageSingletons.add(VarHandleSupport.class, new VarHandleSupportImpl());

        /*
         * Initialize fields of VarHandle instances that are @Stable eagerly, so that during method
         * handle intrinsification loads of those fields and array elements can be constant-folded.
         *
         * Note that we do this on purpose here in an object replacer, and not in an object
         * reachability handler: Intrinsification happens as part of method inlining before
         * analysis, i.e., before the static analysis, i.e., before the VarHandle object itself is
         * marked as reachable. The goal of intrinsification is to actually avoid making the
         * VarHandle object itself reachable.
         */
        var initialize = guest.lookupMethod(guest.lookupType(VarHandleInitialization.class), "initialize", Object.class);
        var hostVM = access.getHostVM();
        access.registerJVMCIObjectReplacer(object -> {
            if (!hostVM.isRelocatedPointer(object) && (guest.elements.java_lang_invoke_VarHandle.isInstance(object) || varFormType.isInstance(object))) {
                guest.invokeStatic(initialize, object);
            }
            return object;
        });

        JVMCIObjectReachableCallback callback = (_, object, reason) -> registerReachableHandle(object, reason);
        access.registerObjectReachableCallback(callback, GuestAccess.elements().java_lang_invoke_VarHandle);
        access.registerObjectReachableCallback(callback, GuestAccess.elements().java_lang_invoke_DirectMethodHandle);
    }

    /**
     * Register the folding of {@link Stable} fields that are initialized as a part of object
     * replacer in {@link VarHandleInitialization#initialize(Object)}. Folding the registered {@link Stable} fields is
     * important for our intrinsification of {@link VarHandle}s to work properly. See the items
     * below for more details:
     *
     * @see VarHandleFeature
     * @see #duringSetup
     * @see VarHandleInitialization
     */
    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        var access = (FeatureImpl.BeforeAnalysisAccessImpl) a;
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.elements().java_lang_invoke_VarHandle, "methodTypeTable"));
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.elements().java_lang_invoke_VarHandle, "methodHandleTable"));
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(varFormType, "methodType_V_table"));
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess a) {
        var access = (BeforeCompilationAccessImpl) a;
        hUniverse = access.getUniverse();
    }

    /** Also used by the hosted foreign-memory and vector plugins. */
    public static void eagerlyInitializeVarHandle(VarHandle varHandle) {
        VarHandleInitialization.eagerlyInitializeVarHandle(varHandle);
    }

    private static Map<ResolvedJavaType, VarHandleInfo> buildInfos(GuestAccess guest) {
        Map<ResolvedJavaType, VarHandleInfo> infos = new HashMap<>();
        for (Map.Entry<String, JavaKind> type : Map.of(
                        "Booleans", JavaKind.Boolean,
                        "Bytes", JavaKind.Byte,
                        "Chars", JavaKind.Char,
                        "Doubles", JavaKind.Double,
                        "Floats", JavaKind.Float,
                        "Ints", JavaKind.Int,
                        "Longs", JavaKind.Long,
                        "Shorts", JavaKind.Short,
                        "References", JavaKind.Object).entrySet()) {
            String prefix = "java.lang.invoke.VarHandle" + type.getKey();
            addFieldHandles(guest, infos, prefix + "$FieldInstance", type.getValue(), false);
            addFieldHandles(guest, infos, prefix + "$FieldStatic", type.getValue(), true);
        }

        ResolvedJavaType staticAccessor = guest.lookupBootClassLoaderType("java.lang.invoke.DirectMethodHandle$StaticAccessor");
        infos.put(staticAccessor, new VarHandleInfo(true, null, field(staticAccessor, "fieldType"), field(staticAccessor, "staticOffset"), field(staticAccessor, "staticBase")));
        ResolvedJavaType accessor = guest.lookupBootClassLoaderType("java.lang.invoke.DirectMethodHandle$Accessor");
        infos.put(accessor, new VarHandleInfo(false, null, field(accessor, "fieldType"), field(accessor, "fieldOffset"), null));
        return infos;
    }

    private static void addFieldHandles(GuestAccess guest, Map<ResolvedJavaType, VarHandleInfo> infos, String prefix, JavaKind kind, boolean isStatic) {
        ResolvedJavaType readOnly = guest.lookupBootClassLoaderType(prefix + "ReadOnly");
        ResolvedJavaType readWrite = guest.lookupBootClassLoaderType(prefix + "ReadWrite");
        assert readOnly.isAssignableFrom(readWrite);
        VarHandleInfo info = new VarHandleInfo(isStatic, kind, null, field(readOnly, "fieldOffset"), field(readOnly, isStatic ? "base" : "receiverType"));
        infos.put(readOnly, info);
        infos.put(readWrite, info);
    }

    private static ResolvedJavaField field(ResolvedJavaType type, String name) {
        return JVMCIReflectionUtil.getUniqueDeclaredField(type, name);
    }

    private void registerReachableHandle(JavaConstant handle, ObjectScanner.ScanReason reason) {
        ResolvedJavaField original = findVarHandleOriginalField(handle);
        if (original == null) {
            return;
        }
        AnalysisField field = aUniverse.lookup(original);
        /*
         * Late class initialization can create new handles after analysis. Their fields must
         * already have been registered by another handle during analysis.
         */
        if (!field.isUnsafeAccessed()) {
            VMError.guarantee(hUniverse == null, "New VarHandle %s found after static analysis for field %s", handle, field);
            field.registerAsUnsafeAccessed(reason);
        }
    }

    /**
     * The offsets stored in a field handle refer to the original VM layout. Resolve them there
     * before looking up the resulting field in the analysis or hosted universe.
     */
    private ResolvedJavaField findVarHandleOriginalField(JavaConstant handle) {
        GuestAccess guest = GuestAccess.get();
        var providers = guest.getProviders();
        var reflection = providers.getConstantReflection();
        VarHandleInfo info = infos.get(providers.getMetaAccess().lookupJavaType(handle));
        if (info == null) {
            /* Array handles and non-field direct method handles have no field to register. */
            return null;
        }
        JavaKind kind = info.kind();
        if (kind == null) {
            kind = reflection.asJavaType(reflection.readFieldValue(info.fieldType(), handle)).getJavaKind();
        }
        JavaConstant fieldOffset = reflection.readFieldValue(info.offset(), handle);
        long offset = fieldOffset.getJavaKind() == JavaKind.Int ? fieldOffset.asInt() : fieldOffset.asLong();
        ResolvedJavaField result;
        if (info.isStatic()) {
            JavaConstant base = reflection.readFieldValue(info.baseOrReceiverType(), handle);
            result = providers.getMetaAccessExtensionProvider().getStaticFieldForAccess(base, offset, kind);
        } else {
            JavaConstant receiver;
            if (info.baseOrReceiverType() != null) {
                receiver = reflection.readFieldValue(info.baseOrReceiverType(), handle);
            } else {
                /* DirectMethodHandle.Accessor carries the receiver type in its method type. */
                JavaConstant type = guest.invoke(guest.elements.java_lang_invoke_MethodHandle_type, handle);
                receiver = guest.invoke(parameterType, type, JavaConstant.INT_0);
            }
            result = reflection.asJavaType(receiver).findInstanceFieldWithOffset(offset, kind);
        }
        VMError.guarantee(result != null, "Could not resolve field for %s with offset %s and kind %s", handle, offset, kind);
        return result;
    }

    private record VarHandleInfo(boolean isStatic, JavaKind kind, ResolvedJavaField fieldType, ResolvedJavaField offset, ResolvedJavaField baseOrReceiverType) {
    }
}
