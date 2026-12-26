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

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipFile;

import org.graalvm.collections.EconomicMap;

import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.graal.compiler.util.json.JsonParser;

/**
 * Compact analysis inputs produced alongside the LLVM modules. The pack contains no trusted
 * compiler objects. Even a consistent pack must prove its expressions against the live method.
 */
final class RoteMethodPack {
    private static final String PREFIX = "META-INF/rote/";
    private static final int MEMBER_LIMIT = 4 * 1024 * 1024;

    record Expression(String source, String symbol, String descriptor, String nodes) {
    }

    record Template(String source, boolean loop, String recipe) {
    }

    record Flow(String source, byte[] data, int offset, int length) {
        RoteFlowRecipe decode() throws IOException {
            return RoteFlowRecipe.decode(java.util.Arrays.copyOfRange(data, offset, offset + length));
        }
    }

    private final Map<String, Flow> flows;
    private final Map<String, Template> templates;
    private final PlatformGraphCache.Bitcode bitcode;
    private final Map<String, Expression> expressions;

    private RoteMethodPack(Map<String, Expression> expressions, Map<String, Template> templates, Map<String, Flow> flows, PlatformGraphCache.Bitcode bitcode) {
        this.flows = flows;
        this.templates = templates;
        this.bitcode = bitcode;
        this.expressions = expressions;
    }

    PlatformGraphCache.Bitcode bitcode() {
        return bitcode;
    }

    Flow flow(String key) {
        return flows.get(key);
    }

    int flowCount() {
        return flows.size();
    }

    Template template(String key) {
        return templates.get(key);
    }

    int templateCount() {
        return templates.size();
    }

    Expression lookup(String key) {
        return expressions.get(key);
    }

    /** A standalone method classifier can identify candidates only for its own expressions. */
    RoteDependency dependency(Path binary, String artifact) throws IOException {
        var owners = new HashSet<String>();
        try (var jar = new ZipFile(binary.toFile())) {
            var keys = new HashSet<>(expressions.keySet());
            keys.addAll(templates.keySet());
            keys.addAll(flows.keySet());
            for (String key : keys) {
                int end = key.indexOf(';');
                if (end > 1 && jar.getEntry(key.substring(1, end) + ".class") != null) {
                    owners.add(key.substring(0, end + 1));
                }
            }
        }
        return new RoteDependency(binary.toRealPath(), artifact, Set.copyOf(owners), artifact);
    }

    int size() {
        return expressions.size();
    }

