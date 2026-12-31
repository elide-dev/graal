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

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.core.monitor.JavaMonitor;
import com.oracle.svm.core.thread.VMOperationControl;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.thread.VMThreadLocalCollector;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.api.replacements.SnippetReflectionProvider;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.java.AccessMonitorNode;
import jdk.graal.compiler.nodes.java.MonitorIdNode;
import jdk.graal.compiler.replacements.ReplacementsUtil;
import jdk.vm.ci.meta.ConstantReflectionProvider;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.MetaAccessProvider;

/**
 * Bind the additional inputs used by MonitorSnippets after the graph checkpoint. Lock identities,
 * enter/exit edges and the objects held across calls are already part of the graph encoding.
 */
final class RoteMonitors {
    private static final int MAX_LOCKS = 64;

    private int count;
    private int executingThreadOffset = -1;
    private List<JavaConstant> constants = List.of();

    boolean accept(Node node) {
        if (node instanceof MonitorIdNode id) {
            if (count >= MAX_LOCKS || id.getLockDepth() < 0 || id.isMultipleEntry() || id.isEliminated()) {
                return false;
            }
            count++;
        }
        if (node instanceof AccessMonitorNode access) {
            // Constant class locks can be redirected to a hub companion during lowering.
            return access.getObjectData() == null && !access.object().isJavaConstant();
        }
        return true;
    }

    int maxLocks() {
        return count;
    }

    List<JavaConstant> constants() {
        return constants;
    }

    /** Only OpInProgress.executingThread can use the folded monitor-thread comparison. */
    int executingThreadOffset(JavaConstant constant) {
        return !constants.isEmpty() && constants.getLast().equals(constant) ? executingThreadOffset : -1;
    }

    boolean write(DataOutputStream out, ConstantReflectionProvider reflection, MetaAccessProvider metaAccess, SnippetReflectionProvider snippets) throws IOException {
        out.writeInt(count);
        if (count == 0) {
            return true;
        }
        boolean fast = SubstrateOptions.UseMonitorFastPath.getValue();
        out.writeBoolean(fast);
        if (!fast) {
            // The slow snippets just call the current image's monitor entry points.
            return true;
        }
        if (!(metaAccess instanceof HostedMetaAccess hosted) || ReplacementsUtil.REPLACEMENTS_ASSERTIONS_ENABLED) {
            return false;
        }
        int offset = DynamicHubOffsets.forHostedCompilation().getMonitorOffsetOffset();
        if (offset < 0) {
            return false;
        }
        out.writeInt(offset);

        // Monitor enter tests the virtual thread identity and updates ownership and
        // recursion depth. Exit checks the first waiting successor before signaling it.
        var monitor = hosted.optionalLookupJavaType(JavaMonitor.class).orElse(null);
        var head = field(monitor, "head");
        if (!writeOffset(out, field(monitor, "state")) || !writeOffset(out, field(monitor, "acquisitions")) || !writeOffset(out, head) ||
                        !writeOffset(out, field(head.getType(), "next")) || !writeOffset(out, field(head.getType(), "status"))) {
            return false;
        }
        if (!writeThreadIdentity(out)) {
            return false;
        }

        // VMOperationControl.isOkayToBlock checks the current VM operation's executing
        // thread. Lowering can fold the singleton and its final inProgress reference.
        // Relocate those two objects against this image, never the mutable thread value.
        var controlType = hosted.optionalLookupJavaType(VMOperationControl.class).orElse(null);
        if (controlType == null || !ImageSingletons.contains(VMOperationControl.class)) {
            return false;
        }
        var declared = JVMCIReflectionUtil.getUniqueDeclaredField(true, controlType.getWrapped(), "inProgress");
        var progressField = declared == null ? null : hosted.getUniverse().optionalLookup(declared);
        var executing = progressField == null ? null : field(progressField.getType(), "executingThread");
        if (!writeOffset(out, executing)) {
            return false;
        }
        out.writeInt(progressField.hasLocation() ? progressField.getLocation() : -1);
        JavaConstant control = snippets.forObject(ImageSingletons.lookup(VMOperationControl.class));
        JavaConstant progress = reflection.readFieldValue(progressField, control);
        if (progress == null || progress.isNull() || !progress.getJavaKind().isObject() || !progressField.getType().equals(hosted.lookupJavaType(progress))) {
            return false;
        }
        constants = List.of(control, progress);
        if (executing.getStorageKind() == JavaKind.Long) {
            executingThreadOffset = executing.getLocation();
        }
        return true;
    }

    private static boolean writeThreadIdentity(DataOutputStream out) throws IOException {
        for (var info : ImageSingletons.lookup(VMThreadLocalCollector.class).getSortedThreadLocalInfos()) {
            if ("JavaThreads.currentVThreadId".equals(info.name) && info.offset >= 0 && info.sizeInBytes == Long.BYTES) {
                out.writeInt(info.offset);
                return true;
            }
        }
        return false;
    }

    private static HostedField field(HostedType type, String name) {
        if (type != null) {
            for (var field : type.getInstanceFields(true)) {
                if (name.equals(field.getName())) {
                    return field;
                }
            }
        }
        return null;
    }

    private static boolean writeOffset(DataOutputStream out, HostedField field) throws IOException {
        if (field == null || !field.hasLocation()) {
            return false;
        }
        out.writeUTF(field.getStorageKind().name());
        out.writeInt(field.getLocation());
        return true;
    }
}
