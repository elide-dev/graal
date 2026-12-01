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
package com.oracle.svm.core.graal.bitcode;

import java.nio.file.Files;
import java.nio.file.Path;

import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.image.LLVMToolchain;

/**
 * Loads elide-toolchain's libLLVM-C into the image builder. The Myna-generated binding
 * ({@code dev.elide.toolchain.llvm.LLVMFFM}) resolves its symbols through the class loader's
 * library lookup, so the library is loaded from this module, which also contains the binding.
 */
final class LLVMLibrary {
    private static final String LIBRARY_NAME = System.mapLibraryName("LLVM-C");

    private static volatile Path loaded;

    private LLVMLibrary() {
    }

    @SuppressWarnings("restricted")
    static synchronized Path load() {
        if (loaded == null) {
            Path library = locate();
            if (!Files.isRegularFile(library)) {
                throw UserError.abort("The bitcode backend needs %s, the LLVM C API library of elide-toolchain, which was not found at %s. Set its path with -H:%s=<path>.",
                                LIBRARY_NAME, library, BitcodeOptions.BitcodeLLVMLibrary.getName());
            }
            System.load(library.toAbsolutePath().toString());
            loaded = library;
        }
        return loaded;
    }

    private static Path locate() {
        String configured = BitcodeOptions.BitcodeLLVMLibrary.getValue();
        if (!configured.isEmpty()) {
            return Path.of(configured);
        }
        return LLVMToolchain.getLLVMBinDir().resolveSibling("lib").resolve(LIBRARY_NAME);
    }
}
