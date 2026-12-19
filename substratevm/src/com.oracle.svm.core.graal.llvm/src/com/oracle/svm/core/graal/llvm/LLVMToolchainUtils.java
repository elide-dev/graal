/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.util.CompletionExecutor;
import com.oracle.objectfile.ObjectFile;
import com.oracle.objectfile.SectionName;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.llvm.util.LLVMOptions;
import com.oracle.svm.core.graal.llvm.util.LLVMTargetSpecific;
import com.oracle.svm.core.graal.llvm.util.RelocatableObjectFile;
import com.oracle.svm.hosted.image.LLVMToolchain;
import com.oracle.svm.hosted.image.NativeImage;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.debug.GraalError;

public class LLVMToolchainUtils {
    private static final int MAX_TOOL_OUTPUT_LINES = 40;

    public static String getLld() {
        return switch (ObjectFile.getNativeFormat()) {
            case ELF -> "ld.lld";
            case PECOFF -> "lld-link";
            case MACH_O -> "ld64.lld";
            case LLVM -> throw VMError.shouldNotReachHere("Cannot have LLVM has native file format as it is linked to OS.");
        };
    }

    /** The bitcode backend runs LLVM's O2 pipeline after statepoint insertion by default. */
    public static final String BITCODE_DEFAULT_LATE_PIPELINE = "default<O2>";

    /**
     * {@link LLVMOptions#LLVMLateOptimizationPipeline} if it is set (an empty value runs no late
     * pipeline), otherwise the backend's default: {@link #BITCODE_DEFAULT_LATE_PIPELINE} for the
     * bitcode backend and none for the LLVM backend.
     */
    public static String lateOptimizationPipeline() {
        if (LLVMOptions.LLVMLateOptimizationPipeline.hasBeenSet() || !SubstrateOptions.useBitcodeBackend()) {
            return LLVMOptions.LLVMLateOptimizationPipeline.getValue();
        }
        return BITCODE_DEFAULT_LATE_PIPELINE;
    }

    /** The new pass manager pipeline that prepares a batch's bitcode for code generation. */
    public static String optimizationPipeline() {
        List<String> passes = new ArrayList<>();
        /*
         * Mem2reg has to be run before rewriting statepoints as it promotes allocas, which are not
         * supported for statepoints.
         */
        passes.add("function(mem2reg)");
        String pipeline = LLVMOptions.LLVMOptimizationPipeline.getValue();
        if (!pipeline.isBlank()) {
            /*
             * General optimizations run on the GC-pointer-typed IR before statepoints are made
             * explicit, the order LLVM's statepoint documentation recommends.
             */
            passes.add(pipeline.strip());
        }
        passes.add("rewrite-statepoints-for-gc");
        passes.add("always-inline");
        String latePipeline = lateOptimizationPipeline();
        if (!latePipeline.isBlank()) {
            /*
             * After statepoint insertion every relocation is an explicit gc.relocate, so an integer
             * derived from an object address before a safepoint cannot be merged with one derived
             * after it. The IR still converts object addresses to integers (barriers, address
             * arithmetic), which makes optimizing before statepoint insertion unsafe for now.
             */
            passes.add(latePipeline.strip());
        }

        return String.join(",", passes);
    }

