/*
 * Copyright (c) 2023, 2027, Oracle and/or its affiliates. All rights reserved.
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
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.svm.core.encoder.SymbolEncoder;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.shared.singletons.AutomaticallyRegisteredImageSingleton;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.PartiallyLayerAware;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.ServiceCatalogTransformers;
import com.oracle.svm.shared.util.ServiceCatalogTransformers.ProviderPolicy;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestInvoked;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.internal.module.ServicesCatalog;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

@AutomaticallyRegisteredImageSingleton
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class, other = PartiallyLayerAware.class)
@Platforms(Platform.HOSTED_ONLY.class)
public class ServiceCatalogSupport implements ProviderPolicy {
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

    public void registerModuleDescriptorTransformers(JVMCIFeatureAccess.BeforeAnalysisAccess access) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType transformers = guest.lookupType(ServiceCatalogTransformers.class);
        JavaConstant policy = guest.createHostProxy(this, guest.lookupType(ProviderPolicy.class));
        var filterProviders = guest.lookupMethod(transformers, "filterProviders", ModuleDescriptor.Provides.class, List.class, ProviderPolicy.class);
        access.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(ModuleDescriptor.Provides.class), "providers"), (receiver, original) -> {
            VMError.guarantee(sealed, "Service provider detector must be registered before the analysis starts");
            return guest.invokeStatic(filterProviders, receiver, original, policy);
        });

        for (ResolvedJavaType type : guest.asResolvedJavaTypes(guest.invokeStatic(guest.lookupMethod(transformers, "immutableSetTypes")))) {
            access.registerAsInHeap(type);
        }
        var copyOf = guest.lookupMethod(guest.elements.java_util_Set, "copyOf", Collection.class);
        ResolvedJavaType descriptor = guest.lookupType(ModuleDescriptor.class);
        for (String fieldName : List.of("requires", "exports", "opens", "provides", "packages")) {
            access.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(descriptor, fieldName), (_, original) -> guest.invokeStatic(copyOf, original));
        }
    }

    public void enableServiceCatalogMapTransformer(JVMCIFeatureAccess.BeforeAnalysisAccess access) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType transformers = guest.lookupType(ServiceCatalogTransformers.class);
        JavaConstant policy = guest.createHostProxy(this, guest.lookupType(ProviderPolicy.class));
        var filterCatalog = guest.lookupMethod(transformers, "filterCatalog", ConcurrentHashMap.class, ProviderPolicy.class);
        access.registerFieldValueTransformer(JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(ServicesCatalog.class), "map"), (_, original) -> {
            VMError.guarantee(sealed);
            return guest.invokeStatic(filterCatalog, original, policy);
        });
    }

    @FunctionalInterface
    public interface ProviderSnapshot {
        List<ServicesCatalog.ServiceProvider> snapshot(List<ServicesCatalog.ServiceProvider> providers, Set<String> omitted);
    }

    @SuppressWarnings("unchecked")
    public void enableServiceCatalogMapTransformer(Feature.BeforeAnalysisAccess access, ProviderSnapshot providerSnapshot) {
        access.registerFieldValueTransformer(ReflectionUtil.lookupField(ServicesCatalog.class, "map"), (_, original) -> {
            VMError.guarantee(sealed);
            var services = (Map<String, List<ServicesCatalog.ServiceProvider>>) original;
            var filtered = new HashMap<String, List<ServicesCatalog.ServiceProvider>>();
            services.forEach((service, providers) -> filtered.put(service, providerSnapshot.snapshot(providers, omittedServiceProviders.get(service))));
            return new ServiceCatalogMap<>(filtered);
        });
    }

    @Override
    @GuestInvoked
    public boolean hasFilter(String service) {
        return omittedServiceProviders.containsKey(service);
    }

    @Override
    @GuestInvoked
    public boolean isOmitted(String service, String provider) {
        return omittedServiceProviders.get(service).contains(provider);
    }

    @Override
    @GuestInvoked
    public String encodeClass(String provider) {
        return SymbolEncoder.singleton().encodeClass(provider);
    }
}
