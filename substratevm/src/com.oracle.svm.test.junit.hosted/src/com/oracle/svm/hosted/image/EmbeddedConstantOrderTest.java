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
package com.oracle.svm.hosted.image;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.Assert;
import org.junit.Test;

public class EmbeddedConstantOrderTest {
    @Test
    public void changingTheFirstUseOrFoldingAnExtraRootDoesNotShiftValueKeys() {
        var first = new LinkedHashMap<Object, String>();
        first.put("z", "last");
        first.put(new byte[]{-1}, "high byte");
        first.put(new int[]{2, 3}, "longer");
        first.put(new int[]{2}, "prefix");
        first.put(new char[]{'a'}, "letter");
        first.put("a", "first");
        first.put(Thread.State.WAITING, "waiting");
        first.put(Thread.State.RUNNABLE, "runnable");
        first.put(new byte[]{0}, "zero");
        var second = new LinkedHashMap<>(first.reversed());
        second.putFirst(new Object(), "incidental");
        Assert.assertEquals(List.of("first", "last", "runnable", "waiting", "zero", "high byte", "letter", "prefix", "longer"), reasons(first));
        Assert.assertEquals(reasons(first), reasons(second).subList(0, first.size()));
    }

    @Test
    public void equalContentsAndOpaqueRootsKeepIdentityAndReason() {
        var input = new LinkedHashMap<Object, String>();
        Object opaque = new Object();
        byte[] first = {7};
        byte[] second = {7};
        input.put(opaque, "opaque");
        input.put(first, "first");
        Object other = new Object();
        input.put(other, null);
        input.put(second, "second");
        var result = new ArrayList<Object>();
        EmbeddedConstantOrder.forEach(input, k -> k == opaque ? null : k, (key, reason) -> {
            Assert.assertSame(input.get(key), reason);
            result.add(key);
        });
        Assert.assertEquals(List.of(first, second, opaque, other), result);
    }

    private static List<String> reasons(Map<Object, String> constants) {
        var result = new ArrayList<String>();
        EmbeddedConstantOrder.forEach(constants, Function.identity(), (key, reason) -> result.add(reason));
        return result;
    }
}
