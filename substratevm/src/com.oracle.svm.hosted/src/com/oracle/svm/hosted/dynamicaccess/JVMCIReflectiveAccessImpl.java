/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.dynamicaccess;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.util.Arrays;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.svm.hosted.DynamicAccessSupport;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.hosted.reflect.serialize.SerializationFeature;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIReflectiveAccess;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

public final class JVMCIReflectiveAccessImpl implements JVMCIReflectiveAccess {
    private static JVMCIReflectiveAccess instance;

    private JVMCIReflectiveAccessImpl() {
    }

    public static JVMCIReflectiveAccess singleton() {
        if (instance == null) {
            instance = new JVMCIReflectiveAccessImpl();
        }
        return instance;
    }

    @Override
    public void register(AccessCondition condition, ResolvedJavaType... types) {
        for (ResolvedJavaType type : types) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, "following classes for reflection: " + type);
            JVMCIRegistrationSupport.forReflection().register(condition, false, type);
        }
    }

    @Override
    public void register(AccessCondition condition, ResolvedJavaMethod... methods) {
        for (ResolvedJavaMethod method : methods) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, "following methods for reflection: " + method);
            JVMCIRegistrationSupport.forReflection().register(condition, false, method);
        }
    }

    @Override
    public void register(AccessCondition condition, ResolvedJavaField... fields) {
        for (ResolvedJavaField field : fields) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(condition, "following fields for reflection: " + field);
            JVMCIRegistrationSupport.forReflection().register(condition, false, false, field);
        }
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#register(AccessCondition, Class[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param classes a {@link JavaConstant} representing the guest {@code Class<?>[]} to register
     */
    @GuestInvoked
    public void registerClasses(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Class[].class) JavaConstant classes) {
        register(JVMCIAccessCondition.guestAccessCondition(condition), GuestAccess.get().asResolvedJavaTypes(classes));
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#register(AccessCondition, java.lang.reflect.Executable[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param executables a {@link JavaConstant} representing the guest {@code Executable[]} to register
     */
    @GuestInvoked
    public void registerExecutables(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Executable[].class) JavaConstant executables) {
        register(JVMCIAccessCondition.guestAccessCondition(condition), GuestAccess.get().asResolvedJavaMethods(executables));
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#register(AccessCondition, java.lang.reflect.Field[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param fields a {@link JavaConstant} representing the guest {@code Field[]} to register
     */
    @GuestInvoked
    public void registerFields(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Field[].class) JavaConstant fields) {
        register(JVMCIAccessCondition.guestAccessCondition(condition), GuestAccess.get().asResolvedJavaFields(fields));
    }

    @Override
    public void registerForSerialization(JavaConstant condition, ResolvedJavaType... types) {
        AccessCondition accessCondition = JVMCIAccessCondition.guestAccessCondition(condition);
        for (ResolvedJavaType type : types) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(accessCondition, "following classes for serialization: " + type);
            SerializationFeature.register(accessCondition, type);
            JVMCIRegistrationSupport.forReflection().register(accessCondition, false, type);
        }
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#registerForSerialization(AccessCondition, Class[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param classes a {@link JavaConstant} representing the guest {@code Class<?>[]} to register
     */
    @GuestInvoked
    public void registerForSerializationClasses(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Class[].class) JavaConstant classes) {
        registerForSerialization(condition, GuestAccess.get().asResolvedJavaTypes(classes));
    }

    @Override
    public ResolvedJavaType registerProxy(JavaConstant condition, ResolvedJavaType... interfaces) {
        AccessCondition accessCondition = JVMCIAccessCondition.guestAccessCondition(condition);
        DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(accessCondition, "following interfaces that define a dynamic proxy class: " + Arrays.toString(interfaces));
        ResolvedJavaType proxy = ImageSingletons.lookup(ProxyRegistry.class).registerResolvedProxy(accessCondition, false, interfaces);
        if (proxy != null) {
            register(accessCondition, proxy);
        }
        return proxy;
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#registerProxy(AccessCondition, Class[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param interfaces a {@link JavaConstant} representing the guest {@code Class<?>[]} of proxy interfaces
     * @return a JVMCI type representing the guest proxy class
     */
    @GuestInvoked
    public ResolvedJavaType registerProxyInterfaces(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Class[].class) JavaConstant interfaces) {
        return registerProxy(condition, GuestAccess.get().asResolvedJavaTypes(interfaces));
    }

    @Override
    public void registerForUnsafeAllocation(JavaConstant condition, ResolvedJavaType... types) {
        AccessCondition accessCondition = JVMCIAccessCondition.guestAccessCondition(condition);
        for (ResolvedJavaType type : types) {
            DynamicAccessSupport.printErrorIfSealedOrInvalidCondition(accessCondition, "following classes for reflection and unsafe allocation: " + type);
            JVMCIRegistrationSupport.forReflection().registerUnsafeAllocation(accessCondition, false, type);
        }
    }

    /**
     * Guest-invoked method for
     * {@link org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess#registerForUnsafeAllocation(AccessCondition, Class[])}.
     *
     * @param condition a {@link JavaConstant} representing the guest {@link AccessCondition}
     * @param classes a {@link JavaConstant} representing the guest {@code Class<?>[]} to register
     */
    @GuestInvoked
    public void registerForUnsafeAllocationClasses(@GuestType(AccessCondition.class) JavaConstant condition, @GuestType(Class[].class) JavaConstant classes) {
        registerForUnsafeAllocation(condition, GuestAccess.get().asResolvedJavaTypes(classes));
    }
}
