/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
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

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.graalvm.collections.EconomicMap;
import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.proxy.DynamicProxyRegistry;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.imagelayer.HostedImageLayerBuildingSupport;
import com.oracle.svm.hosted.imagelayer.SVMImageLayerSnapshotUtil;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.graal.pointsto.infrastructure.SubstitutionProcessor;
import com.oracle.graal.pointsto.meta.BaseLayerType;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * A substitution processor that renames Proxy classes using a stable name. The name is created
 * using the name of the interfaces composing the Proxy type combined with the name of the class
 * loader of the type.
 * <p>
 * Needs to be created before
 * {@link org.graalvm.nativeimage.hosted.Feature#duringSetup(Feature.DuringSetupAccess)} as Proxy
 * types can be created in the serialization feature.
 */
public class ProxyRenamingSubstitutionProcessor extends SubstitutionProcessor {
    public static final String DYNAMIC_MODULE_REGEX = "jdk[.]proxy[0-9]+";
    public static final String NULL_CLASS_LOADER_NAME = "native-image-null-class-loader";
    public static final String NULL_MODULE_NAME = "native-image-null-module";
    public static final String UNNAMED_MODULE_NAME = "native-image-unnamed";
    private static final String STABLE_NAME_TEMPLATE = "$Proxy.s";

    private final ConcurrentMap<ResolvedJavaType, Boolean> proxyCandidates = new ConcurrentHashMap<>();
    private final ConcurrentMap<ResolvedJavaType, ProxySubstitutionType> typeSubstitutions = new ConcurrentHashMap<>();
    private final EconomicSet<String> uniqueTypeNames = EconomicSet.create();

    private final EconomicMap<String, String> baseLayerProxyNames = EconomicMap.create();

    public ProxyRenamingSubstitutionProcessor() {
        if (ImageLayerBuildingSupport.buildingExtensionLayer()) {
            HostedImageLayerBuildingSupport.singleton().getLoader().forEachPersistedProxyName((descriptor, name) -> {
                baseLayerProxyNames.put(descriptor, name);
                // A new proxy may be discovered before the proxy that already owns this name.
                uniqueTypeNames.add(name);
            });
        }
    }

    public static boolean isProxyType(ResolvedJavaType type) {
        return JVMCIReflectionUtil.isProxyClass(type);
    }

    /**
     * The code creating the name of dynamic modules can be found in
     * Proxy$ProxyBuilder.getDynamicModule.
     */
    public static boolean isModuleDynamic(Module module) {
        return module != null && isDynamicModuleName(module.getName());
    }

    public static boolean isDynamicModuleName(String name) {
        return name != null && name.matches(DYNAMIC_MODULE_REGEX);
    }

    @Override
    public ResolvedJavaType lookup(ResolvedJavaType type) {
        if (!shouldReplace(type)) {
            return type;
        }
        return getSubstitution(type);
    }

    private boolean shouldReplace(ResolvedJavaType type) {
        if (type instanceof ProxySubstitutionType || type instanceof BaseLayerType) {
            return false;
        }
        /* The type hierarchy is immutable. Check the JDK proxy registry only for candidates,
         * since registration can follow class definition. */
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            Boolean candidate = proxyCandidates.get(type);
            if (candidate == null) {
                candidate = proxyCandidates.computeIfAbsent(type, t -> guest.lookupType(Proxy.class).isAssignableFrom(OriginalClassProvider.getOriginalType(t)));
            }
            if (!candidate) {
                return false;
            }
        }
        return isProxyType(type);
    }

    private ProxySubstitutionType getSubstitution(ResolvedJavaType original) {
        return typeSubstitutions.computeIfAbsent(original, key -> new ProxySubstitutionType(key, getUniqueProxyName(key)));
    }

    private String getUniqueProxyName(ResolvedJavaType original) {
        GuestAccess guest = GuestAccess.get();
        /*
         * According to the Proxy documentation: "A proxy class implements exactly the interfaces
         * specified at its creation, in the same order. Invoking {@link Class#getInterfaces()
         * getInterfaces} on its {@code Class} object will return an array containing the same list
         * of interfaces (in the order specified at its creation)."
         *
         * This means that this order matches the order of the classes in our Proxy configuration
         * JSON. The order is important as changing it creates a different Proxy type.
         */
        ResolvedJavaType[] interfaces = original.getInterfaces();
        String persistedName = baseLayerProxyNames.isEmpty() ? null : baseLayerProxyNames.get(SVMImageLayerSnapshotUtil.proxyTypeDescriptor(original));
        if (ImageLayerBuildingSupport.buildingSharedLayer() || persistedName != null) {
            // Layer replay recreates the proxy from its interfaces using their common loader.
            var reflection = guest.getProviders().getConstantReflection();
            JavaConstant mirrors = guest.asArrayConstant(guest.elements.java_lang_Class, Arrays.stream(interfaces).map(reflection::asJavaClass).toArray(JavaConstant[]::new));
            var getProxyClass = guest.lookupMethod(guest.lookupType(DynamicProxyRegistry.class), "getProxyClassHosted", Class[].class);
            var recreated = guest.invoke(getProxyClass, GuestImageSingletonSupport.lookup(DynamicProxyRegistry.class), mirrors);
            UserError.guarantee(original.equals(reflection.asJavaType(recreated)),
                            "Layered images require the defining loader of proxy %s to be the common loader of its interfaces %s.", original.toClassName(), Arrays.toString(interfaces));
        }
        if (persistedName != null) {
            return persistedName;
        }
        StringBuilder sb = new StringBuilder();
        Arrays.stream(interfaces).forEach(i -> sb.append(i.toClassName()));

        /*
         * Two proxy classes with the same interfaces and two different class loaders with the same
         * name or without a name but from the same class will produce the same stable name.
         *
         * The module of proxy classes without a package private interface contains a unique id that
         * depends on the class loader. This id is assigned to the class loaders based on the order
         * in which they are used to create a proxy class. In some rare cases, this order can be
         * different in two build processes, meaning the module will contain a different id and the
         * name will not be stable.
         */
        JavaConstant loader = JVMCIReflectionUtil.getClassLoader(original);
        if (loader.isNull()) {
            sb.append(NULL_CLASS_LOADER_NAME);
        } else {
            String loaderName = guest.asHostString(guest.invoke(guest.elements.java_lang_ClassLoader_getName, loader));
            sb.append(loaderName != null ? loaderName : guest.getProviders().getMetaAccess().lookupJavaType(loader).toClassName());
        }

        var module = JVMCIReflectionUtil.getModule(original);
        String moduleName = module == null ? NULL_MODULE_NAME : module.getName();
        if (!isDynamicModuleName(moduleName)) {
            sb.append(moduleName != null ? moduleName : UNNAMED_MODULE_NAME);
        }

        return findUniqueName(JVMCIReflectionUtil.getPackageName(original), sb.toString().hashCode());
    }

    private String findUniqueName(String packageName, int hashCode) {
        CharSequence baseName;
        if (packageName.isEmpty()) {
            baseName = STABLE_NAME_TEMPLATE + Integer.toHexString(hashCode);
        } else {
            baseName = packageName.replace('.', '/') + '/' + STABLE_NAME_TEMPLATE + Integer.toHexString(hashCode);
        }
        String name = "L" + baseName + ";";
        synchronized (uniqueTypeNames) {
            int suffix = 1;
            while (uniqueTypeNames.contains(name)) {
                name = "L" + baseName + "_" + suffix + ";";
                suffix++;
            }
            uniqueTypeNames.add(name);
            return name;
        }
    }

    public static boolean isNameAlwaysStable(String proxyName) {
        return proxyName.lastIndexOf('_') < 0;
    }
}
