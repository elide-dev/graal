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
package com.oracle.svm.util;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.oracle.svm.shared.util.ReflectionUtil;
import jdk.graal.compiler.vmaccess.ResolvedJavaModule;

/**
 * Utilities to access {@linkplain ResolvedJavaModule runtime modules} from hosted code.
 */
public abstract class HostModuleUtil {

    /**
     * Updates the module of {@code hostedClass} to read {@code runtimeModule} during the image
     * build. This method is not meant to change any runtime property of {@code runtimeModule}.
     */
    public static void addReads(Class<?> hostedClass, ResolvedJavaModule runtimeModule) {
        addReads(hostedClass.getModule(), runtimeModule);
    }

    /**
     * Updates a {@code hostedModule} to read {@code runtimeModule} during the image build. This
     * method is not meant to change any runtime property of {@code runtimeModule}.
     */
    private static void addReads(Module hostedModule, ResolvedJavaModule runtimeModule) {
        Method addReadsMethod = ReflectionUtil.lookupMethod(true, runtimeModule.getClass(), "addReads", Module.class);
        if (addReadsMethod != null) {
            ReflectionUtil.invokeMethod(addReadsMethod, runtimeModule, hostedModule);
        }
    }

    /** Return the name of a module from a hosted service catalog, or null for an unnamed module. */
    public static String hostedModuleName(Module module) {
        return module.getName();
    }

    /** Only providers in the same hosted layer and loader may be reordered together. */
    public static boolean sameHostedModuleScope(Module first, Module second) {
        return first.getLayer() == second.getLayer() && first.getClassLoader() == second.getClassLoader();
    }

    /** Compare modules of host classes, such as compiler nodes, without resolving guest types. */
    public static boolean sameHostedModule(Class<?> first, Class<?> second) {
        return first.getModule() == second.getModule();
    }

    /** Identify a builder class by boot module or by its SDK-relative JAR, never by guest name alone. */
    public static String hostedBuilderClassName(Class<?> type, Path home) {
        Module module = type.getModule();
        if (module.getLayer() == ModuleLayer.boot()) {
            return module.getName() + "/" + type.getName();
        }
        // Tools such as the Truffle runtime contribute builder JARs outside the boot layer.
        var source = type.getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null && "file".equals(source.getLocation().getProtocol())) {
            try {
                Path path = Path.of(source.getLocation().toURI());
                if (path.getFileName() == null || !path.getFileName().toString().endsWith(".jar") || !Files.isRegularFile(path)) {
                    return null;
                }
                if ("org.graalvm.truffle.runtime.svm".equals(module.getName())) {
                    // A module-path dependency can supply the same builder as the SDK. Bind only
                    // an exact copy to the installed JAR, which the SDK index validates separately.
                    Path installed = home.resolve("lib/truffle/builder/truffle-runtime-svm.jar");
                    if (!Files.isRegularFile(installed) || Files.mismatch(path, installed) != -1) {
                        return null;
                    }
                    path = installed;
                }
                path = path.normalize();
                if (path.startsWith(home.resolve("lib"))) {
                    return home.relativize(path).toString().replace('\\', '/') + "/" + type.getName();
                }
            } catch (IOException | URISyntaxException | IllegalArgumentException ignored) {
                // An unsupported origin cannot be matched to an installed tool.
            }
        }
        return null;
    }

    /** Resolve a subclass in the same hosted module as its base, without initializing it. */
    public static <T> Class<? extends T> findHostedSubclass(Class<T> base, String name) {
        Class<?> type = Class.forName(base.getModule(), name);
        return type != null && base.isAssignableFrom(type) ? type.asSubclass(base) : null;
    }

    private HostModuleUtil() {
    }
}
