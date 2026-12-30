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
package com.oracle.svm.guest.staging;

import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.Immutable;
import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.RegisterForIsolateArgumentParser;
import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.RelevantForCompilationIsolates;

import org.graalvm.collections.EconomicMap;

import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.LayerVerifiedOption;
import com.oracle.svm.shared.util.SubstrateUtil;

import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionStability;
import jdk.graal.compiler.options.OptionType;

public final class SubstrateGuestOptions {

    /// Using a small stack size, such as 64 KiB, on a machine that has a large page size, such as
    /// 64 KiB, and address space randomization enabled may result in transient isolate
    /// initialization failures. A `StackOverflowError` can be thrown early on because there is
    /// hardly any usable stack space available. Therefore, SVM uses 128 KiB as the minimum usable
    /// stack size for explicitly requested Java stack sizes, including `-Xss`, for now.
    public static final long USABLE_JAVA_THREAD_MINIMUM_STACK_SIZE = 128L * 1024L;

    @Option(help = "Initialize the VM and run startup hooks.")//
    public static final HostedOptionKey<Boolean> InitializeVM = new HostedOptionKey<>(true);

    @Option(help = "The size of each thread stack at run-time, in bytes.", type = OptionType.User)//
    public static final RuntimeOptionKey<Long> StackSize = new RuntimeOptionKey<>(0L, null, SubstrateGuestOptions::validateStackSize);

    private static void validateStackSize(RuntimeOptionKey<Long> option) {
        if (SubstrateUtil.HOSTED) {
            return;
        }

        long stackSize = option.getValue();
        if (stackSize == 0) {
            return;
        }

        long minimumStackSize = USABLE_JAVA_THREAD_MINIMUM_STACK_SIZE;
        if (stackSize < minimumStackSize) {
            throw RuntimeOptionValidation.invalidOptionValue(option, stackSize, "Java thread stack size is too small; specify at least " + minimumStackSize + " bytes");
        }
    }

    // @formatter:off

    /// Controls whether unknown VM options are discarded during startup.
    @Option(help = """
            Ignore unrecognized VM options.

            The last setting of this option determines its policy for the complete command line.
            An incoming JNI `JavaVMInitArgs.ignoreUnrecognized=true` setting remains effective
            when this option is disabled.""")
    public static final RuntimeOptionKey<Boolean> IgnoreUnrecognizedVMOptions = new RuntimeOptionKey<>(false, Immutable);

    /// Records the HotSpot unlock setting. Native Image runtime options do not
    /// have the concept of being diagnostic. This option exists purely for
    /// HotSpot command line compatibility.
    @Option(help = "Accept the HotSpot diagnostic option unlock setting for compatibility; " +
                   "Native Image runtime options do not require unlocking.")
    public static final RuntimeOptionKey<Boolean> UnlockDiagnosticVMOptions = new RuntimeOptionKey<>(false, Immutable);

    // @formatter:on

    @Option(help = "Print final runtime option values and continue application startup.")//
    public static final RuntimeOptionKey<Boolean> PrintFlagsFinal = new RuntimeOptionKey<>(false, Immutable);

    @Option(help = "Internal, instead use 'auxiliary_image_reserved_space_size' in 'graal_create_isolate_params_t', or option ReservedAuxiliaryImageBytes.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Long> AuxiliaryImageBytesIsolateArgument = new RuntimeOptionKey<>(0L, RegisterForIsolateArgumentParser);

    @Option(help = "Internal, instead use 'auxiliary_image_path' in 'graal_create_isolate_params_t'.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<String> AuxiliaryImagePathIsolateArgument = new RuntimeOptionKey<>(null, RegisterForIsolateArgumentParser);

    @Option(help = "Overwrites the available number of processors provided by the OS. Any value <= 0 means using the processor count from the OS.")//
    public static final RuntimeOptionKey<Integer> ActiveProcessorCount = new RuntimeOptionKey<>(-1, RegisterForIsolateArgumentParser, RelevantForCompilationIsolates);

    /** Query these options only through the corresponding runtime accessors. */
    public static final class ConcealedOptions {
        @Option(help = "Determines if the reference handling is executed automatically or manually.", type = OptionType.Expert) //
        public static final RuntimeOptionKey<Boolean> AutomaticReferenceHandling = new RuntimeOptionKey<>(true, RegisterForIsolateArgumentParser);

        @Option(help = "Flag to disable jvmstat instrumentation for performance testing.")//
        public static final RuntimeOptionKey<Boolean> UsePerfData = new RuntimeOptionKey<>(true, RegisterForIsolateArgumentParser);

        @Option(help = "Physical memory size (in bytes). By default, the value is queried from the OS/container during VM startup.", type = OptionType.Expert)//
        public static final RuntimeOptionKey<Long> MaxRAM = new RuntimeOptionKey<>(0L, RegisterForIsolateArgumentParser);

        @Option(help = "Enables signal handling", stability = OptionStability.EXPERIMENTAL, type = OptionType.Expert)//
        public static final RuntimeOptionKey<Boolean> EnableSignalHandling = new RuntimeOptionKey<>(null, RegisterForIsolateArgumentParser) {
            @Override
            protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, Boolean oldValue, Boolean newValue) {
                if (!SubstrateUtil.HOSTED && !installSignalHandlersEarly()) {
                    /* Late handler installation must observe changes made after early startup. */
                    int optionIndex = IsolateArgumentParser.getOptionIndex(EnableSignalHandling);
                    IsolateArgumentParser.singleton().setBooleanOptionValue(optionIndex, newValue);
                }
                super.onValueUpdate(values, oldValue, newValue);
            }
        };

        @Option(help = "Install segfault handler that prints register contents and full Java stacktrace. Default: enabled for an executable, disabled for a shared library, disabled when EnableSignalHandling is disabled.")//
        public static final RuntimeOptionKey<Boolean> InstallSegfaultHandler = new RuntimeOptionKey<>(null, RegisterForIsolateArgumentParser) {
            @Override
            protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, Boolean oldValue, Boolean newValue) {
                if (!SubstrateUtil.HOSTED && !installSignalHandlersEarly()) {
                    /* Late handler installation must observe changes made after early startup. */
                    int optionIndex = IsolateArgumentParser.getOptionIndex(InstallSegfaultHandler);
                    IsolateArgumentParser.singleton().setBooleanOptionValue(optionIndex, newValue);
                }
                super.onValueUpdate(values, oldValue, newValue);
            }
        };
    }

    @LayerVerifiedOption(kind = LayerVerifiedOption.Kind.Changed, severity = LayerVerifiedOption.Severity.Error)//
    @Option(help = "Prefix that is added to the names of entry point methods.")//
    public static final HostedOptionKey<String> EntryPointNamePrefix = new HostedOptionKey<>("");

    @LayerVerifiedOption(kind = LayerVerifiedOption.Kind.Changed, severity = LayerVerifiedOption.Severity.Error)//
    @Option(help = "Prefix that is added to the names of API functions.", stability = OptionStability.STABLE)//
    public static final HostedOptionKey<String> APIFunctionPrefix = new HostedOptionKey<>("graal_");

    /**
     * Determines if the installation of important signal handlers should be tried during early
     * isolate startup.
     */
    @GuestFold
    public static boolean installSignalHandlersEarly() {
        return InitializeVM.getValue();
    }

    // Fold at the call site so analysis can prune Crema paths without inlining the bridge.
    @GuestFold
    public static boolean isRuntimeClassLoadingSupported() {
        return GuestStagingDependencyBridge.singleton().isRuntimeClassLoadingSupported();
    }

    private SubstrateGuestOptions() {
    }
}
