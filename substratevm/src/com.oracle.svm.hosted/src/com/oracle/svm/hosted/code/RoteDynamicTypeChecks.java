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
import java.io.Serializable;
import java.nio.ByteOrder;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.graal.code.SubstrateMetaAccessExtensionProvider;
import com.oracle.svm.core.graal.meta.KnownOffsets;
import com.oracle.svm.core.graal.meta.TypeCheckInfoProvider;
import com.oracle.svm.guest.staging.core.graal.meta.DynamicHubOffsets;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedMetaAccess;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.shared.config.ObjectLayout;

import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaKind;

/** Layout inputs for the dynamic class and interface checks emitted by the type snippets. */
final class RoteDynamicTypeChecks {
    private RoteDynamicTypeChecks() {
    }

    static boolean write(DataOutputStream out, Providers providers, boolean subtype) throws IOException {
        if (providers.getConstantReflection().getClass() != HostedConstantReflectionProvider.class || !(providers.getMetaAccess() instanceof HostedMetaAccess hosted)) {
            return false;
        }
        // The encoded graph includes the mirror, object, null policy and exactness. Exact
        // checks only compare live hubs. A dynamic Pi alone does not read the subtype tables.
        out.writeBoolean(subtype);
        if (!subtype) {
            return true;
        }
        if (SubstrateOptions.useClosedTypeWorldHubLayout()) {
            if (!(providers.getMetaAccessExtensionProvider() instanceof SubstrateMetaAccessExtensionProvider extension) || extension.getTypeCheckInfoProvider() != TypeCheckInfoProvider.DEFAULT) {
                return false;
            }
            // Closed-world fields are absent from the runtime class-loading offset table.
            var hub = hosted.optionalLookupJavaType(DynamicHub.class).orElse(null);
            return writeOffsets(out, KnownOffsets.singleton().getTypeIDSlotsOffset(), shortOffset(hub, "typeCheckStart"), shortOffset(hub, "typeCheckRange"), shortOffset(hub, "typeCheckSlot"));
        }
        return writeOpen(out, hosted);
    }

    private static int shortOffset(HostedType hub, String name) {
        if (hub != null) {
            for (var field : hub.getInstanceFields(true)) {
                if (name.equals(field.getName()) && field.hasLocation() && field.getStorageKind() == JavaKind.Short) {
                    return field.getLocation();
                }
            }
        }
        return -1;
    }

    private static boolean writeOpen(DataOutputStream out, HostedMetaAccess hosted) throws IOException {
        var offsets = DynamicHubOffsets.forHostedCompilation();
        if (!writeOffsets(out, offsets.getTypeIDOffset(), offsets.getTypeIDDepthOffset(), offsets.getNumClassTypesOffset(), offsets.getNumIterableInterfaceTypesOffset(),
                        offsets.getOpenTypeWorldTypeCheckSlotsOffset(), offsets.getInterfaceIDOffset(), offsets.getArrayDimensionsOffset(), offsets.getArrayElementalTypeOffset())) {
            return false;
        }
        // At unequal ranks the source component may itself be an array. The open-world
        // snippet embeds the IDs of the only two interfaces implemented by every array.
        var cloneable = hosted.optionalLookupJavaType(Cloneable.class).orElse(null);
        var serializable = hosted.optionalLookupJavaType(Serializable.class).orElse(null);
        if (cloneable == null || serializable == null || !writeMarkers(out, cloneable.getInterfaceID(), serializable.getInterfaceID())) {
            return false;
        }

        // A dynamic interface ID can use either lookup, even when hashing is enabled.
        var layout = ObjectLayout.singleton();
        out.writeInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(layout, JavaKind.Int));
        out.writeInt(ObjectLayoutCompilerSupport.getArrayIndexScale(layout, JavaKind.Int));
        boolean hashed = SubstrateOptions.useInterfaceHashing();
        out.writeBoolean(hashed);
        if (hashed) {
            out.writeInt(SubstrateOptions.interfaceHashingMaxId());
            out.writeBoolean(SubstrateOptions.usePextInterfaceHashing());
            out.writeBoolean(SubstrateTarget.getArchitecture().getByteOrder() == ByteOrder.LITTLE_ENDIAN);
            out.writeInt(ObjectLayoutCompilerSupport.getArrayBaseOffset(layout, JavaKind.Long));
            out.writeInt(ObjectLayoutCompilerSupport.getArrayIndexScale(layout, JavaKind.Long));
            return writeOffsets(out, offsets.getOpenTypeWorldInterfaceHashParamOffset(), offsets.getOpenTypeWorldInterfaceHashTableOffset());
        }
        return true;
    }

    static boolean writeMarkers(DataOutputStream out, int cloneable, int serializable) throws IOException {
        if (cloneable <= 0 || serializable <= 0 || cloneable == serializable) {
            return false;
        }
        out.writeInt(cloneable);
        out.writeInt(serializable);
        return true;
    }

    static boolean writeOffsets(DataOutputStream out, int... offsets) throws IOException {
        for (int offset : offsets) {
            if (offset < 0) {
                return false;
            }
            out.writeInt(offset);
        }
        return true;
    }
}
