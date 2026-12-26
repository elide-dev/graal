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
package com.oracle.svm.hosted.code;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.TreeMap;

import com.oracle.svm.common.meta.MethodVariant;
import com.oracle.svm.core.code.FrameInfoEncoder;
import com.oracle.svm.core.deopt.DeoptEntryInfopoint;
import com.oracle.svm.core.graal.nodes.DeoptEntryBeginNode;
import com.oracle.svm.core.graal.nodes.DeoptEntryNode;
import com.oracle.svm.core.graal.nodes.DeoptProxyAnchorNode;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.nodes.DeoptProxyNode;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.UnreachableBeginNode;
import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.meta.JavaKind;

/** Deoptimization targets have a separate entry contract, even for identical bytecode. */
final class RoteDeoptTargets {
    private RoteDeoptTargets() {
    }

    static boolean eligible(HostedMethod method) {
        var original = method.getMethodVariant(MethodVariant.ORIGINAL_METHOD);
        return original != null && !original.compilationInfo.canDeoptForTesting() &&
                        SubstrateCompilationDirectives.singleton().getDeoptEntries().containsKey(method.getWrapped());
    }

    static boolean supportedNode(Node node) {
        return node instanceof DeoptProxyNode || node instanceof DeoptEntryNode || node.getClass() == DeoptProxyAnchorNode.class ||
                        node.getClass() == DeoptEntryBeginNode.class || node instanceof UnreachableBeginNode;
    }

    static boolean write(DataOutputStream out, HostedMethod method) throws IOException {
        var entries = SubstrateCompilationDirectives.singleton().getDeoptEntries().get(method.getWrapped());
        if (entries == null || entries.isEmpty()) {
            return false;
        }
        out.writeUTF("svm.deopt.1");
        out.writeInt(entries.size());
        for (var entry : new TreeMap<>(entries).entrySet()) {
            var frame = entry.getValue();
            if (frame.expectedKinds == null || frame.numLocks != 0) {
                return false;
            }
            out.writeLong(entry.getKey());
            out.writeInt(frame.numLocals);
            out.writeInt(frame.numStack);
            for (var kind : frame.expectedKinds) {
                out.writeByte(kind.getTypeChar());
            }
        }
        return true;
    }

    static boolean valid(HostedMethod method, CompilationResult result) {
        if (!method.isDeoptTarget()) {
            return true;
        }
        var entries = SubstrateCompilationDirectives.singleton().getDeoptEntries().get(method.getWrapped());
        if (entries == null || entries.isEmpty()) {
            return false;
        }
        var seen = new HashSet<Long>();
        var addresses = new HashSet<Integer>();
        for (var point : result.getInfopoints()) {
            boolean entry = point instanceof DeoptEntryInfopoint;
            if (point.debugInfo == null) {
                if (entry) {
                    return false;
                }
                continue;
            }
            if (!point.debugInfo.hasFrame()) {
                return false;
            }
            var frame = point.debugInfo.frame();
            if (frame.getBCI() < BytecodeFrame.AFTER_EXCEPTION_BCI || frame.caller() != null || !method.equals(frame.getMethod()) || frame.numLocks != 0 || frame.duringCall && frame.rethrowException) {
                return false;
            }
            long bci = FrameInfoEncoder.encodeBci(frame.getBCI(), FrameState.StackState.of(frame));
            var source = entries.get(bci);
            if (entry) {
                if (frame.duringCall || source == null) {
                    return false;
                }
            } else if (source == null || !frame.duringCall || !(point instanceof Call call) || !result.isValidCallDeoptimizationState(call)) {
                continue;
            }
            // A during-call entry is reached at the return address, not at the call opcode.
            int address = entry ? point.pcOffset : point.pcOffset + ((Call) point).size;
            if (address < 0 || address >= result.getTargetCodeSize() || !addresses.add(address)) {
                return false;
            }
            if (!seen.add(bci) || source.numLocals != frame.numLocals || source.numStack != frame.numStack || source.numLocks != 0 ||
                            !compatible(source.expectedKinds, frame.getSlotKinds())) {
                return false;
            }
        }
        return seen.size() == entries.size();
    }

    static boolean compatible(JavaKind[] source, JavaKind[] target) {
        if (source == null || target == null || source.length != target.length) {
            return false;
        }
        for (int i = 0; i < target.length; i++) {
            if (target[i] != JavaKind.Illegal && target[i] != source[i]) {
                return false;
            }
        }
        return true;
    }
}
