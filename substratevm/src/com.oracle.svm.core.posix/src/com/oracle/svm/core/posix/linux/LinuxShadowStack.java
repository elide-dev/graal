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
package com.oracle.svm.core.posix.linux;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.function.CLibrary;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.nativeimage.c.type.CLongPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.JavaMainWrapper;
import com.oracle.svm.core.SubstrateControlFlowIntegrity;
import com.oracle.svm.core.SubstrateDiagnostics;
import com.oracle.svm.core.SubstrateDiagnostics.DiagnosticThunkRegistry;
import com.oracle.svm.core.SubstrateDiagnostics.ErrorContext;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.thread.ContinuationShadowStack;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator;
import com.oracle.svm.core.thread.ThreadListenerSupport;

import com.oracle.svm.guest.staging.core.headers.LibC;
import com.oracle.svm.guest.staging.core.heap.RestrictHeapAccess;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredInstallationKind.Duplicable;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.options.Option;

/**
 * Run-time support for CET shadow stacks in images built with {@code -H:CFI=HW} on Linux AMD64.
 *
 * The image does not enable a shadow stack itself: glibc does at startup, and only when asked with
 * {@code GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK}. glibc then locks the shadow stack features, so a
 * running process cannot turn them on later. With {@code -XX:+ShadowStack}, an executable started
 * without a shadow stack therefore re-executes itself once, with SHSTK added to that tunable, if the
 * CPU and kernel support shadow stacks. {@code -XX:+RequireShadowStack} also does that and refuses
 * to run if the shadow stack is still not active.
 */
public final class LinuxShadowStack {

    public static class Options {
        @Option(help = "In an image built with -H:CFI=HW, enable the hardware shadow stack if the C library did not: re-execute the executable once with " +
                        "GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK when the CPU and kernel support shadow stacks. Continue without one otherwise.")//
        public static final RuntimeOptionKey<Boolean> ShadowStack = new RuntimeOptionKey<>(false);

        @Option(help = "In an image built with -H:CFI=HW, enable the hardware shadow stack like -XX:+ShadowStack, and exit with an error if it cannot be enabled.")//
        public static final RuntimeOptionKey<Boolean> RequireShadowStack = new RuntimeOptionKey<>(false);
    }

    /** Bit of the shadow stack feature in {@link #status()}. */
    private static final long FEATURE_SHSTK = 1;

    private LinuxShadowStack() {
    }

    /** Whether a shadow stack is active for the current thread. */
    public static boolean isActive() {
        long status = LibCHelper.status();
        return status >= 0 && (status & FEATURE_SHSTK) != 0;
    }

    @RestrictHeapAccess(access = RestrictHeapAccess.Access.NO_ALLOCATION, reason = "Used in diagnostics.")
    static String statusName() {
        long status = LibCHelper.status();
        if (status < 0) {
            return "unsupported by the kernel";
        }
        return (status & FEATURE_SHSTK) != 0 ? "active" : "inactive";
    }

    static final class InitializationHook implements RuntimeSupport.Hook {
        @Override
        public void execute(boolean isFirstIsolate) {
            if (isFirstIsolate) {
                initialize();
            }
        }
    }

    private static void initialize() {
        boolean reexecuted = LibCHelper.wasReexecuted() != 0;
        boolean require = Options.RequireShadowStack.getValue();
        if (isActive() || !(require || Options.ShadowStack.getValue())) {
            return;
        }

        String reason;
        if (LibCHelper.status() < 0) {
            reason = "the kernel does not support shadow stacks";
        } else if (LibCHelper.supported() != 1) {
            reason = "the CPU or the kernel does not support user shadow stacks (no user_shstk CPU flag)";
        } else if (reexecuted) {
            reason = "the C library did not enable it after re-executing with GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK " +
                            "(it needs glibc 2.39 or later built with CET, and every loaded library must be marked as shadow stack compatible)";
        } else if (!ImageInfo.isExecutable() || JavaMainWrapper.MAIN_ISOLATE_PARAMETERS.get().getArgv().isNull()) {
            reason = "only an executable can re-execute itself; start the process with GLIBC_TUNABLES=glibc.cpu.hwcaps=SHSTK";
        } else {
            CCharPointerPointer argv = JavaMainWrapper.MAIN_ISOLATE_PARAMETERS.get().getArgv();
            int error = LibCHelper.reexec(argv);
            /* Only reached if the exec failed. */
            reason = "re-executing the executable failed (errno " + error + ")";
        }

        if (require) {
            Log.log().string("Error: -XX:+RequireShadowStack: the hardware shadow stack is not active: ").string(reason).string(".").newline();
            LibC.exit(1);
        } else {
            LogUtils.warning("-XX:+ShadowStack: the hardware shadow stack is not active: " + reason + ".");
        }
    }

