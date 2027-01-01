/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2021, 2021, Alibaba Group Holding Limited. All rights reserved.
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

package com.oracle.svm.core.option;

import static com.oracle.svm.shared.util.VMError.shouldNotReachHere;

import java.util.function.Function;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.shared.option.APIOption;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.IntentionallyUnsupportedOptions;
import com.oracle.svm.shared.option.SubstrateOptionsParser;

import jdk.graal.compiler.core.common.EnterpriseCompatibility;
import jdk.graal.compiler.core.common.util.CompilationAlarm;
import jdk.graal.compiler.hotspot.CompilerConfigurationFactory;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionDescriptor;
import jdk.graal.compiler.options.OptionDescriptors;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionType;

/**
 * Common option keys and descriptor handling for the driver and image builder.
 */
public class CommonOptions {

    public static final OptionKey<String> PrintFlags = com.oracle.svm.guest.staging.option.CommonOptions.PrintFlags;

    public static final OptionKey<String> PrintFlagsWithExtraHelp = com.oracle.svm.guest.staging.option.CommonOptions.PrintFlagsWithExtraHelp;

    // SDK native-image.properties files use these options even in a minimal application.
    @APIOption(name = "features") //
    @Option(help = "A comma-separated list of fully qualified Feature implementation classes")//
    public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> Features = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Strings.buildWithCommaDelimiter());

    public static final String CLASS_INIT_SEPARATOR = ":";
    public static final String SUFFIX_BUILD_TIME = CLASS_INIT_SEPARATOR + "build_time";
    public static final String SUFFIX_RUN_TIME = CLASS_INIT_SEPARATOR + "run_time";

    private static class InitializationValueTransformer implements Function<Object, Object> {
        private final String suffix;

        InitializationValueTransformer(String suffix) {
            this.suffix = suffix;
        }

        @Override
        public Object apply(Object o) {
            String[] elements = o.toString().split(",");
            if (elements.length == 0) {
                return suffix;
            }
            String[] results = new String[elements.length];
            for (int i = 0; i < elements.length; i++) {
                results[i] = elements[i] + suffix;
            }
            return String.join(",", results);
        }
    }

    private static class InitializationValueRunTime extends InitializationValueTransformer {
        InitializationValueRunTime() {
            super(SUFFIX_RUN_TIME);
        }
    }

    private static class InitializationValueBuildTime extends InitializationValueTransformer {
        InitializationValueBuildTime() {
            super(SUFFIX_BUILD_TIME);
        }
    }

    @APIOption(name = "initialize-at-run-time", valueTransformer = InitializationValueRunTime.class, defaultValue = "", //
                    customHelp = "A comma-separated list of packages and classes (and implicitly all of their subclasses) that must be initialized at runtime and not during image building. An empty string is currently not supported.")//
    @APIOption(name = "initialize-at-build-time", valueTransformer = InitializationValueBuildTime.class, defaultValue = "", //
                    customHelp = "A comma-separated list of packages and classes (and implicitly all of their superclasses) that are initialized during image generation. An empty string designates all packages.")//
    @APIOption(name = "delay-class-initialization-to-runtime", valueTransformer = InitializationValueRunTime.class, deprecated = "Use --initialize-at-run-time.", defaultValue = "")//
    @APIOption(name = "rerun-class-initialization-at-runtime", valueTransformer = InitializationValueRunTime.class, deprecated = "Equivalent to --initialize-at-run-time.", defaultValue = "") //
    @Option(help = "A comma-separated list of classes appended with their initialization strategy ('" + SUFFIX_BUILD_TIME + "' or '" + SUFFIX_RUN_TIME + "')", type = OptionType.User)//
    public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> ClassInitialization = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Strings.build());

    /**
     * Classify descriptors in the calling VM. An embedded driver discovers its own options without
     * loading the hosted parser or exchanging option keys with the builder.
     */
    public static void collectOptions(Iterable<OptionDescriptors> optionDescriptors, EconomicMap<String, OptionDescriptor> allHostedOptions,
                    EconomicMap<String, OptionDescriptor> allRuntimeOptions) {
        IntentionallyUnsupportedOptions.add(CompilerConfigurationFactory.Options.CompilerConfiguration);
        IntentionallyUnsupportedOptions.add(CompilationAlarm.Options.CompilationNoProgressPeriod);

        SubstrateOptionsParser.collectOptions(optionDescriptors, descriptor -> {
            String name = descriptor.getName();

            // The driver and the initial hosted parser run before the annotation extractor exists.
            // Checkstyle: allow direct annotation access
            if (descriptor.getDeclaringClass().getAnnotation(Platforms.class) != null) {
                // Checkstyle: disallow direct annotation access
                throw UserError.abort("Options must not be declared in a class that has a @%s annotation: option %s declared in %s",
                                Platforms.class.getSimpleName(), name, descriptor.getDeclaringClass().getTypeName());
            }

            if (!(descriptor.getOptionKey() instanceof RuntimeOptionKey<?>)) {
                putOption(allHostedOptions, name, descriptor);
            }
            if (!(descriptor.getOptionKey() instanceof HostedOptionKey<?>)) {
                putOption(allRuntimeOptions, name, descriptor);
            }
        });
    }

    private static void putOption(EconomicMap<String, OptionDescriptor> options, String name, OptionDescriptor descriptor) {
        OptionDescriptor existing = options.put(name, descriptor);
        if (existing != null) {
            OptionDescriptor kept = EnterpriseCompatibility.resolveDuplicateOption(existing, descriptor);
            if (kept == null) {
                throw shouldNotReachHere("Option name \"" + name + "\" has multiple definitions: " + existing.getLocation() + " and " + descriptor.getLocation());
            }
            options.put(name, kept);
        }
    }
}
