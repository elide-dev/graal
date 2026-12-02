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
 * An LLVM value handle ({@code LLVMValueRef} of the C API). A value the builder created with a
 * known pointer element type carries that typed view in {@link #type} (see {@link LLVMTypeRef});
 * {@link BitcodeIRBuilder#typeOf} returns it instead of LLVM's opaque {@code ptr}. Equality only
 * compares the LLVM handle.
 */
public final class LLVMValueRef {
    final MemorySegment ref;
    final LLVMTypeRef type;

    LLVMValueRef(MemorySegment ref, LLVMTypeRef type) {
        this.ref = ref;
        this.type = type;
    }

    static LLVMValueRef of(MemorySegment ref) {
        return ref.address() == 0 ? null : new LLVMValueRef(ref, null);
    }

    static LLVMValueRef of(MemorySegment ref, LLVMTypeRef type) {
        return ref.address() == 0 ? null : new LLVMValueRef(ref, type != null && type.pointee != null ? type : null);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof LLVMValueRef other && ref.address() == other.ref.address();
    }

    @Override
    public int hashCode() {
        return Long.hashCode(ref.address());
    }

    @Override
    public String toString() {
        return BitcodeUtils.dumpValues("", this);
    }
}
