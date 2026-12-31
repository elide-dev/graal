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
package com.oracle.svm.core.meta;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Objects;

import org.graalvm.collections.EconomicMap;
import org.graalvm.collections.Equivalence;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunctionPointer;

import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.meta.MethodOffset;
import com.oracle.svm.guest.staging.meta.MethodPointer;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredImageSingleton
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
@Platforms(Platform.HOSTED_ONLY.class)
public final class MethodRefSupport {

    private static final Constructor<MethodPointer> METHOD_POINTER_DEFAULT_CONSTRUCTOR = ReflectionUtil.lookupConstructor(MethodPointer.class);
    private static final Constructor<MethodPointer> METHOD_POINTER_CONSTRUCTOR = ReflectionUtil.lookupConstructor(MethodPointer.class, boolean.class);
    private static final Constructor<MethodOffset> METHOD_OFFSET_DEFAULT_CONSTRUCTOR = ReflectionUtil.lookupConstructor(MethodOffset.class);
    private static final Constructor<MethodOffset> METHOD_OFFSET_CONSTRUCTOR = ReflectionUtil.lookupConstructor(MethodOffset.class, boolean.class);

    private final EconomicMap<MethodRef, ResolvedJavaMethod> methods = EconomicMap.create(Equivalence.IDENTITY_WITH_SYSTEM_HASHCODE);

    /*
     * A guest reference is a symbolic word, never a numerical address. Retain its association
     * with the corresponding builder relocation until the image heap is written.
     */
    private final EconomicMap<MethodRef, JavaConstant> guestReferences = EconomicMap.create(Equivalence.IDENTITY_WITH_SYSTEM_HASHCODE);
    private final EconomicMap<JavaConstant, MethodRef> relocations = EconomicMap.create();

    private final EconomicMap<JavaConstant, ResolvedJavaMethod> guestTargets = EconomicMap.create();

    MethodRefSupport() {
    }

    public static MethodPointer createMethodPointer(ResolvedJavaMethod method) {
        return singleton().register(ReflectionUtil.newInstance(METHOD_POINTER_DEFAULT_CONSTRUCTOR), method);
    }

    public static MethodPointer createMethodPointer(ResolvedJavaMethod method, boolean permitsRewriteToPLT) {
        return singleton().register(ReflectionUtil.newInstance(METHOD_POINTER_CONSTRUCTOR, permitsRewriteToPLT), method);
    }

    public static MethodOffset createMethodOffset(ResolvedJavaMethod method) {
        return singleton().register(ReflectionUtil.newInstance(METHOD_OFFSET_DEFAULT_CONSTRUCTOR), method);
    }

    public static MethodOffset createMethodOffset(ResolvedJavaMethod method, boolean permitsRewriteToPLT) {
        return singleton().register(ReflectionUtil.newInstance(METHOD_OFFSET_CONSTRUCTOR, permitsRewriteToPLT), method);
    }

    public static ResolvedJavaMethod getMethod(MethodRef methodRef) {
        if (ImageInfo.inImageRuntimeCode()) {
            throw VMError.shouldNotReachHere("Cannot materialize a hosted method word in a native builder");
        }
        return singleton().resolve(methodRef);
    }

    /** Construct a guest reference without materializing a symbolic word in the native builder. */
    public static JavaConstant createGuestMethodRef(ResolvedJavaMethod method) {
        return createGuestMethodRef(method, SubstrateOptions.useRelativeCodePointers());
    }

