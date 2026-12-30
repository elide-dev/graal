/*
 * Copyright (c) 2020, 2020, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.heap;

import com.oracle.svm.guest.staging.config.SubstrateGuestTarget;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Allocation and sizing of a continuation's word-aligned frame buffer. The compiler supplies
 * the two hybrid object operations through invocation plugins in {@code ContinuationsFeature}.
 */
public final class StoredContinuationAllocation {
    private StoredContinuationAllocation() {
    }

    public static StoredContinuation allocate(int framesSize) {
        // Using Word[] to ensure that words are properly aligned.
        int wordSize = SubstrateGuestTarget.getWordSize();
        int nwords = Integer.divideUnsigned(framesSize, wordSize);
        assert nwords * wordSize == framesSize;
        /*
         * There is no need to zero the array part (i.e., the stack data) of the StoredContinuation,
         * because the GC won't visit it if StoredContinuation.ip is null.
         */
        StoredContinuation s = allocateWords(nwords);
        assert getFramesSizeInBytes(s) == framesSize;
        return s;
    }

    private static native StoredContinuation allocateWords(int wordCount);

    private static native int arrayLength(StoredContinuation continuation);

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static int getFramesSizeInBytes(StoredContinuation continuation) {
        return arrayLength(continuation) * SubstrateGuestTarget.getWordSize();
    }
}
