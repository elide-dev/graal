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

package probe.myna;

import static fixture.DynCall.Scalar.F32;
import static fixture.DynCall.Scalar.F64;
import static fixture.DynCall.Scalar.I8;
import static fixture.DynCall.Scalar.I16;
import static fixture.DynCall.Scalar.I32;
import static fixture.DynCall.Scalar.I64;
import static fixture.DynCall.Scalar.POINTER;
import static fixture.DynCall.Scalar.U8;
import static fixture.DynCall.Scalar.U16;
import static fixture.DynCall.Scalar.U32;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;

import fixture.DynCall.Plan;
import fixture.DynCall.Scalar;

/** Use the generated Java encoder to load a library and call symbols resolved at run time. */
public final class MynaLoaderTest {
    private static Plan plan(boolean leaf, Scalar result, Scalar... parameters) {
        byte[] signature = Plan.encode(result, parameters);
        return leaf ? Plan.boundedLeaf(signature) : Plan.decode(signature);
    }

    private static long call(Plan plan, long target, long... arguments) {
        return plan.call(target, arguments, new long[plan.scratchWords()]);
    }

    private static void check(long actual, long expected) {
        if (actual != expected) {
            throw new AssertionError("Expected " + expected + " but got " + actual);
        }
    }

    /*
     * The loader may block, run constructors or call back into the VM. All loader operations
     * therefore use normal transitions. The arena owns the loader symbols and C strings.
     */
    private static final class Library implements AutoCloseable {
        private final Arena arena;
        private final long handle;
        private final long lookup;
        private final long close;
        private final Plan find = plan(false, POINTER, POINTER, POINTER);

        Library(Arena arena, Path libc, String path) {
            this.arena = arena;
            SymbolLookup loader = SymbolLookup.libraryLookup(libc, arena);
            long open = loader.find("dlopen").orElseThrow().address();
            lookup = loader.find("dlsym").orElseThrow().address();
            close = loader.find("dlclose").orElseThrow().address();
            int rtldNow = 2; // Linux RTLD_NOW
            handle = call(plan(false, POINTER, POINTER, I32), open, arena.allocateFrom(path).address(), rtldNow);
            if (handle == 0) {
                throw new UnsatisfiedLinkError(path);
            }
        }

        long lookup(String name) {
            return call(find, lookup, handle, arena.allocateFrom(name).address());
        }

        long require(String name) {
            long address = lookup(name);
            if (address == 0) {
                throw new UnsatisfiedLinkError(name);
            }
            return address;
        }

        @Override
        public void close() {
            check(call(plan(false, I32, POINTER), close, handle), 0);
        }
    }

    private static void checkCalls(Library library, boolean leaf) {
        Plan word = plan(leaf, I64, I64);
        check(call(word, library.require("dc_inc"), 41), 42);
        check(call(word, library.require("dc_dec"), 43), 42);

        Plan mixed = plan(leaf, F64, I8, U8, I16, U16, I32, U32, F64, F32);
        long[] arguments = {255, 255, 65534, 65535, 4294967293L, 4294967295L, Double.doubleToRawLongBits(1.25), Float.floatToRawIntBits(2.5f)};
        check(call(mixed, library.require("dc_mixed"), arguments), Double.doubleToRawLongBits(3.75));

        // Each target independently reports the incoming errno and sets a different outgoing one.
        try (Arena arena = Arena.ofConfined()) {
            var error = arena.allocate(ValueLayout.JAVA_INT);
            long swap = library.require("dc_swap_errno");
            error.set(ValueLayout.JAVA_INT, 0, 19);
            check(word.callCaptured(swap, error.address(), true, new long[]{23}, new long[word.scratchWords()]), 19);
            check(error.get(ValueLayout.JAVA_INT, 0), 23);
            check(word.callWordsCaptured(swap, error.address(), true, 27), 23);
            check(error.get(ValueLayout.JAVA_INT, 0), 27);
            check(mixed.callCaptured(library.require("dc_mixed_errno"), error.address(), true, arguments, new long[mixed.scratchWords()]), Double.doubleToRawLongBits(30.75));
            check(error.get(ValueLayout.JAVA_INT, 0), 0x10203);
            word.callWordsCaptured(swap, error.address(), false, 42);
            check(error.get(ValueLayout.JAVA_INT, 0), 42);
        }
    }

    private static void checkForeignCallback() throws Exception {
        var descriptor = FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG);
        var target = MethodHandles.lookup().findStatic(Long.class, "reverseBytes", descriptor.toMethodType());
        try (Arena arena = Arena.ofShared()) {
            var callback = Linker.nativeLinker().upcallStub(target, descriptor, arena);
            // Re-entering Java requires a transitioning Myna call. Keep the stub alive until it returns.
            Plan word = plan(false, I64, I64);
            FutureTask<Long> worker = new FutureTask<>(() -> word.callWords(callback.address(), 0x0102030405060708L));
            new Thread(worker).start();
            check(worker.get(), 0x0807060504030201L);
        }
    }

    public static void main(String[] args) throws Exception {
        // The generated JavaArgs allow ErrnoCache to initialize during the build only.
        ModuleLayer.boot().findModule("org.graalvm.nativeimage.guest.staging").ifPresent(module -> {
            if (module.isExported("com.oracle.svm.guest.staging.core.threadlocal", MynaLoaderTest.class.getModule())) {
                throw new AssertionError("Build-time thread-local access leaked into the application");
            }
        });
        try (Arena arena = Arena.ofConfined(); Library library = new Library(arena, Path.of(args[0]), args[1])) {
            check(library.lookup("dc_missing"), 0);
            checkCalls(library, false);
            // Only the small bounded functions in the fixture use leaf calls.
            checkCalls(library, true);
            Plan stack = plan(false, I64, I64, I64, I64, I64, I64, I64, I64, I64, I8, U8, I16, I32);
            check(call(stack, library.require("dc_packed"), 1, 2, 3, 4, 5, 6, 7, 8, 255, 255, 65534, 4294967293L), 285);
            Plan variadic = Plan.decode(Plan.encodeVariadic(F64, 1, F64, I64, F64, I32));
            check(call(variadic, library.require("dc_variadic"), Double.doubleToRawLongBits(1.25), 16, Double.doubleToRawLongBits(2.75), 22), Double.doubleToRawLongBits(42));
        }
        checkForeignCallback();
        System.out.println("Myna loader, dynamic signatures, errno and FFM callback checks passed");
    }
}
