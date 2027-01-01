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
package com.oracle.svm.guest.staging.core.genscavenge;

import static com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag.RegisterForIsolateArgumentParser;

import java.nio.charset.StandardCharsets;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.nativeimage.c.type.CTypeConversion.CCharPointerHolder;
import org.graalvm.word.UnsignedWord;

import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import com.oracle.svm.guest.staging.util.HostedByteBufferPointer;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.meta.GuestFold;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.NumUtil;
import com.oracle.svm.shared.util.SubstrateUtil;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionType;

/** Serial GC policy selection shared by option validation and early isolate startup. */
public final class CollectionPolicyOptions {
    /** Installed only for the serial collector, until GC selection is guest-owned. */
    @Platforms(Platform.HOSTED_ONLY.class)
    @SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
    public record SerialGCConfiguration(boolean useRememberedSet) {
    }

    @GuestFold
    private static boolean useSerialGC() {
        return ImageSingletons.contains(SerialGCConfiguration.class);
    }

    @GuestFold
    private static boolean useRememberedSet() {
        return useSerialGC() && ImageSingletons.lookup(SerialGCConfiguration.class).useRememberedSet();
    }

    @Option(help = "The garbage collection policy. Default: 'Adaptive2'. Former default: 'Adaptive' (deprecated). Serial GC only.", type = OptionType.User)//
    public static final RuntimeOptionKey<String> InitialCollectionPolicy = new RuntimeOptionKey<>(null,
                    CollectionPolicyOptions::validatePolicyName, CollectionPolicyOptions::validateInitialCollectionPolicy, RegisterForIsolateArgumentParser) {
        @Override
        @Platforms(Platform.HOSTED_ONLY.class)
        public boolean shouldRegisterForIsolateArgumentParser() {
            // Query the active image even when the generator runs a different collector.
            return ImageSingletons.contains(SerialGCConfiguration.class) && super.shouldRegisterForIsolateArgumentParser();
        }
    };

    private static void validateInitialCollectionPolicy(RuntimeOptionKey<String> optionKey) {
        if (optionKey.hasBeenSet() && !useSerialGC()) {
            throw RuntimeOptionValidation.abort("The option '" + optionKey.getName() + "' can only be used together with the serial garbage collector ('--gc=serial').");
        }
        if (optionKey.hasBeenSet() && !useRememberedSet()) {
            throw RuntimeOptionValidation.abort("Collection policies cannot be used when 'UseRememberedSet' is disabled (attempted to set via '" + optionKey.getName() + "').");
        }
    }

    public static final int ADAPTIVE2_POLICY = 0;
    public static final int ADAPTIVE_POLICY = ADAPTIVE2_POLICY + 1;
    public static final int LIBGRAAL_POLICY = ADAPTIVE_POLICY + 1;
    public static final int PROPORTIONATE_POLICY = LIBGRAAL_POLICY + 1;
    public static final int DYNAMIC_POLICY = PROPORTIONATE_POLICY + 1;
    public static final int BY_SPACE_AND_TIME_POLICY = DYNAMIC_POLICY + 1;
    public static final int ONLY_COMPLETELY_POLICY = BY_SPACE_AND_TIME_POLICY + 1;
    public static final int ONLY_INCREMENTALLY_POLICY = ONLY_COMPLETELY_POLICY + 1;
    public static final int NEVER_COLLECT_POLICY = ONLY_INCREMENTALLY_POLICY + 1;
    public static final int POLICY_COUNT = NEVER_COLLECT_POLICY + 1;

    /* Prepare the ASCII names at build time. Startup cannot allocate or decode Java strings. */
    private record PolicyName(byte[] bytes, byte[] legacyBytes) {
        private static final PolicyName[] NAMES = new PolicyName[POLICY_COUNT];
        static {
            NAMES[ADAPTIVE2_POLICY] = new PolicyName("Adaptive2", false);
            NAMES[ADAPTIVE_POLICY] = new PolicyName("Adaptive", false);
            NAMES[LIBGRAAL_POLICY] = new PolicyName("LibGraal", false);
            NAMES[PROPORTIONATE_POLICY] = new PolicyName("Proportionate", false);
            NAMES[DYNAMIC_POLICY] = new PolicyName("Dynamic", false);
            NAMES[BY_SPACE_AND_TIME_POLICY] = new PolicyName("BySpaceAndTime", true);
            NAMES[ONLY_COMPLETELY_POLICY] = new PolicyName("OnlyCompletely", true);
            NAMES[ONLY_INCREMENTALLY_POLICY] = new PolicyName("OnlyIncrementally", true);
            NAMES[NEVER_COLLECT_POLICY] = new PolicyName("NeverCollect", true);
        }

        @Platforms(Platform.HOSTED_ONLY.class)
        PolicyName(String name, boolean allowLegacyName) {
            this(name.getBytes(StandardCharsets.US_ASCII),
                            allowLegacyName ? ("com.oracle.svm.core.genscavenge.CollectionPolicy$" + name).getBytes(StandardCharsets.US_ASCII) : null);
            VMError.guarantee(StandardCharsets.US_ASCII.newEncoder().canEncode(name), "Expected an ASCII policy name.");
        }
    }

    @Uninterruptible(reason = "Called during startup.")
    public static int getPolicyIndex(CCharPointer name) {
        UnsignedWord length = SubstrateUtil.strlen(name);
        if (length.aboveThan(Integer.MAX_VALUE)) {
            return -1;
        }
        int nameLength = NumUtil.safeToInt(length.rawValue());
        for (int i = 0; i < PolicyName.NAMES.length; i++) {
            PolicyName policy = PolicyName.NAMES[i];
            if (matchesPolicyName(name, nameLength, policy.bytes) || (policy.legacyBytes != null && matchesPolicyName(name, nameLength, policy.legacyBytes))) {
                return i;
            }
        }
        return -1;
    }

    @Uninterruptible(reason = "Called during startup.")
    private static boolean matchesPolicyName(CCharPointer name, int length, byte[] expected) {
        if (length != expected.length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (name.read(i) != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static void validatePolicyName(RuntimeOptionKey<String> optionKey, String name) {
        if (name == null) {
            return;
        }

        /* Convert to CCharPointer so that we can use the same code at build-time and run-time. */
        byte[] bytes = (name + '\0').getBytes(StandardCharsets.US_ASCII);
        if (!isValidPolicyName(bytes)) {
            throw RuntimeOptionValidation.invalidOptionValue(optionKey, name, "The specified GC policy does not exist");
        }
    }

    private static boolean isValidPolicyName(byte[] bytes) {
        if (SubstrateUtil.HOSTED) {
            CCharPointer cName = new HostedByteBufferPointer(bytes);
            return getPolicyIndex(cName) >= 0;
        } else {
            try (CCharPointerHolder cName = CTypeConversion.toCBytes(bytes)) {
                return getPolicyIndex(cName.get()) >= 0;
            }
        }
    }

    private CollectionPolicyOptions() {
    }
}
