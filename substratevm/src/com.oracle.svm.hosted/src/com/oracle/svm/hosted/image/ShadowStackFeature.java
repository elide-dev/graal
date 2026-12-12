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
package com.oracle.svm.hosted.image;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.graalvm.nativeimage.Platform;

import com.oracle.svm.core.LinkerInvocation;
import com.oracle.svm.core.ShadowStackLimitations;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.deopt.DeoptimizationSupport;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.AfterImageWriteAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.c.util.FileUtils;
import com.oracle.svm.hosted.image.ELFGNUPropertyNote.Input;
import com.oracle.svm.hosted.pltgot.PLTGOTOptions;
import com.oracle.svm.shared.c.libc.GLibC;
import com.oracle.svm.shared.c.libc.LibCBase;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.SubstrateOptionsParser;
import com.oracle.svm.shared.util.ReflectionUtil;

/**
 * Build-time support for hardware shadow stacks ({@code -H:CFI=HW} on AMD64, see
 * {@link SubstrateControlFlowIntegrity#useShadowStack()}): rejects configurations that are not
 * supported yet, and verifies that the linked image is marked as shadow stack compatible.
 *
 * The image object file carries the GNU property {@code x86 feature: SHSTK} (see
 * {@code NativeImage.addELFGNUPropertyNote}). The linker keeps the property only if every linked
 * relocatable object has it, and glibc enables the shadow stack only for marked executables. A
 * single unmarked object (a JDK or user static library, for example) therefore silently turns the
 * protection off, so the build fails instead and names the unmarked objects. The check reads the
 * ELF files itself and does not depend on linker options such as {@code -z cet-report}. The
 * linker option {@code -z shstk}, which forces the property regardless of the inputs, is never
 * passed.
 */
@AutomaticallyRegisteredFeature
public class ShadowStackFeature implements InternalFeature {

