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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.hosted.meta.HostedType;

import jdk.vm.ci.code.BytecodeFrame;
import jdk.vm.ci.code.VirtualObject;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaValue;

/**
 * Rebind scalar-replaced objects in debug frames to layouts from the current compilation.
 * Declare all ids before their values so repeated references and cycles preserve identity.
 */
final class RoteVirtualObjects {
    // FrameInfoEncoder recursively traverses the mappings. Bound depth as well as total size.
    private static final int MAX_OBJECTS = 64;
    private static final int MAX_VALUES = 65535;

    private RoteVirtualObjects() {
    }

    record Layout(HostedType type, int entries) {
        boolean matches(JavaValue[] values, JavaKind[] kinds) {
            if (values == null || kinds == null || values.length != entries || kinds.length != entries) {
                return false;
            }
            var fields = type.getInstanceFields(true);
            if (!type.isArray() && fields.length != entries) {
                return false;
            }
            for (int i = 0; i < entries; i++) {
                HostedType target = type.isArray() ? type.getComponentType() : fields[i].getType();
                // One slot per field or array element. Packed or reinterpreted values must miss.
                if (kinds[i] == null || kinds[i].getStackKind() != target.getStorageKind().getStackKind() ||
                                values[i] instanceof VirtualObject nested && !target.isAssignableFrom(nested.getType())) {
                    return false;
                }
            }
            return true;
        }
    }

    static boolean write(DataOutputStream out, VirtualObject[] objects, List<Layout> layouts) throws IOException {
        if (objects == null) {
            out.writeByte(0);
            return true;
        }
        if (objects.length == 0 || objects.length > MAX_OBJECTS) {
            return false;
        }
        out.writeByte(objects.length);
        int remaining = MAX_VALUES;
        for (int i = 0; i < objects.length; i++) {
            var object = objects[i];
            if (object == null || object.getId() != i || object.isAutoBox() || !(object.getType() instanceof HostedType type) ||
                            object.getValues() == null || object.getValues().length > remaining) {
                return false;
            }
            var layout = new Layout(type, object.getValues().length);
            int index = layouts.indexOf(layout);
            if (index < 0 || !layout.matches(object.getValues(), object.getSlotKinds())) {
                return false;
            }
            remaining -= layout.entries();
            out.writeInt(index);
        }
        for (var object : objects) {
            if (!RoteFrameValues.writeValues(out, SubstrateTarget.getArchitecture(), object.getValues(), object.getSlotKinds(), objects, false)) {
                return false;
            }
        }
        return true;
    }

    static VirtualObject[] read(DataInputStream in, List<Layout> layouts) throws IOException {
        int count = in.readUnsignedByte();
        if (count == 0) {
            return null;
        }
        if (count > MAX_OBJECTS) {
            throw new IOException("Too many precompiled virtual objects");
        }
        var objects = new VirtualObject[count];
        var declarations = new Layout[count];
        int remaining = MAX_VALUES;
        for (int i = 0; i < count; i++) {
            int index = in.readInt();
            if (index < 0 || index >= layouts.size()) {
                throw new IOException("Unknown precompiled virtual object type");
            }
            var layout = layouts.get(index);
            if (layout.entries() < 0 || layout.entries() > remaining) {
                throw new IOException("Invalid precompiled virtual object size");
            }
            remaining -= layout.entries();
            declarations[i] = layout;
            objects[i] = VirtualObject.get(layout.type(), i);
        }
        for (int i = 0; i < count; i++) {
            var layout = declarations[i];
            var values = new JavaValue[layout.entries()];
            var kinds = new JavaKind[layout.entries()];
            RoteFrameValues.readValues(in, SubstrateTarget.getArchitecture(), values, kinds, objects, false);
            if (!layout.matches(values, kinds)) {
                throw new IOException("Incompatible precompiled virtual object layout");
            }
            objects[i].setValues(values, kinds);
        }
        return objects;
    }

    static boolean reachable(BytecodeFrame frame, VirtualObject[] objects) {
        if (objects == null) {
            return true;
        }
        long seen = 0;
        for (var current = frame; current != null; current = current.caller()) {
            seen = visit(current.values, seen);
        }
        return Long.bitCount(seen) == objects.length;
    }

    private static long visit(JavaValue[] values, long seen) {
        for (var value : values) {
            if (value instanceof VirtualObject object) {
                long bit = 1L << object.getId();
                if ((seen & bit) == 0) {
                    seen = visit(object.getValues(), seen | bit);
                }
            }
        }
        return seen;
    }
}
