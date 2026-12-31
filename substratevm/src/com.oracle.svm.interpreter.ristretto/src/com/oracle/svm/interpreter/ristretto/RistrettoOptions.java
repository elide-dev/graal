/*
 * Copyright (c) 2025, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.interpreter.ristretto;

import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.Immutable;
import static com.oracle.svm.guest.staging.option.RuntimeOptionValidators.NON_NEGATIVE;

import org.graalvm.nativeimage.Platform.HOSTED_ONLY;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues.Origin;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.util.GuestAccess;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.core.ProfileReplaySupport;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionValues;
import jdk.vm.ci.meta.ResolvedJavaMethod;

public class RistrettoOptions {

    private static final String JAVA_BASE_PRESERVATION_FILTER = "java.io.*.*,java.lang.*.*,java.math.*.*,java.net.*.*,java.nio.*.*,java.security.*.*,java.text.*.*," +
                    "java.time.*.*,java.util.*.*,javax.crypto.*.*,javax.net.*.*,javax.security.*.*,jdk.internal.*.*," +
                    "sun.invoke.*.*,sun.launcher.*.*,sun.net.*.*,sun.nio.*.*,sun.reflect.*.*,sun.security.*.*,sun.text.*.*," +
                    "sun.util.*.*,com.sun.crypto.provider.*.*,com.sun.security.ntlm.*.*";

    @Option(help = "Preserve AOT bytecodes for inlining and deoptimization in Ristretto runtime compilations. " +
                    "Example: com.foo.Bar.baz registers baz as an analysis root, while com.foo.Bar.* and negative patterns only match methods that " +
                    "analysis already reaches. Class initializers and bodies loading unresolved runtime-deferred constant dynamics, including through " +
                    "invokedynamic bootstrap arguments, cannot be preserved. Unsupported exact selections fail; wildcard selections are normally skipped, " +
                    "but unsupported field, invocation, or constant semantics newly discovered for a retained body at final analysis are fatal for all selections.")//
    public static final HostedOptionKey<String> JITPreserveBytecodesForRuntime = new HostedOptionKey<>(null, RistrettoOptions::validatePreservedBytecodes);

    @Option(help = "Preserve eligible AOT bytecodes for Ristretto using the Crema java.base package preset. Selection matches package names. " +
                    "Combine with JITPreserveBytecodesForRuntime to add methods or exclude matches from the preset.")//
    public static final HostedOptionKey<Boolean> JITPreserveJavaBaseBytecodesForRuntime = new HostedOptionKey<>(false, RistrettoOptions::validatePreservedJavaBaseBytecodes);

    @Option(help = "Fail when preserving AOT bytecodes requires additional method, type, field or image-heap reachability. " +
                    "By default, retain these dependencies and log them only when -H:Log=PreserveBytecodes is enabled. " +
                    "Reachability is checked before each selected method is registered during analysis.")//
    public static final HostedOptionKey<Boolean> JITPreserveBytecodesFailOnAdditionalReachability = new HostedOptionKey<>(false);

    @Option(help = "Fail if a wildcard-selected AOT method loses its preserved bytecodes after analysis retained them. " +
                    "By default, skip the body and log the rejection only when -H:Log=PreserveBytecodes is enabled. " +
                    "Dependencies registered during preservation analysis may remain in the image. " +
                    "Early wildcard exclusions are unaffected; exact preservation requests still fail if their bodies cannot be kept. This option does not " +
                    "control final-analysis safety rejection of newly resolved unsupported field, invocation, or constant semantics, which always fails.")//
    public static final HostedOptionKey<Boolean> JITPreserveBytecodesFailOnLateRejection = new HostedOptionKey<>(false);

    @Option(help = "Include Ristretto runtime compiler profile capture and replay. This does not affect Native Image profile-guided optimization.")//
    public static final HostedOptionKey<Boolean> JITProfileReplay = new HostedOptionKey<>(true);

    @Fold
    public static boolean profileReplayEnabled() {
        return JITProfileReplay.getValue();
    }

    static void checkProfileReplayOptions(OptionValues options) {
        if (!profileReplayEnabled() && (ProfileReplaySupport.Options.SaveProfiles.getValue(options) || ProfileReplaySupport.Options.LoadProfiles.getValue(options) != null ||
                        ProfileReplaySupport.Options.SaveProfilesPath.getValue(options) != null)) {
            throw new IllegalArgumentException("SaveProfiles, SaveProfilesPath and LoadProfiles require an image built with -H:+JITProfileReplay");
        }
    }

    @Option(help = "Directory for scalar profiles of runtime-loaded methods. Capture on submission and save on successful installation.")//
    public static final RuntimeOptionKey<String> JITProfileCaptureDir = new RuntimeOptionKey<>("", Immutable);

    @Option(help = "Directory of saved method profiles for early compilation when runtime classes link.")//
    public static final RuntimeOptionKey<String> JITProfileReplayDir = new RuntimeOptionKey<>("", Immutable);

    @Option(help = "Report warm profile counters at isolate teardown.")//
    public static final RuntimeOptionKey<Boolean> JITTraceWarmProfiles = new RuntimeOptionKey<>(false, Immutable);

    @Option(help = "Use the Graal JIT compiler at runtime to compile bytecodes. Can only be configured during startup.")//
    public static final RuntimeOptionKey<Boolean> JITEnableCompilation = new RuntimeOptionKey<>(true, Immutable);

    @Option(help = "Number of invocations before compilation is triggered on a method.")//
    public static final RuntimeOptionKey<Integer> JITCompilerInvocationThreshold = new RuntimeOptionKey<>(1000);

    @Option(help = "Use on-stack replacement to enter runtime-compiled Ristretto code from interpreted loops. " +
                    "Requires deoptimization and can only be configured during startup.")//
    public static final RuntimeOptionKey<Boolean> JITUseOnStackReplacement = new RuntimeOptionKey<>(true, Immutable);

    /**
     * Compilation mode, initialized by the startup hook before application execution and unchanged
     * afterwards.
     */
    private static boolean compilationEnabled;
    private static boolean useOSR;

    @Option(help = "Use CallSite target-value assumptions to fold stable mutable and volatile CallSite targets in runtime-compiled code.")//
    public static final RuntimeOptionKey<Boolean> JITUseCallSiteTargetValueAssumptions = new RuntimeOptionKey<>(true, null, RistrettoOptions::validateCallSiteTargetValueAssumptions, Immutable);

    @Option(help = "Number of loop backedges before OSR compilation is triggered for a method and target BCI.")//
    public static final RuntimeOptionKey<Integer> JITCompilerOSRBackedgeThreshold = new RuntimeOptionKey<>(30000, NON_NEGATIVE, null);

    @Option(help = "Disable invocation-entry Ristretto JIT compilations while leaving OSR compilations enabled.")//
    public static final RuntimeOptionKey<Boolean> JITDisableRootCompiles = new RuntimeOptionKey<>(false);

    @Option(help = "Comma-separated method-name filters that restrict which methods may be compiled by the Ristretto JIT.")//
    public static final RuntimeOptionKey<String> JITCompileOnly = new RuntimeOptionKey<>("");

    @Option(help = "Compile eligible Ristretto methods before their first invocation and wait for background compilation.")//
    public static final RuntimeOptionKey<Boolean> JITXComp = new RuntimeOptionKey<>(false);

    @Option(help = "Wait for submitted background Ristretto compilation requests to finish.")//
    public static final RuntimeOptionKey<Boolean> JITXBatch = new RuntimeOptionKey<>(false);

    @Option(help = "Number of threads to use for Graal JIT compilation.")//
    public static final RuntimeOptionKey<Integer> JITCompilerThreadCount = new RuntimeOptionKey<>(1, RistrettoOptions::positive, null);

    @Option(help = "Report a diagnostic message for a Ristretto compilation that runs longer than this many seconds and prevent this watcher from exiting the VM (0 leaves the generic CompilationWatchDog configuration unchanged).")//
    public static final RuntimeOptionKey<Integer> JITCompilationWatchdogTimeoutSeconds = new RuntimeOptionKey<>(0, NON_NEGATIVE, null);

    @Option(help = "Compile a call through a constant direct method handle (MethodHandle.invokeExact, or invoke with a matching type, on a static final handle) " +
                    "as a direct call to the handle's target instead of running its lambda forms in the interpreter.")//
    public static final RuntimeOptionKey<Boolean> JITInlineConstantMethodHandles = new RuntimeOptionKey<>(true);

    @Option(help = "Compile an access through a constant VarHandle (VarHandle.getVolatile and the other access modes on a static final handle) " +
                    "as a call to the handle's access method, which Ristretto may inline, instead of a call to its guard, which links to the access " +
                    "method through the interpreter.")//
    public static final RuntimeOptionKey<Boolean> JITInlineConstantVarHandles = new RuntimeOptionKey<>(true);

    @Option(help = "Let a MethodHandle.invokeBasic, linkToStatic or linkToSpecial call that is not resolved at compile time call the method " +
                    "its member name resolves to directly when that has compiled code, instead of through the interpreter.")//
    public static final RuntimeOptionKey<Boolean> JITFastMethodHandleLinkage = new RuntimeOptionKey<>(true);

    @Option(help = "Trace decisions about when to compile what.")//
    public static final RuntimeOptionKey<Boolean> JITTraceCompilationQueuing = new RuntimeOptionKey<>(false);

    @Option(help = "Trace profiling invocation counters. Enable at image build time.")//
    public static final HostedOptionKey<Boolean> JITTraceProfilingIncrements = new HostedOptionKey<>(false);

    @Option(help = "Trace compilation events.")//
    public static final RuntimeOptionKey<Boolean> JITTraceCompilation = new RuntimeOptionKey<>(false);

    @Option(help = "Trace installed Ristretto JIT code address ranges.")//
    public static final RuntimeOptionKey<Boolean> JITTraceCodeInstallations = new RuntimeOptionKey<>(false);

    @Option(help = "Print stack traces of compiler exceptions.")//
    public static final RuntimeOptionKey<Boolean> JITPrintExceptions = new RuntimeOptionKey<>(false);

    @Option(help = "Periodically dump Ristretto compiler statistics to stdout.")//
    public static final HostedOptionKey<Boolean> JITTraceCompilerStatistics = new HostedOptionKey<>(false);

    @Option(help = "Period, in seconds, between Ristretto compiler statistics dumps.")//
    public static final HostedOptionKey<Integer> JITTraceCompilerStatisticsPeriodSeconds = new HostedOptionKey<>(60, RistrettoOptions::validateCompilerStatisticsPeriod);

    private static void positive(RuntimeOptionKey<Integer> option, int value) {
        if (value <= 0) {
            throw RuntimeOptionValidation.invalidOptionValue(option, value, "The value must be greater than 0");
        }
    }

    private static void validatePreservedBytecodes(HostedOptionKey<String> option) {
        String value = option.getValue();
        if (value != null && !value.isBlank() && !SubstrateOptions.useRistretto()) {
            throw UserError.invalidOptionValue(option, value, "Preserving bytecodes requires Ristretto.");
        }
    }

    private static void validatePreservedJavaBaseBytecodes(HostedOptionKey<Boolean> option) {
        if (option.getValue() && !SubstrateOptions.useRistretto()) {
            throw UserError.invalidOptionValue(option, option.getValue(), "Preserving bytecodes requires Ristretto.");
        }
    }

    @Platforms(HOSTED_ONLY.class)
    static String preservedBytecodeFilter() {
        String configured = JITPreserveBytecodesForRuntime.getValue();
        if (!JITPreserveJavaBaseBytecodesForRuntime.getValue()) {
            return configured;
        }
        if (configured == null || configured.isBlank()) {
            return JAVA_BASE_PRESERVATION_FILTER;
        }
        return JAVA_BASE_PRESERVATION_FILTER + "," + configured;
    }

    private static void validateCompilerStatisticsPeriod(HostedOptionKey<Integer> option) {
        if (option.getValue() <= 0) {
            throw UserError.invalidOptionValue(option, option.getValue(), "The value must be positive.");
        }
    }

    public static int getJITCompilerOSRBackedgeThreshold() {
        return JITCompilerOSRBackedgeThreshold.getValue();
    }

    /** Returns whether compilation was enabled at startup. */
    public static boolean isCompilationEnabled() {
        return compilationEnabled;
    }

    /** Returns whether startup options allow compiling and deoptimizing OSR entries. */
    public static boolean useOSR() {
        return useOSR;
    }

    static void initializeRuntimeOptionCache() {
        compilationEnabled = JITEnableCompilation.getValue();
        useOSR = compilationEnabled && useDeoptimization() && JITUseOnStackReplacement.getValue();
    }

    @Platforms(HOSTED_ONLY.class)
    static void configureCallSiteTargetValueAssumptions() {
        if (!useDeoptimization() && !JITUseCallSiteTargetValueAssumptions.hasBeenSet()) {
            /* No-deoptimization images cannot honor target assumptions. Preserve explicit user values for startup validation. */
            JITUseCallSiteTargetValueAssumptions.update(false, Origin.BuildTime);
        }
    }

    private static void validateCallSiteTargetValueAssumptions(RuntimeOptionKey<Boolean> optionKey) {
        if (optionKey.hasBeenSet() && optionKey.getValue() && !useDeoptimization()) {
            throw new IllegalArgumentException("Option '" + optionKey.getName() + "' requires '-H:+JITUseDeoptimization' to be enabled at build-time.");
        }
    }

    public static final class ConcealedOptions {
        @Option(help = "Use deoptimization for runtime compiled code optimizations.")//
        public static final HostedOptionKey<Boolean> JITUseDeoptimization = new HostedOptionKey<>(true);
    }

    public static boolean matchesJITCompileOnly(Object method) {
        String compileOnly = JITCompileOnly.getValue();
        if (compileOnly.isBlank()) {
            return true;
        }

        String methodName = method instanceof ResolvedJavaMethod resolvedMethod ? resolvedMethod.format("%H.%n(%p)") : String.valueOf(method);
        for (String filter : compileOnly.split(",")) {
            String trimmedFilter = filter.trim();
            if (!trimmedFilter.isEmpty() && methodName.contains(trimmedFilter)) {
                return true;
            }
        }
        return false;
    }

    public static boolean useBlockingCompilation() {
        return JITXComp.getValue() || JITXBatch.getValue();
    }

    /** The isolated runtime archive excludes the compiler test harness. */
    @Fold
    public static boolean includeTestHooks() {
        return !GuestAccess.get().isFullyIsolated();
    }

    @Fold
    public static boolean useDeoptimization() {
        return ConcealedOptions.JITUseDeoptimization.getValue();
    }
}

