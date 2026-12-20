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
package com.oracle.svm.core.graal.llvm;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import jdk.graal.compiler.debug.DebugContext;

/**
 * Turns the bitcode of a batch of methods into an object file for {@link LLVMNativeImageCodeCache}:
 * links the methods' bitcode files into one module, optimizes it (statepoint insertion included)
 * and compiles it. Paths are relative to {@code basePath}; {@code nameFormat} turns a path into a
 * readable name for error messages.
 * <p>
 * The default methods run LLVM's command-line tools ({@code llvm-link}, {@code opt}, {@code llc}).
 * A backend that has LLVM in-process can do the same work through LLVM's API, and can override
 * {@link #compileBatch} to keep the batch in memory between the steps.
 */
public interface LLVMBatchCompiler {
    LLVMBatchCompiler EXTERNAL_TOOLS = new LLVMBatchCompiler() {
    };

    /** Only compilers that can identify every code generation input may cache objects. */
    default LLVMObjectCache objectCache() {
        return null;
    }

    default void link(DebugContext debug, String outputPath, List<String> inputPaths, Path basePath, Function<String, String> nameFormat) {
        LLVMToolchainUtils.llvmLink(debug, outputPath, inputPaths, basePath, nameFormat);
    }

    default void optimize(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> nameFormat) {
        LLVMToolchainUtils.llvmOptimize(debug, outputPath, inputPath, basePath, nameFormat);
    }

    default void compile(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> nameFormat) {
        LLVMToolchainUtils.llvmCompile(debug, outputPath, inputPath, basePath, nameFormat);
    }

    /**
     * Turns one batch into the object file {@code objectPath}. A batch of a single method is not
     * linked: its only input is {@code linkedPath}. {@code linkedPath} and {@code optimizedPath} name
     * the intermediate bitcode files, which an in-process implementation need not write.
     */
    default void compileBatch(DebugContext debug, List<String> inputPaths, String linkedPath, String optimizedPath, String objectPath, Path basePath, Function<String, String> nameFormat) {
        if (!(inputPaths.size() == 1 && inputPaths.get(0).equals(linkedPath))) {
            link(debug, linkedPath, inputPaths, basePath, nameFormat);
        }
        optimize(debug, optimizedPath, linkedPath, basePath, nameFormat);
        compile(debug, objectPath, optimizedPath, basePath, nameFormat);
    }
}
