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
package com.oracle.svm.core.compress;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.impl.InternalPlatform;

import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionValidation;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.BundleMember;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.SubstrateOptionsParser;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.Option;

/**
 * Options for the build-time compression of large, cold image-heap byte arrays (encoded graphs for
 * runtime compilation, frame information, embedded resources, reflection metadata, heap-dump
 * metadata). Compressed blobs are inflated lazily at run time by the statically linked zstd decoder.
 */
public final class CompressedBlobOptions {
    @Option(help = "Compress large cold image-heap blobs (encoded graphs, frame information, embedded resources, reflection and heap-dump metadata) with zstd at build time and inflate them lazily at run time. " +
                    "Only supported on native platforms; ignored by default elsewhere (e.g. Web Image).")//
    public static final HostedOptionKey<Boolean> CompressHeapBlobs = new HostedOptionKey<>(true, CompressedBlobOptions::validateCompressHeapBlobs);

    @Option(help = "Zstd compression level used for image-heap blobs. Only affects build time.")//
    public static final HostedOptionKey<Integer> HeapBlobCompressionLevel = new HostedOptionKey<>(19);

    @Option(help = "Uncompressed chunk size in bytes for image-heap blobs that are accessed randomly (frame information, encoded graphs). Must be a power of 2.")//
    public static final HostedOptionKey<Integer> HeapBlobChunkSize = new HostedOptionKey<>(64 * 1024);

    @Option(help = "Train a zstd dictionary per blob so that small chunks keep the compression ratio of the whole blob.")//
    public static final HostedOptionKey<Boolean> HeapBlobDictionaries = new HostedOptionKey<>(true);

    @Option(help = "Allow runtime compilation graph encodings to be compressed and outlined when heap blob compression is enabled.")//
    public static final HostedOptionKey<Boolean> CompressGraphEncodings = new HostedOptionKey<>(true);

    @Option(help = "Allow frame information to be compressed and outlined when heap blob compression is enabled.")//
    public static final HostedOptionKey<Boolean> CompressFrameInformation = new HostedOptionKey<>(true);

    @Option(help = "Image-heap blobs smaller than this many bytes are stored uncompressed.")//
    public static final HostedOptionKey<Integer> HeapBlobMinimumSize = new HostedOptionKey<>(32 * 1024);

    @Option(help = "Print the uncompressed and compressed size of every kind of image-heap blob, and which blobs are stored raw and why, at the end of the build.")//
    public static final HostedOptionKey<Boolean> PrintHeapBlobCompression = new HostedOptionKey<>(false);

    @Option(help = "Include support for recording a heap-blob profile with -XX:RecordHeapBlobProfile=<file>, for -H:HeapBlobProfile. Implied by -H:HeapBlobProfile, " +
                    "so that the image a profile was recorded with and the image built from it contain the same code.")//
    public static final HostedOptionKey<Boolean> HeapBlobProfiling = new HostedOptionKey<>(false);

