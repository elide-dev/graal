/*
 * Copyright (c) 2012, 2017, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;

import com.oracle.graal.pointsto.flow.PlatformGraphCache.Bitcode;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.LinkerInvocation;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.graal.nodes.CGlobalDataLoadAddressNode;
import com.oracle.svm.core.nodes.SubstrateIndirectCallTargetNode;
import com.oracle.svm.core.util.InterruptImageBuilding;
import com.oracle.svm.hosted.NativeImageOptions;
import com.oracle.svm.hosted.c.codegen.CCompilerInvoker;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;

import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.InvokeNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.util.GraphUtil;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.vm.ci.meta.JavaKind;

/**
 * Retain the Java body for analysis and inlining. Only lower a remaining, independently compiled
 * scalar method to a no-transition native call. The builder must have selected a compatible Clang
 * toolchain and materialized the symbol before we change the compilation graph.
 */
public final class RoteBitcode {
    private record Function(Bitcode module, String symbol) {
    }

    private record ObjectFile(Path file, Set<String> functions, String miss) {
        static ObjectFile unavailable(String reason) {
            return new ObjectFile(null, Set.of(), reason);
        }
    }

    private final Map<AnalysisMethod, Function> candidates = new ConcurrentHashMap<>();
    private final Map<Bitcode, ObjectFile> compiled = new ConcurrentHashMap<>();
    private final Map<String, Path> inputs = new ConcurrentHashMap<>();
    private final LongAdder lowered = new LongAdder();
    private final boolean trace = Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphCache.trace"));

    static RoteBitcode open() {
        if (!Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphCache")) ||
                        !Boolean.parseBoolean(GraalServices.getSavedProperty("svm.roteBitcode", "true")) ||
                        Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphCache.verify"))) {
            return null;
        }
        return new RoteBitcode();
    }

    public static void register(AnalysisMethod method, Bitcode module, String symbol) {
        var linker = CFunctionLinkages.singleton().bitcode;
        if (linker != null && module != null && !module.digests().isEmpty()) {
            linker.candidates.putIfAbsent(method, new Function(module, symbol));
        }
    }

    private static String target() {
        if (Platform.includedIn(Platform.LINUX.class)) {
            if (Platform.includedIn(Platform.AMD64.class)) {
                return "x86_64-unknown-linux-gnu";
            } else if (Platform.includedIn(Platform.AARCH64.class)) {
                return "aarch64-unknown-linux-gnu";
            }
        } else if (Platform.includedIn(Platform.DARWIN.class) && Platform.includedIn(Platform.AARCH64.class)) {
            return "arm64-apple-macos11";
        }
        return null;
    }

