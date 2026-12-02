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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

import jdk.graal.compiler.debug.GraalError;

/**
 * Calls into libLLVM-C through the Myna-generated FFM binding ({@code dev.elide.toolchain.llvm.LLVMFFM}).
 * <p>
 * The binding's methods declare {@code throws Throwable} because they end in
 * {@code MethodHandle.invokeExact}. A downcall cannot throw a checked exception, so these helpers
 * rethrow what can occur ({@link Error}s and {@link RuntimeException}s) unchanged and keep the
 * checked exception out of the IR builder.
 */
final class LLVMCall {
    @FunctionalInterface
    interface SegmentCall {
        MemorySegment call() throws Throwable;
    }

    @FunctionalInterface
    interface IntCall {
        int call() throws Throwable;
    }

    @FunctionalInterface
    interface LongCall {
        long call() throws Throwable;
    }

    @FunctionalInterface
    interface VoidCall {
        void call() throws Throwable;
    }

    /** The empty instruction name, which lets LLVM number values itself. */
    static final MemorySegment NO_NAME = Arena.global().allocateFrom("");

    private LLVMCall() {
    }

    static MemorySegment seg(SegmentCall call) {
        try {
            return call.call();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    static int i32(IntCall call) {
        try {
            return call.call();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    static long i64(LongCall call) {
        try {
            return call.call();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    static void run(VoidCall call) {
        try {
            call.call();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException e) {
            throw e;
        }
        if (t instanceof Error e) {
            throw e;
        }
        throw new GraalError(t);
    }

    /** A NUL-terminated copy of {@code s}, freed by the GC once unreachable. */
    static MemorySegment cString(String s) {
        return Arena.ofAuto().allocateFrom(s);
    }

    /** The UTF-8 bytes of {@code s} without a terminator, for C APIs that take an explicit length. */
    static MemorySegment bytes(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        MemorySegment seg = Arena.ofAuto().allocate(Math.max(1, b.length));
        MemorySegment.copy(b, 0, seg, ValueLayout.JAVA_BYTE, 0, b.length);
        return seg;
    }

    static long byteLength(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    static MemorySegment values(LLVMValueRef[] values) {
        if (values.length == 0) {
            return MemorySegment.NULL;
        }
        MemorySegment array = Arena.ofAuto().allocate(ValueLayout.ADDRESS, values.length);
        for (int i = 0; i < values.length; i++) {
            array.setAtIndex(ValueLayout.ADDRESS, i, values[i].ref);
        }
        return array;
    }

    static MemorySegment types(LLVMTypeRef[] types) {
        if (types.length == 0) {
            return MemorySegment.NULL;
        }
        MemorySegment array = Arena.ofAuto().allocate(ValueLayout.ADDRESS, types.length);
        for (int i = 0; i < types.length; i++) {
            array.setAtIndex(ValueLayout.ADDRESS, i, types[i].ref);
        }
        return array;
    }

    static MemorySegment blocks(LLVMBasicBlockRef[] blocks) {
        if (blocks.length == 0) {
            return MemorySegment.NULL;
        }
        MemorySegment array = Arena.ofAuto().allocate(ValueLayout.ADDRESS, blocks.length);
        for (int i = 0; i < blocks.length; i++) {
            array.setAtIndex(ValueLayout.ADDRESS, i, blocks[i].ref);
        }
        return array;
    }

    /** Reads an LLVM-allocated message and frees it with {@code LLVMDisposeMessage}. */
    @SuppressWarnings("restricted")
    static String message(MemorySegment message) {
        if (message.address() == 0) {
            return null;
        }
        try {
            return message.reinterpret(Long.MAX_VALUE).getString(0);
        } finally {
            run(() -> dev.elide.toolchain.llvm.LLVMFFM.disposeMessage(message));
        }
    }
}
