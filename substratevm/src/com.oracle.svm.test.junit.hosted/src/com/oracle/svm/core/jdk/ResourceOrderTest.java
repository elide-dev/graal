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
import static org.junit.Assert.assertNotEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.oracle.svm.core.jdk.Resources.FlatModuleResourceKey;
import com.oracle.svm.core.jdk.Resources.LoaderModuleResourceKey;
import com.oracle.svm.core.jdk.Resources.ModuleResourceKey;

public class ResourceOrderTest {
    @Test
    public void orderByModuleLoaderAndPath() {
        Module base = Object.class.getModule();
        var unnamed = new FlatModuleResourceKey(null, "a");
        var flat = new FlatModuleResourceKey(base, "z");
        var first = new LoaderModuleResourceKey("a", base, "a");
        var second = new LoaderModuleResourceKey("a", base, "b");
        var last = new LoaderModuleResourceKey("b", base, "a");
        List<ModuleResourceKey> keys = new ArrayList<>(List.of(last, flat, second, unnamed, first));
        keys.sort(Resources.resourceOrder());
        assertEquals(List.of(unnamed, flat, first, second, last), keys);
        assertEquals(31 * base.getName().hashCode() + "z".hashCode(), flat.hashCode());
        assertNotEquals(first, last);
    }

    @Test
    public void keepEqualHashPathsDistinct() {
        var left = new FlatModuleResourceKey(null, "Aa");
        var right = new FlatModuleResourceKey(null, "BB");
        assertEquals(left.hashCode(), right.hashCode());
        assertNotEquals(left, right);
        assertEquals(List.of(left, right), List.of(right, left).stream().sorted(Resources.resourceOrder()).toList());
    }
}
