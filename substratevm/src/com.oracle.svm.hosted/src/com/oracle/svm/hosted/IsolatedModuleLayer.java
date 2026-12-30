/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ResolvedModule;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import com.oracle.graal.pointsto.ObjectScanner.ScanReason;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.guest.staging.core.jdk.GuestModuleLayerBuilder;
import com.oracle.svm.guest.staging.core.jdk.RuntimeBootLayer;
import com.oracle.svm.hosted.FeatureImpl.AnalysisAccessBase;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Transfers the module graph selected by {@link ModuleLayerFeature} into the isolated guest. The
 * builder retains its own modules for resource lookup, module resolution and visibility policy.
 * Heap scans and field transformers must use the corresponding guest identities.
 */
final class IsolatedModuleLayer {
    private record ModuleIdentity(JavaConstant loader, String name) {
    }

    private final GuestAccess guest = GuestAccess.get();
    private final ResolvedJavaType moduleType = guest.lookupType(Module.class);
    private final ResolvedJavaType builderType = guest.lookupType(GuestModuleLayerBuilder.class);
    private final JavaConstant builder = JVMCIReflectionUtil.newInstance(builderType);
    private final ResolvedJavaMethod runtimeModule = guest.lookupMethod(builderType, "runtimeModule", ClassLoader.class, String.class, ModuleDescriptor.class, boolean.class);
    private final ResolvedJavaMethod setAccess = guest.lookupMethod(builderType, "setAccess", Module.class, Module[].class, boolean.class);
    private final ResolvedJavaMethod setPackages = guest.lookupMethod(builderType, "setPackages", Module.class, boolean.class, String[].class, Module[][].class, boolean.class);
    private final ResolvedJavaMethod loaderModules = guest.lookupMethod(builderType, "loaderModules", ClassLoader.class);
    private final Map<Module, ModuleIdentity> identities = new ConcurrentHashMap<>();
    private final Map<Module, JavaConstant> modules = new ConcurrentHashMap<>();
    private final Set<JavaConstant> runtimeIdentities = ConcurrentHashMap.newKeySet();
    private final ImageClassLoader imageClassLoader;
    private final JavaConstant packageToModule;
    private final JavaConstant loaderModuleMaps;
    private final ScanReason reason;

    IsolatedModuleLayer(ImageClassLoader loader, Module everyone, Module allUnnamed, ScanReason reason) {
        this.reason = reason;
        imageClassLoader = loader;
        modules.put(everyone, JVMCIReflectionUtil.readStaticField(moduleType, "EVERYONE_MODULE"));
        modules.put(allUnnamed, JVMCIReflectionUtil.readStaticField(moduleType, "ALL_UNNAMED_MODULE"));
        runtimeIdentities.addAll(modules.values());
        packageToModule = JVMCIReflectionUtil.readInstanceField(builder, builderType, "packageToModule");
        loaderModuleMaps = JVMCIReflectionUtil.readInstanceField(builder, builderType, "loaderModules");
        GuestImageSingletonSupport.add(RuntimeBootLayer.class, JVMCIReflectionUtil.newInstance(guest.lookupType(RuntimeBootLayer.class)));
    }

    ModuleDescriptor proxyDescriptor(String name, JavaConstant descriptor) {
        JavaConstant packages = guest.invokeStatic(guest.lookupMethod(builderType, "proxyPackages", ModuleDescriptor.class), descriptor);
        return GuestModuleLayerBuilder.proxyDescriptor(name, guest.asGuestArrayElements(packages, guest.elements.java_lang_String).map(guest::asHostString).collect(Collectors.toSet()));
    }

    boolean isRuntimeModule(JavaConstant module) {
        return runtimeIdentities.contains(module);
    }

    /** Record the guest loader and name when the policy graph creates a module, before publishing it. */
    void registerModule(Module module, ClassLoader loader, String name) {
        identities.put(module, new ModuleIdentity(imageClassLoader.guestLoader(loader), name));
    }

