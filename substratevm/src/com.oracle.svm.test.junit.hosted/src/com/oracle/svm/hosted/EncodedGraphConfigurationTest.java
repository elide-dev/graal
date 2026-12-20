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
package com.oracle.svm.hosted;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.hosted.code.InliningUtilities;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.options.OptionValues;

public class EncodedGraphConfigurationTest {
    private static boolean isTrivialLeaf(OptionValues options) {
        StructuredGraph graph = new StructuredGraph.Builder(options, DebugContext.disabled(options)).build();
        graph.start().setNext(graph.add(new ReturnNode(null)));
        return InliningUtilities.isTrivialMethod(graph);
    }

    @Test
    public void replayRequiresMatchingTrivialInliningThresholds() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        OptionValues noLeafNodes = defaults.derive(SubstrateOptions.MaxNodesInTrivialLeafMethod, 0);
        Assert.assertTrue(isTrivialLeaf(defaults));
        Assert.assertFalse(isTrivialLeaf(noLeafNodes));

        String settings = SVMHost.trivialInliningConfiguration(defaults);
        Assert.assertNotEquals(settings, SVMHost.trivialInliningConfiguration(noLeafNodes));
        Assert.assertNotEquals(settings, SVMHost.trivialInliningConfiguration(defaults.derive(SubstrateOptions.MaxInvokesInTrivialMethod, 0)));
        Assert.assertNotEquals(settings, SVMHost.trivialInliningConfiguration(defaults.derive(SubstrateOptions.MaxNodesInTrivialMethod, 0)));
        Assert.assertEquals(settings, SVMHost.trivialInliningConfiguration(defaults.derive(SubstrateOptions.PreserveFramePointer, true)));
    }
}
