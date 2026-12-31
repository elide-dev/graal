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
import java.util.List;

import com.oracle.svm.core.identityhashcode.SubstrateIdentityHashCodeNode;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.shared.config.ObjectLayout;

import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.nodes.NodeView;

/** Inputs read by the identity hash snippets after the hosted graph has been encoded. */
final class RoteIdentityHash {
    private RoteIdentityHash() {
    }

    static boolean write(DataOutputStream out, List<SubstrateIdentityHashCodeNode> hashes) throws IOException {
        var layout = ObjectLayout.singleton();
        var offsets = DynamicHubOffsets.forHostedCompilation();
        out.writeUTF(Heap.getHeap().getObjectHeader().getClass().getName());
        if (!writeLayout(out, layout, offsets.getIdentityHashOffsetOffset(), offsets.getLayoutEncodingOffset())) {
            return false;
        }
        out.writeInt(hashes.size());
        for (var hash : hashes) {
            if (!(hash.object().stamp(NodeView.DEFAULT) instanceof ObjectStamp stamp)) {
                return false;
            }
            out.writeBoolean(stamp.type() != null);
            if (stamp.type() != null) {
                if (!(stamp.type() instanceof HostedType type) || !CompilationGraphFingerprint.writeType(out, type)) {
                    return false;
                }
                // Lowering can fold a known hub's fields, including array and hybrid layouts.
                var hub = type.getHub();
                out.writeInt(hub.getLayoutEncoding());
                out.writeInt(hub.getIdentityHashOffsetOrZero());
            }
        }
        return true;
    }

    static boolean writeLayout(DataOutputStream out, ObjectLayout layout, int hashOffset, int encodingOffset) throws IOException {
        // The target key already covers the collector, header mask, alignment and array bases.
        out.writeBoolean(layout.isIdentityHashFieldInObjectHeader());
        out.writeBoolean(layout.isIdentityHashFieldOptional());
        out.writeInt(layout.getIdentityHashCodeNumBits());
        out.writeInt(layout.getIdentityHashCodeShift());
        if (!layout.isIdentityHashFieldOptional()) {
            out.writeInt(layout.getObjectHeaderIdentityHashOffset());
        }
        if (!layout.isIdentityHashFieldInObjectHeader()) {
            if (hashOffset < 0 || layout.isIdentityHashFieldOptional() && encodingOffset < 0) {
                return false;
            }
            out.writeInt(hashOffset);
            if (layout.isIdentityHashFieldOptional()) {
                out.writeInt(encodingOffset);
            }
        }
        return true;
    }
}
