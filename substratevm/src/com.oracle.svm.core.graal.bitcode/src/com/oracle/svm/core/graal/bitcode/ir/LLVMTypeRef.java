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
package com.oracle.svm.core.graal.bitcode.ir;

import java.lang.foreign.MemorySegment;

/**
 * An LLVM type handle ({@code LLVMTypeRef} of the C API).
 * <p>
 * LLVM's IR has opaque pointers: every pointer type in an address space is the same {@code ptr}.
 * The generator was written against typed pointers, and still asks for the element type of a
 * pointer it created, for example to know the function type of a callee or the type a load reads.
 * A pointer type made by {@link BitcodeIRBuilder#pointerType} therefore remembers its element type
 * on the Java side ({@link #pointee}). Equality only compares the LLVM handle, so two pointer types
 * with different remembered element types are still the same LLVM type.
 */
public final class LLVMTypeRef {
    final MemorySegment ref;
    final LLVMTypeRef pointee;

    LLVMTypeRef(MemorySegment ref, LLVMTypeRef pointee) {
        this.ref = ref;
        this.pointee = pointee;
    }

    static LLVMTypeRef of(MemorySegment ref) {
        return ref.address() == 0 ? null : new LLVMTypeRef(ref, null);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof LLVMTypeRef other && ref.address() == other.ref.address();
    }

    @Override
    public int hashCode() {
        return Long.hashCode(ref.address());
    }

    @Override
    public String toString() {
        return BitcodeUtils.dumpTypes("", this);
    }
}
