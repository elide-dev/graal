/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.interpreter.hosted;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.graal.code.PreparedSignature;
import com.oracle.svm.core.interpreter.InterpreterHostedSupport.InterpreterMetadata;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedInstanceClass;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaField;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaType;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.interpreter.metadata.InterpreterUnresolvedSignature;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.LineNumberTable;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Per-build association between analysis objects and interpreter metadata in the isolated guest.
 * Only hierarchy edges are followed during type creation. Members can refer back to their holder.
 */
final class GuestInterpreterMetadata {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType objectType = guest.lookupType(InterpreterResolvedObjectType.class);
    private final ResolvedJavaMethod createType = guest.lookupMethod(objectType, "createInGuest", Class.class, String.class, int.class, InterpreterResolvedJavaType.class,
                    InterpreterResolvedObjectType.class, InterpreterResolvedObjectType[].class, String.class, String[].class);
    private final ResolvedJavaType methodType = guest.lookupType(InterpreterResolvedJavaMethod.class);
    private final ResolvedJavaType fieldType = guest.lookupType(InterpreterResolvedJavaField.class);
    private final JavaConstant signatures = JVMCIReflectionUtil.newInstance(guest.lookupType(InterpreterUnresolvedSignature.Builder.class));
    private final ResolvedJavaMethod createMethod = guest.lookupMethod(methodType, "createInGuest", InterpreterUnresolvedSignature.Builder.class, InterpreterResolvedObjectType.class,
                    String.class, String.class, int.class, int.class, int.class, MethodRef.class, byte[].class, int[].class, int[].class);
    private final ResolvedJavaMethod createField = guest.lookupMethod(fieldType, "createInGuest", InterpreterResolvedObjectType.class, String.class, String.class, int.class, boolean.class);
    private final ResolvedJavaMethod setMethods = guest.lookupMethod(objectType, "setDeclaredMethods", InterpreterResolvedJavaMethod[].class);
    private final ResolvedJavaMethod setFields = guest.lookupMethod(objectType, "setDeclaredFields", InterpreterResolvedJavaField[].class);
    private final Map<AnalysisType, JavaConstant> types = new ConcurrentHashMap<>();
    private final Map<AnalysisMethod, JavaConstant> methods = new ConcurrentHashMap<>();
    private final Map<AnalysisField, JavaConstant> fields = new ConcurrentHashMap<>();
    private final CremaSubstitutions substitutions;
    private GuestInterpreterStubs.EntryPoints entryPoints;

    void installEntryPoints(FeatureImpl.BeforeAnalysisAccessImpl access) {
        entryPoints = GuestInterpreterStubs.installEntryPoints(guest, access);
    }

    GuestInterpreterMetadata(CremaSubstitutions substitutions) {
        this.substitutions = substitutions;
    }

    boolean hasType(AnalysisType type) {
        return types.containsKey(type);
    }

    boolean hasMethod(AnalysisMethod method) {
        return methods.containsKey(method);
    }

    InterpreterMetadata create(AnalysisType type, List<AnalysisMethod> declaredMethods, List<AnalysisField> declaredFields) {
        JavaConstant holder = getOrCreateType(type);
        if (type.isPrimitive()) {
            return new InterpreterMetadata(holder, JavaConstant.NULL_POINTER);
        }
        JavaConstant[] methodObjects = new JavaConstant[declaredMethods.size()];
        for (int i = 0; i < methodObjects.length; i++) {
            methodObjects[i] = methods.computeIfAbsent(declaredMethods.get(i), this::createMethod);
        }
        JavaConstant[] fieldObjects = new JavaConstant[declaredFields.size()];
        for (int i = 0; i < fieldObjects.length; i++) {
            fieldObjects[i] = fields.computeIfAbsent(declaredFields.get(i), this::createField);
        }
        JavaConstant array = guest.asArrayConstant(methodType, methodObjects);
        guest.invoke(setMethods, holder, array);
        guest.invoke(setFields, holder, guest.asArrayConstant(fieldType, fieldObjects));
        return new InterpreterMetadata(holder, array);
    }

