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
package com.oracle.svm.hosted.reflect.proxy;

import java.lang.reflect.InvocationHandler;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.impl.RuntimeProxyRegistrySupport;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.jdk.proxy.DynamicProxyRegistry;
import com.oracle.svm.core.reflect.proxy.DynamicProxySupport;
import com.oracle.svm.hosted.ConditionalConfigurationRegistry;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;

import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public class ProxyRegistry extends ConditionalConfigurationRegistry implements RuntimeProxyRegistrySupport, BiConsumer<AccessCondition, List<String>> {
    private final DynamicProxyRegistry dynamicProxySupport;
    private final ImageClassLoader imageClassLoader;

    public ProxyRegistry(DynamicProxyRegistry dynamicProxySupport, ImageClassLoader imageClassLoader) {
        this.dynamicProxySupport = dynamicProxySupport;
        this.imageClassLoader = imageClassLoader;
    }

    @Override
    public void accept(AccessCondition condition, List<String> proxies) {
        ResolvedJavaType[] interfaces = resolveInterfaces(proxies);
        if (interfaces != null) {
            registerResolvedProxy(condition, false, interfaces);
        }
    }

    @Override
    public Class<?> registerProxy(AccessCondition condition, boolean preserved, Class<?>... interfaces) {
        abortIfSealed();
        requireNonNull(interfaces, "interface", "proxy class creation");
        registerConditionalConfiguration(condition, (cnd) -> dynamicProxySupport.addProxyClass(cnd, preserved, interfaces));
        try {
            return dynamicProxySupport.getProxyClassHosted(interfaces);
        } catch (Throwable t) {
            /* we return null for illegal proxy classes */
            return null;
        }
    }

    /** Registers the same unconditional proxy and reflective members as RuntimeProxyCreation. */
    public void registerAnnotationProxy(ResolvedJavaType annotation) {
        registerResolvedProxy(AccessCondition.unconditional(), false, annotation);
    }

    /**
     * Proxy generation and its cache belong to the VM that defines the interfaces. The builder
     * registers the constructor and interface methods only once the condition becomes reachable.
     */
    public ResolvedJavaType registerResolvedProxy(AccessCondition condition, boolean preserved, ResolvedJavaType... interfaces) {
        abortIfSealed();
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            Class<?>[] classes = Arrays.stream(interfaces).map(OriginalClassProvider::getJavaClass).toArray(Class<?>[]::new);
            Class<?> proxy = registerProxy(condition, preserved, classes);
            return proxy == null ? null : guest.lookupType(proxy);
        }
        JavaConstant mirrors = GuestClassQueries.mirrors(interfaces);
        JavaConstant proxy;
        try {
            proxy = createProxy(guest, mirrors);
        } catch (InvocationException e) {
            JavaConstant error = e.getExceptionObject();
            if (error == null) {
                throw e;
            }
            // As with DynamicProxySupport.createProxyClass, replay a failed request at run time.
            registerConditionalConfiguration(condition, cnd -> cacheProxy(guest, cnd, preserved, mirrors, error));
            return null;
        }
        ResolvedJavaType type = guest.getProviders().getConstantReflection().asJavaType(proxy);
        registerConditionalConfiguration(condition, cnd -> {
            cacheProxy(guest, cnd, preserved, mirrors, proxy);
            var reflection = JVMCIRegistrationSupport.forReflection();
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(type, guest.lookupType(InvocationHandler.class));
            reflection.register(AccessCondition.unconditional(), preserved, constructor);
            guest.asGuestArrayElements(mirrors, guest.elements.java_lang_Class).forEach(mirror -> {
                for (var method : guest.asResolvedJavaMethods(guest.invoke(guest.elements.java_lang_Class_getMethods, mirror))) {
                    reflection.register(AccessCondition.unconditional(), preserved, method);
                }
            });
        });
        return type;
    }

    public static ResolvedJavaType getProxyType(ResolvedJavaType... interfaces) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant proxy = createProxy(guest, GuestClassQueries.mirrors(interfaces));
        return guest.getProviders().getConstantReflection().asJavaType(proxy);
    }

    private static JavaConstant createProxy(GuestAccess guest, JavaConstant interfaces) {
        var method = guest.lookupMethod(guest.lookupType(DynamicProxySupport.class), "getProxyClassHosted", Class[].class);
        return guest.invoke(method, GuestImageSingletonSupport.lookup(DynamicProxyRegistry.class), interfaces);
    }

    private static void cacheProxy(GuestAccess guest, AccessCondition condition, boolean preserved, JavaConstant interfaces, JavaConstant proxyOrError) {
        var method = guest.lookupMethod(guest.lookupType(DynamicProxySupport.class), "addResolvedProxy", AccessCondition.class, boolean.class, Class[].class, Object.class);
        guest.invoke(method, GuestImageSingletonSupport.lookup(DynamicProxyRegistry.class), JVMCIAccessCondition.asGuestCondition(condition), JavaConstant.forBoolean(preserved), interfaces,
                        proxyOrError);
    }

    public ResolvedJavaType createProxyClassForSerialization(List<String> proxies) {
        ResolvedJavaType[] interfaces = resolveInterfaces(proxies);
        if (interfaces == null) {
            return null;
        }
        try {
            return getProxyType(interfaces);
        } catch (InvocationException e) {
            if (GuestAccess.get().lookupType(IllegalArgumentException.class).isInstance(e.getExceptionObject())) {
                return null;
            }
            throw e;
        }
    }

    private ResolvedJavaType[] resolveInterfaces(List<String> names) {
        ResolvedJavaType[] interfaces = new ResolvedJavaType[names.size()];
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            ResolvedJavaType type = imageClassLoader.guestTypes.findType(name).get();
            if (type == null) {
                warning(names, "Class " + name + " not found.");
                return null;
            }
            if (!type.isInterface()) {
                warning(names, "Class " + name + " is not an interface.");
                return null;
            }
            interfaces[i] = type;
        }
        return interfaces;
    }

    private static void warning(List<String> interfaceNames, String reason) {
        LogUtils.warning("Cannot register dynamic proxy for interface list: %s. Reason: %s.", String.join(", ", interfaceNames), reason);
    }
}
