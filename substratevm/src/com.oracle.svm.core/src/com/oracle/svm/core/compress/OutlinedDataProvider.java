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

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;

import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/**
 * Operating-system part of {@link OutlinedData}: finds and maps the file of an outlined-data role.
 * Implementations are called from interruptible code and must not allocate Java objects.
 */
public interface OutlinedDataProvider {
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    static OutlinedDataProvider singleton() {
        return ImageSingletons.lookup(OutlinedDataProvider.class);
    }

    /**
     * Maps the file of the given role read-only.
     *
     * @param lengthOut receives the length of the role file in bytes
     * @param mappingStartOut receives the start of the mapping, for {@link #unmap}
     * @param mappingLengthOut receives the length of the mapping, for {@link #unmap}
     * @return the address of the first byte of the role file, or null if it cannot be mapped
     */
    Pointer map(int role, WordPointer lengthOut, WordPointer mappingStartOut, WordPointer mappingLengthOut);

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    default boolean verifyFrame(Pointer frame, int length, byte[] digests, int chunk) {
        throw VMError.shouldNotReachHere("Provider does not support sidecars");
    }

    void unmap(Pointer mappingStart, UnsignedWord mappingLength);
}
