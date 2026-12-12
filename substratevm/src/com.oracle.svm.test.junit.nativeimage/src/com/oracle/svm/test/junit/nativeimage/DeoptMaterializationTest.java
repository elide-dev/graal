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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.function.CodePointer;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeClassInitialization;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.FrameAccess;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.FrameInfoQueryResult;
import com.oracle.svm.core.deopt.DeoptReturnStack;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.stack.JavaStackWalker;
import com.oracle.svm.core.stack.StackFrameVisitor;
import com.oracle.svm.graal.SubstrateGraalUtils;
import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompilationFeature;
import com.oracle.svm.graal.hosted.runtimecompilation.RuntimeCompilationFeature.AllowInliningPredicate.InlineDecision;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.guest.staging.c.function.InvokeJavaFunctionPointer;
import com.oracle.svm.guest.staging.core.code.CodeInfo;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.test.api.NativeImageBuildArgs;

import jdk.vm.ci.code.InstalledCode;

/**
 * Deoptimization of a runtime-compiled frame with inlined callees, which materializes several
 * deoptimization target frames. Without return address patching (see
 * {@link Deoptimizer#patchesReturnAddresses()}, implied by {@code -H:CFI=HW}), all but the
 * outermost of them return through the deoptimization return trampoline (see
 * {@link DeoptReturnStack}). The tests walk the stack, collect garbage, throw exceptions through the
 * materialized frames, and nest materializations; in child processes, they check that corrupted
 * deoptimization return stack entries are a fatal error and that an overwritten return address of
 * a materialized frame faults with an active shadow stack.
 */
@NativeImageBuildArgs({
                "--features=com.oracle.svm.test.junit.nativeimage.DeoptMaterializationTest$TestFeature",
                "-H:MaxRuntimeCompileMethods=1000",
                /* Let the loop in level3 be trivial, so that it is inlined for runtime compilation. */
                "-H:MaxNodesInTrivialMethod=40",
})
public class DeoptMaterializationTest {
    private static final String CHILD_PROPERTY = "svm.test.deoptMaterializationChild";
    private static final int HIJACKED_EXIT_CODE = 42;
    private static final int SEGV_CPERR = 10;

    /** Number of target frames that one deoptimization of {@link JitSubject#compute} creates. */
    static final int TARGET_FRAMES = 4;

    /** Build-time holder for the method prepared for runtime compilation. */
    public static final class Holder {
        SubstrateMethod compute;
    }

