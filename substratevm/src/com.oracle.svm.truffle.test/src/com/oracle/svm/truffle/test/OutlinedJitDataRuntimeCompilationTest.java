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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.polyglot.Context;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.code.ImageCodeInfo;
import com.oracle.svm.core.compress.HeapBlobProfile;
import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.core.thread.ContinuationSupport;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.test.api.NativeImageBuildArgs;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

/**
 * The encoded graphs for runtime compilation are outlined into the jit role
 * ({@code .svm_outlined.jit}), and the deoptimization entry points of the image code into the deopt
 * role ({@code .svm_outlined.deopt}): both are mapped at the first compilation only, and without
 * either Truffle runs interpreter-only with one warning (or the image fails with
 * {@code -XX:OutlinedData=jit=require}). The degraded cases run in child processes started from a
 * copy of this image with a renamed section or missing sidecar.
 */
@NativeImageBuildArgs({
                "--macro:truffle",
                "-H:MaxRuntimeCompileMethods=2000",
                "--features=com.oracle.svm.truffle.test.OutlinedJitDataRuntimeCompilationTest$BuildTimeAvailabilityFeature",
})
public class OutlinedJitDataRuntimeCompilationTest {
    /**
     * A context pre-initialized at build time can make a call target hot, and Truffle then asks
     * {@link RuntimeCompilationSupport#isRuntimeCompilationDataAvailable()} during the image build,
     * before anything is outlined. It must not fail there (it threw "This can only be called during
     * runtime" for the deopt role); the image build fails otherwise.
     */
    public static final class BuildTimeAvailabilityFeature implements Feature {
        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            if (!RuntimeCompilationSupport.isRuntimeCompilationDataAvailable()) {
                throw new AssertionError("runtime compilation data must count as available during the image build");
            }
            if (ImageCodeInfo.getDeoptFrameInfoRole() != -1) {
                throw new AssertionError("nothing is outlined during the image build");
            }
        }
    }

    private static final String CHILD_PROPERTY = "svm.test.outlinedJitChild";
    private static final String MODE_FRESH = "fresh";
    private static final String MODE_MISSING = "missing";
    private static final String MODE_DEOPT = "deopt";
    private static final String WARNING = "Truffle compilations are disabled and Truffle runs interpreter-only";

    /** Whether the most recent execution of the root ran in compiled code. */
    static volatile boolean lastExecutionCompiled;

    /** Deoptimizes once when called with {@code true} after compilation. */
    static final class DeoptimizingRoot extends RootNode {
        DeoptimizingRoot() {
            super(null);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            boolean deoptimize = (Boolean) frame.getArguments()[0];
            int local = frame.getArguments().length * 7;
            if (deoptimize) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                lastExecutionCompiled = CompilerDirectives.inCompiledCode();
                return local + 1;
            }
            lastExecutionCompiled = CompilerDirectives.inCompiledCode();
            return local;
        }

        @Override
        public String getName() {
            return "outlined-deopt";
        }
    }

    static final class CompiledRoot extends RootNode {
        CompiledRoot() {
            super(null);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            lastExecutionCompiled = CompilerDirectives.inCompiledCode();
            return 42;
        }

        @Override
        public String getName() {
            return "outlined-jit";
        }
    }

    @Before
    public void setUp() {
        Assume.assumeTrue("Needs runtime compilation in a native image", ImageInfo.inImageRuntimeCode());
        Assume.assumeTrue("Image built without outlined data", OutlinedData.isEnabled());
    }

    private static String childMode() {
        return System.getProperty(CHILD_PROPERTY);
    }

    /** Calls a root with immediate compilation; returns whether it ran compiled. */
    private static boolean callUntilCompiled() {
        try (Context context = Context.newBuilder().allowExperimentalOptions(true) //
                        .option("engine.CompileImmediately", "true") //
                        .option("engine.BackgroundCompilation", "false") //
                        .option("engine.MultiTier", "false") //
                        .build()) {
            context.enter();
            try {
                CallTarget target = new CompiledRoot().getCallTarget();
                boolean compiled = false;
                for (int attempt = 0; attempt < 10 && !compiled; attempt++) {
                    Assert.assertEquals(42, target.call());
                    compiled = lastExecutionCompiled;
                }
                return compiled;
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void testCompilationMapsJitRole() throws Exception {
        String mode = childMode();
        if (mode != null && !mode.equals(MODE_FRESH)) {
            return;
        }
        if (MODE_FRESH.equals(mode)) {
            Assert.assertFalse("jit role mapped before the first compilation", OutlinedData.isRoleMapped(OutlinedData.ROLE_JIT));
            Assert.assertFalse("deopt role mapped before the first compilation", OutlinedData.isRoleMapped(OutlinedData.ROLE_DEOPT));
            FutureTask<Boolean> compilation = new FutureTask<>(OutlinedJitDataRuntimeCompilationTest::callUntilCompiled);
            Thread.startVirtualThread(compilation);
            Assert.assertTrue("virtual thread did not run compiled code", compilation.get());
        } else {
            Assert.assertTrue("root did not run in compiled code", callUntilCompiled());
        }
        Assert.assertTrue(RuntimeCompilationSupport.isRuntimeCompilationDataAvailable());
        Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_JIT));
        Assert.assertTrue("deopt role not mapped by the first compilation", OutlinedData.isRoleMapped(OutlinedData.ROLE_DEOPT));
        if (MODE_FRESH.equals(mode)) {
            String prefix = HeapBlobProfile.CHUNK + "\t" + HeapBlobProfile.GRAPH_ENCODINGS + "\t";
            var chunks = HeapBlobProfile.record().lines().filter(line -> line.startsWith(prefix)).toList();
            System.gc();
            if (HeapBlobProfile.isSupported()) {
                Assert.assertFalse("missing graph chunk records", chunks.isEmpty());
                Assert.assertTrue("GC lost a graph chunk record", HeapBlobProfile.record().lines().toList().containsAll(chunks));
            }
            Assert.assertTrue("compilation failed after collection", callUntilCompiled());
            System.out.println("jit role mapped at first compilation");
        }
    }

    @Test
    public void testJitRoleUnmappedAtStartup() throws Exception {
        if (childMode() != null) {
            return;
        }
        ChildResult result = runChild(Path.of(ProcessProperties.getExecutableName()), MODE_FRESH);
        Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
        Assert.assertTrue(result.output, result.output.contains("jit role mapped at first compilation"));
    }

    @Test
    public void testInterpreterOnlyWithoutJitRole() throws Exception {
        if (MODE_MISSING.equals(childMode())) {
            boolean compiled = callUntilCompiled();
            compiled |= callUntilCompiled();
            System.out.println("compiled without jit data: " + compiled);
            return;
        }
        if (childMode() != null) {
            return;
        }
        Path dir = Files.createTempDirectory("outlined-jit-test");
        Path copy = dir.resolve("image");
        try {
            Files.copy(Path.of(ProcessProperties.getExecutableName()), copy);
            if (!OutlinedData.usesSidecars()) {
                renameSection(copy, OutlinedData.getSectionName(OutlinedData.ROLE_JIT));
            }
            copy.toFile().setExecutable(true);

            ChildResult result = runChild(copy, MODE_MISSING);
            Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("compiled without jit data: false"));
            /* One warning per engine; the child creates two engines. */
            Assert.assertEquals(result.output, 2, result.output.split(WARNING, -1).length - 1);

            result = runChild(copy, MODE_MISSING, "-XX:OutlinedData=jit=require");
            Assert.assertNotEquals("Child did not fail with -XX:OutlinedData=jit=require:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("Fatal error: the outlined image data of role 'jit'"));
        } finally {
            Files.deleteIfExists(Path.of(copy + OutlinedData.getSectionName(OutlinedData.ROLE_JIT)));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(dir);
        }
    }

    /**
     * Deoptimizes compiled code to AOT deoptimization targets, whose frame information is read
     * from the outlined deopt role.
     */
    @Test
    public void testDeoptimizationReadsOutlinedFrames() {
        if (childMode() != null && !MODE_DEOPT.equals(childMode())) {
            return;
        }
        try (Context context = Context.newBuilder().allowExperimentalOptions(true) //
                        .option("engine.CompileImmediately", "true") //
                        .option("engine.BackgroundCompilation", "false") //
                        .option("engine.MultiTier", "false") //
                        .build()) {
            context.enter();
            try {
                CallTarget target = new DeoptimizingRoot().getCallTarget();
                boolean compiled = false;
                for (int attempt = 0; attempt < 10 && !compiled; attempt++) {
                    Assert.assertEquals(7, target.call(false));
                    compiled = lastExecutionCompiled;
                }
                Assert.assertTrue("root did not run in compiled code", compiled);
                Assert.assertEquals(8, target.call(true));
                Assert.assertFalse("did not deoptimize", lastExecutionCompiled);
                Assert.assertEquals(7, target.call(false));
            } finally {
                context.leave();
            }
        }
        if (OutlinedData.isRoleMapped(OutlinedData.ROLE_DEOPT)) {
            System.out.println("deoptimized with outlined deopt data");
        }
    }

    @Test
    public void testInterpreterOnlyWithoutDeoptRole() throws Exception {
        if (childMode() != null) {
            return;
        }
        Path dir = Files.createTempDirectory("outlined-deopt-test");
        Path copy = dir.resolve("image");
        try {
            Files.copy(Path.of(ProcessProperties.getExecutableName()), copy);
            if (OutlinedData.usesSidecars()) {
                String suffix = OutlinedData.getSectionName(OutlinedData.ROLE_JIT);
                Files.copy(Path.of(ProcessProperties.getExecutableName() + suffix), Path.of(copy + suffix));
            } else {
                renameSection(copy, OutlinedData.getSectionName(OutlinedData.ROLE_DEOPT));
            }
            copy.toFile().setExecutable(true);

            ChildResult result = runChild(copy, MODE_MISSING);
            Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("compiled without jit data: false"));
            Assert.assertTrue(result.output, result.output.contains("the deoptimization entry points of the image code"));

            result = runChild(Path.of(ProcessProperties.getExecutableName()), MODE_DEOPT);
            Assert.assertEquals("Child failed:\n" + result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("deoptimized with outlined deopt data"));
        } finally {
            Files.deleteIfExists(Path.of(copy + OutlinedData.getSectionName(OutlinedData.ROLE_JIT)));
            Files.deleteIfExists(copy);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testConcurrentFirstUse() throws Exception {
        if ("race".equals(childMode())) {
            if (Boolean.getBoolean("svm.test.requireContinuations")) {
                Assert.assertTrue("Expected continuation-backed virtual threads", ContinuationSupport.isSupported());
            }
            Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_JIT));
            CountDownLatch start = new CountDownLatch(1);
            List<FutureTask<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                FutureTask<Boolean> task = new FutureTask<>(() -> {
                    start.await();
                    Thread.yield();
                    return RuntimeCompilationSupport.isRuntimeCompilationDataAvailable();
                });
                tasks.add(task);
                Thread.startVirtualThread(task);
            }
            start.countDown();
            for (FutureTask<Boolean> task : tasks) {
                Assert.assertTrue(task.get(30, TimeUnit.SECONDS));
            }
            System.gc();
            Assert.assertTrue(callUntilCompiled());
            System.out.println("compiled after concurrent mapping");
        } else if (childMode() == null) {
            ChildResult result = runChild(Path.of(ProcessProperties.getExecutableName()), "race", "-Dsvm.test.requireContinuations=" + Boolean.getBoolean("svm.test.requireContinuations"));
            Assert.assertEquals(result.output, 0, result.exitCode);
            Assert.assertTrue(result.output, result.output.contains("compiled after concurrent mapping"));
        }
    }

    @Test
    public void testSidecarMappingPolicy() throws Exception {
        if (!OutlinedData.usesSidecars()) {
            return;
        }
        if ("map".equals(childMode())) {
            System.out.println("graph mapping available: " + RuntimeCompilationSupport.isGraphEncodingAvailable());
            return;
        }
        if (childMode() != null) {
            return;
        }
        Path dir = Files.createTempDirectory("sidecar-verification");
        Path copy = dir.resolve("image");
        String suffix = OutlinedData.getSectionName(OutlinedData.ROLE_JIT);
        Path file = Path.of(copy + suffix);
        try {
            Files.copy(Path.of(ProcessProperties.getExecutableName()), copy);
            copy.toFile().setExecutable(true);
            byte[] bytes = Files.readAllBytes(Path.of(ProcessProperties.getExecutableName() + suffix));
            bytes[bytes.length - 1] ^= 1;
            Files.write(file, bytes);
            checkMapping(copy, "lazy", true);
            checkMapping(copy, "eager,jit=lazy", true);
            checkMapping(copy, "lazy,jit=eager", false);
            bytes[OutlinedData.HEADER_ROLE] ^= 1;
            Files.write(file, bytes);
            checkMapping(copy, "lazy", false);
            bytes[OutlinedData.HEADER_ROLE] ^= 1;
            bytes[OutlinedData.HEADER_IMAGE_ID] ^= 1;
            Files.write(file, bytes);
            checkMapping(copy, "lazy", false);
            bytes[OutlinedData.HEADER_IMAGE_ID] ^= 1;
            Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 1));
            checkMapping(copy, "lazy", false);
            Files.write(file, new byte[OutlinedData.SIDECAR_HEADER_SIZE - 1]);
            checkMapping(copy, "lazy", false);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(copy);
            Files.deleteIfExists(dir);
        }
    }

    private static void checkMapping(Path copy, String policy, boolean expected) throws Exception {
        ChildResult result = runChild(copy, "map", "-XX:OutlinedDataVerification=" + policy);
        Assert.assertEquals(result.output, 0, result.exitCode);
        Assert.assertTrue(result.output, result.output.contains("graph mapping available: " + expected));
    }

    private record ChildResult(int exitCode, String output) {
    }

    private static ChildResult runChild(Path executable, String mode, String... options) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(List.of(options));
        command.add("-D" + CHILD_PROPERTY + "=" + mode);
        command.add("--run-explicit");
        command.add(OutlinedJitDataRuntimeCompilationTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        return new ChildResult(process.waitFor(), output);
    }

    /** Renames the section, as if a tool removed it from the image file. */
    private static void renameSection(Path image, String sectionName) throws IOException {
        byte[] bytes = Files.readAllBytes(image);
        ByteBuffer elf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long shoff = elf.getLong(0x28);
        int shentsize = elf.getShort(0x3A) & 0xFFFF;
        int shnum = elf.getShort(0x3C) & 0xFFFF;
        int shstrndx = elf.getShort(0x3E) & 0xFFFF;
        int strings = (int) elf.getLong((int) (shoff + (long) shstrndx * shentsize) + 0x18);
        byte[] name = (sectionName + "\0").getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < shnum; i++) {
            int nameOffset = strings + elf.getInt((int) (shoff + (long) i * shentsize));
            boolean match = nameOffset >= 0 && nameOffset + name.length <= bytes.length;
            for (int j = 0; match && j < name.length; j++) {
                match = bytes[nameOffset + j] == name[j];
            }
            if (match) {
                bytes[nameOffset + name.length - 2] ^= 0x20;
                Files.write(image, bytes);
                return;
            }
        }
        Assert.fail("Section " + sectionName + " not found in " + image);
    }
}
