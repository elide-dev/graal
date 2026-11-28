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
package com.oracle.svm.truffle.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.polyglot.Context;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorSpecies;

/**
 * Vector API loads and stores on memory segments from runtime-compiled Truffle code, with shared
 * arena support. The image builder parses the runtime-compiled variants of the @Scoped Vector API
 * accessors of {@code ScopedMemoryAccess}, whose rethrow of a caught exception is guarded by a
 * deoptimizing null check there (elide-dev/graal#261: the image build failed with "No merge
 * predecessor found"). The copies must also be correct in compiled code. As in GraalWasm's v128
 * accesses (GR-81884), the segments are views of native memory without a shared session: shared
 * sessions are not supported in runtime-compiled code (elide-dev/graal#240).
 */
@NativeImageBuildArgs({
                "--macro:truffle",
                "--add-modules=jdk.incubator.vector",
                "-H:MaxRuntimeCompileMethods=3000",
                "-H:+UnlockExperimentalVMOptions",
                "-H:+VectorAPISupport",
                "-H:+SharedArenaSupport",
                // Compiling in isolates aborts when installing typed entries (elide-dev/graal#194).
                "-H:-SupportCompileInIsolates",
                "-H:-UnlockExperimentalVMOptions",
})
public class SharedArenaVectorRuntimeCompilationTest {

    private static final VectorSpecies<Byte> SPECIES = ByteVector.SPECIES_128;

    static volatile boolean lastExecutionCompiled;

    /** Copies 16 bytes from {@code args[0]} at {@code args[1]} to {@code args[2]}. */
    static final class CopyRoot extends RootNode {
        CopyRoot() {
            super(null);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            Object[] args = frame.getArguments();
            MemorySegment from = (MemorySegment) args[0];
            long offset = (long) args[1];
            MemorySegment to = (MemorySegment) args[2];
            ByteVector v = ByteVector.fromMemorySegment(SPECIES, from, offset, ByteOrder.LITTLE_ENDIAN);
            v.intoMemorySegment(to, offset, ByteOrder.LITTLE_ENDIAN);
            lastExecutionCompiled = CompilerDirectives.inCompiledCode();
            return null;
        }

        @Override
        public String getName() {
            return "vector-segment-copy";
        }
    }

    private Context context;

    @Before
    public void setUp() {
        Assume.assumeTrue("Needs runtime compilation in a native image", ImageInfo.inImageRuntimeCode());
        context = Context.newBuilder().allowExperimentalOptions(true) //
                        .option("engine.CompileImmediately", "true") //
                        .option("engine.BackgroundCompilation", "false") //
                        .option("engine.MultiTier", "false") //
                        .option("engine.CompilationFailureAction", "Throw") //
                        .build();
        context.enter();
    }

    @After
    public void tearDown() {
        if (context != null) {
            context.leave();
            context.close();
        }
    }

    /** A non-owning view of all native memory, as GraalWasm uses for its linear memory. */
    @SuppressWarnings("restricted")
    private static MemorySegment nativeView() {
        return MemorySegment.NULL.reinterpret(Long.MAX_VALUE);
    }

    @Test
    public void testCopyNativeView() {
        CallTarget target = new CopyRoot().getCallTarget();
        boolean compiled = false;
        MemorySegment all = nativeView();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = arena.allocate(256);
            MemorySegment to = arena.allocate(256);
            for (int i = 0; i < 256; i++) {
                from.set(ValueLayout.JAVA_BYTE, i, (byte) (i * 7 + 3));
            }
            long delta = to.address() - from.address();
            for (long offset = 0; offset <= 240; offset += 16) {
                // Copies within the view: from + offset to from + delta + offset.
                target.call(all, from.address() + offset, all.asSlice(delta));
                compiled |= lastExecutionCompiled;
            }
            for (int i = 0; i < 256; i++) {
                assertEquals("byte " + i, (byte) (i * 7 + 3), to.get(ValueLayout.JAVA_BYTE, i));
            }
        }
        assertTrue("never ran compiled", compiled);
    }

    @Test
    public void testClosedConfinedArena() {
        CallTarget target = new CopyRoot().getCallTarget();
        MemorySegment from;
        MemorySegment to;
        try (Arena arena = Arena.ofConfined()) {
            from = arena.allocate(64);
            to = arena.allocate(64);
            target.call(from, 0L, to);
            target.call(from, 16L, to);
        }
        try {
            target.call(from, 0L, to);
            throw new AssertionError("access to a closed arena must fail");
        } catch (IllegalStateException expected) {
            // the arena was closed
        }
    }
}
