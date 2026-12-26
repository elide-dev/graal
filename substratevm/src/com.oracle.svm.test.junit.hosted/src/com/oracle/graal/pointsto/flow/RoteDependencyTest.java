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
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import jdk.graal.compiler.bytecode.Bytecodes;

public class RoteDependencyTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private static void entry(ZipOutputStream out, String name, byte[] data) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(data);
        out.closeEntry();
    }

    private Path jar(byte[] code, String binding, byte[] facts) throws IOException {
        Path binary = Files.createTempFile(temporary.getRoot().toPath(), "dep-", ".jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(binary))) {
            // The hint reader hashes class bytes without parsing or loading classes.
            entry(out, "dep/Choice.class", code);
            if (binding != null) {
                entry(out, "META-INF/rote/artifact.sha256", (binding + "\n").getBytes(StandardCharsets.US_ASCII));
                entry(out, "META-INF/rote/facts.json", facts);
            }
        }
        return binary;
    }

    private static String binding(Path binary) throws IOException {
        try (var jar = new JarFile(binary.toFile(), false)) {
            return RoteDependency.classDigest(jar);
        }
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(RoteDependency.sha256().digest(bytes));
    }

    private Path methodPack(String artifact, boolean duplicate, boolean corrupt) throws IOException {
        String symbol = "rote_" + artifact + "_0";
        String row = "[\"jar\",\"dep/Choice\",\"choose\",\"(I)I\",\"" + symbol + "\"]\n";
        byte[] functions = row.repeat(duplicate ? 2 : 1).getBytes(StandardCharsets.UTF_8);
        byte[] graphs = (symbol + "\t(I)I\tParameter:0\tReturn:0\n").getBytes(StandardCharsets.US_ASCII);
        byte[] portable = {0x42, 0x43, (byte) 0xc0, (byte) 0xde};
        byte[] manifest = """
                        {"format":"rote-jvm-methods-v1","release":25,"artifact":"%s","graphs":1,
                         "graphFormat":"graal-scalar-v1","analysisFormat":"scalar-return-v1",
                         "functions":"%s","graphDigest":"%s","bitcode":{"portable":"%s"}}
                        """.formatted(artifact, digest(functions), digest(graphs), digest(portable)).getBytes(StandardCharsets.UTF_8);
        if (corrupt) {
            graphs[0] = 'x';
        }
        Path pack = Files.createTempFile(temporary.getRoot().toPath(), "dep-", "-rote-methods.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(pack))) {
            entry(out, "META-INF/rote/manifest.json", manifest);
            entry(out, "META-INF/rote/functions.jsonl", functions);
            entry(out, "META-INF/rote/graphs.tsv", graphs);
            entry(out, "META-INF/rote/portable.bc", portable);
        }
        return pack;
    }

    @Test
    public void standaloneMethodsRequireAnExactArtifactAndUnambiguousIndex() throws IOException {
        Path binary = jar(new byte[]{1}, null, null);
        String artifact = RoteDependency.binaryDigest(binary);
        Path path = methodPack(artifact, false, false);
        var budget = new AtomicLong(8192);
        var methods = RoteMethodPack.read(path, artifact, false, budget);
        String key = "Ldep/Choice;.choose(I)I";
        Assert.assertEquals("(I)I", methods.lookup(key).descriptor());
        Assert.assertEquals(Set.of("Ldep/Choice;"), methods.dependency(binary, artifact).owners());
        Assert.assertNull(RoteMethodPack.read(methodPack(artifact, true, false), artifact, false, budget).lookup(key));
        Assert.assertThrows(IOException.class, () -> RoteMethodPack.read(path, "0".repeat(64), false, budget));
        Assert.assertThrows(IOException.class, () -> RoteMethodPack.read(path, artifact, true, budget));
        Assert.assertThrows(IOException.class, () -> RoteMethodPack.read(path, artifact, false, new AtomicLong(1)));
        Path corrupt = methodPack(artifact, false, true);
        Assert.assertThrows(IOException.class, () -> RoteMethodPack.read(corrupt, artifact, false, budget));
    }

    private static byte[] facts(String binding, String extra) {
        return """
                        {"format":"rote-jvm-native-v1","release":"%d","artifact":"%s","declarations":{
                            "dep.Choice|class":{"kind":"class","path":"dep.Choice"},
                            "dep.Impostor|class":{"kind":"class","path":"dep.Impostor"}
                        },"extra":%s}
                        """.formatted(Runtime.version().feature(), binding, extra).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void ownersRequireBothDeclarationsAndJarEntries() throws IOException {
        byte[] code = {1, 2, 3};
        Path original = jar(code, null, null);
        Assert.assertNull(RoteDependency.read(original));
        String binding = binding(original);
        Path actual = jar(code, binding, facts(binding, "\"" + "[".repeat(100) + "\""));
        var index = RoteDependency.read(actual);
        Assert.assertNotNull(index);
        Assert.assertEquals(Set.of("Ldep/Choice;"), index.owners());
        Assert.assertTrue(index.matches(actual.toUri().toURL()));
        Assert.assertFalse(index.matches(original.toUri().toURL()));
        Assert.assertFalse(index.matches(null));
        Assert.assertNotEquals(index.key(), RoteDependency.read(jar(code, binding, facts(binding, "null"))).key());
    }

    @Test
    public void indexedClassDirectoryRequiresTheCurrentClassSet() throws IOException {
        byte[] code = {1, 2, 3};
        String digest = binding(jar(code, null, null));
        Path root = temporary.newFolder("classes").toPath();
        Path metadata = Files.createDirectories(root.resolve("META-INF/rote"));
        Path file = Files.createDirectories(root.resolve("dep")).resolve("Choice.class");
        Files.write(file, code);
        Files.write(metadata.resolve("facts.json"), facts(digest, "null"));
        Files.writeString(metadata.resolve("artifact.sha256"), digest + "\n");
        var index = RoteDependency.read(root);
        Assert.assertEquals(Set.of("Ldep/Choice;"), index.owners());
        Assert.assertTrue(index.matches(root.toUri().toURL()));
        Files.write(file, new byte[]{4});
        Assert.assertThrows(IOException.class, () -> RoteDependency.read(root));
    }

    @Test
    public void explicitClassifiersTakePrecedenceAndAmbiguityIsRejected() throws IOException {
        Path home = temporary.newFolder("sdk").toPath();
        Path binary = temporary.newFile("library.jar").toPath();
        String classifier = "library-rote-index.jar";
        Path bundled = Files.createFile(home.resolve(classifier));
        Path listed = Files.createFile(temporary.newFolder("first").toPath().resolve(classifier));
        Path other = Files.createFile(temporary.newFolder("second").toPath().resolve(classifier));
        Assert.assertEquals(bundled, new RoteClassifiers(List.of(), home).find(binary, RoteClassifiers.INDEX));
        Assert.assertEquals(listed, new RoteClassifiers(List.of(listed), home).find(binary, RoteClassifiers.INDEX));
        var conflict = new RoteClassifiers(List.of(listed, other), home);
        Assert.assertThrows(IOException.class, () -> conflict.find(binary, RoteClassifiers.INDEX));
        Path sibling = Files.createFile(binary.resolveSibling(classifier));
        Assert.assertEquals(sibling, conflict.find(binary, RoteClassifiers.INDEX));
    }

    @Test
    public void rejectsStaleOrMalformedDeclarations() throws IOException {
        byte[] code = {4, 5, 6};
        String binding = binding(jar(code, null, null));
        Path stale = jar(new byte[]{7}, binding, facts(binding, "null"));
        Assert.assertThrows(IOException.class, () -> RoteDependency.read(stale));
        Path nested = jar(code, binding, facts(binding, "[".repeat(100) + "]".repeat(100)));
        Assert.assertThrows(IOException.class, () -> RoteDependency.read(nested));
        Path malformed = jar(code, binding, new byte[]{(byte) 0xff});
        Assert.assertThrows(IOException.class, () -> RoteDependency.read(malformed));
    }

    private static boolean supported(int... instructions) {
        var code = new byte[instructions.length];
        for (int i = 0; i < instructions.length; i++) {
            code[i] = (byte) instructions[i];
        }
        return PlatformGraphCache.supportedDependencyCode(code);
    }

    @Test
    public void restrictsDependencyLeavesBeforeResolution() {
        Assert.assertTrue(supported(Bytecodes.ILOAD_0, Bytecodes.ICONST_2, Bytecodes.IMUL, Bytecodes.IRETURN));
        Assert.assertTrue(supported(Bytecodes.ALOAD_0, Bytecodes.GETFIELD, 0, 1, Bytecodes.IRETURN));
        Assert.assertTrue(supported(Bytecodes.ALOAD_0, Bytecodes.ILOAD_1, Bytecodes.PUTFIELD, 0, 1, Bytecodes.RETURN));
        Assert.assertFalse(supported());
        Assert.assertFalse(supported(Bytecodes.GETFIELD, 0));
        Assert.assertFalse(supported(Bytecodes.WIDE));
        for (int op : new int[]{Bytecodes.INVOKEVIRTUAL, Bytecodes.INVOKEINTERFACE, Bytecodes.INVOKESTATIC, Bytecodes.INVOKESPECIAL,
                        Bytecodes.INVOKEDYNAMIC, Bytecodes.GETSTATIC, Bytecodes.PUTSTATIC, Bytecodes.NEW, Bytecodes.LDC, Bytecodes.LDC_W, Bytecodes.LDC2_W,
                        Bytecodes.TABLESWITCH, Bytecodes.LOOKUPSWITCH, Bytecodes.MONITORENTER, Bytecodes.CHECKCAST, Bytecodes.INSTANCEOF}) {
            Assert.assertFalse("opcode " + op, supported(op, 0, 1, 0, 0, Bytecodes.RETURN));
        }
    }
}
