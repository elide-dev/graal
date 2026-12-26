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

import jdk.graal.compiler.nodes.AbstractMergeNode;
import jdk.graal.compiler.nodes.FixedGuardNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.InvokeNode;
import jdk.graal.compiler.nodes.InvokeWithExceptionNode;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.extended.BytecodeExceptionNode;
import jdk.graal.compiler.nodes.java.ArrayLengthNode;
import jdk.graal.compiler.nodes.java.ExceptionObjectNode;
import jdk.graal.compiler.nodes.java.FinalFieldBarrierNode;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.LoadIndexedNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;
import jdk.graal.compiler.nodes.java.StoreIndexedNode;

/**
 * Method-local flow effects after analysis optimization. Each byte describes a fixed operation
 * and its value source. The graph cache already binds the bytecode, fields and host configuration.
 * No caller type states or heap identities survive a build. Recheck the complete chain after
 * inline-before-analysis and use the current nodes for all solver operations.
 */
final class RoteAnalysisSummary {
    private RoteAnalysisSummary() {
    }

    /**
     * Store up to eight effects. A branch has two terminal arms in false/true order. Calls with
     * an exceptional exit must unwind immediately. Reject joins, loops and nested branches.
     */
    static long describe(StructuredGraph graph) {
        long result = 0;
        FixedNode current = graph.start().next();
        FixedNode other = null;
        boolean branched = false;
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            if (current instanceof ReturnNode || current instanceof UnwindNode) {
                result |= current instanceof ReturnNode ret ? 0x10 | source(ret.result()) : 0xd0;
                if (other == null) {
                    return result;
                }
                current = other;
                other = null;
                continue;
            } else if (current instanceof LoadFieldNode load) {
                result |= 0x20 | source(load.object());
            } else if (current instanceof StoreFieldNode store) {
                result |= (store.isStatic() ? 0x30 : 0x40) | source(store.value());
            } else if (current instanceof FinalFieldBarrierNode) {
                result |= 0x50;
            } else if (current instanceof ArrayLengthNode length) {
                result |= 0x60 | source(length.array());
            } else if (current instanceof LoadIndexedNode load) {
                result |= 0x70 | source(load.array());
            } else if (current instanceof StoreIndexedNode store) {
                result |= 0x80 | source(store.value());
            } else if (current instanceof InvokeNode) {
                result |= 0x90;
            } else if (current instanceof InvokeWithExceptionNode split && split.exceptionEdge() instanceof ExceptionObjectNode exception &&
                            exception.next() instanceof UnwindNode && split.next() != null && !(split.next() instanceof AbstractMergeNode)) {
                result |= 0xa0;
                current = split.next().next();
                continue;
            } else if (!branched && current instanceof IfNode split && split.trueSuccessor() != null && split.falseSuccessor() != null &&
                            !(split.trueSuccessor() instanceof AbstractMergeNode) && !(split.falseSuccessor() instanceof AbstractMergeNode)) {
                result |= 0xb0;
                branched = true;
                current = split.falseSuccessor().next();
                other = split.trueSuccessor().next();
                if (other == null) {
                    return 0;
                }
                continue;
            } else if (current instanceof BytecodeExceptionNode) {
                result |= 0xc0;
            } else if (current instanceof FixedGuardNode) {
                result |= 0xe0;
            } else {
                return 0;
            }
            current = ((FixedWithNextNode) current).next();
        }
        return 0;
    }

    static boolean straightLine(long effects) {
        for (long remaining = effects; remaining != 0; remaining >>>= Byte.SIZE) {
            if ((remaining & 0xf0) >= 0x90) {
                return false;
            }
        }
        return effects != 0;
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