    public static void llvmOptimize(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> outputPathFormat) {
        List<String> args = new ArrayList<>();
        args.add("--passes=" + optimizationPipeline());

        args.add("-o");
        args.add(outputPath);
        args.add(inputPath);

        try {
            LLVMToolchain.runLLVMCommand("opt", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("LLVM optimization failed for " + outputPathFormat.apply(inputPath) + ": " + e.getStatus() + System.lineSeparator() + "Command: opt " + String.join(" ", args) + toolOutput(e));
        }
    }

    /** LLVM code generator options (cl::opt) for the statepoints that the optimization pipeline leaves. */
    public static List<String> statepointCodegenOptions() {
        List<String> options = new ArrayList<>();
        if (!lateOptimizationPipeline().isBlank()) {
            /*
             * By default llc spills the GC values of a statepoint to stack slots while it selects
             * instructions, and when a value is a gc.relocate of an earlier statepoint it reuses
             * that statepoint's slot without storing the value again. This assumes that no
             * relocated value is live across a statepoint that does not list it, which holds for
             * the output of rewrite-statepoints-for-gc but not after optimizing it: once a
             * relocated reference is known to be null on a path, the statepoints on that path stop
             * listing it (null needs no relocation) and give its slot to another value, while code
             * after them still uses it and finds the other value in the slot.
             *
             * Passing GC values to statepoints in virtual registers leaves their placement to the
             * register allocator, which sees their real liveness. Values that are in a register at
             * a statepoint are still spilled around the call, callee-saved registers included, so
             * the stack map keeps reporting every reference in a stack slot.
             */
            options.add("-max-registers-for-gc-values=" + Integer.MAX_VALUE);
            options.add("-use-registers-for-gc-values-in-landing-pad");
            if (optimizationLevel() == 0) {
                /*
                 * The fast allocator can exhaust its physical registers for these statepoints,
                 * leaving live references in registers instead of the required stack slots. Keep
                 * O0 instruction selection but use the spilling allocator for this pipeline.
                 */
                options.add("-optimize-regalloc");
            }
        }
        return options;
    }

    public static void llvmCompile(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> outputPathFormat) {
        List<String> args = new ArrayList<>();
        args.add("-relocation-model=pic");
        /*
         * Makes sure that unreachable instructions get emitted into the machine code. This prevents
         * a situation where a call is the last instruction of a function, resulting in its return
         * address being located in the next function, which causes trouble with runtime information
         * emission.
         */
        args.add("--trap-unreachable");
        args.add("-march=" + LLVMTargetSpecific.get().getLLVMArchName());
        args.addAll(LLVMTargetSpecific.get().getLLCAdditionalOptions());
        args.addAll(statepointCodegenOptions());
        args.add("-O" + optimizationLevel());
        args.add("-filetype=obj");
        args.add("-o");
        args.add(outputPath);
        args.add(inputPath);

        try {
            LLVMToolchain.runLLVMCommand("llc", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("LLVM compilation failed for " + outputPathFormat.apply(inputPath) + ": " + e.getStatus() + System.lineSeparator() + "Command: llc " + String.join(" ", args) + toolOutput(e));
        }
    }

    public static int optimizationLevel() {
        return switch (SubstrateOptions.optimizationLevel()) {
            case O0, BUILD_TIME, SIZE -> 0;
            case O1 -> 1;
            case O2 -> 2;
            case O3 -> 3;
        };
    }

    public static void llvmLink(DebugContext debug, String outputPath, List<String> inputPaths, Path basePath, Function<String, String> outputPathFormat) {
        List<String> args = new ArrayList<>();
        args.add("-o");
        args.add(outputPath);
        args.addAll(inputPaths);

        try {
            LLVMToolchain.runLLVMCommand("llvm-link", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("LLVM linking failed into " + outputPathFormat.apply(outputPath) + ": " + e.getStatus() + toolOutput(e));
        }
    }

    public static void nativeLink(DebugContext debug, String outputPath, List<String> inputPaths, Path basePath, Function<String, String> outputPathFormat) {
        if (SubstrateOptions.useBitcodeBackend() && ObjectFile.getNativeFormat() == ObjectFile.Format.MACH_O) {
            linkMachOBatches(outputPath, inputPaths, basePath);
            return;
        }
        List<String> cmd = new ArrayList<>();
        if (LLVMOptions.CustomLD.hasBeenSet()) {
            cmd.add(LLVMOptions.CustomLD.getValue());
        }
        cmd.add("-r");
        cmd.add("-o");
        cmd.add(outputPath);
        cmd.addAll(inputPaths);

        try {
            if (LLVMOptions.CustomLD.hasBeenSet()) {
                LLVMToolchain.runCommand(basePath, cmd);
            } else {
                LLVMToolchain.runLLVMCommand(getLld(), basePath, cmd);
            }
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("Native linking failed into " + outputPathFormat.apply(outputPath) + ": " + e.getStatus() + toolOutput(e));
        }
    }

    /*
     * ld64.lld does not implement relocatable linking. Have the Apple linker combine the
     * batches before SVM computes offsets, using a file list to avoid ARG_MAX on large images.
     * llvm-objcopy cannot add Mach-O symbols. Reserve labels in a separate, empty text section
     * so that the input for every cached batch remains independent of its position in the image.
     */
    private static void linkMachOBatches(String outputPath, List<String> inputPaths, Path basePath) {
        String start = "_" + NativeImage.getTextSectionStartSymbol();
        String end = "_" + NativeImage.getTextSectionEndSymbol();
        String assembly = ".text\n.globl " + start + "\n" + start + ":\n.globl " + end + "\n" + end + ":\n";
        String linker = LLVMOptions.CustomLD.hasBeenSet() ? LLVMOptions.CustomLD.getValue() : "/usr/bin/ld";
        try {
            Files.writeString(basePath.resolve("boundaries.s"), assembly);
            LLVMToolchain.runLLVMCommand("llvm-mc", basePath, "-filetype=obj", "-triple=arm64-apple-darwin", "boundaries.s", "-o", "boundaries.o");
            Files.write(basePath.resolve("batches.list"), inputPaths);
            LLVMToolchain.runCommand(basePath, List.of(linker, "-r", "-arch", "arm64", "-o", outputPath, "boundaries.o", "-filelist", "batches.list"));
        } catch (IOException e) {
            throw new GraalError(e);
        } catch (LLVMToolchain.RunFailureException e) {
            throw new GraalError("Mach-O relocatable linking failed for " + outputPath + ": " + e.getStatus() + toolOutput(e));
        }
    }

    public static void llvmCleanupStackMaps(DebugContext debug, String inputPath, Path basePath) {
        List<String> args = new ArrayList<>();
        String segment = ObjectFile.getNativeFormat() == ObjectFile.Format.MACH_O ? "__LLVM_STACKMAPS," : "";
        args.add("--remove-section=" + segment + SectionName.LLVM_STACKMAPS.getFormatDependentName(ObjectFile.getNativeFormat()));
        args.add(inputPath);

        try {
            LLVMToolchain.runLLVMCommand("llvm-objcopy", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("Removing stack maps failed for " + inputPath + ": " + e.getStatus() + System.lineSeparator() + "Command: llvm-objcopy " + String.join(" ", args) + toolOutput(e));
        }
    }

    public static void llvmCleanupRISCVAttributes(DebugContext debug, String inputPath, Path basePath) {
        if (!LLVMTargetSpecific.get().getLLVMArchName().equals("riscv64")) {
            return;
        }

        List<String> args = new ArrayList<>();
        args.add("--remove-section=.riscv.attributes");
        args.add(inputPath);

        try {
            LLVMToolchain.runLLVMCommand("llvm-objcopy", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("Removing RISC-V attributes failed for " + inputPath + ": " + e.getStatus() + System.lineSeparator() + "Command: llvm-objcopy " + String.join(" ", args) + toolOutput(e));
        }
    }

    public static void llvmAddTextSectionSymbols(DebugContext debug, String inputPath, String startSymbolName, String endSymbolName, long textSectionSize, Path basePath) {
        String textSectionName = SectionName.TEXT.getFormatDependentName(ObjectFile.getNativeFormat());
        String symbolPrefix = ObjectFile.getNativeFormat() == ObjectFile.Format.MACH_O ? "_" : "";
        if (SubstrateOptions.useBitcodeBackend() && ObjectFile.getNativeFormat() == ObjectFile.Format.MACH_O) {
            Path object = basePath.resolve(inputPath);
            try {
                byte[] bytes = Files.readAllBytes(object);
                RelocatableObjectFile.resolveTextBoundaries(bytes, symbolPrefix + startSymbolName, symbolPrefix + endSymbolName, textSectionSize);
                Files.write(object, bytes);
                return;
            } catch (IOException e) {
                throw new GraalError(e);
            }
        }
        List<String> args = new ArrayList<>();
        args.add("--add-symbol=" + symbolPrefix + startSymbolName + "=" + textSectionName + ":0,global");
        args.add("--add-symbol=" + symbolPrefix + endSymbolName + "=" + textSectionName + ":" + textSectionSize + ",global");
        args.add(inputPath);

        try {
            LLVMToolchain.runLLVMCommand("llvm-objcopy", basePath, args);
        } catch (LLVMToolchain.RunFailureException e) {
            debug.log("%s", e.getOutput());
            throw new GraalError("Adding text section symbols failed for " + inputPath + ": " + e.getStatus() + System.lineSeparator() + "Command: llvm-objcopy " + String.join(" ", args) + toolOutput(e));
        }
    }

    /**
     * The end of a failed tool's output (stdout and stderr), for the error message: without it a
     * failing llc or opt reports only its exit status unless the build runs with debug logging.
     */
    private static String toolOutput(LLVMToolchain.RunFailureException e) {
        String output = e.getOutput();
        if (output == null || output.isBlank()) {
            return "";
        }
        String[] lines = output.strip().split("\\R");
        int first = Math.max(0, lines.length - MAX_TOOL_OUTPUT_LINES);
        StringBuilder sb = new StringBuilder(System.lineSeparator()).append("Output");
        if (first > 0) {
            sb.append(" (last ").append(MAX_TOOL_OUTPUT_LINES).append(" of ").append(lines.length).append(" lines)");
        }
        sb.append(':');
        for (int i = first; i < lines.length; i++) {
            sb.append(System.lineSeparator()).append(lines[i]);
        }
        return sb.toString();
    }

    public static final class BatchExecutor {
        private CompletionExecutor executor;

        public BatchExecutor(DebugContext debug, BigBang bb) {
            this.executor = new CompletionExecutor(debug, bb);
            executor.init();
        }

        public void forEach(int num, IntFunction<CompletionExecutor.DebugContextRunnable> callback) {
            try {
                executor.start();
                for (int i = 0; i < num; ++i) {
                    executor.execute(callback.apply(i));
                }
                executor.complete();
                executor.init();
            } catch (InterruptedException e) {
                throw new GraalError(e);
            }
        }

        public <T> void forEach(List<T> list, Function<T, CompletionExecutor.DebugContextRunnable> callback) {
            try {
                executor.start();
                for (T elem : list) {
                    executor.execute(callback.apply(elem));
                }
                executor.complete();
                executor.init();
            } catch (InterruptedException e) {
                throw new GraalError(e);
            }
        }

        public CompletionExecutor getExecutor() {
            return executor;
        }
    }
}