    void prepareDispatch(FeatureImpl.BeforeCompilationAccessImpl access, ResolvedJavaField vtableHolderField, ScanReason reason) {
        var setIndex = guest.lookupMethod(methodType, "setVTableIndex", int.class);
        for (HostedMethod method : access.getUniverse().getMethods()) {
            JavaConstant target = methods.get(method.getWrapped());
            if (target != null) {
                int index = CremaFeature.interpreterVTableIndex(method);
                if (index != InterpreterResolvedJavaMethod.VTBL_UNINITIALIZED) {
                    guest.invoke(setIndex, target, JavaConstant.forInt(index));
                }
            }
        }

        // VTableHolder is an AbstractList over exactly this array, including the interface
        // dispatch tail. Avoid a guest-to-host Consumer invocation for every slot.
        var entriesField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(InterpreterResolvedObjectType.VTableHolder.class), "vtable");
        var setVtable = guest.lookupMethod(objectType, "setVtable", InterpreterResolvedJavaMethod[].class, int.class);
        for (HostedType type : access.getUniverse().getTypes()) {
            JavaConstant holder = types.get(type.getWrapped());
            if (holder == null || type.isPrimitive()) {
                continue;
            }
            HostedMethod[] table = type.getInterpreterDispatchTable();
            VMError.guarantee(table != null, "Missing dispatch table for %s", type);
            JavaConstant[] entries = new JavaConstant[table.length];
            for (int i = 0; i < entries.length; i++) {
                entries[i] = methods.getOrDefault(table[i].getWrapped(), JavaConstant.NULL_POINTER);
            }
            guest.invoke(setVtable, holder, guest.asArrayConstant(methodType, entries), JavaConstant.forInt(type.getInterpreterClassVTableLength()));
            access.getHeapScanner().rescanArrayBackedListField(holder, vtableHolderField, entriesField, reason);
        }

