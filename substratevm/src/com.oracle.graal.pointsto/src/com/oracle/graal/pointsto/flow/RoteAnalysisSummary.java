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

import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.java.FinalFieldBarrierNode;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;

/**
 * Method-local flow effects after analysis optimization. Each byte describes a fixed operation
 * and its value source. The graph cache already binds the bytecode, fields and host configuration.
 * No caller type states or heap identities survive a build. Recheck the complete chain after
 * inline-before-analysis and use the current nodes for all solver operations.
 */
final class RoteAnalysisSummary {
    private RoteAnalysisSummary() {
    }

    static long describe(StructuredGraph graph) {
        long result = 0;
        FixedNode current = graph.start().next();
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            if (current instanceof ReturnNode ret) {
                return result | 0x10 | source(ret.result());
            } else if (current instanceof LoadFieldNode load) {
                result |= 0x20 | source(load.object());
            } else if (current instanceof StoreFieldNode store) {
                result |= (store.isStatic() ? 0x30 : 0x40) | source(store.value());
            } else if (current instanceof FinalFieldBarrierNode) {
                result |= 0x50;
            } else {
                return 0;
            }
            current = ((FixedWithNextNode) current).next();
        }
        return 0;
    }

    private static int source(ValueNode node) {
        if (node == null) {
            return 0;
        }
        if (node instanceof ParameterNode parameter && parameter.index() < 12) {
            return parameter.index() + 1;
        }
        if (node instanceof LoadFieldNode) {
            return 13;
        }
        return node.isConstant() ? 14 : 15;
    }
}
