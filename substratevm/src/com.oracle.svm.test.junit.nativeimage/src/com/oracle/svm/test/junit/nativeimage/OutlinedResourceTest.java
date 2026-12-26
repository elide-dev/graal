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
package com.oracle.svm.test.junit.nativeimage;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeResourceAccess;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.compress.OutlinedData;
import com.oracle.svm.test.api.NativeImageBuildArgs;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

/** Run with the resource prefixes and monitoring options from the outlined-data gate. */
@NativeImageBuildArgs("--features=com.oracle.svm.test.junit.nativeimage.OutlinedResourceTest$ResourcesFeature")
public class OutlinedResourceTest {
    private static final String LANGUAGE = "sample/language/bytecode";
    private static final String ERROR = "sample/errors/messages";
    private static final String DATA = "sample/data";

    public static final class ResourcesFeature implements Feature {
        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            Module module = access.getApplicationClassLoader().getUnnamedModule();
            RuntimeResourceAccess.addResource(module, "sample/duplicate", payload("first"));
            RuntimeResourceAccess.addResource(module, "sample/duplicate", payload("second"));
            for (String name : List.of(LANGUAGE, ERROR, DATA, DATA + "2")) {
                RuntimeResourceAccess.addResource(module, name, payload(name));
            }
        }
    }

    private static byte[] payload(String name) {
        return name.repeat(256).getBytes(StandardCharsets.UTF_8);
    }

    private static void read(String name) throws Exception {
        try (InputStream in = OutlinedResourceTest.class.getResourceAsStream("/" + name)) {
            Assert.assertNotNull(name, in);
            Assert.assertArrayEquals(payload(name), in.readAllBytes());
        }
    }

    @Test
    public void testIndependentRoles() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("svm.test.outlinedResources"));
        Assert.assertTrue(OutlinedData.isEnabled());
        Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_LANG));
        Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_ERROR));
        FutureTask<Void> task = new FutureTask<>(() -> {
            read(LANGUAGE);
            return null;
        });
        Thread.startVirtualThread(task);
        task.get();
        Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_LANG));
        Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_ERROR));
        read(DATA + "2");
        Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_RESOURCES));
        System.gc();
        read(DATA);
        var roots = Collections.list(OutlinedResourceTest.class.getClassLoader().getResources("sample/duplicate"));
        Assert.assertEquals(2, roots.size());
        try (InputStream first = roots.get(0).openStream(); InputStream second = roots.get(1).openStream()) {
            Assert.assertArrayEquals(payload("first"), first.readAllBytes());
            Assert.assertArrayEquals(payload("second"), second.readAllBytes());
        }
        read(LANGUAGE);
        read(ERROR);
        Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_ERROR));
        Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_DIAGNOSTICS));
    }

    @Test
    public void testRecording() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("svm.test.outlinedResources"));
        Assert.assertFalse(OutlinedData.isRoleMapped(OutlinedData.ROLE_JFR));
        Configuration config = Configuration.getConfiguration("default");
        Assert.assertTrue(OutlinedData.isRoleMapped(OutlinedData.ROLE_JFR));
        Assert.assertSame(config, Configuration.getConfiguration("default"));
        Assert.assertFalse(Configuration.getConfiguration("profile").getSettings().isEmpty());
        Assert.assertTrue(Configuration.getConfigurations().contains(config));
        Path path = Files.createTempFile("outlined-recording", ".jfr");
        try (Recording recording = new Recording(config)) {
            recording.enable("jdk.ThreadStart");
            recording.start();
            Thread.ofPlatform().start(() -> {
            }).join();
            recording.stop();
            recording.dump(path);
            Assert.assertTrue(RecordingFile.readAllEvents(path).stream().anyMatch(e -> e.getEventType().getName().equals("jdk.ThreadStart")));
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
