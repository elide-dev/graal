/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.shared.util;

import java.lang.module.ModuleDescriptor;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.shared.BuilderInvoked;

import jdk.internal.module.ServicesCatalog.ServiceProvider;

/**
 * Guest operations for the field transformers registered by {@code ServiceCatalogSupport}.
 * The JDK service providers and their collections stay in the guest. Only names cross the
 * boundary to consult the builder's sealed omission policy and symbol encoder.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class ServiceCatalogTransformers {
    private ServiceCatalogTransformers() {
    }

    public interface ProviderPolicy {
        boolean hasFilter(String service);

        boolean isOmitted(String service, String provider);

        String encodeClass(String provider);
    }

    @BuilderInvoked
    public static ConcurrentHashMap<String, List<ServiceProvider>> filterCatalog(ConcurrentHashMap<String, List<ServiceProvider>> catalog, ProviderPolicy policy) {
        ConcurrentHashMap<String, List<ServiceProvider>> result = new ConcurrentHashMap<>();
        catalog.forEach((service, providers) -> {
            if (policy.hasFilter(service)) {
                result.put(service, providers.stream().filter(p -> !policy.isOmitted(service, p.providerName())).collect(Collectors.toList()));
            } else {
                result.put(service, providers);
            }
        });
        return result;
    }

    @BuilderInvoked
    public static List<String> filterProviders(ModuleDescriptor.Provides declaration, List<String> providers, ProviderPolicy policy) {
        String service = declaration.service();
        if (policy.hasFilter(service)) {
            providers = providers.stream().filter(p -> !policy.isOmitted(service, p)).toList();
        }
        return providers.stream().map(policy::encodeClass).toList();
    }

    /** The concrete set classes produced by the guest JDK's Set.copyOf implementation. */
    @BuilderInvoked
    public static Class<?>[] immutableSetTypes() {
        return new Class<?>[]{Set.of().getClass(), Set.of("", "x").getClass()};
    }
}
