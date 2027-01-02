/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.gc.shenandoah;

import static com.oracle.svm.core.gc.shared.NativeGCOptions.K;
import static com.oracle.svm.core.gc.shared.NativeGCOptions.M;
import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.IsolateCreationOnly;
import static com.oracle.svm.shared.option.HostedOptionKey.HostedOptionKeyFlag.DoNotPassToNativeGC;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.function.Consumer;

import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import org.graalvm.nativeimage.c.type.CCharPointer;

import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.SubstrateGuestOptions;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.core.gc.shared.NativeGCDebugLevel;
import com.oracle.svm.core.gc.shared.NativeGCOptions;
import com.oracle.svm.core.gc.shared.NativeGCOptions.HostedArgumentsSupplier;
import com.oracle.svm.core.gc.shared.NativeGCOptions.NativeGCHostedOptionKey;
import com.oracle.svm.core.gc.shared.NativeGCOptions.NativeGCRuntimeOptionKey;
import com.oracle.svm.core.gc.shared.NativeGCOptions.RuntimeArgumentsSupplier;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.SubstrateOptionKey;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.core.util.UserError;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionType;
import jdk.graal.compiler.options.OptionValues;

/**
 * Contains options that are specific to Shenandoah. See {@link NativeGCOptions} for more details.
 */
public class ShenandoahOptions {
    private static final String SUPPORTED_REGION_SIZES = "Supported values are 256k, 512k, 1m, 2m, 4m, 8m, 16m, or 32m";

    @Option(help = "Specifies the debug level of the linked Shenandoah GC [product, fastdebug, or debug]", type = OptionType.Debug) //
    protected static final HostedOptionKey<String> ShenandoahDebugLevel = new ShenandoahHostedOptionKey<>("product", DoNotPassToNativeGC);

