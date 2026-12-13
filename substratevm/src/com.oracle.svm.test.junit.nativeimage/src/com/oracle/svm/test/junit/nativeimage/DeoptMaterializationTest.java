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
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.code.CodeInfoAccess;
import com.oracle.svm.core.code.CodeInfoTable;
import com.oracle.svm.core.code.FrameInfoQueryResult;
import com.oracle.svm.core.deopt.DeoptReturnStack;
import com.oracle.svm.core.deopt.DeoptimizedFrame;
import com.oracle.svm.core.deopt.Deoptimizer;
import com.oracle.svm.core.stack.JavaStackWalker;
import com.oracle.svm.core.stack.StackFrameVisitor;
import com.oracle.svm.core.thread.ContinuationShadowStack;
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
                /* Virtual threads with runtime-compiled frames, on continuation shadow stacks. */
                "-H:+VMContinuationsWithRuntimeCompilation",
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
                            "com.oracle.svm.core", "com.oracle.svm.core.code", "com.oracle.svm.core.deopt", "com.oracle.svm.core.stack", "com.oracle.svm.core.thread");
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
        /** Only finds the runtime-compiled frame. */
        PROBE,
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
        /** If positive, deoptHere first recurses this deep and deoptimizes from there. */
        static int deoptDepth;
        /** Whether the runtime-compiled frame was chained to another shadow stack segment. */
        static boolean runtimeFrameChained;
        /** The chain state (see ContinuationShadowStack.getChainState) where deoptHere ran. */
        static int chainStateAtDeopt;

        /** Deoptimizes the runtime-compiled frame that called {@link #hook}. */
        @NeverInline("Must remain a separate AOT frame.")
        static int deoptHere(int a) {
            if (mode != Mode.NONE && deoptDepth > 0) {
                return deepen(deoptDepth, a);
            }
            return deoptHere0(a);
        }

        @NeverInline("Recursion depth must be real.")
        static int deepen(int depth, int a) {
            if (depth > 0) {
                return deepen(depth - 1, a) + 0;
            }
            return deoptHere0(a);
        }

        @NeverInline("Must remain a separate AOT frame.")
        static int deoptHere0(int a) {
            if (mode != Mode.NONE) {
                FindRuntimeFrame runtimeFrame = new FindRuntimeFrame();
                JavaStackWalker.walkCurrentThread(KnownIntrinsics.readStackPointer(), runtimeFrame);
                assertTrue("runtime-compiled frame not found", runtimeFrame.sp.isNonNull());
                inliningDepth = runtimeFrame.inliningDepth;
                inlinedMethods = Arrays.toString(runtimeFrame.methodNames);
                assertTrue("caller of the runtime-compiled frame not found", runtimeFrame.callerSp.isNonNull());
                long rawReturnAddress = runtimeFrame.callerSp.readLong(-FrameAccess.returnAddressSize());
                runtimeFrameChained = ContinuationShadowStack.enabled() && ContinuationShadowStack.isChainedForTesting(rawReturnAddress, runtimeFrame.callerSp.rawValue());
                chainStateAtDeopt = ContinuationShadowStack.enabled() ? ContinuationShadowStack.getChainState() : 0;
                if (mode == Mode.PROBE) {
                    return a;
                }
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
        /** The stack pointer of the caller of the runtime-compiled frame. */
        Pointer callerSp = WordFactory.nullPointer();
        int inliningDepth;
        final String[] methodNames = new String[8];

        @Override
        protected boolean visitRegularFrame(Pointer frameSp, CodePointer frameIp, CodeInfo codeInfo) {
            if (sp.isNonNull()) {
                callerSp = frameSp;
                return false;
            }
            if (!CodeInfoAccess.isAOTImageCode(codeInfo)) {
                sp = frameSp;
                for (FrameInfoQueryResult f = CodeInfoTable.lookupCodeInfoQueryResult(codeInfo, frameIp).getFrameInfo(); f != null; f = f.getCaller()) {
                    if (inliningDepth < methodNames.length) {
                        methodNames[inliningDepth] = f.getSourceMethodName();
                    }
                    inliningDepth++;
                }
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
        Hooks.deoptDepth = 0;
        activeCode = code;
    }

    @After
    public void invalidate() {
        Hooks.mode = Mode.NONE;
        Hooks.deoptDepth = 0;
        activeCode = null;
        if (code.isAlive()) {
            code.invalidate();
        }
    }

    int run(int x) {
        ComputeFn fn = WordFactory.pointer(code.getEntryPoint());
        return fn.invoke(x);
    }

    /** The installed code, for virtual threads. */
    static volatile InstalledCode activeCode;

    static int runActive(int x) {
        ComputeFn fn = WordFactory.pointer(activeCode.getEntryPoint());
        return fn.invoke(x);
    }

    /** Calls the runtime-compiled code at the given recursion depth. */
    @NeverInline("Recursion depth must be real.")
    static int descend(int depth, int x) {
        if (depth > 0) {
            return descend(depth - 1, x) + 0;
        }
        return runActive(x);
    }

    /** Runs {@code body} in a virtual thread and rethrows what it throws. */
    static void inVirtualThread(Runnable body) {
        Throwable[] failure = new Throwable[1];
        Thread t = Thread.ofVirtual().unstarted(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failure[0] = e;
            }
        });
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
    }

    /**
     * Deoptimizes the runtime-compiled frame in a virtual thread with an active continuation
     * shadow stack: either the frame itself is chained (its return goes through the barrier), or a
     * frame deeper than it is chained (the runtime-compiled frame is below the barrier, on the
     * previous segment). The materialized frames return and unwind through the barrier.
     */
    private static void chainedDeopt(Mode mode, boolean chainedSelf, boolean throwing) {
        inVirtualThread(() -> {
            boolean chaining = SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActiveUnchecked();
            if (chaining) {
                assertTrue("not on a continuation shadow stack slot", ContinuationShadowStack.getCurrentSegmentBottomForTesting() != 0);
            }
            int depth = 0;
            if (chainedSelf) {
                /*
                 * Find a recursion depth at which the runtime-compiled frame is chained: its return
                 * address slot holds the barrier. The calls must be made from this frame, like the
                 * one below, so that the stack and shadow stack pointers are the same.
                 */
                depth = -1;
                Hooks.mode = Mode.PROBE;
                for (int d = 0; d < 2000 && depth < 0; d++) {
                    Hooks.runtimeFrameChained = false;
                    assertEquals(expected(7), descend(d, 7));
                    if (Hooks.runtimeFrameChained) {
                        depth = d;
                    }
                }
                Hooks.mode = Mode.NONE;
                if (chaining) {
                    assertTrue("no depth at which the runtime-compiled frame is chained", depth >= 0);
                } else {
                    depth = 300;
                }
            } else {
                Hooks.deoptDepth = 3000;
            }
            int[] seen = new int[1];
            Hooks.mode = mode;
            Hooks.afterDeopt = v -> {
                seen[0]++;
                checkMaterializedFrames(1);
                if (throwing) {
                    throw new TestException(v);
                }
            };
            Hooks.runtimeFrameChained = false;
            Hooks.chainStateAtDeopt = 0;
            int result = descend(depth, 7);
            assertEquals(throwing ? -(7 + 3) : expected(7), result);
            assertEquals("afterDeopt calls", 1, seen[0]);
            if (chaining) {
                assertEquals("runtime-compiled frame chained", chainedSelf, Hooks.runtimeFrameChained);
                assertTrue("chain state at the deoptimization: " + Hooks.chainStateAtDeopt, (Hooks.chainStateAtDeopt >> 4) >= 1);
                assertEquals("chain state after the return", 0, ContinuationShadowStack.getChainState());
            }
            if (usesTrampoline()) {
                assertEquals("deoptimization return stack not empty", 0, DeoptReturnStack.sizeForTesting());
            }
            Hooks.mode = Mode.NONE;
            Hooks.deoptDepth = 0;
            Hooks.afterDeopt = v -> {
            };
            /* The code is still installed: it runs again on the same segments. */
            assertEquals(expected(9), descend(depth, 9));
        });
        System.out.println("DMT chained mode=" + mode + " self=" + chainedSelf + " throwing=" + throwing + " chained=" + Hooks.runtimeFrameChained + " chainState=" + Hooks.chainStateAtDeopt);
    }

    @Test
    public void eagerDeoptOfChainedFrame() {
        assumeNotChild();
        chainedDeopt(Mode.EAGER, true, false);
        chainedDeopt(Mode.EAGER, true, true);
    }

    @Test
    public void lazyDeoptOfChainedFrame() {
        assumeNotChild();
        chainedDeopt(Mode.LAZY, true, false);
        chainedDeopt(Mode.LAZY, true, true);
    }

    @Test
    public void eagerDeoptBelowBarrier() {
        assumeNotChild();
        chainedDeopt(Mode.EAGER, false, false);
        chainedDeopt(Mode.EAGER, false, true);
    }

    @Test
    public void lazyDeoptBelowBarrier() {
        assumeNotChild();
        chainedDeopt(Mode.LAZY, false, false);
        chainedDeopt(Mode.LAZY, false, true);
    }

    /**
     * Measures how deep a deoptimization goes on a fresh continuation shadow stack slot (zero when
     * mapped, see docs/CFI.md): the deoptimization stubs and the trampoline helper do not check
     * the stack overflow boundary and must fit into the reserve.
     */
    private static int measureDeoptDepth(Mode mode) {
        return measureDeoptDepth(mode, 0)[0];
    }

    /**
     * Like {@link #measureDeoptDepth(Mode)}, but deoptimizes at every recursion depth up to
     * {@code maxDepth}: with a depth beyond the bound of the slot, some deoptimization happens with
     * the slot full, where the stubs run in the reserve. Returns the entries from the base and the
     * distance in bytes of the deepest entry from the bottom of the slot.
     */
    private static int[] measureDeoptDepth(Mode mode, int maxDepth) {
        List<Thread> keep = new ArrayList<>();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        int[] entries = {-1, -1};
        try {
            for (int attempt = 0; attempt < 50 && entries[0] < 0; attempt++) {
                boolean[] stale = new boolean[1];
                java.util.concurrent.CountDownLatch measured = new java.util.concurrent.CountDownLatch(1);
                Thread t = Thread.ofVirtual().start(() -> {
                    try {
                        long bottom = ContinuationShadowStack.getCurrentSegmentBottomForTesting();
                        long top = ContinuationShadowStack.getCurrentSlotTop().rawValue();
                        long ssp = ContinuationShadowStack.readShadowStackPointerForTesting();
                        if (bottom == 0 || ContinuationShadowStack.lowestWrittenForTesting(bottom, top) < ssp - 64) {
                            stale[0] = true;
                            return;
                        }
                        Hooks.mode = mode;
                        long base = ContinuationShadowStack.readShadowStackPointerForTesting();
                        for (int d = 0; d <= maxDepth; d++) {
                            assertEquals(expected(7), descend(d, 7));
                        }
                        Hooks.mode = Mode.NONE;
                        long lowest = ContinuationShadowStack.lowestWrittenForTesting(bottom, top);
                        entries[1] = (int) (lowest - bottom);
                        entries[0] = (int) ((base - lowest) / 8);
                    } finally {
                        measured.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                keep.add(t);
                measured.await();
                if (!stale[0] && entries[0] < 0) {
                    break;
                }
            }
            release.countDown();
            for (Thread t : keep) {
                t.join();
            }
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        return entries;
    }

    @Test
    public void deoptFitsIntoReserve() {
        assumeNotChild();
        Assume.assumeTrue("No active shadow stack", SubstrateControlFlowIntegrity.useShadowStack() && shadowStackActiveUnchecked());
        int reserveEntries = ContinuationShadowStack.Options.ContinuationShadowStackReserve.getValue() / 8;
        for (Mode mode : new Mode[]{Mode.NONE, Mode.EAGER, Mode.LAZY}) {
            int entries = measureDeoptDepth(mode);
            System.out.println("DMT RESERVE deopt mode=" + mode + " entries=" + entries + " reserveEntries=" + reserveEntries);
            assertTrue("no measurement for " + mode, entries > 0);
            assertTrue("deoptimization deeper than the reserve: " + entries, entries < reserveEntries);
        }
        int slotEntries = ContinuationShadowStack.Options.ContinuationShadowStackSize.getValue() / 8;
        for (Mode mode : new Mode[]{Mode.PROBE, Mode.EAGER, Mode.LAZY}) {
            /*
             * At the bound: the reserve used is the reserve minus the margin left below. PROBE is
             * the control: the stack walk of the hook without a deoptimization.
             */
            int[] r = measureDeoptDepth(mode, slotEntries + 16);
            System.out.println("DMT RESERVE deoptAtBound mode=" + mode + " marginBytes=" + r[1] + " reserveUsedEntries=" + (reserveEntries - r[1] / 8) + " reserveEntries=" + reserveEntries);
            /*
             * The stubs run on the shadow stack of the thread (see Deoptimizer.prepareLazyDeopt);
             * before, lazy deoptimization at the bound used 158 entries and overflowed the 1 KiB
             * default reserve into the neighboring slot.
             */
            assertTrue("deoptimization at the bound left the slot: margin " + r[1] + " bytes", r[1] > 0);
        }
    }

    static boolean shadowStackActiveUnchecked() {
        try {
            return shadowStackActive();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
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
