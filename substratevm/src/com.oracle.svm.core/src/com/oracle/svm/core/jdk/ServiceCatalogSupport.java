/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.jdk;

import java.lang.module.ModuleDescriptor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.svm.core.encoder.SymbolEncoder;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.util.HostModuleUtil;

import jdk.internal.module.ServicesCatalog;

@AutomaticallyRegisteredImageSingleton
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
@Platforms(Platform.HOSTED_ONLY.class)
public class ServiceCatalogSupport {
    final ConcurrentHashMap<String, Set<String>> omittedServiceProviders = new ConcurrentHashMap<>();
    boolean sealed;

    public static ServiceCatalogSupport singleton() {
        return ImageSingletons.lookup(ServiceCatalogSupport.class);
    }

    public void seal() {
        sealed = true;
    }

    public void removeServicesFromServicesCatalog(String serviceProvider, Set<String> services) {
        VMError.guarantee(!sealed,
                        "Removing services from a catalog is allowed only before analysis. ServiceCatalogSupport.removeServicesFromServicesCatalog called during or after analysis. ");
        omittedServiceProviders.put(serviceProvider, services);
    }

    @SuppressWarnings("unchecked")
    public void enableServiceCatalogMapTransformer(Feature.BeforeAnalysisAccess access) {
        access.registerFieldValueTransformer(ReflectionUtil.lookupField(ServicesCatalog.class, "map"), (_, original) -> {
            VMError.guarantee(sealed);
            var services = (Map<String, List<ServicesCatalog.ServiceProvider>>) original;
            var filtered = new HashMap<String, List<ServicesCatalog.ServiceProvider>>();
            services.forEach((service, providers) -> filtered.put(service, snapshotProviders(providers, omittedServiceProviders.get(service))));
            return new ServiceCatalogMap<>(filtered);
        });
        access.registerFieldValueTransformer(ReflectionUtil.lookupField(ModuleDescriptor.Provides.class, "providers"), (receiver, original) -> {
            VMError.guarantee(sealed, "Service provider detector must be registered before the analysis starts");
            List<String> providers = (List<String>) original;
            String service = ((ModuleDescriptor.Provides) receiver).service();
            if (omittedServiceProviders.containsKey(service)) {
                var omittedProviders = omittedServiceProviders.get(service);
                providers = providers.stream().filter(p -> !omittedProviders.contains(p)).toList();
            }
            SymbolEncoder encoder = SymbolEncoder.singleton();
            return providers.stream().map(encoder::encodeClass).toList();
        });
        registerModuleDescriptorSetTransformer(access, ModuleDescriptor.class, "requires");
        registerModuleDescriptorSetTransformer(access, ModuleDescriptor.class, "exports");
        registerModuleDescriptorSetTransformer(access, ModuleDescriptor.class, "opens");
        registerModuleDescriptorSetTransformer(access, ModuleDescriptor.class, "provides");
        registerModuleDescriptorSetTransformer(access, ModuleDescriptor.class, "packages");
    }

    static List<ServicesCatalog.ServiceProvider> snapshotProviders(List<ServicesCatalog.ServiceProvider> providers, Set<String> omitted) {
        /*
         * ServiceLoader leaves the order of modules within a loader unspecified. Only sort
         * peers from the same loader and layer. A stable sort preserves descriptor order and
         * keeps dynamically added providers after the declared providers of their module.
         */
        boolean sort = needsModuleOrder(providers);
        if (omitted == null && !sort) {
            return providers;
        }
        var result = new ArrayList<>(providers);
        if (omitted != null) {
            result.removeIf(provider -> omitted.contains(provider.providerName()));
        }
        if (sort) {
            result.sort(Comparator.comparing(provider -> HostModuleUtil.hostedModuleName(provider.module())));
        }
        return new CopyOnWriteArrayList<>(result);
    }

    private static boolean needsModuleOrder(List<ServicesCatalog.ServiceProvider> providers) {
        if (providers.size() < 2) {
            return false;
        }
        Module first = providers.getFirst().module();
        String previous = "";
        boolean unordered = false;
        for (var provider : providers) {
            Module module = provider.module();
            String name = HostModuleUtil.hostedModuleName(module);
            if (name == null || !HostModuleUtil.sameHostedModuleScope(module, first)) {
                return false;
            }
            unordered |= previous.compareTo(name) > 0;
            previous = name;
        }
        return unordered;
    }

    @SuppressWarnings("unchecked")
    private static void registerModuleDescriptorSetTransformer(Feature.BeforeAnalysisAccess access, Class<?> clazz, String fieldName) {
        access.registerAsInHeap(Set.of().getClass());
        access.registerAsInHeap(Set.of("", "x").getClass());
        access.registerFieldValueTransformer(ReflectionUtil.lookupField(clazz, fieldName), (_, original) -> {
            Set<Object> set = (Set<Object>) original;
            return Set.copyOf(set);
        });
    }
}
