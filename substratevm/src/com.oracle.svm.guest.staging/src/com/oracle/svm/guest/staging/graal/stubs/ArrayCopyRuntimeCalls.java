/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.graal.stubs;

import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.snippets.SubstrateForeignCallTarget;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Primitive array copy targets selected by {@code SubstrateArrayCopyLookup}. The compiler plugins
 * in {@code ArrayCopyForeignCallsFeature} own the JVMCI kinds, CPU feature check and assembler
 * region markers. Each call passes the JVM primitive type descriptor and copy direction as
 * constants. The feature check must be the direct condition of a branch.
 */
public final class ArrayCopyRuntimeCalls {
    private ArrayCopyRuntimeCalls() {
    }

    private static native boolean isAVXSupported();

    private static native void copyRawMemory(char elementType, boolean disjoint, Word source, Word destination, Word length, boolean useAVX);

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void booleanDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('Z', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('Z', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void booleanConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('Z', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('Z', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void byteDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('B', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('B', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void byteConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('B', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('B', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void shortDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('S', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('S', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void shortConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('S', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('S', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void charDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('C', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('C', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void charConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('C', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('C', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void intDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('I', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('I', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void intConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('I', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('I', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void floatDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('F', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('F', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void floatConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('F', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('F', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void longDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('J', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('J', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void longConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('J', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('J', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void doubleDisjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('D', true, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('D', true, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }

    @SubstrateForeignCallTarget(stubCallingConvention = false, fullyUninterruptible = true)
    @Uninterruptible(reason = "Raw memory reads and writes.")
    private static void doubleConjointArraycopy(Word sourceArrayAddress, Word destinationArrayAddress, Word length) {
        if (isAVXSupported()) {
            copyRawMemory('D', false, sourceArrayAddress, destinationArrayAddress, length, true);
        } else {
            copyRawMemory('D', false, sourceArrayAddress, destinationArrayAddress, length, false);
        }
    }
}
