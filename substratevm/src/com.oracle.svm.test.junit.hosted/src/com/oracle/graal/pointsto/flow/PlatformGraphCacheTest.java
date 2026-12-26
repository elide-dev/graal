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
package com.oracle.graal.pointsto.flow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.nodes.SubstrateMethodCallTargetNode;

import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.java.BytecodeParserOptions;
import jdk.graal.compiler.nodes.BeginNode;
import jdk.graal.compiler.nodes.GraphState.StageFlag;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.LogicConstantNode;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StartNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.calc.IntegerLessThanNode.LessThanOp;
import jdk.graal.compiler.nodes.java.FinalFieldBarrierNode;
import jdk.graal.compiler.options.OptionValues;

public class PlatformGraphCacheTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void localBranchRequiresBothArmsAndKeepsTheOptimizer() {
        var options = new OptionValues(OptionValues.newOptionMap());
        var graph = new StructuredGraph.Builder(options, DebugContext.disabled(options)).build();
        var taken = graph.add(new BeginNode());
        var skipped = graph.add(new BeginNode());
        graph.start().setNext(graph.add(new IfNode(LogicConstantNode.tautology(graph), taken, skipped, BranchProbabilityData.unknown())));
        taken.setNext(graph.add(new ReturnNode(null)));
        Assert.assertEquals(0, RoteAnalysisSummary.describe(graph));
        skipped.setNext(graph.add(new ReturnNode(null)));
        long effects = RoteAnalysisSummary.describe(graph);
        Assert.assertNotEquals(0, effects);
        Assert.assertFalse(RoteAnalysisSummary.straightLine(effects));
        graph.addBeforeFixed(taken.next(), graph.add(new FinalFieldBarrierNode(null)));
        Assert.assertNotEquals(effects, RoteAnalysisSummary.describe(graph));
    }

    @Test
    public void localAnalysisRequiresACompleteBoundedChain() {
        var options = new OptionValues(OptionValues.newOptionMap());
        var graph = new StructuredGraph.Builder(options, DebugContext.disabled(options)).build();
        Assert.assertEquals(0, RoteAnalysisSummary.describe(graph));
        var ret = graph.add(new ReturnNode(null));
        graph.start().setNext(ret);
        long previous = RoteAnalysisSummary.describe(graph);
        Assert.assertNotEquals(0, previous);
        for (int i = 1; i < Long.BYTES; i++) {
            graph.addBeforeFixed(ret, graph.add(new FinalFieldBarrierNode(null)));
            long current = RoteAnalysisSummary.describe(graph);
            Assert.assertNotEquals(0, current);
            Assert.assertNotEquals(previous, current);
            previous = current;
        }
        graph.addBeforeFixed(ret, graph.add(new FinalFieldBarrierNode(null)));
        Assert.assertEquals(0, RoteAnalysisSummary.describe(graph));
    }

    @Test
    public void localAnalysisRejectsUnrecognizedFixedNodes() {
        var options = new OptionValues(OptionValues.newOptionMap());
        var graph = new StructuredGraph.Builder(options, DebugContext.disabled(options)).build();
        var begin = graph.add(new BeginNode());
        graph.start().setNext(begin);
        begin.setNext(graph.add(new ReturnNode(null)));
        Assert.assertEquals(0, RoteAnalysisSummary.describe(graph));
    }

    @Test
    public void hostProfileRequiresAnExactDelimitedMatch() {
        Assert.assertTrue(PlatformGraphCache.matchesHost("host-jit|parser|pool", "host-jit"));
        Assert.assertFalse(PlatformGraphCache.matchesHost("host-jit|parser|pool", "host"));
        Assert.assertFalse(PlatformGraphCache.matchesHost("host-jit|parser", "host-locals"));
        Assert.assertFalse(PlatformGraphCache.matchesHost("host-jit", "host-jit"));
        Assert.assertFalse(PlatformGraphCache.matchesHost("host", "host-jit"));
    }

    private static String parserSettings(OptionValues options) {
        StringBuilder settings = new StringBuilder();
        PlatformGraphCache.appendParserOptions(settings, options);
        return settings.toString();
    }

    @Test
    public void parserCompatibilityUsesEffectiveGraphOptions() {
        OptionValues defaults = new OptionValues(OptionValues.newOptionMap());
        String settings = parserSettings(defaults);
        Assert.assertNotEquals(settings, parserSettings(defaults.derive(BytecodeParserOptions.ParserCreateProxies, false)));
        Assert.assertNotEquals(settings, parserSettings(defaults.derive(GraalOptions.DeoptALot, true)));
        Assert.assertEquals(settings, parserSettings(new OptionValues(defaults, BytecodeParserOptions.ParserCreateProxies, true)));
        Assert.assertEquals(settings, parserSettings(defaults.derive(SubstrateOptions.PreserveFramePointer, true)));
    }

    private Path installPlatform() throws IOException {
        var home = temporary.getRoot().toPath();
        var directory = Files.createDirectories(home.resolve("lib/svm/rote/objects")).getParent();
        var builder = Files.createDirectories(home.resolve("lib/svm/builder"));
        String empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        Files.writeString(directory.resolve("platform"), empty);
        Files.createFile(directory.resolve("objects").resolve(empty));
        Files.createFile(directory.resolve("encoded.bin"));
        Files.createFile(home.resolve("lib/modules"));
        Files.createFile(home.resolve("release"));
        Files.createFile(builder.resolve("svm.jar"));
        Files.createFile(builder.resolve("pointsto.jar"));
        Files.createFile(Files.createDirectories(home.resolve("lib/truffle/builder")).resolve("truffle-runtime-svm.jar"));
        Files.writeString(directory.resolve("platform.properties"), """
                        platform=%1$s
                        release=%1$s
                        lib/modules=%1$s
                        lib/svm/builder/svm.jar=%1$s
                        lib/svm/builder/pointsto.jar=%1$s
                        lib/truffle/builder/truffle-runtime-svm.jar=%1$s
                        encoded.bin=%1$s
                        """.formatted(empty));
        return home;
    }

    @Test
    public void installedProfileRequiresMatchingModulesBuilderAndArchive() throws IOException {
        Path home = installPlatform();
        Path archive = home.resolve("lib/svm/rote/encoded.bin");
        Path modules = home.resolve("lib/modules");
        Path pointsto = home.resolve("lib/svm/builder/pointsto.jar");
        PlatformGraphCache.validateInstalledArchive(home, archive);
        for (var file : new Path[]{archive, modules, pointsto, home.resolve("lib/truffle/builder/truffle-runtime-svm.jar")}) {
            Files.writeString(file, "changed");
            Assert.assertThrows(IOException.class, () -> PlatformGraphCache.validateInstalledArchive(home, archive));
            Files.writeString(file, "");
        }
    }

    private static Path indexedJar(Path home) throws IOException, NoSuchAlgorithmException {
        Path jar = home.resolve("dependency.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("dep/Choice.class"));
            out.write(1);
        }
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        try (var out = new ZipOutputStream(Files.newOutputStream(home.resolve("dependency-rote-index.jar")))) {
            out.putNextEntry(new ZipEntry("META-INF/rote/artifact.sha256"));
            out.write((digest + "\n").getBytes(StandardCharsets.US_ASCII));
            out.putNextEntry(new ZipEntry("META-INF/rote/facts.json"));
            out.write("""
                            {"format":"rote-jvm-native-v1","release":"%d","artifact":"%s","declarations":{
                                "dep.Choice|class":{"kind":"class","path":"dep.Choice"}
                            }}
                            """.formatted(Runtime.version().feature(), digest).getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }

    @Test
    public void missingProfileOnlyEnablesBoundDependencies() throws IOException, NoSuchAlgorithmException {
        Path home = installPlatform();
        Path jar = indexedJar(home);
        String profile = "-truffle-locals.bin";
        var cache = PlatformGraphCache.openDependencies(home, profile, List.of(jar));
        Assert.assertNotNull(cache);
        Assert.assertTrue(cache.isFinalGraphCache());
        cache.finish();
        Assert.assertNull(PlatformGraphCache.openDependencies(home, profile, List.of(home)));
        Files.writeString(jar, "stale");
        Assert.assertNull(PlatformGraphCache.openDependencies(home, profile, List.of(jar)));
    }

    @Test
    public void sdkBundledClassifierRequiresExactLibraryBinding() throws IOException, NoSuchAlgorithmException {
        Path home = installPlatform();
        Path binary = indexedJar(home);
        Path directory = Files.createDirectories(home.resolve("lib/svm/rote/maven/org/graalvm/example/1"));
        Files.move(home.resolve("dependency-rote-index.jar"), directory.resolve("dependency-rote-index.jar"));
        var cache = PlatformGraphCache.openDependencies(home, "-locals.bin", List.of(binary));
        Assert.assertNotNull(cache);
        cache.finish();
        Files.writeString(binary, "replaced");
        Assert.assertNull(PlatformGraphCache.openDependencies(home, "-locals.bin", List.of(binary)));
    }

    @Test
    public void dependencyOnlyRejectsDamagedInstallations() throws IOException, NoSuchAlgorithmException {
        Path home = installPlatform();
        List<Path> paths = List.of(indexedJar(home));
        // The default profile is declared. Removing its archive cannot enable a fallback.
        Files.delete(home.resolve("lib/svm/rote/encoded.bin"));
        Assert.assertThrows(IOException.class, () -> PlatformGraphCache.openDependencies(home, ".bin", paths));
        for (String file : List.of("release", "lib/modules", "lib/svm/builder/svm.jar", "lib/svm/builder/pointsto.jar")) {
            Files.writeString(home.resolve(file), "changed");
            Assert.assertThrows(IOException.class, () -> PlatformGraphCache.openDependencies(home, "-locals.bin", paths));
            Files.writeString(home.resolve(file), "");
        }
        Files.writeString(home.resolve("lib/svm/rote/platform"), "stale");
        Assert.assertThrows(IOException.class, () -> PlatformGraphCache.openDependencies(home, "-locals.bin", paths));
    }

    private static boolean supported(int... instructions) {
        byte[] code = new byte[instructions.length];
        for (int i = 0; i < instructions.length; i++) {
            code[i] = (byte) instructions[i];
        }
        return PlatformGraphCache.supportedCode(code);
    }

    @Test
    public void recognizesInstructionsRatherThanOperands() {
        Assert.assertTrue(supported(Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, Bytecodes.INVOKEVIRTUAL, Bytecodes.IRETURN));
        Assert.assertTrue(supported(Bytecodes.ILOAD_0, Bytecodes.BIPUSH, Bytecodes.NEW, Bytecodes.IADD, Bytecodes.IRETURN));
        Assert.assertTrue(supported(Bytecodes.ALOAD_0, Bytecodes.ARRAYLENGTH, Bytecodes.IRETURN));
        Assert.assertTrue(supported(Bytecodes.ALOAD_0, Bytecodes.LDC2_W, 0, 1, Bytecodes.PUTFIELD, 0, 3, Bytecodes.RETURN));
    }

    @Test
    public void rejectsDynamicOrEffectfulBytecodes() {
        Assert.assertFalse(supported());
        for (int op : new int[]{Bytecodes.INVOKEVIRTUAL, Bytecodes.INVOKEDYNAMIC, Bytecodes.INVOKESPECIAL, Bytecodes.INVOKESTATIC, Bytecodes.INVOKEINTERFACE,
                        Bytecodes.GETSTATIC, Bytecodes.PUTSTATIC, Bytecodes.NEW, Bytecodes.ANEWARRAY, Bytecodes.MULTIANEWARRAY, Bytecodes.MONITORENTER,
                        Bytecodes.MONITOREXIT, Bytecodes.CHECKCAST, Bytecodes.INSTANCEOF, Bytecodes.ATHROW, Bytecodes.JSR, Bytecodes.RET}) {
            Assert.assertFalse("opcode " + op, supported(Bytecodes.NOP, op, 0, 1, 0, 0, Bytecodes.RETURN));
        }
    }

    @Test
    public void onlyOptimizedGraphsCanHaveOrdinaryCalls() {
        for (int op : new int[]{Bytecodes.INVOKESTATIC, Bytecodes.INVOKEVIRTUAL, Bytecodes.INVOKEINTERFACE}) {
            byte[] code = {(byte) op, 0, 1, 1, 0, (byte) Bytecodes.RETURN};
            Assert.assertFalse(PlatformGraphCache.supportedCode(code));
            Assert.assertTrue(PlatformGraphCache.supportedCode(code, true));
        }
        for (int op : new int[]{Bytecodes.INVOKESPECIAL, Bytecodes.INVOKEDYNAMIC, Bytecodes.GETSTATIC, Bytecodes.PUTSTATIC,
                        Bytecodes.NEW, Bytecodes.MONITORENTER, Bytecodes.MONITOREXIT}) {
            byte[] code = {(byte) op, 0, 1, 0, 0, (byte) Bytecodes.RETURN};
            Assert.assertFalse(PlatformGraphCache.supportedCode(code, true));
        }
    }

    @Test
    public void onlyTheDeclaredHostCallTargetExtendsTheDictionary() {
        String names = StartNode.class.getName() + "\n" + SubstrateMethodCallTargetNode.class.getName() + "\n";
        Assert.assertNull(PlatformGraphCache.dictionary(names, null));
        var classes = PlatformGraphCache.dictionary(names, SubstrateMethodCallTargetNode.TYPE);
        Assert.assertSame(StartNode.TYPE, classes.get(0));
        Assert.assertSame(SubstrateMethodCallTargetNode.TYPE, classes.get(1));
        Assert.assertNull(PlatformGraphCache.dictionary(names + "unknown.Node\n", SubstrateMethodCallTargetNode.TYPE));
    }

    @Test
    public void verificationKeepsExplicitNullUntilComparison() {
        var symbols = new GraphSymbols();
        Object[] objects = {null, new LessThanOp()};
        byte[] binding = GraphSymbols.describe(null, objects, EnumSet.noneOf(StageFlag.class), new TreeSet<>());
        Assert.assertNull(symbols.bindComplete(binding, 2, true));
        Assert.assertNull(symbols.bindComplete(binding, 2, false));
        symbols.observe(objects[1]);
        Assert.assertArrayEquals(objects, symbols.bindComplete(binding, 2, false));
        Assert.assertTrue(GraphSymbols.matchesTable(symbols.bindComplete(binding, 2, true), objects));
        Assert.assertNull(symbols.bindComplete(binding, 3, false));
    }
}