    JavaConstant runtimeModule(Module module, JavaConstant descriptor) {
        return modules.computeIfAbsent(module, key -> {
            ModuleIdentity identity = identities.get(key);
            VMError.guarantee(identity != null, "Missing guest identity for %s", key);
            JavaConstant name = identity.name() == null ? JavaConstant.NULL_POINTER : guest.asGuestString(identity.name());
            /*
             * Private runtime modules are absent from the application boot layer. Their grants
             * must be copied at creation, before the later refresh of the layer members.
             */
            boolean nativeAccess = ReflectionUtil.readField(Module.class, "enableNativeAccess", key);
            JavaConstant result = guest.invoke(runtimeModule, builder, identity.loader(), name, descriptor, JavaConstant.forBoolean(nativeAccess));
            runtimeIdentities.add(result);
            return result;
        });
    }

    JavaConstant module(Module key) {
        return runtimeModule(key, JavaConstant.NULL_POINTER);
    }

    private JavaConstant moduleArray(Collection<Module> values) {
        if (values == null) {
            return JavaConstant.NULL_POINTER;
        }
        return guest.asArrayConstant(moduleType, values.stream().map(this::module).toArray(JavaConstant[]::new));
    }

    JavaConstant packageToModule() {
        return packageToModule;
    }

    JavaConstant loaderModules(JavaConstant receiver, JavaConstant original) {
        JavaConstant result = guest.invoke(loaderModules, builder, receiver);
        return result.isNull() ? original : result;
    }

    JavaConstant materialize(ModuleLayer layer, AnalysisAccessBase access, boolean compact) {
        String[] names = layer.configuration().modules().stream().map(ResolvedModule::name).toArray(String[]::new);
        var build = guest.lookupMethod(builderType, "build", String[].class, Module[].class, boolean.class);
        JavaConstant result = guest.invoke(build, builder, guest.asGuestStringArray(names), moduleArray(layer.modules()), JavaConstant.forBoolean(compact));
        for (Module member : layer.modules()) {
            JavaConstant target = module(member);
            Set<Module> reads = ReflectionUtil.readField(Module.class, "reads", member);
            boolean nativeAccess = ReflectionUtil.readField(Module.class, "enableNativeAccess", member);
            guest.invokeStatic(setAccess, target, moduleArray(reads), JavaConstant.forBoolean(nativeAccess));
            copyPackages(member, target, false, compact);
            copyPackages(member, target, true, compact);
            access.rescanConstant(target, reason);
            /* Existing modules may already have a snapshot from the earlier prototype. */
            if (access instanceof FeatureImpl.AfterAnalysisAccessImpl) {
                for (String field : new String[]{"layer", "reads", "openPackages", "exportedPackages", "enableNativeAccess"}) {
                    access.getUniverse().getHeapScanner().rescanFieldConstant(target, JVMCIReflectionUtil.getUniqueDeclaredField(moduleType, field), reason);
                }
            }
        }
        access.rescanConstant(packageToModule, reason);
        /* Only the individual nameToModule maps reach the image through field transformers. */
        GuestCollectionHelper.forEachMapEntry(loaderModuleMaps, (loader, nameToModule) -> access.rescanConstant(nameToModule, reason));
        return result;
    }

    private void copyPackages(Module member, JavaConstant target, boolean open, boolean compact) {
        Map<String, Set<Module>> grants = ReflectionUtil.readField(Module.class, open ? "openPackages" : "exportedPackages", member);
        if (grants != null) {
            String[] packages = grants.keySet().toArray(String[]::new);
            JavaConstant[] targets = new JavaConstant[packages.length];
            for (int i = 0; i < packages.length; i++) {
                targets[i] = moduleArray(grants.get(packages[i]));
            }
            guest.invokeStatic(setPackages, target, JavaConstant.forBoolean(open), guest.asGuestStringArray(packages),
                            guest.asArrayConstant(moduleType.getArrayClass(), targets), JavaConstant.forBoolean(compact));
        }
    }

    void publish(JavaConstant layer) {
        var setLayer = guest.lookupMethod(guest.lookupType(RuntimeBootLayer.class), "setBootLayer", ModuleLayer.class);
        guest.invoke(setLayer, GuestImageSingletonSupport.lookup(RuntimeBootLayer.class), layer);
        GuestClassLoaderValueSupport.update(layer);
    }
}
