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
package com.oracle.svm.graal.test;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.graal.GraalCompilerSupport;
import com.oracle.svm.graal.meta.GuestRuntimeGraphs;
import com.oracle.svm.graal.meta.GuestRuntimeSuites;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.lir.NullCheckOptimizer;
import jdk.graal.compiler.lir.StandardOp.LabelOp;
import jdk.graal.compiler.nodes.BeginNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.phases.PhaseSuite;
import jdk.graal.compiler.phases.common.CanonicalizerPhase;

public class GuestGraalCompilerSupportTest {
    @Test
    public void compilerRegistriesArePerImage() {
        var first = new GraalCompilerSupport();
        var second = new GraalCompilerSupport();
        first.initializeGuestCompiler(new Class<?>[0]);
        second.initializeGuestCompiler(new Class<?>[0]);

        Assert.assertSame(ReturnNode.TYPE, first.registerGuestClass(ReturnNode.class));
        Assert.assertSame(LabelOp.TYPE, first.registerGuestClass(LabelOp.class));
        Assert.assertSame(ReturnNode.TYPE, first.nodeClasses.get(ReturnNode.class));
        Assert.assertSame(LabelOp.TYPE, first.instructionClasses.get(LabelOp.class));
        Assert.assertTrue(second.nodeClasses.isEmpty());
        Assert.assertTrue(second.instructionClasses.isEmpty());

        Assert.assertNull(first.registerGuestClass(CanonicalizerPhase.class));
        Assert.assertNull(first.registerGuestClass(NullCheckOptimizer.class));
        Assert.assertTrue(second.getBasePhaseStatistics().isEmpty());
        Assert.assertTrue(second.getLirPhaseStatistics().isEmpty());
        second.registerGuestClass(CanonicalizerPhase.class);
        second.registerGuestClass(NullCheckOptimizer.class);
        Assert.assertNotSame(first.getBasePhaseStatistics().get(CanonicalizerPhase.class), second.getBasePhaseStatistics().get(CanonicalizerPhase.class));
        Assert.assertNotSame(first.getLirPhaseStatistics().get(NullCheckOptimizer.class), second.getLirPhaseStatistics().get(NullCheckOptimizer.class));
    }

    @Test
    public void guestGraphIndicesAreLocalToEachTable() {
        var first = GuestRuntimeGraphs.nodeClasses(new Class<?>[]{ReturnNode.class, BeginNode.class});
        var second = GuestRuntimeGraphs.nodeClasses(new Class<?>[]{BeginNode.class, ReturnNode.class});
        Assert.assertSame(ReturnNode.TYPE, first.get(0));
        Assert.assertSame(ReturnNode.TYPE, second.get(1));
        Assert.assertEquals(1, first.getId(BeginNode.TYPE));
        Assert.assertEquals(0, second.getId(BeginNode.TYPE));
        Assert.assertThrows(VMError.HostedError.class, () -> GuestRuntimeGraphs.nodeClasses(new Class<?>[]{ReturnNode.class, ReturnNode.class}));
    }

    @Test
    public void guestPhaseOrderPreservesDistinctInstances() {
        var defaults = new PhaseSuite<CoreProviders>();
        var first = CanonicalizerPhase.create();
        var second = CanonicalizerPhase.createSingleShot();
        var extra = CanonicalizerPhase.create();
        defaults.appendPhase(first);
        defaults.appendPhase(second);
        var plan = new Object[]{CanonicalizerPhase.class, extra, CanonicalizerPhase.class};
        var ordered = GuestRuntimeSuites.order(defaults, plan, false).getPhases();
        Assert.assertSame(first, ordered.get(0));
        Assert.assertSame(extra, ordered.get(1));
        Assert.assertSame(second, ordered.get(2));
        Assert.assertEquals(2, defaults.getPhases().size());
    }

    @Test
    public void onlyEconomyMidTierCanAddFinalCanonicalizer() {
        var defaults = new PhaseSuite<CoreProviders>();
        defaults.appendPhase(CanonicalizerPhase.create());
        var plan = new Object[]{CanonicalizerPhase.class, CanonicalizerPhase.class};
        var ordered = GuestRuntimeSuites.order(defaults, plan, true).getPhases();
        Assert.assertNotSame(ordered.getFirst(), ordered.getLast());
        Assert.assertThrows(VMError.HostedError.class, () -> GuestRuntimeSuites.order(defaults, plan, false));
    }
}
