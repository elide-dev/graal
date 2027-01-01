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
import static org.junit.Assert.assertTrue;

import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.module.ResolvedModule;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

public class ModuleNameMapTest {
    @Test
    public void lookupAndIterationAgree() {
        var configuration = ModuleLayer.boot().configuration();
        var index = new ModuleNameMap(configuration);
        var modules = index.moduleSet();
        assertEquals(configuration.modules(), modules);
        assertEquals(configuration.modules().stream().map(ResolvedModule::name).sorted().toList(), modules.stream().map(ResolvedModule::name).toList());
        assertEquals(modules.size(), index.size());
        for (var module : modules) {
            assertSame(module, index.get(module.name()));
            assertTrue(index.containsKey(module.name()));
            assertTrue(modules.contains(module));
        }
        assertNull(index.get("java.base.missing"));
        assertFalse(index.containsKey("JAVA.BASE"));
        assertThrows(UnsupportedOperationException.class, modules::clear);
        assertThrows(UnsupportedOperationException.class, () -> modules.iterator().remove());
    }

    @Test
    public void sameNameInDifferentConfigurations() {
        var finder = ModuleFinder.ofSystem();
        var one = Configuration.empty().resolve(finder, ModuleFinder.of(), Set.of("java.base"));
        var two = Configuration.empty().resolve(finder, ModuleFinder.of(), Set.of("java.base"));
        var index = new ModuleNameMap(one);
        assertEquals(Map.of("java.base", one.findModule("java.base").orElseThrow()), index);
        assertFalse(index.moduleSet().contains(two.findModule("java.base").orElseThrow()));
        var child = one.resolve(ModuleFinder.of(), ModuleFinder.of(), List.of());
        assertTrue(child.findModule("java.base").isPresent());
        assertNull(new ModuleNameMap(child).get("java.base"));
        assertTrue(new ModuleNameMap(Configuration.empty()).moduleSet().isEmpty());
    }
}
