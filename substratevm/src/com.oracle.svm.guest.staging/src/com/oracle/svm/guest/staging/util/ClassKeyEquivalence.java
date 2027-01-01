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
package com.oracle.svm.guest.staging.util;

import java.util.Comparator;

import org.graalvm.collections.Equivalence;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * Class identity with name-based bucket placement for maps embedded in the image heap. A name
 * can be shared by classes from different loaders, so it must never determine key equality.
 */
public final class ClassKeyEquivalence extends Equivalence {
    public static final ClassKeyEquivalence INSTANCE = new ClassKeyEquivalence();

    private ClassKeyEquivalence() {
    }

    @Override
    public boolean equals(Object a, Object b) {
        return a == b;
    }

    @Override
    public int hashCode(Object key) {
        return ((Class<?>) key).getName().hashCode();
    }

    /** Only for ordering snapshots. Classes from indistinguishable loaders may compare equal. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static Comparator<Class<?>> order() {
        return Comparator.<Class<?>, String> comparing(Class::getName)
                        .thenComparing(c -> c.getModule().getName(), Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(c -> c.getClassLoader() == null ? "" : c.getClassLoader().getClass().getName())
                        .thenComparing(c -> c.getClassLoader() == null ? null : c.getClassLoader().getName(), Comparator.nullsFirst(Comparator.naturalOrder()));
    }
}
