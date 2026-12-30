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
package com.oracle.svm.hosted.jni;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.configure.ClassNameSupport;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.hub.PredefinedClassesSupport;
import com.oracle.svm.core.jni.access.JNINativeLinkage;
import com.oracle.svm.core.jni.access.JNIReflectionDictionary;
import com.oracle.svm.core.jni.functions.JNIFunctions;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleClass;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleField;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleMethod;
import com.oracle.svm.guest.staging.core.jni.access.JNIAccessibleMethodDescriptor;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.hosted.classloading.ClassRegistryFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Builder access to the current layer's JNI dictionary. The guest owns the runtime maps, class
 * mirrors and method pointers. The builder retains analysis types and handles for rescanning and
 * completing entries after layout. Both VM configurations use the same registration path.
 */
final class JNIHostedDictionary {
    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType dictionaryType = guest.lookupType(JNIReflectionDictionary.class);
    private final ResolvedJavaType classType = guest.lookupType(JNIAccessibleClass.class);
    private final ResolvedJavaField methods = JVMCIReflectionUtil.getUniqueDeclaredField(classType, "methods");
    private final ResolvedJavaField fields = JVMCIReflectionUtil.getUniqueDeclaredField(classType, "fields");
    private final ResolvedJavaMethod addClass = JVMCIReflectionUtil.getUniqueDeclaredMethod(dictionaryType, "addOrUpdateClass",
                    guest.lookupType(Class.class), DynamicHubUtils.guestType(), guest.lookupType(String.class), guest.lookupType(boolean.class));
    private final ResolvedJavaMethod addMethod = guest.lookupMethod(classType, "addOrUpdateMethod", String.class, String.class, int.class, boolean.class, boolean.class);
    private final ResolvedJavaMethod addField = guest.lookupMethod(classType, "addOrUpdateField", String.class, int.class, boolean.class, boolean.class);
    private final ResolvedJavaMethod setAccessible = guest.lookupMethod(DynamicHubUtils.guestType(), "setJNIAccessible");
    private final ResolvedJavaMethod finishField = guest.lookupMethod(guest.lookupType(JNIAccessibleField.class), "finishBeforeCompilation", int.class, int.class, Class[].class);
    private final ResolvedJavaMethod finishMethod = guest.lookupMethod(guest.lookupType(JNIAccessibleMethod.class), "finishBeforeCompilation", Class[].class, int.class, int.class,
                    MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class, MethodRef.class);
    private final Map<AnalysisType, RegisteredClass> classes = new ConcurrentHashMap<>();
    private final Map<JNINativeLinkage, JavaConstant> linkages = new ConcurrentHashMap<>();
    private final JavaConstant dictionary;

    JNIHostedDictionary() {
        JNIReflectionDictionary.create();
        if (guest.isFullyIsolated()) {
            dictionary = JVMCIReflectionUtil.newInstance(dictionaryType);
            GuestImageSingletonSupport.add(dictionaryType, dictionary);
        } else {
            dictionary = guest.getSnippetReflection().forObject(JNIReflectionDictionary.currentLayer());
        }
    }

    void beforeAnalysis(BeforeAnalysisAccessImpl access) {
        /*
         * Classes indexed by hub ID are only published after analysis. Mark these fields as read
         * so the first assignment of each lazily allocated map is visible to the heap scanner.
         */
        access.registerAsRead(access.getUniverse().lookup(methods), "stores JNI-accessible methods");
        access.registerAsRead(access.getUniverse().lookup(fields), "stores JNI-accessible fields");
    }

    RegisteredClass registerClass(AnalysisType type, boolean preserved, DuringAnalysisAccessImpl access) {
        JavaConstant hub = access.getHostVM().dynamicHubConstant(type);
        JavaConstant clazz = JVMCIReflectionUtil.asReflectionConstant(guest, type);
        String name = ClassNameSupport.reflectionNameToJNIName(type.toClassName());
        JavaConstant entry = guest.invoke(addClass, dictionary, clazz, hub, guest.asGuestString(name), JavaConstant.forBoolean(preserved));
        return classes.computeIfAbsent(type, key -> {
            key.registerAsReachable("is accessed via JNI");
            guest.invoke(setAccessible, hub);
            if (!PredefinedClassesSupport.isPredefined(key) && JNIFunctions.Support.useClassRegistriesInFindClass()) {
                ClassRegistryFeature.addAOTClass(key);
            }
            access.rescanConstant(entry, OtherReason.UNKNOWN);
            return new RegisteredClass(entry);
        });
    }

