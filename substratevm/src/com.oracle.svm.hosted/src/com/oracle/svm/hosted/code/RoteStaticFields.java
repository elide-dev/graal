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

import java.lang.reflect.Modifier;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.oracle.svm.core.StaticFieldsSupport;
import com.oracle.svm.hosted.meta.HostedField;
import com.oracle.svm.util.GuestAnnotationAccess;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.memory.MemoryOrderMode;
import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.graal.compiler.nodes.java.AccessFieldNode;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.phases.util.Providers;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

/** A symbolic reference to the current image's primitive static storage, never its contents. */
final class RoteStaticFields {
    private static final int READ = 1;
    private static final int WRITE = 2;

    private final List<HostedField> fields = new ArrayList<>();
    private final List<Integer> accesses = new ArrayList<>();
    private JavaConstant base;

    boolean add(AccessFieldNode access, Providers providers) {
        if (!(access.field() instanceof HostedField field) || access.getMemoryOrder() != MemoryOrderMode.VOLATILE || !field.hasLocation() ||
                        !field.isAccessed() || !field.isWritten() || access.getLocationIdentity().isImmutable() ||
                        !supported(field.getJavaKind(), field.getStorageKind(), field.getModifiers(), field.getLocation()) ||
                        GuestAnnotationAccess.isAnnotationPresent(field, jdk.internal.vm.annotation.Stable.class) ||
                        providers.getMetaAccessExtensionProvider().getStaticFieldOffset(field, field.getLocation()) != field.getLocation()) {
            return false;
        }
        if (base == null) {
            var storage = providers.getSnippetReflection().forObject(StaticFieldsSupport.getCurrentLayerStaticPrimitiveFields());
            if (!(storage instanceof CompressibleConstant) || storage.isNull() || CompressibleConstant.isCompressed(storage)) {
                return false;
            }
            base = storage;
        }
        int mode = access instanceof LoadFieldNode ? READ : WRITE;
        int index = slot(field);
        if (index < 0) {
            fields.add(field);
            accesses.add(mode);
        } else {
            accesses.set(index, accesses.get(index) | mode);
        }
        return true;
    }

    static boolean supported(JavaKind kind, JavaKind storage, int modifiers, int offset) {
        return Modifier.isStatic(modifiers) && Modifier.isVolatile(modifiers) && !Modifier.isFinal(modifiers) && kind == storage &&
                        (kind == JavaKind.Boolean || kind == JavaKind.Int || kind == JavaKind.Long) && offset > 0 && offset % kind.getByteCount() == 0;
    }

    int slot(HostedField field) {
        return fields.indexOf(field);
    }

    JavaConstant base() {
        return base;
    }

    int fieldAt(byte[] code, int operand) {
        for (int i = 0; i < fields.size(); i++) {
            if (RoteHeapPatches.displacementEquals(code, operand, fields.get(i).getLocation())) {
                return i;
            }
        }
        return -1;
    }

    int prefix(byte[] code, int size, int operand, int heap, int slot) {
        if (slot < 0 || slot >= fields.size()) {
            return -1;
        }
        var field = fields.get(slot);
        int mode = accesses.get(slot);
        return displacementOffset(code, size, operand, heap, field.getStorageKind(), field.getLocation(), (mode & READ) != 0, (mode & WRITE) != 0);
    }

    /** Clear only validated operands in the archive copy. Keep the compiled method intact. */
    boolean normalize(CompilationResult result, byte[] archive) {
        boolean found = false;
        for (var annotation : result.getCodeAnnotations()) {
            if (annotation instanceof HostedImageHeapConstantPatch patch && base.equals(patch.constant)) {
                // The archive starts with the code length followed by the instruction bytes.
                int start = Integer.BYTES + patch.getPosition();
                Arrays.fill(archive, start, start + Integer.BYTES, (byte) 0);
                found = true;
            }
        }
        return found;
    }

    int rebind(byte[] code, int size, int pc, int offset, int heap, int slot) throws IOException {
        if (slot < 0 || slot >= fields.size()) {
            throw new IOException("Missing static field");
        }
        var field = fields.get(slot);
        int mode = accesses.get(slot);
        return rebind(code, size, pc, offset, heap, field.getStorageKind(), field.getLocation(), (mode & READ) != 0, (mode & WRITE) != 0);
    }

    static int rebind(byte[] code, int size, int pc, int offset, int heap, JavaKind kind, int field, boolean read, boolean write) throws IOException {
        if (pc < 0 || size > code.length || (offset != 3 && offset != 4) || pc > size - offset - Integer.BYTES || !RoteHeapPatches.displacementEquals(code, pc + offset, 0)) {
            throw new IOException("Invalid static field placeholder");
        }
        int operand = pc + offset;
        if (displacementOffset(code, size, operand, heap, kind, 0, read, write) != offset || field <= 0) {
            throw new IOException("Invalid static field instruction");
        }
        for (int i = 0; i < Integer.BYTES; i++) {
            code[operand + i] = (byte) (field >>> (Byte.SIZE * i));
        }
        int opcode = code[operand - 2] & 255;
        return offset + Integer.BYTES + (opcode == 0xc6 || opcode == 0x80 ? 1 : 0);
    }

    static int displacementOffset(byte[] code, int size, int operand, int heap, JavaKind kind, int field, boolean read, boolean write) {
        if (operand < 3 || size > code.length || operand > size - Integer.BYTES || heap < 0 || heap > 15 || (heap & 7) == 4 ||
                        !RoteHeapPatches.displacementEquals(code, operand, field)) {
            return -1;
        }
        int modrm = code[operand - 1] & 255;
        if ((modrm & 0xc7) != (0x80 | (heap & 7))) {
            return -1;
        }
        int rex = 0x40 | (heap >>> 3);
        int opcode = code[operand - 2] & 255;
        if (kind == JavaKind.Boolean) {
            // MOVZX from a byte or MOV to a byte, including the conditional store of true.
            if (read && operand >= 4 && (code[operand - 4] & 0xfb) == rex && code[operand - 3] == 0x0f && opcode == 0xb6) {
                return 4;
            }
            if (write && (code[operand - 3] & 0xfb) == rex && opcode == 0x88) {
                return 3;
            }
            if (code[operand - 3] == rex && operand < size - Integer.BYTES && (code[operand + Integer.BYTES] & 0xfe) == 0) {
                // C6 /0 stores a byte. 80 /7 compares a byte.
                if (write && opcode == 0xc6 && (modrm & 0x38) == 0 || read && opcode == 0x80 && (modrm & 0x38) == 0x38) {
                    return 3;
                }
            }
        } else if ((kind == JavaKind.Int || kind == JavaKind.Long) && (code[operand - 3] & 0xfb) == (rex | (kind == JavaKind.Long ? 8 : 0))) {
            if (read && opcode == 0x8b || write && opcode == 0x89) {
                return 3;
            }
        }
        return -1;
    }
}