    @Override
    public void duringSetup(DuringSetupAccess access) {
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return;
        }
        String option = optionName();
        UserError.guarantee(Platform.includedIn(Platform.LINUX.class) && LibCBase.targetLibCIs(GLibC.class),
                        "%s (shadow stacks) requires Linux with glibc: glibc enables the shadow stack at startup.", option);
        /*
         * Deoptimization must not write return addresses: a patched return address does not match
         * its shadow stack entry (see Deoptimizer.patchesReturnAddresses, which the option implies).
         */
        UserError.guarantee(!Deoptimizer.Options.DeoptPatchReturnAddresses.hasBeenSet() || !Deoptimizer.Options.DeoptPatchReturnAddresses.getValue(),
                        "%s (shadow stacks) requires deoptimization without return address patching and cannot be combined with %s.", option,
                        SubstrateOptionsParser.commandArgument(Deoptimizer.Options.DeoptPatchReturnAddresses, "+"));
        checkNotYetSupported(option);
    }

    /**
     * The backend emits code that reads and writes the {@link ContinuationShadowStack} thread
     * locals around every call that leaves Java (see {@code AMD64ShadowStackOps}), in every image
     * with continuation shadow stacks, also in images whose Java code never reaches
     * {@link ContinuationShadowStack}. Thread locals are only laid out if they are reachable, so
     * register them here; otherwise compiling such a call fails because the thread local has no
     * offset.
     */
    private static final String[] BACKEND_THREAD_LOCALS = {"slotTopTL", "slotBoundTL", "realBoundTL", "threadTokenTL", "offSlotTokenTL", "offSlotSspTL", "offSlotTopTL", "offSlotBoundTL"};

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        if (!ContinuationShadowStack.enabled()) {
            return;
        }
        BeforeAnalysisAccessImpl access = (BeforeAnalysisAccessImpl) a;
        for (String name : BACKEND_THREAD_LOCALS) {
            access.registerAsAccessed(ReflectionUtil.lookupField(ContinuationShadowStack.class, name));
        }
    }

    /**
     * The temporary limitations listed in {@link ShadowStackLimitations}. Continuations are not
     * checked here: they are disabled instead, see
     * {@link SubstrateControlFlowIntegrity#continuationsSupported()}.
     */
    private static void checkNotYetSupported(String option) {
        UserError.guarantee(ShadowStackLimitations.DEOPTIMIZATION_SUPPORTED || !DeoptimizationSupport.enabled(),
                        "Deoptimization (runtime compilation, for example Truffle) is not supported with %s (shadow stacks) yet.", option);
        UserError.guarantee(ShadowStackLimitations.LAYERED_IMAGES_SUPPORTED || !ImageLayerBuildingSupport.buildingImageLayer(),
                        "Layered images are not supported with %s (shadow stacks) yet.", option);
        UserError.guarantee(ShadowStackLimitations.PLT_GOT_SUPPORTED || !PLTGOTOptions.EnablePLTGOT.getValue(),
                        "Calls through the PLT/GOT (%s) are not supported with %s (shadow stacks) yet.", SubstrateOptionsParser.commandArgument(PLTGOTOptions.EnablePLTGOT, "+"), option);
    }

    @Override
    public void afterImageWrite(AfterImageWriteAccess a) {
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return;
        }
        LinkerInvocation linkerInvocation = ((AfterImageWriteAccessImpl) a).getLinkerInvocation();
        if (linkerInvocation == null) {
            return;
        }
        Path image = linkerInvocation.getOutputFile();
        OptionalInt features;
        try {
            features = ELFGNUPropertyNote.readX86Feature1And(Files.readAllBytes(image));
        } catch (IOException | IllegalArgumentException e) {
            throw UserError.abort(e, "%s: cannot read the GNU property note of %s: %s", optionName(), image, e.getMessage());
        }
        if (new Input(image.toString(), features).has(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_SHSTK)) {
            return;
        }
        List<String> unmarked = findUnmarkedInputs(linkerInvocation);
        StringBuilder message = new StringBuilder();
        message.append(String.format("%s (shadow stacks): the linked image %s is not marked as shadow stack compatible. " +
                        "The linker drops the GNU property 'x86 feature: SHSTK' if any linked object lacks it, and glibc then runs the image without a shadow stack.%n", optionName(), image));
        if (unmarked.isEmpty()) {
            message.append(String.format("Could not determine the unmarked objects from the linker trace. Check the linker inputs with 'readelf -n'.%n"));
        } else {
            message.append(String.format("Objects without the property:%n"));
            for (String input : unmarked) {
                message.append("  ").append(input).append(System.lineSeparator());
            }
            String javaHome = System.getProperty("java.home");
            if (javaHome != null && unmarked.stream().anyMatch(input -> input.startsWith(Path.of(javaHome).toString()))) {
                message.append(String.format("Static libraries of this GraalVM/JDK distribution are among them: it was not built with -fcf-protection.%n"));
            }
        }
        message.append("Compile C and C++ code with -fcf-protection=return (or =full). Assembly files need the property note (include <cet.h> when __CET__ is defined). " +
                        "Check a file with 'readelf -n <file>': it must report 'x86 feature: SHSTK' for every object.");
        try {
            /* Do not leave an unprotected image behind under the requested name. */
            Files.deleteIfExists(image);
        } catch (IOException e) {
            message.append(String.format("%nThe unmarked image could not be deleted: %s", e.getMessage()));
        }
        throw UserError.abort("%s", message);
    }

    private static String optionName() {
        return SubstrateOptionsParser.commandArgument(SubstrateControlFlowIntegrity.Options.CFI, SubstrateControlFlowIntegrity.CFIOptions.HW.name());
    }

    /** {@code archive(member)}, as printed by GNU ld (2.3x and later) and lld with {@code -t -t}. */
    private static final Pattern ARCHIVE_MEMBER = Pattern.compile("^(.*)\\(([^()]+)\\)$");
    /** {@code (archive)member}, as printed by older GNU ld versions. */
    private static final Pattern OLD_ARCHIVE_MEMBER = Pattern.compile("^\\(([^()]+)\\)(.+)$");

    /**
     * Runs the linker command again with {@code -Wl,-t,-t}, which prints every input file and every
     * archive member it pulls in, into a throw-away output file, and returns the relocatable
     * objects among them that are not marked.
     */
    private static List<String> findUnmarkedInputs(LinkerInvocation linkerInvocation) {
        List<String> command = new ArrayList<>(linkerInvocation.getCommand());
        int outputIndex = command.indexOf("-o");
        Path traceOutput = linkerInvocation.getTempDirectory().resolve("shadow-stack-trace.out");
        if (outputIndex < 0 || outputIndex + 1 >= command.size()) {
            return List.of();
        }
        command.set(outputIndex + 1, traceOutput.toString());
        command.add("-Wl,-t,-t");
        List<String> lines;
        try {
            ProcessBuilder pb = FileUtils.prepareCommand(command, linkerInvocation.getTempDirectory());
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try (InputStream inputStream = process.getInputStream()) {
                lines = FileUtils.readAllLines(inputStream);
            }
            process.waitFor();
        } catch (IOException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }

        Set<String> unmarked = new LinkedHashSet<>();
        Map<Path, List<Input>> archives = new HashMap<>();
        for (String line : lines) {
            String entry = line.trim();
            Matcher m = ARCHIVE_MEMBER.matcher(entry);
            Matcher old = OLD_ARCHIVE_MEMBER.matcher(entry);
            try {
                boolean newFormat = m.matches();
                if (newFormat || old.matches()) {
                    String archiveName = newFormat ? m.group(1) : old.group(1);
                    String memberName = newFormat ? m.group(2) : old.group(2);
                    Path archive = linkerInvocation.getTempDirectory().resolve(archiveName);
                    if (!Files.isRegularFile(archive)) {
                        continue;
                    }
                    List<Input> members = archives.computeIfAbsent(archive.normalize(), ShadowStackFeature::readOrEmpty);
                    String suffix = "(" + memberName + ")";
                    for (Input member : members) {
                        if (member.name().endsWith(suffix) && !member.has(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_SHSTK)) {
                            unmarked.add(member.name());
                        }
                    }
                } else if (!entry.isEmpty()) {
                    Path file = linkerInvocation.getTempDirectory().resolve(entry);
                    if (!Files.isRegularFile(file) || archives.containsKey(file.normalize())) {
                        continue;
                    }
                    byte[] bytes = Files.readAllBytes(file);
                    if (ELFGNUPropertyNote.isRelocatableObject(bytes)) {
                        Input input = new Input(file.normalize().toString(), ELFGNUPropertyNote.readX86Feature1And(bytes));
                        if (!input.has(ELFGNUPropertyNote.GNU_PROPERTY_X86_FEATURE_1_SHSTK)) {
                            unmarked.add(input.name());
                        }
                    }
                }
            } catch (IOException | IllegalArgumentException e) {
                /* Not a file name (linker diagnostics; InvalidPathException), or not an x86-64 ELF object: skip. */
            }
        }
        try {
            Files.deleteIfExists(traceOutput);
        } catch (IOException e) {
            /* Best effort, the temporary directory is deleted anyway. */
        }
        return new ArrayList<>(unmarked);
    }

    private static List<Input> readOrEmpty(Path archive) {
        try {
            return ELFGNUPropertyNote.readArchiveOrObject(archive);
        } catch (IOException | IllegalArgumentException e) {
            return List.of();
        }
    }
}
