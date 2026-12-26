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
import java.lang.reflect.Modifier;
import java.util.List;

import org.graalvm.collections.Equivalence;
import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.hosted.meta.HostedArrayClass;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.hosted.meta.HostedInstanceClass;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.shared.config.ObjectLayout;

import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.extended.RawLoadNode;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.LoadIndexedNode;
import jdk.graal.compiler.nodes.util.GraphUtil;
import jdk.vm.ci.meta.JavaKind;

/**
 * Binds the storage underlying object-relative reads. The graph contains the offset expression,
 * location identity and access mode. Lowering and canonicalization also consult the current field
 * or array layout. The target key covers reference compression and the collector's barriers.
 */
final class RoteRawAccess {
    private RoteRawAccess() {
    }

    static boolean write(DataOutputStream out, List<RawLoadNode> loads) throws IOException {
        out.writeInt(loads.size());
        for (var load : loads) {
            if (!supported(load) || !(load.object().stamp(NodeView.DEFAULT) instanceof ObjectStamp stamp) || !(stamp.type() instanceof HostedType type) ||
                            !CompilationGraphFingerprint.writeType(out, type)) {
                return false;
            }
            if (type instanceof HostedArrayClass array) {
                var component = array.getComponentType();
                JavaKind kind = component.getStorageKind();
                // Word arrays have a Java reference type but primitive storage.
                if (kind != component.getJavaKind() || !writeArray(out, load, kind, ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), kind),
                                ObjectLayoutCompilerSupport.getArrayIndexScale(ObjectLayout.singleton(), kind))) {
                    return false;
                }
            } else if (!(type instanceof HostedInstanceClass instance) || !writeInstance(out, load, instance)) {
                return false;
            }
        }
        return true;
    }

    static boolean supported(RawLoadNode load) {
        // A null object base can mean an absolute native address. Native Image splits such
        // accesses when parsing Unsafe, so accept only the non-null, heap-relative branch.
        if (load.getClass() != RawLoadNode.class || !(load.object().stamp(NodeView.DEFAULT) instanceof ObjectStamp stamp) || !stamp.nonNull() ||
                        GraphUtil.unproxify(load.object()).isConstant() || load.offset().getStackKind() != JavaKind.Long ||
                        load.getStackKind() != load.accessKind().getStackKind() || load.getLocationIdentity().isImmutable()) {
            return false;
        }
        return switch (load.getMemoryOrder()) {
            case PLAIN, OPAQUE, ACQUIRE, VOLATILE -> true;
            default -> false;
        };
    }

    static boolean writeArray(DataOutputStream out, RawLoadNode load, JavaKind kind, int base, int scale) throws IOException {
        // Truffle strings can read several bytes at once. Permit primitive reinterpretation
        // within an array, but never change the reference representation or alias identity.
        LocationIdentity identity = load.getLocationIdentity();
        if (kind.isObject() != load.accessKind().isObject() || !(identity.isAny() || Equivalence.IDENTITY.equals(identity, NamedLocationIdentity.getArrayLocation(kind)))) {
            return false;
        }
        if (load.offset().isJavaConstant()) {
            long offset = load.offset().asJavaConstant().asLong();
            if (offset < base || kind.isObject() && (offset - base) % scale != 0) {
                return false;
            }
        }
        out.writeUTF(kind.name());
        out.writeInt(base);
        out.writeInt(scale);
        return true;
    }

    private static boolean writeInstance(DataOutputStream out, RawLoadNode load, HostedInstanceClass type) throws IOException {
        out.writeBoolean(load.offset() instanceof LoadFieldNode);
        if (load.offset() instanceof LoadFieldNode offset) {
            return load.getLocationIdentity().isAny() && writeTruffleOffset(out, type, offset);
        }
        if (!load.offset().isJavaConstant()) {
            return false;
        }
        long offset = load.offset().asJavaConstant().asLong();
        if (offset < 0 || !(type.findInstanceFieldWithOffset(offset, load.accessKind()) instanceof HostedField field) ||
                        field.getJavaKind() != load.accessKind() || field.isInternal() || !field.wrapped.isUnsafeAccessed()) {
            return false;
        }
        LocationIdentity identity = load.getLocationIdentity();
        return (identity.isAny() || identity instanceof FieldLocationIdentity location && field.equals(location.getField())) &&
                        CompilationGraphFingerprint.writeField(out, field);
    }

    /**
     * TruffleBaseFeature recomputes these descriptor offsets for each image. The emitted
     * instructions read the displacement from a live descriptor and then read the node.
     * Bind the descriptor field, including its location, and exclude values that can fold
     * from a constant descriptor after this checkpoint.
     */
    private static boolean writeTruffleOffset(DataOutputStream out, HostedType receiver, LoadFieldNode offset) throws IOException {
        if (!(offset.field() instanceof HostedField field) || !field.isRead() || field.isInternal() || field.getStorageKind() != JavaKind.Long ||
                        !isTruffleOffset(field.getDeclaringClass().toJavaName(), field.getName(), field.getJavaKind(), field.getModifiers()) ||
                        !fromParameter(offset.object())) {
            return false;
        }
        for (HostedType type = receiver; type != null; type = type.getSuperclass()) {
            if ("com.oracle.truffle.api.nodes.Node".equals(type.toJavaName())) {
                String origin = CompilationGraphFingerprint.origin(type);
                return origin != null && origin.equals(CompilationGraphFingerprint.origin(field.getDeclaringClass())) &&
                                CompilationGraphFingerprint.writeType(out, type) && CompilationGraphFingerprint.writeField(out, field);
            }
        }
        return false;
    }

    static boolean isTruffleOffset(String owner, String name, JavaKind kind, int modifiers) {
        return kind == JavaKind.Long && Modifier.isFinal(modifiers) && !Modifier.isStatic(modifiers) && !Modifier.isVolatile(modifiers) && "offset".equals(name) &&
                        ("com.oracle.truffle.api.dsl.InlineSupport$UnsafeField".equals(owner) || "com.oracle.truffle.api.nodes.NodeClassImpl$NodeFieldData".equals(owner));
    }

    private static boolean fromParameter(ValueNode value) {
        while (value != null) {
            value = GraphUtil.unproxify(value);
            if (value instanceof LoadFieldNode field) {
                value = field.object();
            } else if (value instanceof LoadIndexedNode indexed) {
                value = indexed.array();
            } else {
                return value instanceof ParameterNode;
            }
        }
        return false;
    }
}