    public static final class TestFeature implements Feature {
        public TestFeature() {
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, TestFeature.class, false,
                            "org.graalvm.nativeimage.builder",
                            "com.oracle.svm.graal", "com.oracle.svm.graal.hosted.runtimecompilation", "com.oracle.svm.hosted",
                            "com.oracle.svm.core", "com.oracle.svm.core.code", "com.oracle.svm.core.deopt", "com.oracle.svm.core.stack");
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, TestFeature.class, false, "org.graalvm.nativeimage.guest.staging", "com.oracle.svm.guest.staging.core.graal",
                            "com.oracle.svm.guest.staging.core.code", "com.oracle.svm.guest.staging.c.function");
            ModuleSupport.accessPackagesToClass(ModuleSupport.Access.EXPORT, TestFeature.class, false, "jdk.internal.vm.ci", "jdk.vm.ci.code");
        }

        @Override
        public List<Class<? extends Feature>> getRequiredFeatures() {
            return List.of(RuntimeCompilationFeature.class);
        }

        @Override
        public void beforeAnalysis(BeforeAnalysisAccess a) {
            BeforeAnalysisAccessImpl config = (BeforeAnalysisAccessImpl) a;
            RuntimeClassInitialization.initializeAtBuildTime(Holder.class);
            RuntimeClassInitialization.initializeAtBuildTime(JitSubject.class);
            RuntimeClassInitialization.initializeAtBuildTime(TestException.class);
            Holder holder = new Holder();
            ImageSingletons.add(Holder.class, holder);
            RuntimeCompilationFeature rcf = RuntimeCompilationFeature.singleton();
            rcf.initializeRuntimeCompilationForTesting(config);
            /* Inline the levels of the subject, but nothing else: the hooks stay calls. */
            rcf.registerAllowInliningPredicate((b, root, target) -> target.getDeclaringClass().toJavaName().equals(JitSubject.class.getName()) &&
                            target.getName().startsWith("level") ? InlineDecision.INLINE : InlineDecision.INLINING_DISALLOWED);
            try {
                holder.compute = rcf.prepareMethodForRuntimeCompilation(JitSubject.class.getMethod("compute", int.class), config);
            } catch (NoSuchMethodException e) {
                throw new AssertionError(e);
            }
        }
    }

    @SuppressWarnings("serial")
    public static final class TestException extends RuntimeException {
        final int value;

        TestException(int value) {
            super(null, null, false, false);
            this.value = value;
        }
    }

    /**
     * Compiled at image run time: {@link #level1}, {@link #level2} and {@link #level3} are inlined
     * (see {@link TestFeature}), so the compiled frame of {@link #compute} has
     * {@link #TARGET_FRAMES} virtual frames at the call of {@link Hooks#hook}.
     */
    public static final class JitSubject {
        public static int compute(int x) {
            try {
                return level1(x) + 1;
            } catch (TestException e) {
                return -e.value;
            }
        }

        static int level1(int x) {
            return level2(x + 1) * 2;
        }

        static int level2(int x) {
            return level3(x + 2) + 3;
        }

        /**
         * Calls {@link Hooks#hook} twice from a single call site: methods with one invoke are
         * inlined (see {@code -H:MaxNodesInTrivialMethod}). The first call deoptimizes, the second
         * runs in the materialized target frame.
         */
        static int level3(int x) {
            int a = x;
            for (int i = 0; i < 2; i++) {
                a = Hooks.hook(a, i);
            }
            return a + 5;
        }
    }

    static int expected(int x) {
        return 2 * (x + 3 + 5 + 3) + 1;
    }

    enum Mode {
        NONE,
        LAZY,
        EAGER
    }

    interface AfterDeopt {
        void run(int value);
    }

    public static final class Hooks {
        static Mode mode = Mode.NONE;
        static AfterDeopt afterDeopt = v -> {
        };
        static int inliningDepth;
        static String inlinedMethods;

        /** Deoptimizes the runtime-compiled frame that called {@link #hook}. */
        @NeverInline("Must remain a separate AOT frame.")
        static int deoptHere(int a) {
            if (mode != Mode.NONE) {
                FindRuntimeFrame runtimeFrame = new FindRuntimeFrame();
                JavaStackWalker.walkCurrentThread(KnownIntrinsics.readStackPointer(), runtimeFrame);
                assertTrue("runtime-compiled frame not found", runtimeFrame.sp.isNonNull());
                inliningDepth = runtimeFrame.inliningDepth;
                inlinedMethods = Arrays.toString(runtimeFrame.methodNames);
                if (mode == Mode.EAGER) {
                    Deoptimizer.deoptimizeFrameEagerly(runtimeFrame.sp, false, null);
                } else {
                    Deoptimizer.deoptimizeFrame(runtimeFrame.sp, false, null);
                }
            }
            return a;
        }

        @NeverInline("Must remain a separate AOT frame directly below the runtime-compiled frame.")
        static int hook(int a, int i) {
            return i == 0 ? deoptHere(a) : afterDeopt(a);
        }

        /** Called by the materialized target frame of {@link JitSubject#level3}. */
        @NeverInline("Must remain a separate AOT frame.")
        static int afterDeopt(int a) {
            afterDeopt.run(a);
            return a;
        }
    }

    static final class FindRuntimeFrame extends StackFrameVisitor {
        Pointer sp = WordFactory.nullPointer();
        int inliningDepth;
        final String[] methodNames = new String[8];

        @Override
        protected boolean visitRegularFrame(Pointer frameSp, CodePointer frameIp, CodeInfo codeInfo) {
            if (!CodeInfoAccess.isAOTImageCode(codeInfo)) {
                sp = frameSp;
                for (FrameInfoQueryResult f = CodeInfoTable.lookupCodeInfoQueryResult(codeInfo, frameIp).getFrameInfo(); f != null; f = f.getCaller()) {
                    if (inliningDepth < methodNames.length) {
                        methodNames[inliningDepth] = f.getSourceMethodName();
                    }
                    inliningDepth++;
                }
                return false;
            }
            return true;
        }

        @Override
        protected boolean visitDeoptimizedFrame(Pointer originalSP, CodePointer deoptStubIP, DeoptimizedFrame deoptimizedFrame) {
            return true;
        }
    }

    /** Collects the stack pointers of frames whose return address slot holds the trampoline. */
    static final class TrampolineFrames extends StackFrameVisitor {
        final List<Long> sps = new ArrayList<>();
        boolean runtimeCompiledFrame;

        @Override
        protected boolean visitRegularFrame(Pointer frameSp, CodePointer frameIp, CodeInfo codeInfo) {
            if (!CodeInfoAccess.isAOTImageCode(codeInfo)) {
                runtimeCompiledFrame = true;
            }
            if (DeoptReturnStack.returnsThroughTrampoline(frameSp)) {
                sps.add(frameSp.rawValue());
            }
            return true;
        }

        @Override
        protected boolean visitDeoptimizedFrame(Pointer originalSP, CodePointer deoptStubIP, DeoptimizedFrame deoptimizedFrame) {
            return true;
        }
    }

    @NeverInline("Starts a stack walk in the caller frame.")
    static TrampolineFrames findTrampolineFrames() {
        TrampolineFrames v = new TrampolineFrames();
        JavaStackWalker.walkCurrentThread(KnownIntrinsics.readCallerStackPointer(), v);
        return v;
    }

    interface ComputeFn extends CFunctionPointer {
        @InvokeJavaFunctionPointer
        int invoke(int x);
    }

    private InstalledCode code;

    @Before
    public void compile() {
        code = SubstrateGraalUtils.compileAndInstall(ImageSingletons.lookup(Holder.class).compute);
        assertTrue(code.isValid());
        Hooks.mode = Mode.NONE;
        Hooks.afterDeopt = v -> {
        };
        Hooks.inliningDepth = 0;
    }

    @After
    public void invalidate() {
        Hooks.mode = Mode.NONE;
        if (code.isAlive()) {
            code.invalidate();
        }
    }

    int run(int x) {
        ComputeFn fn = WordFactory.pointer(code.getEntryPoint());
        return fn.invoke(x);
    }

    static boolean usesTrampoline() {
        return DeoptReturnStack.enabled();
    }

    /** Checks the state of the stack in the materialized frames; called from afterDeopt. */
    static void checkMaterializedFrames(int nesting) {
        assertTrue("callees not inlined: " + Hooks.inlinedMethods, Hooks.inliningDepth >= TARGET_FRAMES);
        TrampolineFrames frames = findTrampolineFrames();
        assertFalse("runtime-compiled frame still on the stack after deoptimization", frames.runtimeCompiledFrame);
        if (usesTrampoline()) {
            assertEquals("frames returning through the trampoline", nesting * (TARGET_FRAMES - 1), frames.sps.size());
            assertEquals("deoptimization return stack entries", nesting * (TARGET_FRAMES - 1), DeoptReturnStack.sizeForTesting());
        } else {
            assertEquals(0, frames.sps.size());
        }
        /* The stack trace must show all target frames, in order. */
        List<String> names = Arrays.stream(new Throwable().getStackTrace()).map(StackTraceElement::getMethodName).collect(Collectors.toList());
        int i = names.indexOf("level3");
        assertTrue(names.toString(), i > 0);
        assertEquals(names.toString(), List.of("level3", "level2", "level1", "compute"), names.subList(i, i + TARGET_FRAMES));
        List<String> walked = StackWalker.getInstance().walk(s -> s.map(StackWalker.StackFrame::getMethodName).collect(Collectors.toList()));
        i = walked.indexOf("level3");
        assertTrue(walked.toString(), i > 0);
        assertEquals(walked.toString(), List.of("level3", "level2", "level1", "compute"), walked.subList(i, i + TARGET_FRAMES));
        /* The GC walks the materialized frames. */
        System.gc();
    }

    /** The child process (see {@link #runChild}) runs this class, but only {@link #childMain}. */
    private static void assumeNotChild() {
        Assume.assumeTrue("child process", System.getProperty(CHILD_PROPERTY) == null);
    }

    private void deoptAndCheck(Mode mode) {
        assumeNotChild();
        int[] seen = new int[1];
        Hooks.mode = mode;
        Hooks.afterDeopt = v -> {
            seen[0]++;
            checkMaterializedFrames(1);
        };
        assertEquals(expected(7), run(7));
        assertEquals("afterDeopt calls", 1, seen[0]);
        assertTrue("callees not inlined: " + Hooks.inlinedMethods, Hooks.inliningDepth >= TARGET_FRAMES);
        if (usesTrampoline()) {
            assertEquals("deoptimization return stack not empty", 0, DeoptReturnStack.sizeForTesting());
        }
    }

    @Test
    public void lazyDeoptMaterializesInlinedFrames() {
        deoptAndCheck(Mode.LAZY);
    }

    @Test
    public void eagerDeoptMaterializesInlinedFrames() {
        deoptAndCheck(Mode.EAGER);
    }

    /** An exception thrown in the innermost target frame unwinds to a handler in the outermost. */
    @Test
    public void exceptionThroughMaterializedFrames() {
        assumeNotChild();
        for (Mode mode : new Mode[]{Mode.LAZY, Mode.EAGER}) {
            Hooks.mode = mode;
            Hooks.afterDeopt = v -> {
                checkMaterializedFrames(1);
                throw new TestException(v);
            };
            assertEquals(-(7 + 3), run(7));
            if (usesTrampoline()) {
                assertEquals("deoptimization return stack not empty", 0, DeoptReturnStack.sizeForTesting());
            }
        }
    }

    /**
     * Nested materializations: each innermost target frame calls the compiled code again, until
     * the deoptimization return stack has grown past its initial capacity. The innermost level
     * throws an exception that unwinds two materializations at once.
     */
    @Test
    public void nestedMaterializations() {
        assumeNotChild();
        int depth = 8;
        int[] nesting = new int[1];
        int[] maxNesting = new int[1];
        boolean[] caught = new boolean[1];
        Hooks.mode = Mode.LAZY;
        Hooks.afterDeopt = v -> {
            nesting[0]++;
            try {
                maxNesting[0] = Math.max(maxNesting[0], nesting[0]);
                checkMaterializedFrames(nesting[0]);
                if (nesting[0] == depth) {
                    throw new IllegalStateException("innermost");
                } else if (nesting[0] == depth - 2) {
                    try {
                        run(v);
                        throw new AssertionError("exception expected");
                    } catch (IllegalStateException e) {
                        caught[0] = true;
                        if (usesTrampoline()) {
                            assertEquals("entries of unwound frames", nesting[0] * (TARGET_FRAMES - 1), DeoptReturnStack.sizeForTesting());
                        }
                        checkMaterializedFrames(nesting[0]);
                    }
                } else {
                    assertEquals(expected(v), run(v));
                }
            } finally {
                nesting[0]--;
            }
        };
        assertEquals(expected(1), run(1));
        assertEquals(depth, maxNesting[0]);
        assertTrue(caught[0]);
        if (usesTrampoline()) {
            assertEquals("deoptimization return stack not empty", 0, DeoptReturnStack.sizeForTesting());
        }
    }

    // Negative tests, in child processes.

    enum Corruption {
        RETURN_ADDRESS,
        KEY,
        STACK_SLOT
    }

    @Test
    public void corruptedReturnAddressIsFatal() throws Exception {
        assumeNotChild();
        Assume.assumeTrue("deoptimization patches return addresses", usesTrampoline());
        String output = runChild(Corruption.RETURN_ADDRESS, 1);
        assertTrue(output, output.contains("the return address is not a deoptimization entry point"));
    }

    @Test
    public void corruptedKeyIsFatal() throws Exception {
        assumeNotChild();
        Assume.assumeTrue("deoptimization patches return addresses", usesTrampoline());
        String output = runChild(Corruption.KEY, 1);
        assertTrue(output, output.contains("no deoptimization return stack entry"));
    }

    /**
     * Overwrites the trampoline address in the return address slot of a materialized frame. With
     * an active shadow stack, the return faults; without, the hijacked return reaches its target.
     */
    @Test
    public void overwrittenReturnAddressFaults() throws Exception {
        assumeNotChild();
        Assume.assumeTrue("deoptimization patches return addresses", usesTrampoline());
        if (shadowStackActive()) {
            String output = runChild(Corruption.STACK_SLOT, -1);
            assertTrue(output, output.contains("si_signo: 11, si_code: " + SEGV_CPERR + ","));
        } else {
            runChild(Corruption.STACK_SLOT, HIJACKED_EXIT_CODE);
        }
    }

    /** Runs a corruption in a child process; {@code expectedExit} 1 means any failure but 42. */
    private static String runChild(Corruption corruption, int expectedExit) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(ProcessProperties.getExecutableName());
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-D" + CHILD_PROPERTY + "=" + corruption.name());
        command.add("--run-explicit");
        command.add(DeoptMaterializationTest.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();
        assertFalse("child did not reach the corruption:\n" + output, output.contains("child finished normally"));
        assertTrue("child did not corrupt:\n" + output, output.contains("child corrupted"));
        if (expectedExit == HIJACKED_EXIT_CODE) {
            assertEquals(output, HIJACKED_EXIT_CODE, exitCode);
        } else {
            assertNotEquals("hijacked return was taken:\n" + output, HIJACKED_EXIT_CODE, exitCode);
            assertNotEquals(output, 0, exitCode);
        }
        return output;
    }

    /** The child process: deoptimizes and corrupts the deoptimization return state. */
    @Test
    public void childMain() {
        String property = System.getProperty(CHILD_PROPERTY);
        Assume.assumeTrue("only run in a child process", property != null);
        Corruption corruption = Corruption.valueOf(property);
        Hooks.mode = Mode.LAZY;
        Hooks.afterDeopt = v -> corrupt(corruption);
        run(3);
        System.out.println("child finished normally");
    }

    @NeverInline("Starts a stack walk in the caller frame.")
    static void corrupt(Corruption corruption) {
        TrampolineFrames frames = findTrampolineFrames();
        assertEquals(TARGET_FRAMES - 1, frames.sps.size());
        /* The innermost frame that is returned into through the trampoline: level2. */
        Pointer sp = WordFactory.pointer(frames.sps.get(0));
        System.out.println("child corrupted " + corruption);
        System.out.flush();
        switch (corruption) {
            case RETURN_ADDRESS -> DeoptReturnStack.corruptInnermostEntryForTesting(ShadowStackEnforcementTest.Landing.ENTRY.getFunctionPointer().rawValue(), 0);
            case KEY -> DeoptReturnStack.corruptInnermostEntryForTesting(0, sp.rawValue() + 16);
            case STACK_SLOT -> overwriteReturnAddress(sp, ShadowStackEnforcementTest.Landing.ENTRY.getFunctionPointer());
        }
    }

    @Uninterruptible(reason = "Writes a return address.")
    private static void overwriteReturnAddress(Pointer sp, CodePointer target) {
        FrameAccess.singleton().unsafeReturnAddressLocation(sp).writeWord(0, target);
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
}
