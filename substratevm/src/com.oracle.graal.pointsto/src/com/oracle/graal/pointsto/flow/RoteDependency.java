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
package com.oracle.graal.pointsto.flow;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.graalvm.collections.EconomicMap;

import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.graal.compiler.util.json.JsonParser;

/**
 * Rote JVM declaration hints. Only the builder can produce executable cache entries. Never load
 * serialized graphs, node classes, ABI stubs or machine code supplied by an application JAR.
 */
record RoteDependency(Path binary, String key, Set<String> owners) {
    private static final String FACTS = "META-INF/rote/facts.json";
    private static final String ARTIFACT = "META-INF/rote/artifact.sha256";
    private static final int MEMBER_LIMIT = 48 * 1024 * 1024;
    private static final int ARCHIVE_LIMIT = 128 * 1024 * 1024;
    private static final int ENTRY_LIMIT = 32768;
    private static final int JSON_DEPTH_LIMIT = 64;
    private static final int JSON_TOKEN_LIMIT = 1_000_000;
    private static final Set<String> TYPES = Set.of("class", "interface", "annotation", "enum", "record");

    boolean matches(URL source) {
        if (source == null || !"file".equals(source.getProtocol())) {
            return false;
        }
        try {
            return binary.equals(Path.of(source.toURI()).toRealPath());
        } catch (IOException | URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    static RoteDependency read(Path binary) throws IOException {
        if (binary.getFileName() == null) {
            return null;
        }
        String file = binary.getFileName().toString();
        if (!file.endsWith(".jar") || file.endsWith("-rote-index.jar") || !Files.isRegularFile(binary)) {
            return null;
        }
        Path sibling = binary.resolveSibling(file.substring(0, file.length() - 4) + "-rote-index.jar");
        boolean embedded = !Files.isRegularFile(sibling);
        if (Files.size(binary) > ARCHIVE_LIMIT || !embedded && Files.size(sibling) > ARCHIVE_LIMIT) {
            throw new IOException("Oversized Rote input");
        }
        try (JarFile jar = new JarFile(binary.toFile(), false)) {
            if (embedded && jar.getEntry(FACTS) == null) {
                return null;
            }
            if (jar.size() > ENTRY_LIMIT) {
                throw new IOException("Oversized Rote input");
            }
            if (embedded) {
                return parse(binary, jar, jar);
            }
            try (ZipFile index = new ZipFile(sibling.toFile())) {
                return parse(binary, jar, index);
            }
        }
    }

    private static RoteDependency parse(Path binary, JarFile jar, ZipFile index) throws IOException {
        boolean embedded = index == jar;
        if (index.size() > ENTRY_LIMIT) {
            throw new IOException("Oversized Rote index");
        }
        // ZipFile.getEntry can silently select one of several same-name members.
        var seen = new HashSet<String>();
        for (var entries = index.entries(); entries.hasMoreElements();) {
            if (!seen.add(entries.nextElement().getName())) {
                throw new IOException("Duplicate Rote index entry");
            }
        }
        var manifest = jar.getEntry(JarFile.MANIFEST_NAME);
        if (manifest != null && manifest.getSize() > 1024 * 1024) {
            throw new IOException("Oversized Rote manifest");
        }
        byte[] facts = member(index, FACTS, MEMBER_LIMIT);
        String artifact = new String(member(index, ARTIFACT, 65), StandardCharsets.US_ASCII);
        String actual;
        if (embedded) {
            actual = classDigest(jar);
        } else {
            try (InputStream in = Files.newInputStream(binary)) {
                actual = HexFormat.of().formatHex(digest(in, Files.size(binary)));
            }
        }
        if (!artifact.equals(actual + "\n")) {
            throw new IOException("Stale Rote binary binding");
        }
        checkJsonLimits(facts);
        var data = JsonParser.parseDict(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(facts)).toString());
        if (data == null || !("rote-jvm-whole-v1".equals(data.get("format")) || "rote-jvm-native-v1".equals(data.get("format"))) || !actual.equals(data.get("artifact")) ||
                        !(data.get("declarations") instanceof EconomicMap<?, ?> declarations) ||
                        !(data.get("release") instanceof String release) ||
                        !(release.equals(GraalServices.getSavedProperty("java.specification.version")) || release.equals("21") && !jar.isMultiRelease())) {
            throw new IOException("Incompatible Rote declarations");
        }
        Set<String> names = new HashSet<>();
        var rows = declarations.getEntries();
        while (rows.advance()) {
            if (rows.getValue() instanceof EconomicMap<?, ?> row) {
                addOwner(jar, names, rows.getKey(), row);
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        // Include both the actual container (even for embedded facts) and the projection.
        var hash = sha256();
        if (embedded) {
            try (InputStream in = Files.newInputStream(binary)) {
                hash.update(digest(in, Files.size(binary)));
            }
        }
        return new RoteDependency(binary.toRealPath(), HexFormat.of().formatHex(hash.digest(facts)), Set.copyOf(names));
    }

    // JsonParser recursively materializes maps, lists and strings. Bound both depth and the
    // potential number of objects before the first allocation. Leave syntax checking to it.
    private static void checkJsonLimits(byte[] json) throws IOException {
        int depth = 0;
        int tokens = 0;
        boolean quoted = false;
        int i = 0;
        while (i < json.length) {
            byte b = json[i++];
            if (b == '"') {
                quoted = !quoted;
            } else if (quoted) {
                if (b == '\\') {
                    i++;
                }
            } else if (b == '{' || b == '[') {
                depth++;
                tokens++;
            } else if (b == '}' || b == ']') {
                depth--;
            } else if (b == ',' || b == ':') {
                tokens++;
            }
            if (depth < 0 || depth > JSON_DEPTH_LIMIT || tokens > JSON_TOKEN_LIMIT) {
                throw new IOException("Rote declarations exceed JSON limits");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void addOwner(JarFile jar, Set<String> owners, Object key, EconomicMap<?, ?> row) {
        var fields = (EconomicMap<String, Object>) row;
        if (fields.get("kind") instanceof String kind && TYPES.contains(kind) && fields.get("path") instanceof String name &&
                        !name.isEmpty() && name.length() <= 4096 && key.equals(name + "|" + kind) && name.indexOf('/') < 0 && name.indexOf(';') < 0 &&
                        name.indexOf('[') < 0 && name.indexOf('\0') < 0 && !name.startsWith(".") && !name.endsWith(".") && !name.contains("..")) {
            String internal = name.replace('.', '/');
            if (jar.getEntry(internal + ".class") != null) {
                owners.add("L" + internal + ";");
            }
        }
    }

    private static byte[] member(ZipFile zip, String name, int limit) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.getSize() < 1 || entry.getSize() > limit) {
            throw new IOException("Missing or oversized Rote member " + name);
        }
        try (var in = zip.getInputStream(entry)) {
            byte[] bytes = in.readNBytes((int) entry.getSize() + 1);
            if (bytes.length != entry.getSize()) {
                throw new IOException("Invalid Rote member length");
            }
            return bytes;
        }
    }

    // A JAR cannot contain its own SHA-256. Bind embedded declarations to all physical class
    // entries (including versioned ones) sorted by name, with each name followed by NUL and the
    // 32-byte class digest. The cache identity additionally covers every byte of the final JAR.
    static String classDigest(JarFile jar) throws IOException {
        var hash = sha256();
        long remaining = ARCHIVE_LIMIT;
        String previous = null;
        for (String name : jar.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".class")).sorted().toList()) {
            ZipEntry entry = jar.getEntry(name);
            if (name.equals(previous) || name.indexOf('\0') >= 0 || entry.getSize() < 1 || entry.getSize() > MEMBER_LIMIT || (remaining -= entry.getSize()) < 0) {
                throw new IOException("Invalid Rote class entry");
            }
            previous = name;
            hash.update(name.getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            try (var in = jar.getInputStream(entry)) {
                hash.update(digest(in, entry.getSize()));
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static byte[] digest(InputStream input, long limit) throws IOException {
        var hash = sha256();
        byte[] buffer = new byte[8192];
        for (int size; (size = input.read(buffer)) != -1;) {
            limit -= size;
            if (limit < 0) {
                throw new IOException("Oversized Rote member");
            }
            hash.update(buffer, 0, size);
        }
        if (limit != 0) {
            throw new IOException("Truncated Rote member");
        }
        return hash.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