    static boolean matchesSDKJar(String source, URL location) {
        if (!source.startsWith("lib/") || !source.endsWith(".jar") || location == null || !"file".equals(location.getProtocol())) {
            return false;
        }
        try {
            var home = Path.of(GraalServices.getSavedProperty("java.home"));
            var path = Path.of(location.toURI()).normalize();
            return path.startsWith(home) && home.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/").equals(source);
        } catch (URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] checked(ZipFile zip, String name, Object digest, AtomicLong budget) throws IOException {
        int limit = switch (name) {
            case "templates.bin" -> 24 * 1024 * 1024;
            case "flows.bin" -> 32 * 1024 * 1024;
            default -> MEMBER_LIMIT;
        };
        var bytes = RoteDependency.member(zip, PREFIX + name, limit);
        if (budget.addAndGet(-bytes.length) < 0 || !HexFormat.of().formatHex(RoteDependency.sha256().digest(bytes)).equals(digest)) {
            throw new IOException("Oversized or damaged Rote " + name);
        }
        return bytes;
    }

    private static String portableDigest(Object bitcode) throws IOException {
        if (bitcode instanceof EconomicMap<?, ?> modules) {
            var entries = modules.getEntries();
            while (entries.advance()) {
                if ("portable".equals(entries.getKey()) && entries.getValue() instanceof String digest && digest.matches("[a-f0-9]{64}")) {
                    return digest;
                }
            }
        }
        throw new IOException("Missing paired Rote module");
    }

    private static Map<String, Template> readTemplates(byte[] bytes, boolean sdk) throws IOException {
        var result = new HashMap<String, Template>();
        var ambiguous = new HashSet<String>();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != 1) {
                throw new IOException("Unknown Rote template version");
            }
            for (int count = 0; in.available() != 0; count++) {
                int kind = in.readUnsignedByte();
                String source = in.readUTF();
                String key = in.readUTF();
                String recipe = in.readUTF();
                if (count >= 150000 || kind != 1 && kind != 2 || source.isEmpty() || source.length() > 4096 || !sdk && !"jar".equals(source) ||
                                !key.startsWith("L") || key.length() > 4096 || key.indexOf(";.") < 2 || recipe.isEmpty() || recipe.length() > 1024) {
                    throw new IOException("Invalid Rote method template");
                }
                if (result.putIfAbsent(key, new Template(source, kind == 2, recipe)) != null) {
                    ambiguous.add(key);
                }
            }
        }
        ambiguous.forEach(result::remove);
        return result;
    }

    private static Map<String, Flow> readFlows(byte[] bytes, boolean sdk) throws IOException {
        // Index by byte range. Decode the typed edges only when a method becomes reachable.
        var result = new HashMap<String, Flow>();
        var ambiguous = new HashSet<String>();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != 1) {
                throw new IOException("Unknown Rote flow version");
            }
            for (int count = 0; in.available() != 0; count++) {
                String source = in.readUTF();
                String key = in.readUTF();
                int length = in.readUnsignedShort();
                if (count >= 150000 || source.isEmpty() || source.length() > 4096 || !sdk && !"jar".equals(source) ||
                                !key.startsWith("L") || key.indexOf(";.") < 2 || key.length() > 4096 || length == 0 || length > RoteFlowRecipe.MAX_BYTES) {
                    throw new IOException("Invalid Rote method flow");
                }
                var region = new Flow(source, bytes, bytes.length - in.available(), length);
                in.skipNBytes(length);
                if (result.putIfAbsent(key, region) != null) {
                    ambiguous.add(key);
                }
            }
        }
        ambiguous.forEach(result::remove);
        return result;
    }

    static RoteMethodPack read(Path path, String binding, boolean sdk, AtomicLong budget) throws IOException {
        if (binding == null || budget.get() <= 0 || !Files.isRegularFile(path)) {
            return null;
        }
        if (Files.size(path) > 128 * 1024 * 1024) {
            throw new IOException("Oversized Rote method pack");
        }
        try (var zip = new ZipFile(path.toFile())) {
            var seen = new HashSet<String>();
            if (zip.size() > 32 || !zip.stream().allMatch(entry -> seen.add(entry.getName()))) {
                throw new IOException("Ambiguous Rote method pack");
            }
            byte[] manifest = RoteDependency.member(zip, PREFIX + "manifest.json", 16384);
            RoteDependency.checkJsonLimits(manifest);
            var info = JsonParser.parseDict(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(manifest)).toString());
            boolean legacy = "graal-scalar-v1".equals(info.get("graphFormat")) && "scalar-return-v1".equals(info.get("analysisFormat"));
            boolean current = "graal-scalar-v2".equals(info.get("graphFormat")) && "scalar-return-v2".equals(info.get("analysisFormat")) &&
                            "graal-method-v1".equals(info.get("templateFormat"));
            if (!"rote-jvm-methods-v1".equals(info.get("format")) || !Integer.valueOf(25).equals(info.get("release")) || !binding.equals(info.get(sdk ? "platform" : "artifact")) ||
                            !legacy && !current || !(info.get("graphs") instanceof Integer count)) {
                throw new IOException("Stale or incompatible Rote method pack");
            }
            Map<String, Template> templates = legacy ? Map.of() : readTemplates(checked(zip, "templates.bin", info.get("templates"), budget), sdk);
            Map<String, Flow> flows = Map.of();
            if (current && "graal-flow-v1".equals(info.get("flowFormat"))) {
                flows = readFlows(checked(zip, "flows.bin", info.get("flows"), budget), sdk);
            }
            if (count == 0) {
                return templates.isEmpty() && flows.isEmpty() ? null : new RoteMethodPack(Map.of(), templates, flows, null);
            }
            // Bind the portable module to this pack. Never pass external code to a compiler or
            // linker during analysis. Target-specific modules stay compressed.
            checked(zip, "portable.bc", portableDigest(info.get("bitcode")), budget);
            byte[] graphs = checked(zip, "graphs.tsv", info.get("graphDigest"), budget);
            byte[] functions = checked(zip, "functions.jsonl", info.get("functions"), budget);
            if (count < 1 || count > 16384) {
                throw new IOException("Invalid Rote graph count");
            }
            var rows = new HashMap<String, String>();
            for (String line : new String(graphs, StandardCharsets.US_ASCII).split("\n", count + 2)) {
                if (line.isEmpty() && rows.size() == count) {
                    continue;
                }
                int tab = line.indexOf('\t');
                if (tab < 1 || line.length() > 8192 || rows.put(line.substring(0, tab), line.substring(tab + 1)) != null) {
                    throw new IOException("Invalid Rote graph row");
                }
            }
            if (count != rows.size()) {
                throw new IOException("Incomplete Rote graphs");
            }
            RoteDependency.checkJsonLimits(functions);
            var result = new HashMap<String, Expression>();
            var ambiguous = new HashSet<String>();
            var referenced = new HashMap<String, String>();
            var digest = RoteDependency.sha256();
            String index = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(functions)).toString();
            for (String line : index.split("\n", 32769)) {
                if (line.isEmpty() && referenced.size() == count) {
                    continue;
                }
                if (line.length() > 8192 || !(new JsonParser(line).parse() instanceof List<?> fields) || fields.size() != 5 ||
                                !(fields.get(0) instanceof String source) || !(fields.get(1) instanceof String owner) || !(fields.get(2) instanceof String name) ||
                                !(fields.get(3) instanceof String descriptor) || !(fields.get(4) instanceof String symbol) ||
                                !descriptor.matches(legacy ? "\\([IJ]{0,3}\\)[IJ]" : "\\([IJ]{0,8}\\)[IJZ]") || !symbol.matches("rote_[a-f0-9]{64}_[0-9]+") || !sdk && !"jar".equals(source)) {
                    throw new IOException("Invalid Rote scalar index");
                }
                String row = rows.get(symbol);
                if (row == null || !row.startsWith(descriptor + "\t")) {
                    throw new IOException("Unbound Rote graph");
                }
                String key = "L" + owner + ";." + name + descriptor;
                var previous = referenced.putIfAbsent(symbol, key);
                if (previous != null && !previous.equals(key)) {
                    throw new IOException("Conflicting Rote scalar symbol");
                }
                // Legacy packs and mismatched symbols can never supply a native implementation.
                // The graph must still pass the independent proof against live bytecode.
                String nativeSymbol = current && symbol.startsWith(RoteValueGraph.symbolPrefix(digest, owner, name, row)) ? symbol : null;
                var expression = new Expression(source, nativeSymbol, descriptor, row);
                if (result.putIfAbsent(key, expression) != null) {
                    ambiguous.add(key);
                }
            }
            if (referenced.size() != count) {
                throw new IOException("Incomplete Rote scalar index");
            }
            ambiguous.forEach(result::remove);
            var modules = new HashMap<String, String>();
            if (current && info.get("bitcode") instanceof EconomicMap<?, ?> bitcode) {
                var entries = bitcode.getEntries();
                while (entries.advance()) {
                    if (entries.getKey() instanceof String name && entries.getValue() instanceof String hash && hash.matches("[0-9a-f]{64}")) {
                        modules.put(name, hash);
                    }
                }
            }
            return new RoteMethodPack(result, templates, flows, new PlatformGraphCache.Bitcode(path, Map.copyOf(modules), Set.copyOf(referenced.keySet())));
        }
    }
}
