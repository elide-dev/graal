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
import java.util.ArrayList;
import java.util.List;

import com.oracle.graal.pointsto.heap.ImageHeapArray;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.graal.pointsto.heap.ImageHeapInstance;
import com.oracle.graal.pointsto.heap.ImageHeapPrimitiveArray;
import com.oracle.svm.hosted.meta.HostedConstantReflectionProvider;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.graal.compiler.debug.DebugCloseable;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

/**
 * A graph-local dictionary of live image heap objects. Only the graph fingerprint depends on
 * their contents. The archive stores slot numbers, never object bytes, addresses or heap IDs.
 */
final class RoteHeapConstants {
    private static final int MAX_OBJECTS = 128;
    private static final int MAX_ELEMENTS = 16384;

    private final List<JavaConstant> objects = new ArrayList<>();
    private int remaining = MAX_ELEMENTS;
    private List<ImageHeapInstance> symbolic;
    private boolean readSymbolicField;
    private boolean sdkRoot;
    private List<FieldLoad> fieldLoads;

    boolean hasSDKRoot() {
        return sdkRoot;
    }

    record FieldLoad(ImageHeapInstance receiver, JavaKind kind, int offset) {
    }

    FieldLoad fieldLoad(JavaConstant receiver) {
        if (fieldLoads != null) {
            for (var load : fieldLoads) {
                if (load.receiver().equals(receiver)) {
                    return load;
                }
            }
        }
        return null;
    }

    private void trackLoad(ImageHeapInstance receiver, JavaKind kind, int offset) {
        if (fieldLoads == null) {
            fieldLoads = new ArrayList<>();
        }
        fieldLoads.add(new FieldLoad(receiver, kind, offset));
    }

    private void trackSymbolicInstance(ImageHeapInstance instance) {
        if (symbolic == null) {
            symbolic = new ArrayList<>();
        }
        symbolic.add(instance);
    }

    DebugCloseable observeFieldReads() {
        if (symbolic == null) {
            return null;
        }
        return HostedConstantReflectionProvider.observeFieldReads(receiver -> {
            if (symbolic.contains(CompressibleConstant.uncompress(receiver))) {
                readSymbolicField = true;
            }
        });
    }

    boolean readSymbolicField() {
        return readSymbolicField;
    }

    int instanceSlot(ImageHeapInstance instance) {
        return instance.isCompressed() ? -1 : objects.indexOf(instance);
    }

    ImageHeapInstance instanceAt(int slot) {
        if (slot >= 0 && slot < objects.size() && objects.get(slot) instanceof ImageHeapInstance instance) {
            return instance;
        }
        return null;
    }

    int size() {
        return objects.size();
    }

    JavaConstant get(int index) {
        return objects.get(index);
    }