    public static JavaConstant createGuestMethodRef(ResolvedJavaMethod method, boolean useOffsets) {
        if (method == null) {
            return JavaConstant.NULL_POINTER;
        }
        if (!ImageInfo.inImageRuntimeCode()) {
            return asGuestReference(useOffsets ? createMethodOffset(method) : createMethodPointer(method));
        }
        /*
         * Construct the word only in the guest. Its concrete type distinguishes a code offset
         * from an absolute address even when both refer to the same compiled method.
         */
        GuestAccess guest = GuestAccess.get();
        VMError.guarantee(guest.isFullyIsolated() && MethodVariant.isOriginalMethod(method));
        ResolvedJavaType type = guest.lookupType(useOffsets ? MethodOffset.class : MethodPointer.class);
        ResolvedJavaMethod constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveBoolean);
        boolean permitsRewriteToPLT = useOffsets ? MethodOffset.DEFAULT_PERMIT_REWRITE_TO_PLT : MethodPointer.DEFAULT_PERMIT_REWRITE_TO_PLT;
        JavaConstant constant = guest.invoke(constructor, null, JavaConstant.forBoolean(permitsRewriteToPLT));
        MethodRefSupport support = singleton();
        synchronized (support) {
            support.guestTargets.put(constant, method);
        }
        return constant;
    }

    /** Initializers and native entry points require an absolute address in either dispatch mode. */
    public static JavaConstant createGuestMethodPointer(ResolvedJavaMethod method) {
        return createGuestMethodRef(method, false);
    }

    /**
     * Invoke a guest initializer with absolute entry points. The symbolic relocations must stay
     * in the guest until linking, even when ordinary dispatch uses relative offsets.
     */
    public static void initializeGuestPointers(MetaAccessProvider metaAccess, Class<?> owner, String initializer, Method... entries) {
        GuestAccess guest = GuestAccess.get();
        Class<?>[] parameters = new Class<?>[entries.length];
        Arrays.fill(parameters, CFunctionPointer.class);
        JavaConstant[] pointers = new JavaConstant[entries.length];
        for (int i = 0; i < entries.length; i++) {
            pointers[i] = createGuestMethodPointer(metaAccess.lookupJavaMethod(entries[i]));
        }
        guest.invoke(guest.lookupMethod(guest.lookupType(owner), initializer, parameters), null, pointers);
    }

    public static JavaConstant asGuestReference(MethodRef reference) {
        if (reference == null) {
            return JavaConstant.NULL_POINTER;
        }
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            return guest.getSnippetReflection().forObject(reference);
        }
        return singleton().guestReference(reference, guest);
    }

    private synchronized JavaConstant guestReference(MethodRef reference, GuestAccess guest) {
        JavaConstant existing = guestReferences.get(reference);
        if (existing != null) {
            return existing;
        }
        VMError.guarantee(methods.containsKey(reference), "Unregistered method reference");
        ResolvedJavaType type = guest.lookupType(reference.getClass());
        ResolvedJavaMethod constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.elements.primitiveBoolean);
        JavaConstant constant = guest.invoke(constructor, null, JavaConstant.forBoolean(reference.permitsRewriteToPLT()));
        guestReferences.put(reference, constant);
        relocations.put(constant, reference);
        return constant;
    }

    public static ResolvedJavaMethod guestTarget(JavaConstant reference) {
        MethodRefSupport support = singleton();
        synchronized (support) {
            ResolvedJavaMethod target = support.guestTargets.get(reference);
            VMError.guarantee(target != null, "Unknown guest method reference");
            return target;
        }
    }

    public static MethodRef getRelocation(JavaConstant constant) {
        MethodRefSupport support = singleton();
        synchronized (support) {
            MethodRef reference = support.relocations.get(constant);
            VMError.guarantee(reference != null, "Unregistered guest method reference");
            return reference;
        }
    }

    private static MethodRefSupport singleton() {
        return ImageSingletons.lookup(MethodRefSupport.class);
    }

    private synchronized <T extends MethodRef> T register(T methodRef, ResolvedJavaMethod method) {
        Objects.requireNonNull(methodRef);
        Objects.requireNonNull(method);
        VMError.guarantee(MethodVariant.isOriginalMethod(method), "Only original method variants may be registered: %s", method);
        methods.put(methodRef, method);
        return methodRef;
    }

    private synchronized ResolvedJavaMethod resolve(MethodRef methodRef) {
        Objects.requireNonNull(methodRef);
        ResolvedJavaMethod method = methods.get(methodRef);
        VMError.guarantee(method != null, "No resolved method registered for method reference type %s", methodRef.getClass().getName());
        return method;
    }
}
