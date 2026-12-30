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

import static jdk.graal.compiler.util.Digest.DigestBuilder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.Assert;
import org.junit.Test;

import jdk.graal.compiler.test.AddExports;

@AddExports({"java.base/jdk.internal.loader", "java.base/jdk.internal.module"})
public class NativeImageClassLoaderSupportTest {

    @Test
    public void guestConfigurationRespectsModuleEncapsulation() throws IOException {
        String metadata = "META-INF/native-image/test/reachability-metadata.json";
        String lock = "config/.lock";
        String closed = "internal/closed.json";
        URI root = URI.create("file:///guest%20application/");
        ModuleDescriptor descriptor = ModuleDescriptor.newModule("application").opens("config").packages(Set.of("internal")).build();
        ModuleReference application = new ModuleReference(descriptor, root) {
            @Override
            public ModuleReader open() {
                return new ModuleReader() {
                    @Override
                    public Optional<URI> find(String name) {
                        return list().filter(name::equals).findFirst().map(root::resolve);
                    }

                    @Override
                    public Stream<String> list() {
                        return Stream.of(metadata, lock, closed);
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        };
        NativeImageClassLoader loader = new NativeImageClassLoader(List.of(), Configuration.empty(), ClassLoader.getPlatformClassLoader());
        List<ModuleReference> guest = List.of(application);
        Assert.assertEquals(List.of(root.resolve(metadata).toURL()), Collections.list(loader.findGuestResources(metadata, guest)));
        Assert.assertEquals(List.of(root.resolve(lock).toURL()), Collections.list(loader.findGuestResources(lock, guest)));
        Assert.assertFalse(loader.findGuestResources(closed, guest).hasMoreElements());
        // The extra search is local to configuration parsing, even after opening the module reader.
        Assert.assertFalse(loader.getResources(metadata).hasMoreElements());
        Assert.assertNull(loader.getResource(lock));
        // Configuration discovery must not inherit resources from the builder or its parents.
        String parentResource = "java/lang/Object.class";
        Assert.assertTrue(loader.getResources(parentResource).hasMoreElements());
        Assert.assertFalse(loader.findGuestResources(parentResource, guest).hasMoreElements());
        Assert.assertFalse(loader.findGuestResources(parentResource, List.of()).hasMoreElements());
    }

    @Test
    public void pathDigestForSmallInputMatchesSingleArrayDigest() throws IOException {
        byte[] input = createInput(1024);

        DigestBuilder expected = new DigestBuilder();
        expected.update(input);

        Assert.assertArrayEquals(expected.digest(), digest(input, 1));
    }

    @Test
    public void pathDigestForLargeInputIgnoresShortReadBoundaries() throws IOException {
        byte[] input = createInput(200_000);
        byte[] expected = digest(input, input.length);

        Assert.assertArrayEquals(expected, digest(input, 1));
        Assert.assertArrayEquals(expected, digest(input, 17));
        Assert.assertArrayEquals(expected, digest(input, 8191));
    }

    private static byte[] digest(byte[] input, int maxBytesPerRead) throws IOException {
        DigestBuilder db = new DigestBuilder();
        NativeImageClassLoaderSupport.updatePathDigest(db, new ShortReadInputStream(input, maxBytesPerRead));
        return db.digest();
    }

    private static byte[] createInput(int length) {
        byte[] input = new byte[length];
        for (int i = 0; i < input.length; i++) {
            input[i] = (byte) (31 * i + 7);
        }
        return input;
    }

    private static final class ShortReadInputStream extends ByteArrayInputStream {
        private final int maxBytesPerRead;

        private ShortReadInputStream(byte[] input, int maxBytesPerRead) {
            super(Arrays.copyOf(input, input.length));
            this.maxBytesPerRead = maxBytesPerRead;
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            return super.read(b, off, Math.min(len, maxBytesPerRead));
        }
    }
}
