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
package com.oracle.svm.core.methodhandles;

import java.lang.invoke.MethodType;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.svm.guest.staging.util.AbstractImageHeapList;

import jdk.internal.util.ReferencedKeySet;

/**
 * Accessor for the JDK MethodType intern table. A hosted hash table would put weak keys and
 * concurrent hash bins in the image in an order determined by the builder's Class identity hashes.
 * Store just the canonical types, sorted by descriptor. The descriptor is only an ordering key:
 * different loaders can define distinct classes with the same name.
 */
public final class MethodTypeInternTable {
    private MethodTypeInternTable() {
    }

    /* Installed by MethodHandleFeature in the final image. */
    private static AbstractImageHeapList<MethodType> initialTypes;
    private static volatile ReferencedKeySet<MethodType> table;

    static ReferencedKeySet<MethodType> get() {
        ReferencedKeySet<MethodType> result = table;
        return result != null ? result : initialize(null);
    }

    /* The shared layer also parses MethodType.<clinit>, which supplies its own empty set. */
    static void set(ReferencedKeySet<MethodType> emptyTable) {
        initialize(emptyTable);
    }

    private static synchronized ReferencedKeySet<MethodType> initialize(ReferencedKeySet<MethodType> emptyTable) {
        if (table == null) {
            ReferencedKeySet<MethodType> result = emptyTable != null ? emptyTable : ReferencedKeySet.create(false, () -> new ConcurrentHashMap<>(initialTypes.size()));
            for (int i = 0; i < initialTypes.size(); i++) {
                result.add(initialTypes.get(i));
            }
            /* Publish only after every image type can be found by a concurrent lookup. */
            table = result;
        }
        return table;
    }
}
