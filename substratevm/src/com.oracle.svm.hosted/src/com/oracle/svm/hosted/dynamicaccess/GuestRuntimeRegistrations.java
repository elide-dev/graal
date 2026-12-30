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
package com.oracle.svm.hosted.dynamicaccess;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeJNIAccessSupport;
import org.graalvm.nativeimage.impl.RuntimeProxyRegistrySupport;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.hosted.ConditionalConfigurationRegistry;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.hosted.reflect.proxy.ProxyRegistry;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.GuestType;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Adapters for the older static SDK registration methods used by guest features. These may be
 * called after the access objects supplied to {@code Feature.afterRegistration} have been sealed.
 * Delegate to the underlying registries so they enforce the same deadlines as in the host VM.
 * The SDK's default methods still run in the guest and expand arrays to individual registrations.
 */
public final class GuestRuntimeRegistrations {
    private GuestRuntimeRegistrations() {
    }

    public static void install() {
        install(RuntimeReflectionSupport.class, new Reflection());
        if (ImageSingletons.contains(RuntimeJNIAccessSupport.class)) {
            install(RuntimeJNIAccessSupport.class, new JNI());
        }
        install(RuntimeProxyRegistrySupport.class, new Proxies());
    }

    private static void install(Class<?> service, Object target) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType key = guest.lookupType(service);
        GuestImageSingletonSupport.add(key, guest.createHostProxy(target, key));
    }

    /** Common methods of the SDK's reflection and JNI registries. */
    public abstract static class Members {
        abstract JVMCIRegistrationSupport registry();

        /** Reject invalid SDK input in the VM where the feature can catch the exception. */
        private AccessCondition registrationCondition(JavaConstant condition, Object member, String kind) {
            if (member == null) {
                throw guestNullPointerException(ConditionalConfigurationRegistry.nullErrorMessage(kind, this instanceof JNI ? "JNI access" : "reflection"));
            }
            if (condition.isNull()) {
                throw guestNullPointerException(ConditionalConfigurationRegistry.NULL_CONDITION_MESSAGE);
            }
            return JVMCIAccessCondition.guestAccessCondition(condition);
        }

        private static InvocationException guestNullPointerException(String message) {
            GuestAccess guest = GuestAccess.get();
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.lookupType(NullPointerException.class), guest.elements.java_lang_String);
            return new InvocationException(guest.invoke(constructor, null, guest.asGuestString(message)));
        }

        @GuestInvoked
        public void register(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type) {
            registry().register(registrationCondition(condition, type, "class"), preserved, type);
        }

        @GuestInvoked
        public void register(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaMethod method) {
            registry().register(registrationCondition(condition, method, "executable"), preserved, method);
        }

        @GuestInvoked
        public void register(@GuestType(AccessCondition.class) JavaConstant condition, boolean finalIsWritable, boolean preserved, ResolvedJavaField field) {
            registry().register(registrationCondition(condition, field, "field"), finalIsWritable, preserved, field);
        }

        @GuestInvoked
        public void registerClassLookup(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, String name) {
            registry().registerClassLookup(JVMCIAccessCondition.guestAccessCondition(condition), preserved, name);
        }
    }

    public static final class Reflection extends Members {
        @Override
        JVMCIRegistrationSupport.Reflection registry() {
            return JVMCIRegistrationSupport.forReflection();
        }

        @GuestInvoked
        public void registerClassLookupException(@GuestType(AccessCondition.class) JavaConstant condition, String name, @GuestType(Throwable.class) JavaConstant error) {
            registry().registerClassLookupException(JVMCIAccessCondition.guestAccessCondition(condition), name, error.isNull() ? null : new InvocationException(error));
        }

        @GuestInvoked
        public void registerFieldLookup(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type, String name) {
            registry().registerFieldLookup(JVMCIAccessCondition.guestAccessCondition(condition), preserved, type, name);
        }

        @GuestInvoked
        public void registerUnsafeAllocation(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type) {
            registry().registerUnsafeAllocation(JVMCIAccessCondition.guestAccessCondition(condition), preserved, type);
        }
    }

    public static final class JNI extends Members {
        @Override
        JVMCIRegistrationSupport.JNI registry() {
            return (JVMCIRegistrationSupport.JNI) JVMCIRegistrationSupport.forJNI();
        }

        @GuestInvoked
        public void registerFieldLookup(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type, String name) {
            ResolvedJavaField field = GuestClassQueries.declaredField(type, name);
            if (field == null) {
                registry().registerNegativeFieldLookup(type, name);
            } else {
                register(condition, false, preserved, field);
            }
        }

        @GuestInvoked
        public void registerMethodLookup(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type, String name,
                        @GuestType(Class[].class) JavaConstant parameters) {
            ResolvedJavaType[] types = GuestAccess.get().asResolvedJavaTypes(parameters);
            ResolvedJavaMethod method = GuestClassQueries.declaredMethod(type, name, types);
            if (method == null) {
                registry().registerNegativeMethodLookup(type, name, types);
            } else {
                register(condition, preserved, method);
            }
        }

        @GuestInvoked
        public void registerConstructorLookup(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, ResolvedJavaType type,
                        @GuestType(Class[].class) JavaConstant parameters) {
            ResolvedJavaType[] types = GuestAccess.get().asResolvedJavaTypes(parameters);
            ResolvedJavaMethod constructor = GuestClassQueries.declaredConstructor(type, types);
            if (constructor == null) {
                registry().registerNegativeMethodLookup(type, "<init>", types);
            } else {
                register(condition, preserved, constructor);
            }
        }
    }

    public static final class Proxies {
        @GuestInvoked
        public ResolvedJavaType registerProxy(@GuestType(AccessCondition.class) JavaConstant condition, boolean preserved, @GuestType(Class[].class) JavaConstant interfaces) {
            ResolvedJavaType[] types = GuestAccess.get().asResolvedJavaTypes(interfaces);
            return ImageSingletons.lookup(ProxyRegistry.class).registerResolvedProxy(JVMCIAccessCondition.guestAccessCondition(condition), preserved, types);
        }
    }
}
