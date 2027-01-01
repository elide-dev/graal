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
package com.oracle.svm.core.code;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.code.CodeInfoEncoder.Encoders;
import com.oracle.svm.core.code.CodeInfoEncoder.Encoders.Member;
import com.oracle.svm.shared.Uninterruptible;

import jdk.graal.compiler.core.common.util.FrequencyEncoder;
import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;

/**
 * Optional fixed-width encoding for image method tables that include JFR descriptors. Each word
 * holds an 18-bit class index, an 18-bit name index, a 20-bit offset into the descriptor records
 * and an 8-bit index into the table's dictionary of unsigned 16-bit flags. The dictionary immediately
 * follows the last word. Method IDs and the descriptor and symbol pool formats are unchanged.
 */
final class PackedMethodTable {
    private static final int INDEX_BITS = 18;
    private static final int INDEX_LIMIT = 1 << INDEX_BITS;
    private static final int SIGNATURE_BITS = 20;
    private static final int SIGNATURE_LIMIT = 1 << SIGNATURE_BITS;
    private static final int SIGNATURE_SHIFT = 2 * INDEX_BITS;
    private static final int FLAGS_SHIFT = SIGNATURE_SHIFT + SIGNATURE_BITS;
    private static final int FLAGS_LIMIT = 1 << (Long.SIZE - FLAGS_SHIFT);

    private PackedMethodTable() {
    }

    /**
     * Returns false without writing any bytes if the table needs a wider field or would grow.
     * Build the dictionary in method ID order so the same inputs always produce the same bytes.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    static boolean tryEncode(UnsafeArrayTypeWriter writer, Member[] methods, FrequencyEncoder<Class<?>> classes, FrequencyEncoder<String> names, int[] signatureOffsets) {
        int classCount = classes.getLength();
        int nameCount = names.getLength();
        int signatureBytes = signatureOffsets[methods.length];
        if (classCount > INDEX_LIMIT || nameCount > INDEX_LIMIT || signatureBytes > SIGNATURE_LIMIT) {
            return false;
        }
        int extraBytesPerEntry = (classCount > 0xffff ? 2 : 0) + (nameCount > 0xffff ? 2 : 0) + (signatureBytes > 0xffff ? 2 : 0);
        if (extraBytesPerEntry == 0) {
            return false;
        }

        int[] flags = new int[FLAGS_LIMIT];
        short[] indexes = new short[1 << Short.SIZE];
        int count = 0;
        for (int id = 0; id < methods.length; id++) {
            int value = (id == 0 ? Encoders.INVALID_METHOD_MODIFIERS : methods[id].flags()) & 0xffff;
            if (indexes[value] == 0) {
                if (count == flags.length) {
                    return false;
                }
                flags[count++] = value;
                indexes[value] = (short) count;
            }
        }
        if ((long) extraBytesPerEntry * methods.length <= (long) count * Short.BYTES) {
            return false;
        }

        assert writer.getBytesWritten() == 0;
        for (int id = 0; id < methods.length; id++) {
            Member method = methods[id];
            int clazz = classes.getIndex(id == 0 ? Encoders.INVALID_CLASS : method.clazz());
            int name = names.getIndex(id == 0 ? Encoders.INVALID_METHOD_NAME : method.name());
            int value = (id == 0 ? Encoders.INVALID_METHOD_MODIFIERS : method.flags()) & 0xffff;
            writer.putS8(pack(clazz, name, signatureOffsets[id], indexes[value] - 1));
        }
        for (int i = 0; i < count; i++) {
            writer.putU2(flags[i]);
        }
        return true;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    static long pack(int clazz, int name, int offset, int flags) {
        assert clazz >= 0 && clazz < INDEX_LIMIT && name >= 0 && name < INDEX_LIMIT;
        assert offset >= 0 && offset < SIGNATURE_LIMIT && flags >= 0 && flags < FLAGS_LIMIT;
        return clazz | ((long) name << INDEX_BITS) | ((long) offset << SIGNATURE_SHIFT) | ((long) flags << FLAGS_SHIFT);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int classIndex(long entry) {
        return (int) entry & (INDEX_LIMIT - 1);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int nameIndex(long entry) {
        return (int) (entry >>> INDEX_BITS) & (INDEX_LIMIT - 1);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int signatureOffset(long entry) {
        return (int) (entry >>> SIGNATURE_SHIFT) & (SIGNATURE_LIMIT - 1);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static int flagsIndex(long entry) {
        return (int) (entry >>> FLAGS_SHIFT);
    }
}
