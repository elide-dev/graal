/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.graal.copying;

import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Runtime targets of the foreign calls in {@code RawMemCopyForeignCalls}. The compiler plugins in
 * {@code MemoryCopyPluginsFeature} replace the native calls with the vectorized copy nodes. Keep
 * object bases and offsets separate until the compiler has inserted the reference barriers.
 */
public final class RawMemCopyRuntimeCalls {
    private RawMemCopyRuntimeCalls() {
    }

    private static native void copyRawMemory(boolean disjoint, Word source, Word target, Word length);

    private static native void copyRawObjects(boolean disjoint, Object source, long sourceOffset, Object target, long targetOffset, long length);

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void copyPrimitiveDisjoint(Word sourceAddress, Word destinationAddress, Word size) {
        copyRawMemory(true, sourceAddress, destinationAddress, size);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void copyPrimitiveConjoint(Word sourceAddress, Word destinationAddress, Word size) {
        copyRawMemory(false, sourceAddress, destinationAddress, size);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void copyReferencesDisjoint(Object fromArray, long fromOffset, Object toArray, long toOffset, long size) {
        copyRawObjects(true, fromArray, fromOffset, toArray, toOffset, size);
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void copyReferencesConjoint(Object fromArray, long fromOffset, Object toArray, long toOffset, long size) {
        copyRawObjects(false, fromArray, fromOffset, toArray, toOffset, size);
    }
}
