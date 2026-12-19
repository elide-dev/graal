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
package com.oracle.svm.core.graal.llvm.util;

import jdk.graal.compiler.util.Digest;

/**
 * The JVMCI call site stores an int, LLVM stack maps store a long. Number sites locally in
 * emission order and put a stable method identifier in the upper word in the bitcode. Keep
 * bit 63 clear for LLVM command-line tools that accept signed decimal IDs. The batch planner
 * separates symbols whose high words collide, so correctness does not depend on hash uniqueness.
 */
public final class LLVMPatchpoints {
    private final long base;
    private int next;

    public LLVMPatchpoints(String symbol) {
        base = baseFor(symbol);
    }

    public static long baseFor(String symbol) {
        return Digest.digestAsUUID(symbol).getMostSignificantBits() & 0x7fff_ffff_0000_0000L;
    }

    public int next() {
        int id = next;
        next = Math.incrementExact(next);
        return id;
    }

    public long encodedId(long localId) {
        return base + localId;
    }
}