/**
 * Initializes the effective Ristretto compilation mode during runtime initialization, after option
 * parsing and validation. The options are immutable once runtime initialization begins.
 */
final class RistrettoOptionsStartupHook implements RuntimeSupport.Hook {
    @Override
    public void execute(boolean isFirstIsolate) {
        if (!RistrettoOptions.profileReplayEnabled()) {
            RistrettoOptions.checkProfileReplayOptions(RuntimeOptionValues.singleton().get());
        }
        RistrettoOptions.initializeRuntimeOptionCache();
        if (!RistrettoOptions.JITProfileCaptureDir.getValue().isEmpty() || !RistrettoOptions.JITProfileReplayDir.getValue().isEmpty()) {
            if (!RistrettoOptions.profileReplayEnabled()) {
                throw new IllegalArgumentException("JITProfileCaptureDir and JITProfileReplayDir require an image built with -H:+JITProfileReplay");
            }
            OptionValues options = RuntimeOptionValues.singleton().get();
            if (ProfileReplaySupport.Options.SaveProfiles.getValue(options) || ProfileReplaySupport.Options.LoadProfiles.getValue(options) != null ||
                            ProfileReplaySupport.Options.SaveProfilesPath.getValue(options) != null) {
                throw new IllegalArgumentException("Use separate runs for warm profiles and SaveProfiles or LoadProfiles");
            }
            if (RistrettoOptions.isCompilationEnabled()) {
                RistrettoWarmStart.initialize();
            }
        }
    }
}
