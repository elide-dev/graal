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

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.TreeSet;

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.GraphState.GuardsStage;
import jdk.graal.compiler.nodes.GraphState.StageFlag;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode.LessThanOp;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;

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

    @Test
    public void conflictingSymbolsRemainAmbiguous() {
        var symbols = new GraphSymbols();
        Object first = new Object();
        Assert.assertNull(symbols.resolve("method"));
        symbols.register("method", first);
        symbols.register("method", first);
        Assert.assertSame(first, symbols.resolve("method"));
        symbols.register("method", new Object());
        symbols.register("method", first);
        Assert.assertNull(symbols.resolve("method"));
    }

    @Test
    public void restoresTypedValuesAndOwnsMutableStorage() {
        var object = new ObjectStamp(null, false, false, false, false);
        var array = new ObjectStamp(null, false, true, false, true);
        var range = IntegerStamp.create(32, -100, 100, 0, 0xffffffffL, false);
        Object[] original = {object, StampPair.create(object, array), array, range, JavaConstant.forInt(91), JavaConstant.NULL_POINTER,
                        InvokeKind.Static, new ArrayList<>(List.of(0, 1, 1)), new ArrayList<>(List.of(true, false)), new ResolvedJavaField[0]};
        int[] recipe = new int[original.length];
        Arrays.fill(recipe, -1);
        byte[] bytes = GraphSymbols.describe(recipe, original);
        Object[] values = new GraphSymbols().bind(bytes, original.length);
        for (int i = 0; i < original.length; i++) {
            Assert.assertTrue("binding " + i, GraphSymbols.matches(values[i], original[i]));
        }
        Assert.assertNotSame(original[7], values[7]);
        Assert.assertNotSame(original[9], values[9]);
        Assert.assertFalse(((IntegerStamp) values[3]).contains(0));
        Assert.assertFalse(GraphSymbols.matches(values[0], array));
        Assert.assertFalse(GraphSymbols.matches(values[6], InvokeKind.Virtual));
        Assert.assertThrows(UncheckedIOException.class, () -> new GraphSymbols().bind(Arrays.copyOf(bytes, bytes.length - 1), original.length));
    }

    @Test
    public void skipsOpaqueObjectsAndExistingBindings() {
        Object[] values = {new Object(), new ArrayList<>(List.of("opaque")), InvokeKind.Interface};
        Assert.assertEquals(0, GraphSymbols.describe(new int[]{-1, -1, 0}, values).length);
        Assert.assertFalse(GraphSymbols.matches(null, null));
    }

    @Test
    public void sourcePositionMustFitCurrentMethod() {
        Assert.assertFalse(GraphSymbols.validPosition(14, 14));
        Assert.assertFalse(GraphSymbols.validPosition(14, 15));
        Assert.assertTrue(GraphSymbols.validPosition(14, 13));
        Assert.assertTrue(GraphSymbols.validPosition(14, -1));
        Assert.assertTrue(GraphSymbols.validPosition(0, 14));
    }

    @Test
    public void compilerObjectsMustHaveOneObservedIdentity() {
        Object[] values = {new LessThanOp(), NamedLocationIdentity.ARRAY_LENGTH_LOCATION};
        var symbols = new GraphSymbols();
        var recipe = GraphSymbols.describe(new int[2], values, EnumSet.noneOf(StageFlag.class), new TreeSet<>());
        Assert.assertFalse(GraphSymbols.matchesTable(symbols.bind(recipe, 2), values));
        symbols.observe(values[0]);
        symbols.observe(values[1]);
        Assert.assertTrue(GraphSymbols.matchesTable(symbols.bind(recipe, 2), values));
        symbols.observe(new LessThanOp());
        Assert.assertFalse(GraphSymbols.matchesTable(symbols.bind(recipe, 2), values));
    }

    @Test
    public void standaloneRequiresAllSlotsAndDistinguishesNullFromMissing() {
        var flags = EnumSet.of(StageFlag.GUARD_LOWERING);
        var values = new Object[]{null, GuardsStage.FIXED_DEOPTS, flags, InvokeKind.Interface, BranchProbabilityData.injected(0.75)};
        var slots = new int[values.length];
        var unsupported = new TreeSet<String>();
        byte[] recipe = GraphSymbols.describe(slots, values, flags, unsupported);
        Assert.assertTrue(unsupported.isEmpty());
        var symbols = new GraphSymbols();
        Assert.assertTrue(GraphSymbols.matchesTable(symbols.bind(recipe, values.length), values));
        Assert.assertFalse(GraphSymbols.matchesTable(new Object[values.length], values));
        values[4] = BranchProbabilityData.injected(0.25);
        Assert.assertFalse(GraphSymbols.matchesTable(symbols.bind(recipe, values.length), values));
        values[4] = new Object();
        Assert.assertEquals(0, GraphSymbols.describe(slots, values, flags, unsupported).length);
        Assert.assertTrue(unsupported.contains(Object.class.getName()));
    }
}
