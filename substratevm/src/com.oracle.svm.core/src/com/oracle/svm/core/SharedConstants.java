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
package com.oracle.svm.core;

import java.util.function.BiConsumer;

import jdk.graal.compiler.util.Digest;

/**
 * Contains constants shared between the driver and the image builder.
 */
public final class SharedConstants {
    /* Launch protocol for a separate builder. An embedded driver cannot resolve its classes. */
    public static final String GENERATOR_MODULE = "org.graalvm.nativeimage.builder";
    public static final String GENERATOR_CLASS = "com.oracle.svm.hosted.NativeImageGeneratorRunner";
    public static final String SYSTEM_CLASS_LOADER = "com.oracle.svm.hosted.NativeImageSystemClassLoader";
    public static final String COMMON_POOL_THREAD_FACTORY = SYSTEM_CLASS_LOADER + "$NativeImageForkJoinWorkerThreadFactory";
    public static final String COMMON_POOL_EXCEPTION_HANDLER = "com.oracle.svm.hosted.CommonPoolUncaughtExceptionHandler";
    public static final String IMAGE_BUILDER_ARG_FILE_OPTION = "--image-args-file=";
    public static final String CLASS_IDENTITY_HASH_CODES_FILE_NAME = "class-identity-hash-codes.bin";
    public static final String VISUAL_STUDIO_MINIMUM_REQUIRED_VERSION = "17.6";
    public static final String VISUAL_STUDIO_MINIMUM_REQUIRED_VERSION_TEXT = "Visual Studio 2022 version " + VISUAL_STUDIO_MINIMUM_REQUIRED_VERSION + ".0";

    public static String imageBuildID(String value) {
        return Digest.digestAsUUID(value).toString();
    }

    /**
     * The name of the environment variable containing the path to the temporary directory that is
     * available during the process lifetime of the Native Image driver.
     */
    public static final String DRIVER_TEMP_DIR_ENV_VARIABLE = "DRIVER_TEMP_DIR_ENV_VARIABLE";

    /**
     * The name of the Java environment variable used to indicate that it is a build initiated due
     * to a {@link com.oracle.svm.core.util.ExitStatus#REBUILD_AFTER_ANALYSIS exit status}. The
     * environment variable is not set for all other builds.
     */
    public static final String REBUILD_AFTER_ANALYSIS_MARKER = "com.oracle.svm.rebuild";

    /**
     * The name of the environment variable containing paths to JAR files that are provided
     * internally by the native image on its image class or module path.
     */
    public static final String IMAGE_PROVIDED_JARS_ENV_VARIABLE = "com.oracle.svm.provided";

    /**
     * Configure the JDK in the VM that links application call sites. In the default configuration
     * this is the builder JVM. Isolated builds also need these properties at guest startup.
     */
    public static void forEachMethodHandleProperty(BiConsumer<String, String> setProperty) {
        // A linked call site must not put a lambda with run-time initialization in the image heap.
        setProperty.accept("jdk.internal.lambda.disableEagerInitialization", "true");
        // Retain the driver defaults for JDKs that use the older property names.
        setProperty.accept("jdk.internal.lambda.eagerlyInitialize", "false");
        setProperty.accept("java.lang.invoke.InnerClassLambdaMetafactory.initializeLambdas", "false");

        /*
         * JIT profiling normally delays inlining and specializes guardWithTest based on its
         * observed targets. AOT compilation cannot rely on either profile. In particular, the
         * method handles used by record hashCode and equals must be optimizable immediately.
         */
        setProperty.accept("java.lang.invoke.MethodHandle.DONT_INLINE_THRESHOLD", "-1");
        setProperty.accept("java.lang.invoke.MethodHandle.PROFILE_GWT", "false");
    }
}
