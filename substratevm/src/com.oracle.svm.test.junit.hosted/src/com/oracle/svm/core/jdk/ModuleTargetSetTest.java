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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

public class ModuleTargetSetTest {
    @Test
    public void orderIsIndependentOfInsertion() {
        Module base = Object.class.getModule();
        Module unnamed = new ClassLoader() {
        }.getUnnamedModule();
        var source = new LinkedHashSet<>(List.of(unnamed, base));
        var targets = new ModuleTargetSet(source, Comparator.comparing(Module::getName, Comparator.nullsLast(Comparator.naturalOrder())));
        source.clear();
        assertEquals(List.of(base, unnamed), List.copyOf(targets));
        assertEquals(Set.of(base, unnamed), targets);
        assertThrows(UnsupportedOperationException.class, () -> targets.remove(base));
    }

    @Test
    public void equalSortKeysDoNotMergeDistinctIdentities() {
        Module first = new ClassLoader() {
        }.getUnnamedModule();
        Module second = new ClassLoader() {
        }.getUnnamedModule();
        var targets = new ModuleTargetSet(Set.of(first, second), (a, b) -> 0);
        assertEquals(2, targets.size());
        assertTrue(targets.contains(first));
        assertTrue(targets.contains(second));
        assertFalse(targets.contains(Object.class.getModule()));
    }
}
