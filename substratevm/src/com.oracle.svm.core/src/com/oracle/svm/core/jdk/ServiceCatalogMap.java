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

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * The JDK service catalog looks up provider lists by service name and publishes new lists with
 * putIfAbsent. Keep alternating names and lists sorted by name. Readers see a complete snapshot
 * even when a runtime module adds a service. The order within each provider list is significant.
 */
final class ServiceCatalogMap<V> extends AbstractMap<String, V> {
    private volatile Object[] entries;

    @Platforms(Platform.HOSTED_ONLY.class)
    ServiceCatalogMap(Map<String, V> services) {
        String[] names = services.keySet().toArray(String[]::new);
        Arrays.sort(names);
        Object[] snapshot = new Object[2 * names.length];
        for (int i = 0; i < names.length; i++) {
            snapshot[2 * i] = names[i];
            snapshot[2 * i + 1] = Objects.requireNonNull(services.get(names[i]));
        }
        entries = snapshot;
    }

    /** Find the first name greater than or equal to the requested name. */
    private static int lowerBound(Object[] snapshot, String name) {
        int low = 0;
        int high = snapshot.length / 2;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (((String) snapshot[2 * mid]).compareTo(name) < 0) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return 2 * low;
    }

    @Override
    public int size() {
        return entries.length / 2;
    }

    @Override
    public V get(Object key) {
        return getOrDefault(key, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public V getOrDefault(Object key, V defaultValue) {
        if (!(Objects.requireNonNull(key) instanceof String name)) {
            return defaultValue;
        }
        Object[] snapshot = entries;
        int index = lowerBound(snapshot, name);
        return index < snapshot.length && name.equals(snapshot[index]) ? (V) snapshot[index + 1] : defaultValue;
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized V putIfAbsent(String name, V providers) {
        Objects.requireNonNull(name);
        Objects.requireNonNull(providers);
        Object[] snapshot = entries;
        int index = lowerBound(snapshot, name);
        if (index < snapshot.length && name.equals(snapshot[index])) {
            return (V) snapshot[index + 1];
        }
        Object[] updated = new Object[snapshot.length + 2];
        System.arraycopy(snapshot, 0, updated, 0, index);
        updated[index] = name;
        updated[index + 1] = providers;
        System.arraycopy(snapshot, index, updated, index + 2, snapshot.length - index);
        entries = updated;
        return null;
    }

    @Override
    public Set<Entry<String, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return ServiceCatalogMap.this.size();
            }

            @Override
            public Iterator<Entry<String, V>> iterator() {
                Object[] snapshot = entries;
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < snapshot.length;
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public Entry<String, V> next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        int offset = index;
                        index += 2;
                        return new SimpleImmutableEntry<>((String) snapshot[offset], (V) snapshot[offset + 1]);
                    }
                };
            }
        };
    }
}
