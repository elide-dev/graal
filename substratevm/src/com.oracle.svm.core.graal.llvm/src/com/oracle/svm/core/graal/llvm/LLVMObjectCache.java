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
package com.oracle.svm.core.graal.llvm;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntFunction;

/**
 * Relocatable objects from a trusted SDK or the builder's private, local cache. The key covers
 * exactly the ordered bitcode inputs to the batch compiler and the implementation and settings
 * of that compiler. In particular, filenames, batch numbers and worker counts are immaterial.
 * Never read objects from application dependencies. Each hit takes the same stack map, symbol
 * resolution and final link path as a fresh compilation.
 */
public final class LLVMObjectCache {
    private static final String FORMAT = "llvm-v1";
    private static final int LIMIT = 64 * 1024 * 1024;
    private static final boolean TRACE = Boolean.getBoolean("svm.llvmCache.trace") || Boolean.getBoolean("svm.graphCache.trace");
    private final Path installed;
    private final Path local;
    private final byte[] profile;
    private final LongAdder hits = new LongAdder();
    private final LongAdder sdkHits = new LongAdder();
    private final LongAdder reused = new LongAdder();

    private LLVMObjectCache(Path installed, Path local, byte[] profile) {
        this.installed = installed;
        this.local = local;
        this.profile = profile;
    }

    public static LLVMObjectCache open(Path library, Class<?> backend, List<String> settings) {
        if (!Boolean.parseBoolean(System.getProperty("svm.llvmCache", "true"))) {
            return null;
        }
        try {
            var digest = sha256();
            add(digest, FORMAT);
            add(digest, System.getProperty("os.name"));
            add(digest, System.getProperty("os.arch"));
            // Cover changes to the C bindings, LLVM preparation steps and command-line settings.
            for (var type : List.of(LLVMObjectCache.class, backend)) {
                Path source = builderJar(type);
                if (source == null) {
                    return null;
                }
                digest.update(fileDigest(source));
            }
            digest.update(fileDigest(library));
            for (String value : settings) {
                add(digest, value);
            }
            Path sdk = Path.of(System.getProperty("java.home"), "lib", "svm", "rote", FORMAT);
            Path root = Path.of(System.getProperty("svm.rote.cacheDir", System.getenv().getOrDefault("XDG_CACHE_HOME", System.getProperty("user.home") + "/.cache")));
            return new LLVMObjectCache(sdk, root.resolve("graalvm/native-image").resolve(FORMAT), digest.digest());
        } catch (IOException | URISyntaxException | ClassNotFoundException | IllegalArgumentException e) {
            trace("disabled", e);
            return null;
        }
    }

    private static Path builderJar(Class<?> type) throws IOException, URISyntaxException, ClassNotFoundException {
        String name = type.getName();
        if (ClassLoader.getSystemClassLoader().loadClass(name) != type) {
            return null;
        }
        // The builder's system loader may expose the same resource through both its parent and
        // its delegate. Disable caching if any other source could supply the class.
        var resources = ClassLoader.getSystemResources(name.replace('.', '/') + ".class");
        if (!resources.hasMoreElements()) {
            return null;
        }
        var resource = resources.nextElement();
        while (resources.hasMoreElements()) {
            if (!resource.toExternalForm().equals(resources.nextElement().toExternalForm())) {
                return null;
            }
        }
        if (!"jar".equals(resource.getProtocol()) || !(resource.openConnection() instanceof JarURLConnection jar) || !"file".equals(jar.getJarFileURL().getProtocol())) {
            return null;
        }
        return Path.of(jar.getJarFileURL().toURI());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] fileDigest(Path path) throws IOException {
        var digest = sha256();
        try (var in = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) != -1;) {
                digest.update(buffer, 0, n);
            }
        }
        return digest.digest();
    }

    private static void add(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    String key(int start, int end, IntFunction<byte[]> bitcode) {
        var digest = sha256();
        digest.update(profile);
        for (int id = start; id < end; id++) {
            byte[] data = bitcode.apply(id);
            for (int shift = 0; shift < Integer.SIZE; shift += Byte.SIZE) {
                digest.update((byte) (data.length >>> shift));
            }
            digest.update(data);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static byte[] checksum(String key, byte[] object) {
        var digest = sha256();
        add(digest, key);
        return digest.digest(object);
    }

    boolean restore(String key, Path output, int methods) {
        if (read(installed.resolve(key), key, output)) {
            sdkHits.increment();
        } else if (!read(local.resolve(key), key, output)) {
            return false;
        }
        hits.increment();
        reused.add(methods);
        return true;
    }

    private static boolean read(Path file, String key, Path output) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (var in = Files.newInputStream(file)) {
            int header = 32;
            long size = Files.size(file) - header;
            if (size <= 0 || size > LIMIT) {
                return false;
            }
            byte[] expected = in.readNBytes(header);
            byte[] object = in.readNBytes((int) size + 1);
            if (object.length != size || !MessageDigest.isEqual(expected, checksum(key, object))) {
                return false;
            }
            Files.write(output, object);
            return true;
        } catch (IOException e) {
            trace("read skipped", e);
            return false;
        }
    }

    void save(String key, Path objectPath) {
        try {
            if (Files.size(objectPath) > LIMIT) {
                return;
            }
            byte[] object = Files.readAllBytes(objectPath);
            Files.createDirectories(local);
            Path temp = Files.createTempFile(local, "batch", ".tmp");
            try {
                try (var out = Files.newOutputStream(temp)) {
                    out.write(checksum(key, object));
                    out.write(object);
                }
                Files.move(temp, local.resolve(key), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | UnsupportedOperationException e) {
            trace("write skipped", e);
        }
    }

    private static void trace(String operation, Exception e) {
        if (TRACE) {
            System.out.printf("LLVM object cache %s (%s)%n", operation, e.getMessage());
        }
    }

    void report(int batches, int methods) {
        if (TRACE) {
            System.out.printf("LLVM object cache batches=%d hits=%d sdk_hits=%d methods=%d reused=%d%n", batches, hits.sum(), sdkHits.sum(), methods, reused.sum());
        }
    }
}
