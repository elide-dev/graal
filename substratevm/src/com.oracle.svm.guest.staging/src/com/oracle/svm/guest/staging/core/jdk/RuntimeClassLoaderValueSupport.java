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

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.guest.staging.core.heap.UnknownObjectField;
import com.oracle.svm.shared.BuildPhaseProvider.AfterHostedUniverse;
import com.oracle.svm.shared.BuilderInvoked;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.internal.loader.ClassLoaderValue;
import jdk.internal.module.ServicesCatalog;

/**
 * Runtime support for {@link ClassLoaderValue} (CLV) mappings in the JDK.
 * {@link jdk.internal.loader.BootLoader} has a static CLV map and each {@link ClassLoader}
 * instance has its own map. Only the services catalog and module layer entries are preserved.
 * <p>
 * The guest owns both the keys used by the JDK field transformers and the maps that contain
 * them. Populate the maps after analysis, when the synthesized runtime layers are available,
 * to avoid retaining the original build-time modules and layers.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
public final class RuntimeClassLoaderValueSupport {
    @UnknownObjectField(availability = AfterHostedUniverse.class) //
    private ConcurrentHashMap<Object, Object> bootLoaderCLV = new ConcurrentHashMap<>();

    @UnknownObjectField(availability = AfterHostedUniverse.class) //
    private ConcurrentHashMap<ClassLoader, ConcurrentHashMap<Object, Object>> classLoaderValueMaps = new ConcurrentHashMap<>();

    @UnknownObjectField(availability = AfterHostedUniverse.class) //
    ClassLoaderValue<ServicesCatalog> servicesCatalogCLV = new ClassLoaderValue<>();

    @UnknownObjectField(availability = AfterHostedUniverse.class) //
    ClassLoaderValue<List<ModuleLayer>> moduleLayerCLV = new ClassLoaderValue<>();

    @Platforms(Platform.HOSTED_ONLY.class) private final ClassLoader hostedBootLoader;

    @Platforms(Platform.HOSTED_ONLY.class)
    public RuntimeClassLoaderValueSupport(ClassLoader hostedBootLoader) {
        this.hostedBootLoader = hostedBootLoader;
    }

    public static RuntimeClassLoaderValueSupport instance() {
        return ImageSingletons.lookup(RuntimeClassLoaderValueSupport.class);
    }

    /** Make the types of the eventual entries reachable before the analysis universe is sealed. */
    @BuilderInvoked
    @Platforms(Platform.HOSTED_ONLY.class)
    public ConcurrentHashMap<Object, Object> createPrototype(ModuleLayer runtimeLayer) {
        ConcurrentHashMap<Object, Object> prototype = new ConcurrentHashMap<>();
        prototype.put(moduleLayerCLV, new CopyOnWriteArrayList<>(List.of(runtimeLayer)));
        prototype.put(servicesCatalogCLV, ServicesCatalog.create());
        return prototype;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void update(List<ModuleLayer> runtimeModuleLayers) {
        for (ModuleLayer runtimeLayer : runtimeModuleLayers) {
            update(runtimeLayer);
        }
    }

    @BuilderInvoked
    @Platforms(Platform.HOSTED_ONLY.class)
    public void update(ModuleLayer runtimeLayer) {
        Set<ClassLoader> loaders = runtimeLayer.modules().stream().map(Module::getClassLoader).collect(Collectors.toSet());
        for (ClassLoader loaderOrNull : loaders) {
            /* The JDK uses its boot class loader object for modules whose public loader is null. */
            ClassLoader loader = loaderOrNull == null ? hostedBootLoader : loaderOrNull;
            bindRuntimeModuleLayerToLoader(runtimeLayer, loader);
            registerServicesCatalog(loader);
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    ConcurrentHashMap<Object, Object> getClassLoaderValueMapForLoader(ClassLoader loader) {
        if (loader == null) {
            return bootLoaderCLV;
        }
        return classLoaderValueMaps.computeIfAbsent(loader, key -> new ConcurrentHashMap<>());
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void bindRuntimeModuleLayerToLoader(ModuleLayer layer, ClassLoader loader) {
        /* Mirror java.lang.ModuleLayer.bindToLoader using the runtime CLV key. */
        List<ModuleLayer> list = moduleLayerCLV.get(loader);
        if (list == null) {
            list = new CopyOnWriteArrayList<>();
            List<ModuleLayer> previous = moduleLayerCLV.putIfAbsent(loader, list);
            if (previous != null) {
                list = previous;
            }
        }
        list.add(layer);
        getClassLoaderValueMapForLoader(loader).put(moduleLayerCLV, list);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void registerServicesCatalog(ClassLoader loader) {
        ServicesCatalog catalog = ServicesCatalog.getServicesCatalogOrNull(loader);
        if (catalog == null) {
            catalog = ServicesCatalog.create();
        }
        servicesCatalogCLV.putIfAbsent(loader, catalog);
        getClassLoaderValueMapForLoader(loader).put(servicesCatalogCLV, catalog);
    }
}