    @Option(help = "Heap-blob profiles recorded with -XX:RecordHeapBlobProfile (comma-separated files). Blobs and chunks that a profiled run read are stored uncompressed, " +
                    "so that startup does not inflate them; without a profile, every blob is stored as -H:CompressHeapBlobs decides.")//
    @BundleMember(role = BundleMember.Role.Input)//
    public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Paths> HeapBlobProfile = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Paths.buildWithCommaDelimiter());

    @Option(help = "Write a profile of the compressed image-heap blobs that this run reads to the given file when the isolate tears down, for -H:HeapBlobProfile. " +
                    "Requires an image built with -H:+HeapBlobProfiling.")//
    public static final RuntimeOptionKey<String> RecordHeapBlobProfile = new RuntimeOptionKey<>(null);

    @Option(help = "Store cold image-heap blobs (e.g. heap-dump metadata) outside the mapped image, in non-allocated sections of the image file that are mapped on first use, one per role " +
                    "(error, jit, deopt, diagnostics, resources, lang, jfr). Requires the LIR backend on Linux or, with sidecars, macOS.")//
    public static final HostedOptionKey<Boolean> OutlineHeapBlobs = new HostedOptionKey<>(true);

    @Option(help = "Store outlined data in files named <executable>.svm_outlined.<role> next to the executable. Requires Linux or macOS.")//
    public static final HostedOptionKey<Boolean> OutlinedDataSidecars = new HostedOptionKey<>(false);

    @Option(help = "Outline cold embedded resources of at least 512 bytes per slot in the resources role.")//
    public static final HostedOptionKey<Boolean> OutlineResourceBlobs = new HostedOptionKey<>(false);

    @Option(help = "Route nonempty embedded resources by path prefix, for example lang:languages/ or error:errors/. The longest matching prefix wins.")//
    public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> OutlinedResourcePrefix = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Strings.build());

    @Option(help = "Outline the built-in JFR recording configurations in a separate jfr role.")//
    public static final HostedOptionKey<Boolean> OutlineJfrConfigurations = new HostedOptionKey<>(false);

    @Option(help = "Verify sidecar chunks on first use (lazy, the default) or all at mapping time (eager). Per-role overrides: eager,jit=lazy,deopt=lazy.")//
    public static final RuntimeOptionKey<String> OutlinedDataVerification = new RuntimeOptionKey<>("lazy", null, CompressedBlobOptions::validateOutlinedData) {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, String oldValue, String newValue) {
            super.onValueUpdate(values, oldValue, newValue);
            eagerRoles = parseRoles(newValue, "eager");
        }
    };

    private static int eagerRoles;

    static boolean verifyAtMapping(int role) {
        return (eagerRoles & (1 << role)) != 0;
    }

    @Option(help = "What to do when outlined image data is missing or invalid, e.g. because a tool removed its section from the image file: 'optional' degrades the feature that needs it " +
                    "(heap dumps report that they are unsupported), 'require' is a fatal error. A comma-separated list sets the policy per role, e.g. 'optional,diagnostics=require'.")//
    public static final RuntimeOptionKey<String> OutlinedData = new RuntimeOptionKey<>("optional", null, CompressedBlobOptions::validateOutlinedData) {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, String oldValue, String newValue) {
            super.onValueUpdate(values, oldValue, newValue);
            requiredOutlinedRoles = parseRoles(newValue, POLICY_REQUIRE);
        }
    };

    /**
     * Whether image-heap blobs are compressed. Compressed blobs are inflated by the statically
     * linked native zstd decoder through {@link org.graalvm.nativeimage.PinnedObject pinned}
     * arrays, so this is only supported on native platforms: on others (Web Image) the default is
     * ignored, which keeps the inflation paths unreachable.
     */
    @Fold
    public static boolean isEnabled() {
        return CompressHeapBlobs.getValue() && isSupported();
    }

    private static boolean isSupported() {
        return Platform.includedIn(InternalPlatform.NATIVE_ONLY.class);
    }

    private static void validateCompressHeapBlobs(HostedOptionKey<Boolean> optionKey) {
        if (optionKey.hasBeenSet() && optionKey.getValue() && !isSupported()) {
            throw UserError.abort("%s is supported only with native target platforms.", SubstrateOptionsParser.commandArgument(optionKey, "+"));
        }
    }

    private static final String POLICY_REQUIRE = "require";
    private static final String POLICY_OPTIONAL = "optional";

    private static void validateOutlinedData(RuntimeOptionKey<String> optionKey) {
        String value = optionKey.getValue();
        for (String token : value.split(",", -1)) {
            String policy = token;
            int equals = token.indexOf('=');
            if (equals >= 0) {
                String role = token.substring(0, equals);
                boolean known = false;
                for (int r = 0; r < com.oracle.svm.core.compress.OutlinedData.ROLE_COUNT; r++) {
                    known |= com.oracle.svm.core.compress.OutlinedData.getRoleName(r).equals(role);
                }
                if (!known) {
                    throw RuntimeOptionValidation.abort("Option '" + optionKey.getName() + "': unknown outlined-data role '" + role + "'.");
                }
                policy = token.substring(equals + 1);
            }
            if (optionKey == OutlinedDataVerification) {
                if (!"lazy".equals(policy) && !"eager".equals(policy)) {
                    throw RuntimeOptionValidation.abort("Option '" + optionKey.getName() + "': expected 'lazy' or 'eager', got '" + policy + "'.");
                }
            } else if (!POLICY_REQUIRE.equals(policy) && !POLICY_OPTIONAL.equals(policy)) {
                throw RuntimeOptionValidation.abort("Option '" + optionKey.getName() + "': the policy must be 'require' or 'optional', but is '" + policy + "'.");
            }
        }
    }

    /**
     * Bit per role whose data {@link #OutlinedData} requires, updated whenever the option changes
     * (including at build time, so that a baked-in default is part of the image).
     */
    private static int requiredOutlinedRoles;

    private static int parseRoles(String value, String enabled) {
        int defaultMask = 0;
        int overridden = 0;
        int required = 0;
        for (String token : value.split(",", -1)) {
            int equals = token.indexOf('=');
            if (equals < 0) {
                defaultMask = enabled.equals(token) ? (1 << com.oracle.svm.core.compress.OutlinedData.ROLE_COUNT) - 1 : 0;
                continue;
            }
            String role = token.substring(0, equals);
            for (int r = 0; r < com.oracle.svm.core.compress.OutlinedData.ROLE_COUNT; r++) {
                if (com.oracle.svm.core.compress.OutlinedData.getRoleName(r).equals(role)) {
                    overridden |= 1 << r;
                    required = enabled.equals(token.substring(equals + 1)) ? required | (1 << r) : required & ~(1 << r);
                }
            }
        }
        /* Per-role policies win over the default, regardless of their order. */
        return (defaultMask & ~overridden) | required;
    }

    /**
     * Whether {@link #OutlinedData} requires the data of the given role. Does not allocate, so that
     * it can be called from code that must not allocate.
     */
    public static boolean isOutlinedRoleRequired(int role) {
        return (requiredOutlinedRoles & (1 << role)) != 0;
    }

    /** Whether images include support for recording heap-blob profiles. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static boolean includeProfiling() {
        return HeapBlobProfiling.getValue() || !HeapBlobProfile.getValue().values().isEmpty();
    }

    private CompressedBlobOptions() {
    }
}
