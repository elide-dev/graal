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

import com.oracle.svm.shared.Uninterruptible;

import jdk.graal.compiler.core.common.util.UnsafeArrayTypeWriter;

/**
 * A read-only pool of symbols (identifiers, type descriptors, ...) stored as UTF-8 bytes in a
 * region of an image-heap byte array, so that it can be read in uninterruptible code without
 * allocating: by JFR while it serializes stack traces, by heap dumps and by crash logs. A symbol
 * is identified by its index in the pool.
 *
 * The region starts with the number of symbols {@code n}, followed by {@code n + 1} offsets of the
 * symbols relative to the end of the offsets, followed by the bytes of all symbols. Symbol
 * {@code i} spans the bytes from offset {@code i} to offset {@code i + 1}. All values are 4-byte
 * integers in native byte order. The bytes are UTF-8 as {@code UninterruptibleUtils.String#toUTF8}
 * produces it, so that JFR symbols written from the pool are the same as the ones written from
 * {@link String}s.
 *
 * The array that holds a pool must not be compressed (see {@code -H:CompressHeapBlobs}).
 */
public final class SymbolPool {
    private SymbolPool() {
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static int count(Pointer pool) {
        return pool.readInt(0);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int offset(Pointer pool, int id) {
        return pool.readInt(Integer.BYTES * (1 + id));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer bytes(Pointer pool) {
        return pool.add(Integer.BYTES * (2 + count(pool)));
    }

    /** The address of the first byte of symbol {@code id}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer address(Pointer pool, int id) {
        assert id >= 0 && id < count(pool) : "symbol id out of bounds";
        return bytes(pool).add(offset(pool, id));
    }

    /** The length in bytes of symbol {@code id}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static int length(Pointer pool, int id) {
        assert id >= 0 && id < count(pool) : "symbol id out of bounds";
        return offset(pool, id + 1) - offset(pool, id);
    }

    /** Whether two symbols of the same pool have the same bytes. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static boolean equals(Pointer pool, int id1, int id2) {
        if (id1 == id2) {
            return true;
        }
        int length = length(pool, id1);
        if (length != length(pool, id2)) {
            return false;
        }
        Pointer a = address(pool, id1);
        Pointer b = address(pool, id2);
        for (int i = 0; i < length; i++) {
            if (a.readByte(i) != b.readByte(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Copies the bytes of symbol {@code id} to {@code dest}, which must have room for
     * {@link #length} bytes.
     *
     * @return the address after the last byte written
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static Pointer writeTo(Pointer pool, int id, Pointer dest) {
        int length = length(pool, id);
        Pointer src = address(pool, id);
        for (int i = 0; i < length; i++) {
            dest.writeByte(i, src.readByte(i));
        }
        return dest.add(length);
    }

    /** Creates a {@link String} from symbol {@code id}. Allocates. */
    public static String toString(Pointer pool, int id) {
        int length = length(pool, id);
        byte[] bytes = new byte[length];
        Pointer src = address(pool, id);
        for (int i = 0; i < length; i++) {
            bytes[i] = src.readByte(i);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** Collects symbols at image build time and assigns them ids in the order they are added. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static final class Builder {
        private final Map<String, Integer> ids = new HashMap<>();
        private final List<byte[]> symbols = new ArrayList<>();
        private int totalBytes;

        public int add(String symbol) {
            Integer id = ids.get(symbol);
            if (id == null) {
                id = symbols.size();
                ids.put(symbol, id);
                byte[] bytes = symbol.getBytes(StandardCharsets.UTF_8);
                symbols.add(bytes);
                totalBytes += bytes.length;
            }
            return id;
        }

        public int size() {
            return symbols.size();
        }

        /** The number of bytes {@link #write} writes. */
        public int byteSize() {
            return Integer.BYTES * (2 + symbols.size()) + totalBytes;
        }

        public void write(UnsafeArrayTypeWriter writer) {
            long start = writer.getBytesWritten();
            writer.putS4(symbols.size());
            int offset = 0;
            writer.putS4(offset);
            for (byte[] symbol : symbols) {
                offset += symbol.length;
                writer.putS4(offset);
            }
            for (byte[] symbol : symbols) {
                for (byte b : symbol) {
                    writer.putS1(b);
                }
            }
            assert writer.getBytesWritten() - start == byteSize();
        }
    }
}
