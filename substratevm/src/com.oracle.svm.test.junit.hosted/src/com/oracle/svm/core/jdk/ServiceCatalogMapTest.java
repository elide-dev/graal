/*
 * Copyright (c) 2027, 2027, Oracle and/or its affiliates. All rights reserved.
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.Test;

import com.oracle.svm.hosted.ModuleLayerFeature;

import jdk.internal.module.ServicesCatalog.ServiceProvider;

public class ServiceCatalogMapTest {
    @Test
    public void moduleOrderPreservesDeclarationOrderAndOmissions() {
        Module base = Object.class.getModule();
        Module logging = ModuleLayer.boot().findModule("java.logging").orElseThrow();
        var first = new ServiceProvider(logging, "Z");
        var omitted = new ServiceProvider(logging, "Omitted");
        var second = new ServiceProvider(logging, "A");
        var other = new ServiceProvider(base, "Other");
        var original = List.of(first, omitted, second, other);
        var snapshot = ModuleLayerFeature.snapshotProviders(original, Set.of("Omitted"));
        assertEquals(List.of(other, first, second), snapshot);
        assertEquals(List.of(first, omitted, second, other), original);
        snapshot.add(omitted);
        assertEquals(omitted, snapshot.getLast());
    }

    @Test
    public void doesNotReorderAcrossLoaders() {
        Module sql = ModuleLayer.boot().findModule("java.sql").orElseThrow();
        var original = List.of(new ServiceProvider(sql, "SQL"), new ServiceProvider(Object.class.getModule(), "Base"));
        assertSame(original, ModuleLayerFeature.snapshotProviders(original, null));
    }

    @Test
    public void sortsOnlyServiceNames() {
        var input = new LinkedHashMap<String, List<String>>();
        input.put("z", List.of("second", "first"));
        input.put("a", List.of());
        var catalog = new ServiceCatalogMap<>(input);
        assertEquals(List.of("a", "z"), List.copyOf(catalog.keySet()));
        assertSame(input.get("z"), catalog.get("z"));
        assertSame(input.get("a"), catalog.getOrDefault("a", List.of("fallback")));
        assertEquals(List.of("fallback"), catalog.getOrDefault("m", List.of("fallback")));
        assertNull(catalog.get("zz"));
        assertEquals(input, catalog);
    }

    @Test
    public void publishesNewServicesWithoutChangingExistingLists() {
        var catalog = new ServiceCatalogMap<String>(Map.of());
        var view = catalog.entrySet();
        assertNull(catalog.putIfAbsent("middle", "original"));
        var old = view.iterator();
        assertNull(catalog.putIfAbsent("last", "z"));
        assertNull(catalog.putIfAbsent("start", "a"));
        assertEquals("original", catalog.putIfAbsent("middle", "replacement"));
        assertEquals("original", catalog.get("middle"));
        assertEquals(List.of("last", "middle", "start"), new ArrayList<>(catalog.keySet()));
        assertEquals(3, view.size());
        assertEquals(Map.entry("middle", "original"), old.next());
        assertFalse(old.hasNext());
        assertThrows(NoSuchElementException.class, old::next);
    }

    @Test
    public void concurrentRegistrationHasOneWinnerPerName() {
        var catalog = new ServiceCatalogMap<Object>(Map.of());
        IntStream.range(0, 256).parallel().forEach(i -> {
            String name = "service" + (i % 8);
            Object candidate = new Object();
            Object winner = catalog.putIfAbsent(name, candidate);
            assertSame(winner == null ? candidate : winner, catalog.get(name));
        });
        assertEquals(8, catalog.size());
    }
}