    boolean write(DataOutputStream out, ImageHeapConstant object, CompilationGraphFingerprint.Bindings bindings) throws IOException {
        // Equality on uncompressed ImageHeapConstants is snapshot identity. Two distinct
        // Strings with equal contents must retain different slots, including across fields.
        int index = objects.indexOf(object);
        out.writeInt(index);
        if (index >= 0) {
            return true;
        }
        if (objects.size() >= MAX_OBJECTS || object.isCompressed() ||
                        !(bindings.providers.getMetaAccess().lookupJavaType(object) instanceof HostedType type) || !CompilationGraphFingerprint.writeType(out, type)) {
            return false;
        }
        objects.add(object);
        if (object instanceof ImageHeapArray array) {
            int length = array.getLength();
            if (length < 0 || length > remaining) {
                return false;
            }
            remaining -= length;
            out.writeInt(length);
            if (length == 0) {
                return true;
            }
            if (!(array instanceof ImageHeapPrimitiveArray primitives)) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (!writePrimitive(out, primitives.readElementValue(i))) {
                    return false;
                }
            }
            return true;
        }
        if (!(object instanceof ImageHeapInstance instance)) {
            return false;
        }
        // A mutable object needs a unique path from a known root in the current image.
        String descriptor = JVMCIReflectionUtil.getTypeDescriptor(type);
        boolean string = object.getType().getWrapped().equals(GuestAccess.elements().java_lang_String);
        boolean bitSet = descriptor.equals("Lcom/oracle/truffle/api/utilities/FinalBitSet;");
        boolean emptyList = descriptor.equals("Ljava/util/Collections$EmptyList;");
        boolean plain = descriptor.equals("Ljava/lang/Object;");
        boolean simpleEnum = type.isEnum() && type.getSuperclass() != null && JVMCIReflectionUtil.getTypeDescriptor(type.getSuperclass()).equals("Ljava/lang/Enum;");
        if (!string && !bitSet && !emptyList && !plain && (!simpleEnum || RoteCompilationCache.DEPENDENCIES && RoteHeapPaths.sdkConstant(descriptor))) {
            if (!bindings.paths.write(out, instance, type, bindings.reflection)) {
                return false;
            }
            sdkRoot |= RoteHeapPaths.sdkConstant(descriptor) || descriptor.equals("Ljdk/graal/compiler/nodes/NodeView$Default;");
            trackSymbolicInstance(instance);
            if (descriptor.equals("Ljava/util/concurrent/ConcurrentHashMap;")) {
                // A generated dispatcher can load the table directly through a heap-relative
                // address. Bind the field layout, never the table contents.
                for (var field : type.getInstanceFields(false)) {
                    if (field.getName().equals("table") && field.getStorageKind() == JavaKind.Object && field.hasLocation() &&
                                    JVMCIReflectionUtil.getTypeDescriptor(field.getType()).equals("[Ljava/util/concurrent/ConcurrentHashMap$Node;")) {
                        if (!CompilationGraphFingerprint.writeField(out, field)) {
                            return false;
                        }
                        trackLoad(instance, JavaKind.Object, field.getLocation());
                        return true;
                    }
                }
                return false;
            }
            return true;
        }
        var fields = type.getInstanceFields(true);
        out.writeInt(fields.length);
        boolean storage = false;
        boolean name = false;
        boolean ordinal = false;
        for (var field : fields) {
            if (!field.isValueAvailable(object) || !CompilationGraphFingerprint.writeField(out, field)) {
                return false;
            }
            if (string && field.getName().equals("coder") && field.getStorageKind() == JavaKind.Byte) {
                trackLoad(instance, JavaKind.Byte, field.getLocation());
            }
            var value = bindings.reflection.readFieldValue(field, object);
            if (simpleEnum) {
                if (!field.getDeclaringClass().equals(type.getSuperclass())) {
                    return false;
                }
                if (field.getName().equals("name") && value instanceof ImageHeapInstance text && text.getType().getWrapped().equals(GuestAccess.elements().java_lang_String)) {
                    name = write(out, text, bindings);
                } else if (field.getName().equals("ordinal")) {
                    ordinal = writePrimitive(out, value);
                } else if (field.getName().equals("hash") && field.getStorageKind() == JavaKind.Int && value instanceof PrimitiveConstant hash && hash.getJavaKind() == JavaKind.Int) {
                    /*
                     * ImageHeapScanner eagerly initializes Enum.hash from the builder's object
                     * identity. A reference uses the new image's enum. A hash already folded into
                     * the graph is still a literal, and a later field read bars recording.
                     */
                    if (RoteCompilationCache.DEPENDENCIES && bindings.reflection.getClass() == HostedConstantReflectionProvider.class && hash.asInt() != 0) {
                        out.writeByte(0); // Distinct from every primitive kind, including the old exact hash.
                        trackSymbolicInstance(instance);
                    } else if (!writePrimitive(out, hash)) {
                        return false;
                    }
                } else {
                    return false;
                }
            } else if ((string || bitSet) && value instanceof ImageHeapPrimitiveArray array) {
                // String.value and FinalBitSet.words can also occur as separate
                // constants after folding. Preserve the alias across those uses.
                if (!write(out, array, bindings)) {
                    return false;
                }
                storage = true;
            } else if (!writePrimitive(out, value)) {
                return false;
            }
        }
        return storage || emptyList || plain && fields.length == 0 || name && ordinal;
    }

    static boolean writePrimitive(DataOutputStream out, JavaConstant value) throws IOException {
        if (!(value instanceof PrimitiveConstant primitive) || !primitive.getJavaKind().isPrimitive()) {
            return false;
        }
        out.writeByte(primitive.getJavaKind().getTypeChar());
        out.writeLong(primitive.getRawValue());
        return true;
    }
}
