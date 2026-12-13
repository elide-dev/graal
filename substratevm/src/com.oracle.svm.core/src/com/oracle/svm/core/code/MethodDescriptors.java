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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;

import com.oracle.svm.core.util.ByteArrayReader;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;

/**
 * Method descriptors (such as {@code (Ljava/lang/String;I)V}) of the methods in the method tables
 * of image code. They are only stored when {@link CodeInfoEncoder#shouldEncodeMethodSignatureAndModifiers()
 * JFR is included}, which needs them for its stack traces.
 *
 * A descriptor is not stored as a {@link String}, but as a record of the ids of its parameter and
 * return types in the {@link SymbolPool} of the method table: the number of parameters, the return
 * type and the parameter types, each as an unsigned LEB128 value. Each distinct record is stored
 * once. The type descriptors in the pool are shared by all methods, so a record takes a few bytes
 * where a {@link String} took about 40 bytes plus the descriptor itself.
 *
 * JFR renders the descriptor into a buffer without allocating ({@link #getDescriptorLength} and
 * {@link #writeDescriptor}); everything else uses {@link #getDescriptor}, which allocates.
 */
public final class MethodDescriptors {
    private MethodDescriptors() {
    }

    /**
     * Returns the length in UTF-8 bytes of the descriptor of the method with the given id, or -1 if
     * no descriptors are stored.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static int getDescriptorLength(int methodId) {
        if (!CodeInfoEncoder.shouldEncodeMethodSignatureAndModifiers() || methodId <= 0) {
            return -1;
        }
        CodeInfo info = CodeInfoDecoder.findMethodTableCodeInfo(methodId);
        Pointer pool = CodeInfoDecoder.getMethodSymbolPool(info);
        Pointer p = CodeInfoDecoder.getMethodSignatureRecord(info, methodId);

        long value = readUnsigned(p);
        p = p.add(unsignedSize(value));
        int parameterCount = (int) value;
        int length = 2; // '(' and ')'
        for (int i = 0; i <= parameterCount; i++) {
            value = readUnsigned(p);
            p = p.add(unsignedSize(value));
            length += SymbolPool.length(pool, (int) value);
        }
        return length;
    }

    /**
     * Writes the UTF-8 bytes of the descriptor of the method with the given id to {@code dest},
     * which must have room for {@link #getDescriptorLength} bytes.
     *
     * @return the address after the last byte written
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer writeDescriptor(int methodId, Pointer dest) {
        assert getDescriptorLength(methodId) >= 0;
        CodeInfo info = CodeInfoDecoder.findMethodTableCodeInfo(methodId);
        Pointer pool = CodeInfoDecoder.getMethodSymbolPool(info);
        Pointer p = CodeInfoDecoder.getMethodSignatureRecord(info, methodId);

        long value = readUnsigned(p);
        p = p.add(unsignedSize(value));
        int parameterCount = (int) value;
        value = readUnsigned(p);
        p = p.add(unsignedSize(value));
        int returnType = (int) value;

        Pointer pos = dest;
        pos.writeByte(0, (byte) '(');
        pos = pos.add(1);
        for (int i = 0; i < parameterCount; i++) {
            value = readUnsigned(p);
            p = p.add(unsignedSize(value));
            pos = SymbolPool.writeTo(pool, (int) value, pos);
        }
        pos.writeByte(0, (byte) ')');
        pos = pos.add(1);
        return SymbolPool.writeTo(pool, returnType, pos);
    }

    /**
     * Returns the descriptor of the method with the given id, or null if no descriptors are stored.
     * Allocates.
     */
    public static String getDescriptor(int methodId) {
        int length = getDescriptorLength(methodId);
        if (length < 0) {
            return null;
        }
        CodeInfo info = CodeInfoDecoder.findMethodTableCodeInfo(methodId);
        Pointer pool = CodeInfoDecoder.getMethodSymbolPool(info);
        Pointer p = CodeInfoDecoder.getMethodSignatureRecord(info, methodId);
        /* The method table is in the image heap, so the addresses stay valid. */
        byte[] bytes = new byte[length];
        int pos = 0;
        long value = readUnsigned(p);
        p = p.add(unsignedSize(value));
        int parameterCount = (int) value;
        value = readUnsigned(p);
        p = p.add(unsignedSize(value));
        int returnType = (int) value;
        bytes[pos++] = '(';
        for (int i = 0; i < parameterCount; i++) {
            value = readUnsigned(p);
            p = p.add(unsignedSize(value));
            pos = copy(pool, (int) value, bytes, pos);
        }
        bytes[pos++] = ')';
        pos = copy(pool, returnType, bytes, pos);
        VMError.guarantee(pos == length);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static int copy(Pointer pool, int id, byte[] dest, int destPos) {
        int length = SymbolPool.length(pool, id);
        Pointer src = SymbolPool.address(pool, id);
        for (int i = 0; i < length; i++) {
            dest[destPos + i] = src.readByte(i);
        }
        return destPos + length;
    }

    /**
     * Reads an unsigned LEB128 value of at most 5 bytes. The number of bytes it was stored in is
     * {@link #unsignedSize}.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long readUnsigned(Pointer p) {
        long result = 0;
        int shift = 0;
        int i = 0;
        int b;
        do {
            b = p.readByte(i++) & 0xff;
            result |= ((long) (b & 0x7f)) << shift;
            shift += 7;
        } while ((b & 0x80) != 0);
        return result;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int unsignedSize(long value) {
        int size = 1;
        long v = value >>> 7;
        while (v != 0) {
            size++;
            v >>>= 7;
        }
        return size;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static void writeUnsigned(UnsafeArrayTypeWriter writer, long value) {
        assert value >= 0;
        long v = value;
        do {
            int b = (int) (v & 0x7f);
            v >>>= 7;
            writer.putU1(v != 0 ? (b | 0x80) : b);
        } while (v != 0);
    }

    /**
     * Encodes method descriptors at image build time: returns the records followed by the
     * {@link SymbolPool} of their types, and stores the offset of the record of
     * {@code descriptors[i]} into {@code offsets[i]} (0 for null) and the length of the records
     * into {@code offsets[descriptors.length]}.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    static byte[] encode(String[] descriptors, int[] offsets) {
        assert offsets.length == descriptors.length + 1;
        UnsafeArrayTypeWriter records = UnsafeArrayTypeWriter.create(ByteArrayReader.supportsUnalignedMemoryAccess());
        Builder builder = new Builder(records);
        for (int i = 0; i < descriptors.length; i++) {
            offsets[i] = builder.add(descriptors[i]);
        }
        offsets[descriptors.length] = Math.toIntExact(records.getBytesWritten());
        builder.getPool().write(records);
        return records.toArray();
    }

    /**
     * Encodes the descriptors of the methods of a method table at image build time: the records
     * into one stream and the type descriptors into a {@link SymbolPool}.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    static final class Builder {
        private final SymbolPool.Builder pool = new SymbolPool.Builder();
        private final Map<String, Integer> recordOffsets = new HashMap<>();
        private final UnsafeArrayTypeWriter records;

        Builder(UnsafeArrayTypeWriter records) {
            this.records = records;
        }

        /**
         * Returns the offset of the record of {@code descriptor} in the record stream, adding it if
         * it is new.
         */
        int add(String descriptor) {
            if (descriptor == null) {
                return 0;
            }
            Integer offset = recordOffsets.get(descriptor);
            if (offset == null) {
                List<String> types = splitDescriptor(descriptor);
                offset = Math.toIntExact(records.getBytesWritten());
                recordOffsets.put(descriptor, offset);
                writeUnsigned(records, types.size() - 1);
                writeUnsigned(records, pool.add(types.getLast()));
                for (int i = 0; i < types.size() - 1; i++) {
                    writeUnsigned(records, pool.add(types.get(i)));
                }
            }
            return offset;
        }

        SymbolPool.Builder getPool() {
            return pool;
        }

        /** Splits a method descriptor into its parameter types followed by its return type. */
        static List<String> splitDescriptor(String descriptor) {
            VMError.guarantee(descriptor.charAt(0) == '(', "Not a method descriptor: %s", descriptor);
            List<String> types = new ArrayList<>();
            int i = 1;
            boolean inParameters = true;
            while (i < descriptor.length()) {
                char c = descriptor.charAt(i);
                if (c == ')') {
                    VMError.guarantee(inParameters, "Not a method descriptor: %s", descriptor);
                    inParameters = false;
                    i++;
                    continue;
                }
                int start = i;
                while (descriptor.charAt(i) == '[') {
                    i++;
                }
                if (descriptor.charAt(i) == 'L') {
                    i = descriptor.indexOf(';', i);
                    VMError.guarantee(i > 0, "Not a method descriptor: %s", descriptor);
                }
                i++;
                types.add(descriptor.substring(start, i));
            }
            VMError.guarantee(!inParameters && !types.isEmpty(), "Not a method descriptor: %s", descriptor);
            /* The return type must be the last type, after the closing parenthesis. */
            assert descriptor.endsWith(types.getLast()) && descriptor.lastIndexOf(')') == descriptor.length() - types.getLast().length() - 1 : descriptor;
            return types;
        }
    }
}
