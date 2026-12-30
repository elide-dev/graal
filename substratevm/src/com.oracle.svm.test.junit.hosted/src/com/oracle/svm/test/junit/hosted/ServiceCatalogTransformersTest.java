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
package com.oracle.svm.test.junit.hosted;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import java.lang.module.ModuleDescriptor;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import com.oracle.svm.shared.util.ServiceCatalogTransformers;
import com.oracle.svm.shared.util.ServiceCatalogTransformers.ProviderPolicy;

import jdk.internal.module.ServicesCatalog.ServiceProvider;

public class ServiceCatalogTransformersTest {
    private static final ProviderPolicy POLICY = new ProviderPolicy() {
        @Override
        public boolean hasFilter(String service) {
            return service.equals("api.Service");
        }

        @Override
        public boolean isOmitted(String service, String provider) {
            assertEquals("api.Service", service);
            return provider.equals("impl.Excluded");
        }

        @Override
        public String encodeClass(String provider) {
            return "encoded." + provider;
        }
    };

    @Test
    public void filterCatalogPreservesOtherServicesAndOriginalLists() {
        Module module = getClass().getModule();
        var kept = new ServiceProvider(module, "impl.Kept");
        var excluded = new ServiceProvider(module, "impl.Excluded");
        var providers = List.of(excluded, kept);
        var catalog = new ConcurrentHashMap<String, List<ServiceProvider>>();
        catalog.put("api.Service", providers);
        catalog.put("api.Other", providers);
        var result = ServiceCatalogTransformers.filterCatalog(catalog, POLICY);
        assertNotSame(catalog, result);
        assertEquals(List.of(kept), result.get("api.Service"));
        assertSame(providers, result.get("api.Other"));
        assertSame(providers, catalog.get("api.Service"));
    }

    @Test
    public void filterBeforeEncodingModuleProviders() {
        List<String> names = List.of("impl.First", "impl.Excluded", "impl.Last");
        var descriptor = ModuleDescriptor.newModule("impl").provides("api.Service", names).build();
        var declaration = descriptor.provides().iterator().next();
        var result = ServiceCatalogTransformers.filterProviders(declaration, declaration.providers(), POLICY);
        assertEquals(List.of("encoded.impl.First", "encoded.impl.Last"), result);
        assertEquals(names, declaration.providers());
    }
}