        var prepare = guest.lookupMethod(guest.lookupType(InterpreterSupport.class), "prepareSignature", ResolvedJavaMethod.class);
        var setSignature = guest.lookupMethod(methodType, "setPreparedSignature", PreparedSignature.class);
        JavaConstant support = GuestImageSingletonSupport.lookup(InterpreterSupport.class);
        for (JavaConstant method : methods.values()) {
            guest.invoke(setSignature, method, guest.invoke(prepare, support, method));
        }
    }

    boolean verifyPreparedSignatures() {
        var getSignature = guest.lookupMethod(methodType, "getPreparedSignature");
        for (JavaConstant method : methods.values()) {
            assert !guest.invoke(getSignature, method).isNull();
        }
        return true;
    }

    void finishFieldLayout(HostedUniverse universe) {
        var setOffset = guest.lookupMethod(fieldType, "setOffset", int.class);
        var setLayer = guest.lookupMethod(fieldType, "setInstalledLayerNum", int.class);
        var setType = guest.lookupMethod(fieldType, "setResolvedType", InterpreterResolvedJavaType.class);
        for (HostedField field : universe.getFields()) {
            JavaConstant target = fields.get(field.getWrapped());
            if (target == null) {
                assert !field.isAccessed() : "No interpreter field for " + field;
                continue;
            }
            guest.invoke(setOffset, target, JavaConstant.forInt(field.getOffset()));
            if (field.hasInstalledLayerNum()) {
                guest.invoke(setLayer, target, JavaConstant.forInt(field.getInstalledLayerNum()));
            }
            JavaConstant resolved = types.get(field.getType().getWrapped());
            if (resolved != null) {
                guest.invoke(setType, target, resolved);
            }
        }

        /* Sorting must wait until all the fields in the guest have their target offsets. */
        var setEnd = guest.lookupMethod(objectType, "setAfterFieldsOffset", int.class);
        var sort = guest.lookupMethod(objectType, "sortDeclaredFields");
        for (HostedType type : universe.getTypes()) {
            if (type.isPrimitive() || type.isArray()) {
                continue;
            }
            JavaConstant holder = types.get(type.getWrapped());
            if (holder == null) {
                assert !type.getWrapped().isReachable() : "No interpreter type for " + type;
                continue;
            }
            if (type instanceof HostedInstanceClass instanceClass) {
                guest.invoke(setEnd, holder, JavaConstant.forInt(instanceClass.getAfterFieldsOffset()));
            }
            guest.invoke(sort, holder);
        }
    }

    private JavaConstant createField(AnalysisField field) {
        String descriptor = JVMCIReflectionUtil.getTypeDescriptor(field.getType());
        return guest.invokeStatic(createField, getOrCreateType(field.getDeclaringClass()), guest.asGuestString(field.getName()), guest.asGuestString(descriptor),
                        JavaConstant.forInt(InterpreterResolvedJavaField.buildTimeFlags(field)), JavaConstant.forBoolean(field.getType().isWordType()));
    }

    private JavaConstant createMethod(AnalysisMethod method) {
        var modifiers = BuildTimeInterpreterUniverse.methodModifiers(method);
        String descriptor = method.getSignature().toMethodDescriptor().replace('.', '+');
        int flags = InterpreterResolvedJavaMethod.buildTimeFlags(method, modifiers.modifiers(), modifiers.substitutedNative(), descriptor);
        JavaConstant entry;
        if (method.isAbstract()) {
            entry = entryPoints.abstractMethod();
        } else if (substitutions.returnsFalse(method)) {
            entry = entryPoints.returnsFalse();
        } else {
            entry = MethodRefSupport.createGuestMethodRef(method);
        }
        JavaConstant code = JavaConstant.NULL_POINTER;
        JavaConstant lines = JavaConstant.NULL_POINTER;
        JavaConstant bcis = JavaConstant.NULL_POINTER;
        if (InterpreterHostedSupportImpl.shouldRetainMethodCode(method)) {
            byte[] bytes = method.getCode();
            if (bytes != null) {
                JavaConstant[] values = new JavaConstant[bytes.length];
                for (int i = 0; i < bytes.length; i++) {
                    values[i] = JavaConstant.forByte(bytes[i]);
                }
                code = guest.asArrayConstant(guest.lookupType(byte.class), values);
            }
            LineNumberTable table = method.getLineNumberTable();
            if (table != null) {
                lines = ints(table.getLineNumbers());
                bcis = ints(table.getBcis());
            }
        }
        return guest.invokeStatic(createMethod, signatures, getOrCreateType(method.getDeclaringClass()), guest.asGuestString(method.getName()), guest.asGuestString(descriptor),
                        JavaConstant.forInt(method.getMaxLocals()), JavaConstant.forInt(method.getMaxStackSize()), JavaConstant.forInt(flags), entry, code, lines, bcis);
    }

    private JavaConstant ints(int[] values) {
        JavaConstant[] constants = new JavaConstant[values.length];
        for (int i = 0; i < values.length; i++) {
            constants[i] = JavaConstant.forInt(values[i]);
        }
        return guest.asArrayConstant(guest.lookupType(int.class), constants);
    }

    private JavaConstant getOrCreateType(AnalysisType type) {
        if (type == null) {
            return JavaConstant.NULL_POINTER;
        }
        JavaConstant existing = types.get(type);
        if (existing != null) {
            return existing;
        }
        ResolvedJavaType original = OriginalClassProvider.getOriginalType(type);
        JavaConstant mirror = guest.getProviders().getConstantReflection().asJavaClass(original);
        AnalysisType[] interfaces = type.getInterfaces();
        JavaConstant[] parents = new JavaConstant[interfaces.length];
        for (int i = 0; i < parents.length; i++) {
            parents[i] = getOrCreateType(interfaces[i]);
        }
        var permitted = original.getPermittedSubclasses();
        JavaConstant names = permitted == null ? JavaConstant.NULL_POINTER : guest.asGuestStringArray(permitted.stream().map(JVMCIReflectionUtil::getTypeDescriptor).toArray(String[]::new));
        String source = type.getSourceFileName();
        JavaConstant result = guest.invokeStatic(createType, mirror, guest.asGuestString(JVMCIReflectionUtil.getTypeDescriptor(type)), JavaConstant.forInt(original.getModifiers()),
                        getOrCreateType(type.getComponentType()), getOrCreateType(type.getSuperclass()), guest.asArrayConstant(objectType, parents),
                        source == null ? JavaConstant.NULL_POINTER : guest.asGuestString(source), names);
        /*
         * Another analysis worker may be building the same parent. Never hold a map lock
         * across recursive hierarchy lookups. Publish only the winning guest object.
         */
        JavaConstant previous = types.putIfAbsent(type, result);
        return previous == null ? result : previous;
    }
}
