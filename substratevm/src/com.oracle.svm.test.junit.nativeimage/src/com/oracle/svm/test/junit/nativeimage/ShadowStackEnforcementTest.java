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
package com.oracle.svm.test.junit.nativeimage;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.word.Pointer;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoEpilogue;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions.NoPrologue;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Checks that an image built with {@code -H:CFI=HW} is protected by a CET shadow stack when one is
 * active: a child process (this image, started with {@code --run-explicit} for this test only)
 * overwrites a return address on the stack and returns.
 * <ul>
 * <li>With an active shadow stack, the return must fault (SIGSEGV with si_code SEGV_CPERR).</li>
 * <li>Without one (glibc does not enable shadow stacks by default; start the test with
 * {@code GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK} on a CPU and kernel with user shadow stacks), the
 * hijacked return must reach its target, which shows that the attack itself works.</li>
 * </ul>
 * Also checks {@code -XX:+RequireShadowStack}. Ignored in images built without {@code -H:CFI=HW}.
 */
public class ShadowStackEnforcementTest {
    private static final String CHILD_PROPERTY = "svm.test.shadowStackEnforcementChild";
    private static final String STATUS_CHILD_PROPERTY = "svm.test.shadowStackStatusChild";
    private static final int HIJACKED_EXIT_CODE = 42;
    /** si_code SEGV_CPERR: a control protection fault raised by the shadow stack. */
    private static final int SEGV_CPERR = 10;

    /** Initialized at build time (see native-image.properties), as entry point literals must be. */
    static final class Landing {
        static final CEntryPointLiteral<CFunctionPointer> ENTRY = CEntryPointLiteral.create(ShadowStackEnforcementTest.class, "landing");
    }

    @Before
    public void setUp() {
        Assume.assumeTrue("Image not built with -H:CFI=HW", SubstrateControlFlowIntegrity.useShadowStack());
    }

    @Test
    public void testReturnAddressOverwrite() throws Exception {
        if (Boolean.getBoolean(CHILD_PROPERTY)) {
            hijackReturn(Landing.ENTRY.getFunctionPointer());
            System.out.println("hijacked return was not taken");
            return;
        }

        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-D" + CHILD_PROPERTY + "=true");
        command.add("--run-explicit");
        command.add(ShadowStackEnforcementTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();

        /* The child inherits the environment, so it gets a shadow stack if this process has one. */
        if (shadowStackActive()) {
            Assert.assertNotEquals("Hijacked return was taken despite an active shadow stack:\n" + output, HIJACKED_EXIT_CODE, exitCode);
            Assert.assertTrue("Child did not fail with a control protection fault (exit code " + exitCode + "):\n" + output,
                            output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ",") && output.contains("Control protection fault"));
            Assert.assertTrue("Diagnostics do not report the active shadow stack:\n" + output, output.contains("Shadow stack (-H:CFI=HW): active"));
        } else {
            Assert.assertEquals("Hijacked return did not reach its target without a shadow stack:\n" + output, HIJACKED_EXIT_CODE, exitCode);
        }
    }

    /**
     * {@code -XX:+RequireShadowStack} must enable the shadow stack (by re-executing the image with
     * {@code GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK}) where the CPU and kernel support it, and must
     * refuse to run otherwise.
     */
    @Test
    public void testRequireShadowStack() throws Exception {
        if (Boolean.getBoolean(STATUS_CHILD_PROPERTY)) {
            System.out.println("shadow stack active: " + shadowStackActive());
            return;
        }

        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        command.add("-XX:+RequireShadowStack");
        command.add("-D" + STATUS_CHILD_PROPERTY + "=true");
        command.add("--run-explicit");
        command.add(ShadowStackEnforcementTest.class.getName());
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().remove("GLIBC_TUNABLES");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();

        if (cpuSupportsShadowStack()) {
            Assert.assertEquals("Child failed:\n" + output, 0, exitCode);
            Assert.assertTrue("Shadow stack not enabled:\n" + output, output.contains("shadow stack active: true"));
        } else {
            Assert.assertEquals("Child did not refuse to run:\n" + output, 1, exitCode);
            Assert.assertTrue(output, output.contains("Error: -XX:+RequireShadowStack"));
        }
    }

    /** Whether the CPU and the kernel support user shadow stacks. */
    private static boolean cpuSupportsShadowStack() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
            if (line.startsWith("flags")) {
                return List.of(line.substring(line.indexOf(':') + 1).trim().split("\\s+")).contains("user_shstk");
            }
        }
        return false;
    }

    /** Whether the kernel reports an enabled shadow stack for this process. */
    private static boolean shadowStackActive() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("x86_Thread_features:")) {
                return List.of(line.substring(line.indexOf(':') + 1).trim().split("\\s+")).contains("shstk");
            }
        }
        return false;
    }

    /** Replaces this method's return address with {@code target}, then returns. */
    @NeverInline("Needs its own frame and return address.")
    @Uninterruptible(reason = "Writes its own return address.")
    private static void hijackReturn(CodePointer target) {
        Pointer sp = KnownIntrinsics.readCallerStackPointer();
        FrameAccess.singleton().writeReturnAddress(CurrentIsolate.getCurrentThread(), sp, target);
    }

    /** Reached only through the hijacked return: exits at once, the stack is not usable. */
    @CEntryPoint(include = CEntryPoint.NotIncludedAutomatically.class, publishAs = CEntryPoint.Publish.NotPublished)
    @CEntryPointOptions(prologue = NoPrologue.class, epilogue = NoEpilogue.class)
    @Uninterruptible(reason = "No thread state.")
    private static void landing() {
        exitImmediately(HIJACKED_EXIT_CODE);
    }

    @CFunction(value = "_exit", transition = CFunction.Transition.NO_TRANSITION)
    private static native void exitImmediately(int status);
}
