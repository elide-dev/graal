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
package com.oracle.svm.core.compress;

import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.shared.Uninterruptible;

/**
 * XXH64 (https://github.com/Cyan4973/xxHash, version 0.8 algorithm) over little-endian data, used
 * to verify outlined blobs. The {@code byte[]} variant is used by the image builder, the
 * {@link Pointer} variant at run time; both must produce identical results.
 */
public final class XXH64 {
    private static final long PRIME1 = 0x9E3779B185EBCA87L;
    private static final long PRIME2 = 0xC2B2AE3D27D4EB4FL;
    private static final long PRIME3 = 0x165667B19E3779F9L;
    private static final long PRIME4 = 0x85EBCA77C2B2AE63L;
    private static final long PRIME5 = 0x27D4EB2F165667C5L;

    private XXH64() {
    }

    /** Hashes {@code length} bytes at {@code data}; the memory must be readable little-endian. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static long hash(Pointer data, long length, long seed) {
        long position = 0;
        long h;
        if (length >= 32) {
            long v1 = seed + PRIME1 + PRIME2;
            long v2 = seed + PRIME2;
            long v3 = seed;
            long v4 = seed - PRIME1;
            long limit = length - 32;
            do {
                v1 = round(v1, data.readLong(Word.unsigned(position)));
                v2 = round(v2, data.readLong(Word.unsigned(position + 8)));
                v3 = round(v3, data.readLong(Word.unsigned(position + 16)));
                v4 = round(v4, data.readLong(Word.unsigned(position + 24)));
                position += 32;
            } while (position <= limit);
            h = mergeAccumulators(v1, v2, v3, v4);
        } else {
            h = seed + PRIME5;
        }
        h += length;
        while (position + 8 <= length) {
            h = mix8(h, data.readLong(Word.unsigned(position)));
            position += 8;
        }
        if (position + 4 <= length) {
            h = mix4(h, data.readInt(Word.unsigned(position)));
            position += 4;
        }
        while (position < length) {
            h = mix1(h, data.readByte(Word.unsigned(position)));
            position++;
        }
        return avalanche(h);
    }

    /** Like {@link Long#rotateLeft}, which is not annotated as uninterruptible. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long rotateLeft(long value, int distance) {
        return (value << distance) | (value >>> -distance);
    }

    /** Hashes {@code length} bytes of {@code data} starting at {@code offset}. */
    public static long hash(byte[] data, int offset, int length, long seed) {
        int position = offset;
        int end = offset + length;
        long h;
        if (length >= 32) {
            long v1 = seed + PRIME1 + PRIME2;
            long v2 = seed + PRIME2;
            long v3 = seed;
            long v4 = seed - PRIME1;
            int limit = end - 32;
            do {
                v1 = round(v1, readLong(data, position));
                v2 = round(v2, readLong(data, position + 8));
                v3 = round(v3, readLong(data, position + 16));
                v4 = round(v4, readLong(data, position + 24));
                position += 32;
            } while (position <= limit);
            h = mergeAccumulators(v1, v2, v3, v4);
        } else {
            h = seed + PRIME5;
        }
        h += length;
        while (position + 8 <= end) {
            h = mix8(h, readLong(data, position));
            position += 8;
        }
        if (position + 4 <= end) {
            h = mix4(h, readInt(data, position));
            position += 4;
        }
        while (position < end) {
            h = mix1(h, data[position]);
            position++;
        }
        return avalanche(h);
    }

    private static long readLong(byte[] data, int position) {
        return (readInt(data, position) & 0xFFFFFFFFL) | ((long) readInt(data, position + 4) << 32);
    }

    private static int readInt(byte[] data, int position) {
        return (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8 | (data[position + 2] & 0xFF) << 16 | (data[position + 3] & 0xFF) << 24;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long round(long acc, long input) {
        return rotateLeft(acc + input * PRIME2, 31) * PRIME1;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long mergeRound(long acc, long value) {
        return (acc ^ round(0, value)) * PRIME1 + PRIME4;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long mergeAccumulators(long v1, long v2, long v3, long v4) {
        long h = rotateLeft(v1, 1) + rotateLeft(v2, 7) + rotateLeft(v3, 12) + rotateLeft(v4, 18);
        h = mergeRound(h, v1);
        h = mergeRound(h, v2);
        h = mergeRound(h, v3);
        return mergeRound(h, v4);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long mix8(long h, long input) {
        return rotateLeft(h ^ round(0, input), 27) * PRIME1 + PRIME4;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long mix4(long h, int input) {
        return rotateLeft(h ^ (input & 0xFFFFFFFFL) * PRIME1, 23) * PRIME2 + PRIME3;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long mix1(long h, byte input) {
        return rotateLeft(h ^ (input & 0xFFL) * PRIME5, 11) * PRIME1;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static long avalanche(long hash) {
        long h = hash;
        h ^= h >>> 33;
        h *= PRIME2;
        h ^= h >>> 29;
        h *= PRIME3;
        h ^= h >>> 32;
        return h;
    }
}