    private static void run(Path output, List<String> command) throws IOException {
        var process = new ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Could not process bitcode with " + command.getFirst());
            }
        } catch (InterruptedException interrupted) {
            throw new InterruptImageBuilding();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private ObjectFile compile(Bitcode module) {
        String triple = target();
        if (triple == null || !ImageSingletons.contains(CCompilerInvoker.class)) {
            return ObjectFile.unavailable("bitcode_unsupported_target");
        }
        var cc = ImageSingletons.lookup(CCompilerInvoker.class);
        if (!"clang".equals(cc.compilerInfo.shortName)) {
            return ObjectFile.unavailable(cc.compilerInfo.shortName == null ? "bitcode_unchecked_toolchain" : "bitcode_requires_clang");
        }
        try {
            Path clang = cc.compilerInfo.compilerPath;
            Path nm = clang.resolveSibling("llvm-nm");
            if (!Files.isExecutable(nm)) {
                nm = clang.toRealPath().resolveSibling("llvm-nm");
                if (!Files.isExecutable(nm)) {
                    throw new IOException("Missing llvm-nm beside Clang");
                }
            }
            byte[] data = module.read(triple);
            Path directory = Files.createTempDirectory(cc.tempDirectory, "rote-");
            Path source = Files.write(directory.resolve("methods.bc"), data, StandardOpenOption.CREATE_NEW);
            Path file = directory.resolve("methods.o");
            Path log = directory.resolve("symbols.txt");
            var flags = List.of("--target=" + triple, "-c", "-x", "ir", "-O2", "-fPIC", "-ffunction-sections", "-fno-lto");
            run(log, cc.createCompilerCommand(flags, file, source));
            run(log, List.of(nm.toString(), "--extern-only", "--format=posix", file.toString()));
            if (Files.size(log) > 4 * 1024 * 1024) {
                throw new IOException("Oversized Rote symbol table");
            }
            var functions = new HashSet<String>();
            // The pack contains only leaf functions. Reject unexpected definitions and any
            // external references before replacing a Java body with a native call.
            boolean darwin = Platform.includedIn(Platform.DARWIN.class);
            for (String line : Files.readAllLines(log)) {
                int end = line.indexOf(' ');
                if (end <= 1 || !line.startsWith(darwin ? " T " : " W ", end) || darwin && !line.startsWith("_") || !functions.add(line.substring(darwin ? 1 : 0, end))) {
                    throw new IOException("Invalid Rote object symbol");
                }
            }
            if (!functions.equals(module.symbols())) {
                throw new IOException("Mismatched Rote object symbols");
            }
            return new ObjectFile(file, module.symbols(), null);
        } catch (IOException e) {
            if (trace) {
                System.out.printf("Rote bitcode ignored %s (%s)%n", module.pack(), e.getMessage());
            }
            return ObjectFile.unavailable("bitcode_object_unavailable");
        }
    }

    @SuppressWarnings("try")
    String lower(HostedMethod method, StructuredGraph graph) {
        var function = candidates.get(method.getWrapped());
        if (function == null) {
            return "bitcode_no_entry";
        }
        if (!method.isOriginalMethod() || !method.isStatic() || method.isEntryPoint() || method.isDeoptTarget() || method.isUninterruptible() ||
                        method.compilationInfo.specializedArguments != null || !(graph.start().next() instanceof ReturnNode ret) || graph.start().stateAfter() == null ||
                        NativeImageOptions.ExitAfterRelocatableImageWrite.getValue() || !SubstrateOptions.useLIRBackend() || SubstrateOptions.useBitcodeBackend() || SubstrateControlFlowIntegrity.enabled()) {
            return "bitcode_ineligible";
        }
        var signature = method.getSignature();
        JavaKind kind = signature.getReturnKind();
        if (kind != JavaKind.Int && kind != JavaKind.Long) {
            return "bitcode_return_kind";
        }
        ValueNode[] args = new ValueNode[signature.getParameterCount(false)];
        for (int i = 0; i < args.length; i++) {
            args[i] = graph.getParameter(i);
            if (args[i] == null) {
                return "bitcode_arguments";
            }
        }
        var object = compiled.computeIfAbsent(function.module(), this::compile);
        if (!object.functions().contains(function.symbol())) {
            return object.miss() == null ? "bitcode_missing_symbol" : object.miss();
        }
        inputs.putIfAbsent(function.module().digests().get(target()), object.file());
        var linkage = CFunctionLinkages.singleton().addOrLookupSymbol(function.symbol());
        try (var _ = graph.withNodeSourcePosition(ret)) {
            var address = graph.unique(new CGlobalDataLoadAddressNode(linkage));
            var target = graph.add(new SubstrateIndirectCallTargetNode(address, args, StampPair.createSingle(StampFactory.forKind(kind)), signature.toParameterTypes(null),
                            null, SubstrateCallingConventionKind.Native.toType(true), InvokeKind.Static));
            var invoke = graph.add(new InvokeNode(target, 0));
            graph.addBeforeFixed(ret, invoke);
            // A pure native leaf can be restarted from the original entry if execution has
            // to resume during the call. No JVM invoke bytecode exists at this synthetic site.
            // The final ireturn/lreturn requires only its result. All local slots are dead.
            invoke.setStateDuring(graph.start().stateAfter());
            int stack = kind.getSlotCount();
            int locals = method.getMaxLocals();
            var values = new ValueNode[stack];
            values[0] = invoke;
            invoke.setStateAfter(graph.add(new FrameState(null, graph.start().stateAfter().getCode(), method.getCodeSize() - 1, Arrays.asList(values),
                            locals, stack, 0, FrameState.StackState.BeforePop, true, null, null, null)));
            var old = ret.result();
            ret.replaceFirstInput(old, invoke);
            GraphUtil.tryKillUnused(old);
        }
        lowered.increment();
        if (trace) {
            System.out.printf("Rote bitcode bound %s %s%n", method.format("%H.%n(%p)"), function.symbol());
        }
        return "bitcode_lowered";
    }

    public static void link(LinkerInvocation invocation) {
        var linker = CFunctionLinkages.singleton().bitcode;
        if (linker != null) {
            linker.inputs.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> invocation.addInputFile(entry.getValue()));
            if (linker.trace) {
                System.out.printf("Rote bitcode candidates=%d lowered=%d modules=%d%n", linker.candidates.size(), linker.lowered.sum(), linker.inputs.size());
            }
        }
    }
}
