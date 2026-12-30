/*
 * Copyright (c) 2014, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.c.enums;

import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.SignedWord;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.jdk.UninterruptibleUtils.CodeUtil;
import com.oracle.svm.guest.staging.util.PreallocatedExceptions;
import com.oracle.svm.shared.Uninterruptible;

public abstract class CEnumRuntimeData {
    private static final NullPointerException CACHED_NULL_EXCEPTION = PreallocatedExceptions.createNullPointerException(
                    "null enum object cannot be converted to C enum integer (typically for automatic conversions on return to C code)");

    /** Stores the sign- or zero-extended C values (depending on the signedness of the C enum). */
    private final long[] javaToC;
    private final int bytesInC;
    private final boolean isCEnumTypeUnsigned;

    /**
     * Construct the reverse lookup using the actual enum objects in the image VM. The verifier
     * has already excluded constants that must not take part in reverse lookup.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static CEnumRuntimeData create(long[] javaToC, int bytesInC, boolean unsigned, Enum<?>[] reverseValues) {
        if (reverseValues.length == 0) {
            return new CEnumNoLookup(javaToC, bytesInC, unsigned);
        }
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (Enum<?> value : reverseValues) {
            long cValue = javaToC[value.ordinal()];
            min = Math.min(min, cValue);
            max = Math.max(max, cValue);
        }
        /*
         * The mathematical difference fits in an unsigned long, even for the two signed extrema.
         * An array is more compact than a map even if most entries are null.
         */
        long spread = max - min;
        if (Long.compareUnsigned(spread, reverseValues.length * 5L) < 0 && spread < Integer.MAX_VALUE - 10) {
            Enum<?>[] lookup = new Enum<?>[(int) spread + 1];
            for (Enum<?> value : reverseValues) {
                int index = Math.toIntExact(javaToC[value.ordinal()] - min);
                assert lookup[index] == null;
                lookup[index] = value;
            }
            return new CEnumArrayLookup(javaToC, bytesInC, unsigned, min, lookup);
        }
        Map<Long, Enum<?>> lookup = new HashMap<>();
        for (Enum<?> value : reverseValues) {
            lookup.put(javaToC[value.ordinal()], value);
        }
        return new CEnumMapLookup(javaToC, bytesInC, unsigned, Map.copyOf(lookup));
    }

    protected CEnumRuntimeData(long[] javaToC, int bytesInC, boolean isCEnumTypeUnsigned) {
        this.javaToC = javaToC;
        this.bytesInC = bytesInC;
        this.isCEnumTypeUnsigned = isCEnumTypeUnsigned;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final boolean enumToBoolean(Enum<?> value) {
        return enumToLong(value) != 0L;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final byte enumToByte(Enum<?> value) {
        return (byte) enumToLong(value);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final short enumToShort(Enum<?> value) {
        return (short) enumToLong(value);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final char enumToChar(Enum<?> value) {
        return (char) CodeUtil.zeroExtend(enumToLong(value), bytesInC * Byte.SIZE);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final int enumToInt(Enum<?> value) {
        return (int) enumToLong(value);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final long enumToLong(Enum<?> value) {
        if (value == null) {
            throw CACHED_NULL_EXCEPTION;
        }
        return javaToC[value.ordinal()];
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final SignedWord enumToSignedWord(Enum<?> value) {
        long result = enumToLong(value);
        return Word.signed(result);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public final UnsignedWord enumToUnsignedWord(Enum<?> value) {
        long result = CodeUtil.zeroExtend(enumToLong(value), bytesInC * Byte.SIZE);
        return Word.unsigned(result);
    }

    /**
     * Reduce the C value to the bits that fit into the C enum type. Then, sign- or zero-extend that
     * value to 64-bit so that it can be compared to the data in the image heap.
     */
    public final Enum<?> longToEnum(long rawValue) {
        long lookupValue;
        if (isCEnumTypeUnsigned) {
            lookupValue = CodeUtil.zeroExtend(rawValue, bytesInC * Byte.SIZE);
        } else {
            lookupValue = CodeUtil.signExtend(rawValue, bytesInC * Byte.SIZE);
        }
        return lookupEnum(lookupValue);
    }

    protected abstract Enum<?> lookupEnum(long value);
}
