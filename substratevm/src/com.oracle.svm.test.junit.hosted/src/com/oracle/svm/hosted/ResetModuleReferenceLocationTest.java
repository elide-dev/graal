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
package com.oracle.svm.hosted;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.guest.staging.core.jdk.ResetModuleReferenceLocation;

public class ResetModuleReferenceLocationTest {
    private final Path path = Path.of("module path", "example.jar").toAbsolutePath();
    private final ResetModuleReferenceLocation transformer = ResetModuleReferenceLocation.create(new String[]{"example.module"}, new String[]{path.toUri().toString()});

    @Test
    public void fileLocationsUseModuleNameAndPreserveType() throws IOException {
        String redactedPath = "/REDACTED/example.module";
        Assert.assertEquals(redactedPath, transformer.transform(null, path.toString()));
        Assert.assertEquals(Path.of(redactedPath), transformer.transform(null, path));
        Assert.assertEquals(new File(redactedPath), transformer.transform(null, path.toFile()));
        Assert.assertEquals(URI.create("file:///REDACTED/example.module"), transformer.transform(null, path.toUri()));
        URL url = (URL) transformer.transform(null, path.toUri().toURL());
        Assert.assertEquals("file:/REDACTED/example.module", url.toExternalForm());
    }

    @Test
    public void receiverTakesPrecedenceAndUnknownPathsAreRedacted() {
        var receiver = ModuleLayer.boot().configuration().findModule("java.base").orElseThrow().reference();
        Assert.assertEquals("/REDACTED/java.base", transformer.transform(receiver, path.toString()));
        Assert.assertEquals(URI.create("file:///REDACTED/java.base"), transformer.transform(receiver, path.toUri()));
        Assert.assertEquals("/REDACTED", transformer.transform(null, "unknown.jar"));
        Assert.assertEquals(URI.create("file:///REDACTED"), transformer.transform(null, URI.create("file:///unknown.jar")));
    }

    @Test
    public void nonFileLocationsKeepTheirIdentity() throws IOException {
        URI uri = URI.create("jrt:/java.base");
        URL url = uri.toURL();
        Assert.assertSame(uri, transformer.transform(null, uri));
        Assert.assertSame(url, transformer.transform(null, url));
        Assert.assertNull(transformer.transform(null, null));
    }

    @Test
    public void clearsJarReaderCache() throws IOException {
        Path jar = Files.createTempFile("module-reader", ".jar");
        try {
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
                out.finish();
            }
            try (JarFile file = new JarFile(jar.toFile())) {
                Assert.assertNull(transformer.transform(null, file));
            }
        } finally {
            Files.delete(jar);
        }
    }
}
