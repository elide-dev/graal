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

import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.NO_NAME;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.cString;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.i32;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.run;
import static com.oracle.svm.core.graal.bitcode.ir.LLVMCall.seg;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.graalvm.nativeimage.Platform;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.graal.llvm.LLVMBatchCompiler;
import com.oracle.svm.core.graal.llvm.LLVMObjectCache;
import com.oracle.svm.core.graal.llvm.LLVMToolchainUtils;
import com.oracle.svm.core.graal.llvm.util.LLVMTargetSpecific;

import dev.elide.toolchain.llvm.LLVMConstants.LLVMCodeGenFileType;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMCodeGenOptLevel;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMCodeModel;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMOpcode;
import dev.elide.toolchain.llvm.LLVMConstants.LLVMRelocMode;
import dev.elide.toolchain.llvm.LLVMFFM;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.debug.GraalError;

/**
 * Links, optimizes and compiles a batch's bitcode inside the image builder through libLLVM-C, in
 * place of {@code llvm-link}, {@code opt} and {@code llc}. It runs the same pass pipeline
 * ({@link LLVMToolchainUtils#optimizationPipeline()}) and code generator options. The
 * {@code llc} flags that are not LLVM library options are expressed in the IR before code
 * generation: {@code --frame-pointer=all} as the {@code frame-pointer} function attribute, and
 * {@code --trap-unreachable} as a call to {@code llvm.trap} before every {@code unreachable}.
 * <p>
 * {@link #compileBatch} keeps a batch in memory from linking to object emission. Every call works
 * in its own LLVM context and target machine, so batches compile in parallel.
 */
public final class LLVMInProcessCompiler implements LLVMBatchCompiler {
    private static final String FRAME_POINTER_ALL = "--frame-pointer=all";
    private static final String TRIPLE_OPTION = "-mtriple=";

    private final String triple;
    private final boolean framePointerAll;
    private final int optLevel;
    private final LLVMObjectCache objectCache;

    public LLVMInProcessCompiler(Path library) {
        List<String> targetOptions = LLVMTargetSpecific.get().getLLCAdditionalOptions();
        this.framePointerAll = targetOptions.contains(FRAME_POINTER_ALL);
        this.triple = targetOptions.stream().filter(o -> o.startsWith(TRIPLE_OPTION)).map(o -> o.substring(TRIPLE_OPTION.length())).findFirst()
                        .orElse(LLVMTargetSpecific.get().getTargetTriple());
        this.optLevel = switch (LLVMToolchainUtils.optimizationLevel()) {
            case 0 -> LLVMCodeGenOptLevel.CODE_GEN_LEVEL_NONE;
            case 1 -> LLVMCodeGenOptLevel.CODE_GEN_LEVEL_LESS;
            case 2 -> LLVMCodeGenOptLevel.CODE_GEN_LEVEL_DEFAULT;
            default -> LLVMCodeGenOptLevel.CODE_GEN_LEVEL_AGGRESSIVE;
        };

        initializeTarget();
        List<String> options = new ArrayList<>();
        for (String option : targetOptions) {
            if (!option.equals(FRAME_POINTER_ALL) && !option.startsWith(TRIPLE_OPTION)) {
                options.add(option);
            }
        }
        options.addAll(LLVMToolchainUtils.statepointCodegenOptions());
        parseCommandLineOptions(options);

        List<String> settings = new ArrayList<>(List.of(llvmVersion(), triple, Integer.toString(optLevel), Boolean.toString(framePointerAll), LLVMToolchainUtils.optimizationPipeline()));
        /*
         * Fingerprint resolved features, including -march=native and runtime feature checks.
         * The same triple can identify several incompatible image targets on one builder.
         */
        SubstrateTarget target = SubstrateTarget.singleton();
        settings.add(target.arch.getFeatures().stream().map(Object::toString).sorted().toList().toString());
        settings.add(target.getRuntimeCheckedCPUFeatures().stream().map(Enum::name).sorted().toList().toString());
        settings.addAll(options);
        objectCache = LLVMObjectCache.open(library, LLVMInProcessCompiler.class, settings);
    }

    @Override
    public LLVMObjectCache objectCache() {
        return objectCache;
    }

