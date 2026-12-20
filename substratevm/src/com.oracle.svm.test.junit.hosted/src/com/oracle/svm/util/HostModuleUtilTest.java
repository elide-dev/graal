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
package com.oracle.svm.util;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ModuleDesc;
import java.lang.module.ModuleFinder;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HostModuleUtilTest {
    private static final String MODULE = "org.graalvm.truffle.runtime.svm";
    private static final String INSTALLED = "lib/truffle/builder/truffle-runtime-svm.jar";
    private static final String FEATURE = "fixture.BuilderFeature";
    private static final String CLASS_FILE = "fixture/BuilderFeature.class";

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private static byte[] moduleInfo(String name) {
        return ClassFile.of().buildModule(ModuleAttribute.of(ModuleDesc.of(name), builder -> builder.requires(ModuleDesc.of("java.base"), ClassFile.ACC_MANDATED, null)));
    }

    private static byte[] feature() {
        return ClassFile.of().build(ClassDesc.of(FEATURE), builder -> builder.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER));
    }

    private static Path install(Path home, String module) throws IOException {
        Path path = home.resolve(INSTALLED);
        Files.createDirectories(path.getParent());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new JarEntry("module-info.class"));
            out.write(moduleInfo(module));
            out.putNextEntry(new JarEntry(CLASS_FILE));
            out.write(feature());
            out.setComment("sdk");
        }
        return path;
    }

    private static String identify(Path home, Path source, String module) throws IOException, ClassNotFoundException {
        try (var loader = new URLClassLoader(new URL[]{source.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            if (module != null) {
                ModuleLayer parent = ModuleLayer.boot();
                var configuration = parent.configuration().resolve(ModuleFinder.of(source), ModuleFinder.of(), Set.of(module));
                parent.defineModules(configuration, _ -> loader);
            }
            Class<?> type = Class.forName(FEATURE, false, loader);
            Assert.assertEquals(module, type.getModule().getName());
            return HostModuleUtil.hostedBuilderClassName(type, home);
        }
    }

    @Test
    public void acceptsOnlyAnExactModulePathCopy() throws Exception {
        Path home = temporary.getRoot().toPath();
        Path installed = install(home, MODULE);
        Path copy = Files.copy(installed, home.resolve("truffle-runtime-svm-25.jar"));
        Assert.assertEquals(INSTALLED + "/" + FEATURE, identify(home, installed, MODULE));
        Assert.assertEquals(INSTALLED + "/" + FEATURE, identify(home, copy, MODULE));
        Assert.assertNull(identify(home, copy, null));

        // Change only the final byte of the ZIP comment, leaving a loadable JAR of the same size.
        byte[] modified = Files.readAllBytes(copy);
        modified[modified.length - 1]++;
        Path other = Files.write(home.resolve("modified.jar"), modified);
        Assert.assertNull(identify(home, other, MODULE));
        Files.delete(installed);
        Assert.assertNull(identify(home, copy, MODULE));
    }

    @Test
    public void rejectsOtherModulesAndExplodedClasses() throws Exception {
        Path home = temporary.getRoot().toPath();
        String foreign = "other.builder";
        Path copy = Files.copy(install(home, foreign), home.resolve("foreign.jar"));
        Assert.assertNull(identify(home, copy, foreign));

        Path classes = home.resolve("classes.jar");
        Files.createDirectories(classes.resolve("fixture"));
        Files.write(classes.resolve("module-info.class"), moduleInfo(MODULE));
        Files.write(classes.resolve(CLASS_FILE), feature());
        Assert.assertNull(identify(home, classes, MODULE));
    }
}
