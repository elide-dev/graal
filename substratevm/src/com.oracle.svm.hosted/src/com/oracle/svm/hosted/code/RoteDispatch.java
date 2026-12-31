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
import java.util.Set;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.graal.meta.KnownOffsets;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;
import com.oracle.svm.shared.config.ObjectLayout;

import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaMethodProfile;
import jdk.vm.ci.meta.JavaTypeProfile;

/**
 * Image-specific inputs to virtual and interface dispatch after the graph checkpoint. Bind the
 * slot and the lookup algorithm. The address and the per-receiver table entries are always
 * loaded from the current image at run time.
 */
final class RoteDispatch {
    private RoteDispatch() {
    }

    static boolean supported(HostedMethod method) {
        // NonSnippetLowerings can replace a single-implementation call with a direct call.
        // Also exclude cross-layer, interpreter and native entry points.
        return method.hasVTableIndex() && method.getVTableIndex() >= 0 && method.getImplementations() != null && method.getImplementations().length > 1 &&
                        !method.isStatic() && !method.forceIndirectCall() && method.getCallingConventionKind() == SubstrateCallingConventionKind.Java;
    }

    static boolean write(DataOutputStream out, Set<HostedMethod> targets) throws IOException {
        out.writeInt(targets.size());
        if (targets.isEmpty()) {
            return true;
        }
        var offsets = KnownOffsets.singleton();
        out.writeInt(offsets.getVTableBaseOffset());
        out.writeInt(offsets.getVTableEntrySize());
        boolean closedLayout = SubstrateOptions.useClosedTypeWorldHubLayout();
        out.writeBoolean(closedLayout);
        for (var method : targets) {
            if (!CompilationGraphFingerprint.writeMethod(out, method)) {
                return false;
            }
            out.writeInt(method.getVTableIndex());
            if (!closedLayout) {
                // The effective declaring class for open-world dispatch can be an alias.
                var alias = method.getIndirectCallTarget();
                if (!CompilationGraphFingerprint.writeMethod(out, alias)) {
                    return false;
                }
                HostedType owner = alias.getDeclaringClass();
                out.writeBoolean(owner.isInterface());
                if (owner.isInterface() && !writeInterfaceLayout(out, owner)) {
                    return false;
                }
            }
            // UniverseBuilder sorts the same implementation list CompileQueue follows on a hit.
            HostedMethod[] implementations = method.getImplementations();
            out.writeInt(implementations.length);
            for (var implementation : implementations) {
                if (!CompilationGraphFingerprint.writeMethod(out, implementation)) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean writeInterfaceLayout(DataOutputStream out, HostedType type) throws IOException {
        // OpenTypeWorldDispatchTableSnippets uses either the hash table or the ID and
        // offset pairs after the class portion of the type-check slots.
        int id = type.getInterfaceID();
        if (id <= 0) {
            return false;
        }
        out.writeInt(id);
        boolean hashed = SubstrateOptions.useInterfaceHashing() && id <= SubstrateOptions.interfaceHashingMaxId();
        out.writeBoolean(hashed);
        var offsets = DynamicHubOffsets.forHostedCompilation();
        if (hashed) {
            out.writeBoolean(SubstrateOptions.usePextInterfaceHashing());
            out.writeInt(offsets.getOpenTypeWorldInterfaceHashParamOffset());
            out.writeInt(offsets.getOpenTypeWorldInterfaceHashTableOffset());
        } else {
            out.writeInt(offsets.getNumClassTypesOffset());
            out.writeInt(offsets.getNumIterableInterfaceTypesOffset());
            out.writeInt(offsets.getOpenTypeWorldTypeCheckSlotsOffset());
        }
        var kind = hashed ? JavaKind.Long : JavaKind.Int;
        out.writeInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), kind));
        out.writeInt(ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), kind));
        return true;
    }

    static boolean writeProfile(DataOutputStream out, JavaMethodProfile profile) throws IOException {
        out.writeLong(Double.doubleToRawLongBits(profile.getNotRecordedProbability()));
        out.writeInt(profile.getMethods().length);
        for (var item : profile.getMethods()) {
            out.writeLong(Double.doubleToRawLongBits(item.getProbability()));
            if (!(item.getMethod() instanceof HostedMethod method) || !CompilationGraphFingerprint.writeMethod(out, method)) {
                return false;
            }
        }
        return true;
    }

    static boolean writeProfile(DataOutputStream out, JavaTypeProfile profile) throws IOException {
        if (profile.getNullSeen() == null) {
            return false;
        }
        out.writeUTF(profile.getNullSeen().name());
        out.writeLong(Double.doubleToRawLongBits(profile.getNotRecordedProbability()));
        out.writeInt(profile.getTypes().length);
        for (var item : profile.getTypes()) {
            out.writeLong(Double.doubleToRawLongBits(item.getProbability()));
            if (!(item.getType() instanceof HostedType type) || !CompilationGraphFingerprint.writeType(out, type)) {
                return false;
            }
        }
        return true;
    }
}