    private static String llvmVersion() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment major = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment minor = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment patch = arena.allocate(ValueLayout.JAVA_INT);
            run(() -> LLVMFFM.getVersion(major, minor, patch));
            return major.get(ValueLayout.JAVA_INT, 0) + "." + minor.get(ValueLayout.JAVA_INT, 0) + "." + patch.get(ValueLayout.JAVA_INT, 0);
        }
    }

    private static void initializeTarget() {
        if (Platform.includedIn(Platform.AMD64.class)) {
            run(LLVMFFM::initializeX86TargetInfo);
            run(LLVMFFM::initializeX86Target);
            run(LLVMFFM::initializeX86TargetMC);
            run(LLVMFFM::initializeX86AsmPrinter);
            /* Object emission parses inline assembly. */
            run(LLVMFFM::initializeX86AsmParser);
        } else if (Platform.includedIn(Platform.AARCH64.class)) {
            run(LLVMFFM::initializeAArch64TargetInfo);
            run(LLVMFFM::initializeAArch64Target);
            run(LLVMFFM::initializeAArch64TargetMC);
            run(LLVMFFM::initializeAArch64AsmPrinter);
            run(LLVMFFM::initializeAArch64AsmParser);
        } else {
            throw new GraalError("The bitcode backend does not support this architecture");
        }
    }

    private static List<String> parsedOptions;

    /*
     * The code generator options are process-wide LLVM settings (cl::opt), so they are set once.
     */
    private static synchronized void parseCommandLineOptions(List<String> options) {
        if (parsedOptions != null) {
            GraalError.guarantee(parsedOptions.equals(options), "Cannot change LLVM code generation options after initialization");
            return;
        }
        parsedOptions = List.copyOf(options);
        if (options.isEmpty()) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment argv = arena.allocate(ValueLayout.ADDRESS, options.size() + 1L);
            argv.setAtIndex(ValueLayout.ADDRESS, 0, arena.allocateFrom("native-image"));
            for (int i = 0; i < options.size(); i++) {
                argv.setAtIndex(ValueLayout.ADDRESS, i + 1, arena.allocateFrom(options.get(i)));
            }
            run(() -> LLVMFFM.parseCommandLineOptions(options.size() + 1, argv, NO_NAME));
        }
    }

    @Override
    public void link(DebugContext debug, String outputPath, List<String> inputPaths, Path basePath, Function<String, String> nameFormat) {
        MemorySegment context = seg(LLVMFFM::contextCreate);
        try {
            MemorySegment module = readAndLink(context, outputPath, inputPaths, basePath, nameFormat);
            try {
                writeModule(module, basePath.resolve(outputPath));
            } finally {
                run(() -> LLVMFFM.disposeModule(module));
            }
        } finally {
            run(() -> LLVMFFM.contextDispose(context));
        }
    }

    @Override
    public void optimize(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> nameFormat) {
        withModule(List.of(inputPath), inputPath, basePath, nameFormat, (module, targetMachine) -> {
            runPipeline(module, targetMachine, inputPath, nameFormat);
            writeModule(module, basePath.resolve(outputPath));
        });
    }

    @Override
    public void compile(DebugContext debug, String outputPath, String inputPath, Path basePath, Function<String, String> nameFormat) {
        withModule(List.of(inputPath), inputPath, basePath, nameFormat, (module, targetMachine) -> emitObject(module, targetMachine, outputPath, inputPath, basePath, nameFormat));
    }

    /** Links, optimizes and compiles the batch in one context, without intermediate files. */
    @Override
    public void compileBatch(DebugContext debug, List<String> inputPaths, String linkedPath, String optimizedPath, String objectPath, Path basePath, Function<String, String> nameFormat) {
        withModule(inputPaths, linkedPath, basePath, nameFormat, (module, targetMachine) -> {
            runPipeline(module, targetMachine, linkedPath, nameFormat);
            emitObject(module, targetMachine, objectPath, linkedPath, basePath, nameFormat);
        });
    }

    private static MemorySegment readAndLink(MemorySegment context, String outputPath, List<String> inputPaths, Path basePath, Function<String, String> nameFormat) {
        MemorySegment dest = readModule(context, basePath.resolve(inputPaths.get(0)), nameFormat);
        try {
            for (int i = 1; i < inputPaths.size(); i++) {
                MemorySegment src = readModule(context, basePath.resolve(inputPaths.get(i)), nameFormat);
                /* LLVMLinkModules2 consumes src. */
                if (i32(() -> LLVMFFM.linkModules2(dest, src)) != 0) {
                    throw new GraalError("LLVM linking failed into " + nameFormat.apply(outputPath) + " at " + nameFormat.apply(inputPaths.get(i)));
                }
            }
            return dest;
        } catch (Throwable t) {
            run(() -> LLVMFFM.disposeModule(dest));
            throw t;
        }
    }

    private static void runPipeline(MemorySegment module, MemorySegment targetMachine, String name, Function<String, String> nameFormat) {
        String pipeline = LLVMToolchainUtils.optimizationPipeline();
        MemorySegment options = seg(LLVMFFM::createPassBuilderOptions);
        try {
            MemorySegment error = seg(() -> LLVMFFM.runPasses(module, cString(pipeline), targetMachine, options));
            if (error.address() != 0) {
                throw new GraalError("LLVM optimization failed for " + nameFormat.apply(name) + ": " + errorMessage(error) + System.lineSeparator() + "Passes: " + pipeline);
            }
        } finally {
            run(() -> LLVMFFM.disposePassBuilderOptions(options));
        }
    }

    private void emitObject(MemorySegment module, MemorySegment targetMachine, String outputPath, String name, Path basePath, Function<String, String> nameFormat) {
        prepareForCodegen(module);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment message = arena.allocate(ValueLayout.ADDRESS);
            String objectPath = basePath.resolve(outputPath).toString();
            if (i32(() -> LLVMFFM.targetMachineEmitToFile(targetMachine, module, arena.allocateFrom(objectPath), LLVMCodeGenFileType.OBJECT_FILE, message)) != 0) {
                throw new GraalError("LLVM compilation failed for " + nameFormat.apply(name) + ": " + LLVMCall.message(message.get(ValueLayout.ADDRESS, 0)));
            }
        }
    }

    @FunctionalInterface
    private interface ModuleAction {
        void accept(MemorySegment module, MemorySegment targetMachine);
    }

    /** Reads (and links) a module into a fresh context, with the target machine's data layout. */
    private void withModule(List<String> inputPaths, String name, Path basePath, Function<String, String> nameFormat, ModuleAction action) {
        MemorySegment context = seg(LLVMFFM::contextCreate);
        try {
            MemorySegment targetMachine = createTargetMachine();
            try {
                MemorySegment module = readAndLink(context, name, inputPaths, basePath, nameFormat);
                try {
                    MemorySegment dataLayout = seg(() -> LLVMFFM.createTargetDataLayout(targetMachine));
                    run(() -> LLVMFFM.setModuleDataLayout(module, dataLayout));
                    run(() -> LLVMFFM.disposeTargetData(dataLayout));
                    action.accept(module, targetMachine);
                } finally {
                    run(() -> LLVMFFM.disposeModule(module));
                }
            } finally {
                run(() -> LLVMFFM.disposeTargetMachine(targetMachine));
            }
        } finally {
            run(() -> LLVMFFM.contextDispose(context));
        }
    }

    private MemorySegment createTargetMachine() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment target = arena.allocate(ValueLayout.ADDRESS);
            MemorySegment message = arena.allocate(ValueLayout.ADDRESS);
            MemorySegment tripleString = arena.allocateFrom(triple);
            if (i32(() -> LLVMFFM.getTargetFromTriple(tripleString, target, message)) != 0) {
                throw new GraalError("No LLVM target for " + triple + ": " + LLVMCall.message(message.get(ValueLayout.ADDRESS, 0)));
            }
            MemorySegment empty = arena.allocateFrom("");
            return seg(() -> LLVMFFM.createTargetMachine(target.get(ValueLayout.ADDRESS, 0), tripleString, empty, empty, optLevel, LLVMRelocMode.RELOC_PIC, LLVMCodeModel.DEFAULT));
        }
    }

    private static MemorySegment readModule(MemorySegment context, Path path, Function<String, String> nameFormat) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buffer = arena.allocate(ValueLayout.ADDRESS);
            MemorySegment message = arena.allocate(ValueLayout.ADDRESS);
            if (i32(() -> LLVMFFM.createMemoryBufferWithContentsOfFile(arena.allocateFrom(path.toString()), buffer, message)) != 0) {
                throw new GraalError("Cannot read " + path + ": " + LLVMCall.message(message.get(ValueLayout.ADDRESS, 0)));
            }
            MemorySegment memoryBuffer = buffer.get(ValueLayout.ADDRESS, 0);
            try {
                MemorySegment module = arena.allocate(ValueLayout.ADDRESS);
                if (i32(() -> LLVMFFM.parseBitcodeInContext2(context, memoryBuffer, module)) != 0) {
                    throw new GraalError("Cannot parse the bitcode of " + nameFormat.apply(path.getFileName().toString()));
                }
                return module.get(ValueLayout.ADDRESS, 0);
            } finally {
                run(() -> LLVMFFM.disposeMemoryBuffer(memoryBuffer));
            }
        }
    }

    private static void writeModule(MemorySegment module, Path path) {
        if (i32(() -> LLVMFFM.writeBitcodeToFile(module, cString(path.toString()))) != 0) {
            throw new GraalError("Cannot write " + path);
        }
    }

    @SuppressWarnings("restricted")
    private static String errorMessage(MemorySegment error) {
        MemorySegment message = seg(() -> LLVMFFM.getErrorMessage(error));
        try {
            return message.reinterpret(Long.MAX_VALUE).getString(0);
        } finally {
            run(() -> LLVMFFM.disposeErrorMessage(message));
        }
    }

    /**
     * Applies the llc flags that are not LLVM library options. {@code --trap-unreachable} keeps a
     * call that ends a function from having its return address in the next function, which would
     * confuse the code-info lookup by return address.
     */
    private void prepareForCodegen(MemorySegment module) {
        MemorySegment context = seg(() -> LLVMFFM.getModuleContext(module));
        MemorySegment builder = seg(() -> LLVMFFM.createBuilderInContext(context));
        try {
            MemorySegment trap = null;
            for (MemorySegment function = seg(() -> LLVMFFM.getFirstFunction(module)); function.address() != 0; function = nextFunction(function)) {
                MemorySegment f = function;
                if (i32(() -> LLVMFFM.isDeclaration(f)) != 0) {
                    continue;
                }
                if (framePointerAll) {
                    run(() -> LLVMFFM.addTargetDependentFunctionAttr(f, cString("frame-pointer"), cString("all")));
                }
                for (MemorySegment block = seg(() -> LLVMFFM.getFirstBasicBlock(f)); block.address() != 0; block = nextBlock(block)) {
                    MemorySegment b = block;
                    MemorySegment terminator = seg(() -> LLVMFFM.getBasicBlockTerminator(b));
                    if (terminator.address() == 0 || i32(() -> LLVMFFM.getInstructionOpcode(terminator)) != LLVMOpcode.UNREACHABLE) {
                        continue;
                    }
                    if (trap == null) {
                        trap = trapFunction(module, context);
                    }
                    if (isCallTo(seg(() -> LLVMFFM.getPreviousInstruction(terminator)), trap)) {
                        continue;
                    }
                    MemorySegment trapFunction = trap;
                    run(() -> LLVMFFM.positionBuilderBefore(builder, terminator));
                    MemorySegment trapType = seg(() -> LLVMFFM.globalGetValueType(trapFunction));
                    run(() -> LLVMFFM.buildCall2(builder, trapType, trapFunction, MemorySegment.NULL, 0, NO_NAME));
                }
            }
        } finally {
            run(() -> LLVMFFM.disposeBuilder(builder));
        }
    }

    private static MemorySegment nextFunction(MemorySegment function) {
        return seg(() -> LLVMFFM.getNextFunction(function));
    }

    private static MemorySegment nextBlock(MemorySegment block) {
        return seg(() -> LLVMFFM.getNextBasicBlock(block));
    }

    private static MemorySegment trapFunction(MemorySegment module, MemorySegment context) {
        MemorySegment name = cString("llvm.trap");
        MemorySegment existing = seg(() -> LLVMFFM.getNamedFunction(module, name));
        if (existing.address() != 0) {
            return existing;
        }
        MemorySegment voidType = seg(() -> LLVMFFM.voidTypeInContext(context));
        MemorySegment type = seg(() -> LLVMFFM.functionType(voidType, MemorySegment.NULL, 0, 0));
        return seg(() -> LLVMFFM.addFunction(module, name, type));
    }

    private static boolean isCallTo(MemorySegment instruction, MemorySegment function) {
        if (instruction.address() == 0 || seg(() -> LLVMFFM.isACallInst(instruction)).address() == 0) {
            return false;
        }
        return seg(() -> LLVMFFM.getCalledValue(instruction)).address() == function.address();
    }
}
