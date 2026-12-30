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
package com.oracle.svm.guest.staging.core.jdk;

import java.lang.module.Configuration;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;

import jdk.internal.loader.BuiltinClassLoader;
import jdk.internal.loader.ClassLoaders;
import jdk.internal.module.ServicesCatalog;

/**
 * Builds a detached runtime module graph in the guest. The builder selects the modules and computes
 * their visibility. Module references, class loaders and the JDK's special module identities must
 * come from the VM that owns the image heap. Never define a second set of modules to that VM.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class GuestModuleLayerBuilder {
    private final Map<ClassLoader, Map<String, Module>> modules = new IdentityHashMap<>();
    private final Map<String, Object> packageToModule = new ConcurrentHashMap<>();
    private final Map<ClassLoader, Map<String, ModuleReference>> loaderModules = new IdentityHashMap<>();
    private final BuiltinClassLoader bootLoader = ReflectionUtil.invokeMethod(ReflectionUtil.lookupMethod(ClassLoaders.class, "bootLoader"), null);
    private final Constructor<?> loadedModule = ReflectionUtil.lookupConstructor(ReflectionUtil.lookupClass("jdk.internal.loader.BuiltinClassLoader$LoadedModule"),
                    BuiltinClassLoader.class, ModuleReference.class);

    public GuestModuleLayerBuilder() {
        /*
         * The field transformer retains these maps across successive builds of the layer. Even a
         * loader with no selected modules must replace its original build-time nameToModule map.
         */
        loaderModules.put(bootLoader, new ConcurrentHashMap<>());
        loaderModules.put(ClassLoaders.platformClassLoader(), new ConcurrentHashMap<>());
        loaderModules.put(ClassLoaders.appClassLoader(), new ConcurrentHashMap<>());
    }

    /**
     * Dynamic proxies have no module reference. Verify the shape used by ProxyBuilder before
     * transferring the packages to the builder. The runtime module retains the actual descriptor.
     */
    public static String[] proxyPackages(ModuleDescriptor descriptor) {
        VMError.guarantee(descriptor.equals(proxyDescriptor(descriptor.name(), descriptor.packages())), "Unexpected proxy module descriptor %s", descriptor);
        return descriptor.packages().toArray(String[]::new);
    }

    public static ModuleDescriptor proxyDescriptor(String name, Set<String> packages) {
        return ModuleDescriptor.newModule(name, Set.of(ModuleDescriptor.Modifier.SYNTHETIC)).packages(packages).exports(name).build();
    }

    /** The prototype and final layer share module identities, including unnamed modules. */
    public synchronized Module runtimeModule(ClassLoader loader, String name, ModuleDescriptor descriptor, boolean nativeAccess) {
        Map<String, Module> byName = modules.computeIfAbsent(loader, key -> new HashMap<>());
        Module existing = byName.get(name);
        if (existing != null) {
            return existing;
        }
        Module result;
        if (name == null) {
            result = ReflectionUtil.newInstance(ReflectionUtil.lookupConstructor(Module.class, ClassLoader.class), loader);
        } else {
            ModuleDescriptor actual = descriptor == null ? reference(name).descriptor() : descriptor;
            result = ReflectionUtil.newInstance(ReflectionUtil.lookupConstructor(Module.class, ClassLoader.class, ModuleDescriptor.class), loader, actual);
        }
        ReflectionUtil.writeField(Module.class, "enableNativeAccess", result, nativeAccess);
        byName.put(name, result);
        return result;
    }

    private static ModuleReference reference(String name) {
        return ModuleLayer.boot().configuration().findModule(name).map(ResolvedModule::reference)
                        .or(() -> ModuleFinder.ofSystem().find(name))
                        .orElseThrow(() -> VMError.shouldNotReachHere("No guest module reference for " + name));
    }

    /** Resolve the selected configuration using the guest's own module references. */
    private static Configuration configuration(String[] names) {
        Map<String, ModuleReference> references = new HashMap<>();
        for (String name : names) {
            references.put(name, reference(name));
        }
        ModuleFinder finder = new ModuleFinder() {
            @Override
            public Optional<ModuleReference> find(String name) {
                return Optional.ofNullable(references.get(name));
            }

            @Override
            public Set<ModuleReference> findAll() {
                return Set.copyOf(references.values());
            }
        };
        return Configuration.empty().resolve(finder, ModuleFinder.of(), references.keySet());
    }

    public ModuleLayer build(String[] names, Module[] members, boolean compact) {
        Configuration config = configuration(names);
        ModuleLayer layer = ReflectionUtil.newInstance(ReflectionUtil.lookupConstructor(ModuleLayer.class, Configuration.class, List.class, Function.class), config, List.of(), null);
        ServicesCatalog catalog = ServicesCatalog.create();
        Map<String, Module> byName = new HashMap<>();
        packageToModule.clear();
        loaderModules.values().forEach(Map::clear);
        for (Module member : members) {
            ReflectionUtil.writeField(Module.class, "layer", member, layer);
            // A null package map in the final layer must not preserve a prototype-only grant.
            ReflectionUtil.writeField(Module.class, "openPackages", member, null);
            ReflectionUtil.writeField(Module.class, "exportedPackages", member, null);
            byName.put(member.getName(), member);
            catalog.register(member);
        }
        for (ResolvedModule resolved : config.modules()) {
            Module member = byName.get(resolved.name());
            VMError.guarantee(member != null, "Missing selected runtime module %s", resolved.name());
            ClassLoader loader = member.getClassLoader() == null ? bootLoader : member.getClassLoader();
            ModuleReference ref = resolved.reference();
            loaderModules.computeIfAbsent(loader, key -> new ConcurrentHashMap<>()).put(resolved.name(), ref);
            Object loaded = ReflectionUtil.newInstance(loadedModule, loader, ref);
            for (String pkg : ref.descriptor().packages()) {
                packageToModule.put(pkg, loaded);
            }
        }
        ReflectionUtil.writeField(ModuleLayer.class, "nameToModule", layer, compact ? Map.copyOf(byName) : byName);
        ReflectionUtil.writeField(ModuleLayer.class, "parents", layer, List.of(ModuleLayer.empty()));
        ReflectionUtil.writeField(ModuleLayer.class, "servicesCatalog", layer, catalog);
        layer.modules();
        return layer;
    }

    public Map<String, ModuleReference> loaderModules(ClassLoader loader) {
        return loaderModules.get(loader);
    }

    public static void setAccess(Module module, Module[] reads, boolean nativeAccess) {
        Set<Module> targets = reads == null ? null : new HashSet<>(Arrays.asList(reads));
        ReflectionUtil.writeField(Module.class, "reads", module, targets);
        ReflectionUtil.writeField(Module.class, "enableNativeAccess", module, nativeAccess);
    }

    public static void setPackages(Module module, boolean open, String[] packages, Module[][] targets, boolean compact) {
        Map<String, Set<Module>> grants = new HashMap<>();
        for (int i = 0; i < packages.length; i++) {
            grants.put(packages[i], compact ? Set.copyOf(Arrays.asList(targets[i])) : new HashSet<>(Arrays.asList(targets[i])));
        }
        ReflectionUtil.writeField(Module.class, open ? "openPackages" : "exportedPackages", module, compact ? Map.copyOf(grants) : grants);
    }
}