    @Option(help = "Embed read-only reference slot maps for ordinary adaptive-svm image regions on Linux AMD64.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> ShenandoahImageHeapSlotMap = new ShenandoahHostedOptionKey<>(false, DoNotPassToNativeGC);

    @Option(help = "Defer the VM operation and reference handler threads in single-generation mode until first use.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> ShenandoahDeferServiceThreads = new ShenandoahHostedOptionKey<>(false, DoNotPassToNativeGC);

    @Fold
    public static boolean deferServiceThreads() {
        if (!SubstrateOptions.useShenandoahGC() || isGenerational()) {
            return false;
        }
        return ShenandoahDeferServiceThreads.hasBeenSet() ? ShenandoahDeferServiceThreads.getValue() : isAdaptiveSVM();
    }

    @Fold
    public static NativeGCDebugLevel getDebugLevel() {
        NativeGCDebugLevel result = NativeGCDebugLevel.fromString(ShenandoahDebugLevel.getValue());
        UserError.guarantee(result != null, "'%s' is not a valid value for the option %s.", ShenandoahDebugLevel.getValue(), ShenandoahDebugLevel.getName());
        return result;
    }

    @Option(help = "Size of the Shenandoah heap regions in bytes. " + SUPPORTED_REGION_SIZES + ".", type = OptionType.User)//
    public static final HostedOptionKey<Integer> ShenandoahRegionSize = new ShenandoahHostedOptionKey<>(1 * M, ShenandoahOptions::validateRegionSize);

    private static final String STW_EVACUATION_MODE = "satb-stw-evac";
    private static final String ADAPTIVE_SVM_MODE = "adaptive-svm";
    private static final String SUPPORTED_GC_MODES = "satb, " + STW_EVACUATION_MODE + ", " + ADAPTIVE_SVM_MODE + ", passive, generational";

    /**
     * The GC mode is a build-time decision because it determines which barriers are emitted into
     * compiled code. Stop-the-world modes need no barriers. SATB needs load-reference, pre-write, and CAS
     * barriers. Restricting evacuation to pauses removes strong load barriers. Generational
     * additionally needs card marking for the remembered set. Each mode pays for the barriers it
     * actually needs (see SubstrateShenandoahBarrierSet). The value is passed to the GC library as
     * a hosted argument and consumed by ShenandoahHeap::initialize_mode().
     */
    @Option(help = "GC mode to use. The mode is fixed at image build time. Possible values are: [" + SUPPORTED_GC_MODES + "].", type = OptionType.User)//
    public static final HostedOptionKey<String> ShenandoahGCMode = new ShenandoahHostedOptionKey<>("satb", ShenandoahOptions::validateGCMode) {
        @Override
        protected String getValueForNativeGC(OptionValues values) {
            // Never let a collector mistake a legacy barrier-free image for a concurrent one.
            String mode = getValue(values);
            return ADAPTIVE_SVM_MODE.equals(mode) ? "adaptive-svm-satb" : mode;
        }
    };

    @Option(help = "Collection policy for adaptive-svm at isolate creation: concurrent (default), stw, explicit (host requests only), or off (no reclamation).", type = OptionType.Expert)//
    public static final RuntimeOptionKey<String> ShenandoahCollectionPolicy = new ShenandoahRuntimeOptionKey<>("concurrent", IsolateCreationOnly);

    /**
     * Unlike the mode, the heuristics only affect when the GC starts a cycle and which regions it
     * collects, so they can be chosen at isolate creation. Shenandoah validates the value.
     */
    @Option(help = "Heuristics that decide when to start a GC cycle and which regions to collect. Possible values are: [adaptive, static, aggressive, compact].", type = OptionType.Expert)//
    public static final RuntimeOptionKey<String> ShenandoahGCHeuristics = new ShenandoahRuntimeOptionKey<>("adaptive", IsolateCreationOnly);

    @Fold
    public static String getGCMode() {
        return ShenandoahGCMode.getValue();
    }

    @Fold
    public static boolean isSingleGenerationSATB() {
        return "satb".equals(getGCMode()) || isSTWEvacuation() || isAdaptiveSVM();
    }

    @Fold
    public static boolean isSTWEvacuation() {
        return STW_EVACUATION_MODE.equals(getGCMode());
    }

    @Fold
    public static boolean isAdaptiveSVM() {
        return ADAPTIVE_SVM_MODE.equals(getGCMode());
    }

    @Fold
    public static boolean isStopTheWorld() {
        return isPassive();
    }

    @Fold
    public static boolean isGenerational() {
        return "generational".equals(getGCMode());
    }

    @Fold
    public static boolean isPassive() {
        return "passive".equals(getGCMode());
    }

    @Option(help = "Percentage of the heap reserved for evacuation, from 1 to 100.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Integer> ShenandoahEvacReserve = new ShenandoahRuntimeOptionKey<>(5, IsolateCreationOnly);

    @Option(help = "Soft target in bytes for the mutable heap with adaptive-svm and adaptive heuristics. Zero uses the automatic allocation policy.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Long> ShenandoahActiveHeapTarget = new ShenandoahRuntimeOptionKey<>(0L, IsolateCreationOnly);

    @Option(help = "Prefer low mutator regions with an explicit adaptive-svm active heap target on variable heaps.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Boolean> ShenandoahPreferLowRegions = new ShenandoahRuntimeOptionKey<>(false, IsolateCreationOnly);

    @Option(help = "Skip verified file-backed image heap pages during adaptive-svm root scans on supported Linux systems.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Boolean> ShenandoahImageHeapPageFilter = new ShenandoahRuntimeOptionKey<>(false, IsolateCreationOnly);

    @Option(help = "Request transparent huge pages for the initial mutable heap in adaptive-svm mode on Linux.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Boolean> ShenandoahInitialHeapTHP = new ShenandoahRuntimeOptionKey<>(false, IsolateCreationOnly);

    @Option(help = "Return empty heap regions to the operating system when the heap can shrink.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Boolean> ShenandoahUncommit = new ShenandoahRuntimeOptionKey<>(true, IsolateCreationOnly);

    @Option(help = "Milliseconds of low allocation before the controller attempts to return empty heap regions.", type = OptionType.Expert)//
    public static final RuntimeOptionKey<Long> ShenandoahUncommitDelay = new ShenandoahRuntimeOptionKey<>(1000L, IsolateCreationOnly);

    @Option(help = "Enable internal verification. Catch many GC bugs but also stalls the collector which might hide other bugs", type = OptionType.Debug)//
    public static final RuntimeOptionKey<Boolean> ShenandoahVerify = new ShenandoahRuntimeOptionKey<>(false, IsolateCreationOnly);

    @Option(help = "Verification level, higher levels check more, taking more time. An integer between 0 and 4 (default 4).", type = OptionType.Debug)//
    public static final RuntimeOptionKey<Integer> ShenandoahVerifyLevel = new ShenandoahRuntimeOptionKey<>(4, IsolateCreationOnly);

    @Option(help = "Enable Degenerated GC as the graceful degradation step. Disabling this option leads to degradation to Full GC instead.", type = OptionType.Debug)//
    public static final RuntimeOptionKey<Boolean> ShenandoahDegeneratedGC = new ShenandoahRuntimeOptionKey<>(true, IsolateCreationOnly);

    /* Encoded option values. */
    public static final CGlobalData<CCharPointer> HOSTED_ARGUMENTS = CGlobalDataFactory.createBytes(new HostedArgumentsSupplier(getOptionFields()));
    public static final CGlobalData<CCharPointer> RUNTIME_ARGUMENTS = CGlobalDataFactory.createBytes(new RuntimeArgumentsSupplier(getOptionFields()));

    public static ArrayList<Field> getOptionFields() {
        Class<?>[] optionClasses = {SubstrateGCOptions.class, SubstrateGCOptions.ConcealedOptions.class, NativeGCOptions.class, ShenandoahOptions.class};
        ArrayList<Field> result = NativeGCOptions.getOptionFields(optionClasses);
        /*
         * Shenandoah checks UnlockDiagnosticVMOptions before it accepts diagnostic GC modes and
         * heuristics (e.g., the passive mode). The option itself is defined once for all of Native
         * Image in SubstrateGuestOptions, so only pass that field on to the C++ code. Look it up by
         * its field name: an option key only gets its name once its descriptors are loaded, which
         * need not have happened yet (elide-dev/graal#257).
         */
        result.add(ReflectionUtil.lookupField(SubstrateGuestOptions.class, "UnlockDiagnosticVMOptions"));
        return result;
    }

    private static void validateShenandoahOption(SubstrateOptionKey<?> optionKey) {
        if (optionKey.hasBeenSet() && !SubstrateOptions.useShenandoahGC()) {
            throw RuntimeOptionValidation.abort("The option '" + optionKey.getName() + "' can only be used together with the Shenandoah garbage collector ('--gc=shenandoah').");
        }
    }

    private static void validateGCMode(HostedOptionKey<String> optionKey) {
        String value = optionKey.getValue();
        if (!"satb".equals(value) && !STW_EVACUATION_MODE.equals(value) && !ADAPTIVE_SVM_MODE.equals(value) && !"passive".equals(value) && !"generational".equals(value)) {
            throw UserError.invalidOptionValue(ShenandoahGCMode, value, "Supported values are: " + SUPPORTED_GC_MODES);
        }
    }

    private static void validateRegionSize(HostedOptionKey<Integer> optionKey) {
        int value = optionKey.getValue();
        if (value >= 256 * K && value <= 32 * M && SubstrateUtil.isPowerOf2(value)) {
            return;
        }
        throw UserError.invalidOptionValue(ShenandoahRegionSize, value, SUPPORTED_REGION_SIZES);
    }

    private static class ShenandoahHostedOptionKey<T> extends NativeGCHostedOptionKey<T> {
        ShenandoahHostedOptionKey(T defaultValue, HostedOptionKeyFlag... flags) {
            this(defaultValue, null, flags);
        }

        ShenandoahHostedOptionKey(T defaultValue, Consumer<HostedOptionKey<T>> validation, HostedOptionKeyFlag... flags) {
            super(defaultValue, validation, flags);
        }

        @Override
        public void validateAfterParsing() {
            validateShenandoahOption(this);
            super.validateAfterParsing();
        }
    }

    @SuppressWarnings("unused")
    private static class ShenandoahRuntimeOptionKey<T> extends NativeGCRuntimeOptionKey<T> {
        ShenandoahRuntimeOptionKey(T defaultValue, RuntimeOptionKeyFlag... flags) {
            super(defaultValue, ShenandoahRuntimeOptionKey::validateShenandoahAndNativeGCOption, flags);
        }

        private static void validateShenandoahAndNativeGCOption(RuntimeOptionKey<?> optionKey) {
            validateShenandoahOption(optionKey);
            validateNativeGCOption(optionKey);
        }
    }
}
