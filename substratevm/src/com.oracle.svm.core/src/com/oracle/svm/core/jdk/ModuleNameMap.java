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

import java.lang.module.Configuration;
import java.lang.module.ResolvedModule;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * A configuration has one resolved module per local name. Share a sorted array between its name
 * index and its module set. Parent configurations keep their own indexes and lookup precedence.
 */
public final class ModuleNameMap extends AbstractMap<String, ResolvedModule> {
    private final ResolvedModule[] modules;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ModuleNameMap(Configuration configuration) {
        modules = configuration.modules().toArray(ResolvedModule[]::new);
        Arrays.sort(modules, Comparator.comparing(ResolvedModule::name));
    }

    @Override
    public int size() {
        return modules.length;
    }

    @Override
    public ResolvedModule get(Object key) {
        if (!(Objects.requireNonNull(key) instanceof String name)) {
            return null;
        }
        int low = 0;
        int high = modules.length - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            ResolvedModule module = modules[mid];
            int cmp = module.name().compareTo(name);
            if (cmp < 0) {
                low = mid + 1;
            } else if (cmp > 0) {
                high = mid - 1;
            } else {
                return module;
            }
        }
        return null;
    }

    @Override
    public boolean containsKey(Object key) {
        return get(key) != null;
    }

    @Override
    public Set<Entry<String, ResolvedModule>> entrySet() {
        // Configuration only uses get. Keep the general Map view out of the image heap.
        var entries = new LinkedHashSet<Entry<String, ResolvedModule>>();
        for (ResolvedModule module : modules) {
            entries.add(Map.entry(module.name(), module));
        }
        return Collections.unmodifiableSet(entries);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public Set<ResolvedModule> moduleSet() {
        return Collections.unmodifiableSet(new ModuleSet());
    }

    private final class ModuleSet extends AbstractSet<ResolvedModule> {
        @Override
        public int size() {
            return modules.length;
        }

        @Override
        public boolean contains(Object candidate) {
            return Objects.requireNonNull(candidate) instanceof ResolvedModule module && module.equals(get(module.name()));
        }

        @Override
        public Iterator<ResolvedModule> iterator() {
            return Arrays.asList(modules).iterator();
        }
    }
}