    void registerNegativeClassLookup(String name) {
        guest.invoke(guest.lookupMethod(dictionaryType, "addNegativeClassLookupIfAbsent", String.class), dictionary, guest.asGuestString(name));
    }

    final class RegisteredClass {
        private final JavaConstant entry;
        private boolean hasMethods;
        private boolean hasFields;

        RegisteredClass(JavaConstant entry) {
            this.entry = entry;
        }

        JavaConstant registerMethod(JNIAccessibleMethodDescriptor descriptor, int modifiers, boolean preserved, boolean negative, DuringAnalysisAccessImpl access) {
            JavaConstant method = guest.invoke(addMethod, entry, guest.asGuestString(descriptor.getName()), guest.asGuestString(descriptor.getSignature()),
                            JavaConstant.forInt(modifiers), JavaConstant.forBoolean(preserved), JavaConstant.forBoolean(negative));
            if (!hasMethods) {
                access.getUniverse().getHeapScanner().rescanFieldConstant(entry, methods, OtherReason.UNKNOWN);
                hasMethods = true;
            }
            return method;
        }

        JavaConstant registerField(String name, int modifiers, boolean preserved, boolean negative, DuringAnalysisAccessImpl access) {
            JavaConstant field = guest.invoke(addField, entry, guest.asGuestString(name), JavaConstant.forInt(modifiers), JavaConstant.forBoolean(preserved), JavaConstant.forBoolean(negative));
            if (!hasFields) {
                access.getUniverse().getHeapScanner().rescanFieldConstant(entry, fields, OtherReason.UNKNOWN);
                hasFields = true;
            }
            return field;
        }
    }

    JavaConstant linkage(JNINativeLinkage linkage) {
        if (!guest.isFullyIsolated()) {
            return guest.getSnippetReflection().forObject(linkage);
        }
        return linkages.computeIfAbsent(linkage, key -> {
            var string = guest.elements.java_lang_String;
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(JNINativeLinkage.class), string, string, string);
            return guest.invoke(constructor, null, guest.asGuestString(key.getDeclaringClassName()), guest.asGuestString(key.getMethodName()), guest.asGuestString(key.getDescriptor()));
        });
    }

    void registerLinkage(JNINativeLinkage linkage, JavaConstant hub) {
        JavaConstant value = linkage(linkage);
        guest.invoke(JVMCIReflectionUtil.getUniqueDeclaredMethod(guest.lookupType(JNINativeLinkage.class), "setDeclaringClass", DynamicHubUtils.guestType()), value, hub);
        guest.invoke(guest.lookupMethod(dictionaryType, "addLinkage", JNINativeLinkage.class), dictionary, value);
    }

    int classCount() {
        return classes.size();
    }

    boolean containsClassInPackage(String prefix) {
        return classes.keySet().stream().anyMatch(type -> type.toClassName().startsWith(prefix));
    }

    void seal() {
        guest.invoke(guest.lookupMethod(dictionaryType, "seal"), dictionary);
    }

    void finishField(JavaConstant field, int offset, int layerNumber, JavaConstant hidingSubclasses) {
        guest.invoke(finishField, field, JavaConstant.forInt(offset), JavaConstant.forInt(layerNumber), hidingSubclasses);
    }

    void finishMethod(JavaConstant method, JavaConstant hidingSubclasses, int vtableIndex, int interfaceTypeID, ResolvedJavaMethod nonvirtualTarget, ResolvedJavaMethod newObjectTarget,
                    ResolvedJavaMethod callWrapper,
                    ResolvedJavaMethod varargs, ResolvedJavaMethod array, ResolvedJavaMethod valist, ResolvedJavaMethod varargsNonvirtual, ResolvedJavaMethod arrayNonvirtual,
                    ResolvedJavaMethod valistNonvirtual) {
        guest.invoke(finishMethod, method, hidingSubclasses, JavaConstant.forInt(vtableIndex), JavaConstant.forInt(interfaceTypeID),
                        MethodRefSupport.createGuestMethodRef(nonvirtualTarget), MethodRefSupport.createGuestMethodRef(newObjectTarget), MethodRefSupport.createGuestMethodRef(callWrapper),
                        MethodRefSupport.createGuestMethodRef(varargs), MethodRefSupport.createGuestMethodRef(array), MethodRefSupport.createGuestMethodRef(valist),
                        MethodRefSupport.createGuestMethodRef(varargsNonvirtual), MethodRefSupport.createGuestMethodRef(arrayNonvirtual), MethodRefSupport.createGuestMethodRef(valistNonvirtual));
    }
}
