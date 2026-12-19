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
package com.oracle.graal.pointsto.flow;

import java.util.EnumSet;

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.nodes.GraphState.StageFlag;

public class EncodedGraphProbeTest {
    @Test
    public void flagsAreAValueSnapshot() {
        var original = EnumSet.allOf(StageFlag.class);
        long mask = EncodedGraphProbe.encodeFlags(original);
        var restored = EncodedGraphProbe.decodeFlags(mask);
        Assert.assertEquals(original, restored);
        original.clear();
        Assert.assertEquals(EnumSet.allOf(StageFlag.class), restored);
        Assert.assertEquals(original, EncodedGraphProbe.decodeFlags(0));
    }

    @Test
    public void slotsFollowCurrentInputsAndDistinguishMissingFromNull() {
        var flags = EnumSet.of(StageFlag.GUARD_LOWERING);
        Object first = new Object();
        Object second = new Object();
        Object[] inputs = {first, second, null, flags};
        Object[] outputs = {second, first, second, new Object(), null, flags};
        Assert.assertArrayEquals(new int[]{1, 0, 1, -1, 2, -2}, EncodedGraphProbe.recipe(inputs, outputs, flags));
    }
}