    @CLibrary(value = "libchelper", requireStatic = true)
    @Platforms(Platform.LINUX_AMD64.class)
    static final class LibCHelper {
        @CFunction(value = "svm_shadow_stack_status", transition = Transition.NO_TRANSITION)
        static native long status();

        @CFunction(value = "svm_shadow_stack_supported", transition = Transition.NO_TRANSITION)
        static native int supported();

        @CFunction(value = "svm_shadow_stack_was_reexecuted", transition = Transition.NO_TRANSITION)
        static native int wasReexecuted();

        @CFunction("svm_shadow_stack_reexec")
        static native int reexec(CCharPointerPointer argv);

        @CFunction("svm_shstk_map_chunk")
        static native long mapChunk(long size, long gap, long align);

        @CFunction("svm_shstk_unmap")
        static native int unmap(long addr, long size);

        @CFunction("svm_shstk_mint")
        static native int mint(long chunkBase, CLongPointer tops, int count);

        @CFunction("svm_shstk_rearm")
        static native void rearm(long token, long top);

        @CFunction("svm_shstk_map_first_segment")
        static native long mapFirstSegment(long chunkSize, long slotSize, long align);

        @CFunction("svm_shstk_map_segments")
        static native int mapSegments(long address, long slotSize, int count);

        @CFunction("svm_shstk_discard")
        static native void discard(long address, long size);
    }

    /** Shadow stack mappings for continuation shadow stacks, see ContinuationShadowStack. */
    @SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, layeredInstallationKind = Duplicable.class)
    static final class ContinuationBackend implements ContinuationShadowStackAllocator.Backend {
        @Override
        public long mapChunk(long size, long gap, long align) {
            return LibCHelper.mapChunk(size, gap, align);
        }

        @Override
        public void unmapChunk(long base, long size) {
            int error = LibCHelper.unmap(base, size);
            VMError.guarantee(error == 0, "Unmapping a continuation shadow stack chunk failed");
        }

        @Override
        public int mint(long chunkBase, long[] tops, int count) {
            /* Called on virtual threads, which must not use StackValue. */
            VMError.guarantee(count <= tops.length);
            try (PinnedObject pinned = PinnedObject.create(tops)) {
                return LibCHelper.mint(chunkBase, pinned.addressOfArrayElement(0), count);
            }
        }

        @Override
        public void rearm(long token, long top) {
            LibCHelper.rearm(token, top);
        }

        @Override
        public long readWord(long address) {
            return ((Pointer) Word.pointer(address)).readLong(0);
        }

        @Override
        public long mapFirstSegment(long chunkSize, long slotSize, long align) {
            return LibCHelper.mapFirstSegment(chunkSize, slotSize, align);
        }

        @Override
        public int mapSegments(long address, long slotSize, int count) {
            return LibCHelper.mapSegments(address, slotSize, count);
        }

        @Override
        public void discard(long address, long size) {
            LibCHelper.discard(address, size);
        }
    }
}

class DumpShadowStackInfo extends SubstrateDiagnostics.DiagnosticThunk {
    @Override
    public int maxInvocationCount() {
        return 1;
    }

    @Override
    @RestrictHeapAccess(access = RestrictHeapAccess.Access.NO_ALLOCATION, reason = "Must not allocate while printing diagnostics.")
    public void printDiagnostics(Log log, ErrorContext context, int maxDiagnosticLevel, int invocationCount) {
        log.string("Shadow stack (-H:CFI=HW): ").string(LinuxShadowStack.statusName()).newline();
    }
}

@AutomaticallyRegisteredFeature
class LinuxShadowStackFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return Platform.includedIn(Platform.LINUX_AMD64.class);
    }

    @Override
    public void duringSetup(DuringSetupAccess access) {
        /* The CFI configuration is only available after registration. */
        if (!SubstrateControlFlowIntegrity.useShadowStack()) {
            return;
        }
        DiagnosticThunkRegistry.singleton().addAfter(new DumpShadowStackInfo(), SubstrateDiagnostics.DumpRuntimeInfo.class);
        RuntimeSupport.getRuntimeSupport().addInitializationHook(new LinuxShadowStack.InitializationHook());
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        if (ContinuationShadowStack.enabled()) {
            ImageSingletons.add(ContinuationShadowStackAllocator.Backend.class, new LinuxShadowStack.ContinuationBackend());
            ThreadListenerSupport.get().register(new ContinuationShadowStack.SpareReleaser());
        }
    }
}
