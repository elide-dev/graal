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
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.constraints.UnresolvedElementException;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalFieldProvider;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.bytecode.BytecodeStream;
import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.GraphDecoder;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

/**
 * Experimental SDK-local cache of parser output. Only for trusted archives produced by the same
 * builder. The graph still goes through all current host checks, listeners and optimizations.
 */
public final class PlatformGraphCache {
    private static final String FORMAT = "svm.platform.parser.3";
    private static final String PROPERTY = "svm.graphCache";
    private static final int LIMIT = 64 * 1024 * 1024;
    private final Path output;
    private final Set<String> owners = new HashSet<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, NodeClassMap> dictionaries = new ConcurrentHashMap<>();
    private final GraphSymbols symbols = new GraphSymbols();
    private final boolean verify = Boolean.getBoolean(PROPERTY + ".verify");
    private final boolean trace = Boolean.getBoolean(PROPERTY + ".trace");
    private final boolean time = trace && GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    private final LongAdder parserTime = new LongAdder();
    private final LongAdder bindTime = new LongAdder();
    private final LongAdder decodeTime = new LongAdder();
    private final LongAdder verified = new LongAdder();
    private final LongAdder eligible = new LongAdder();
    private final LongAdder hits = new LongAdder();
    private final LongAdder bytes = new LongAdder();
    private final LongAdder missing = new LongAdder();

    private record Entry(String config, byte[] code, int count, byte[] bindings, String dictionary, int offset, byte[] encoding, boolean positions) {
    }

    private PlatformGraphCache(Path output) {
        this.output = output;
        symbols.observe(NamedLocationIdentity.ARRAY_LENGTH_LOCATION);
        for (var kind : JavaKind.values()) {
            if (kind.isPrimitive() || kind == JavaKind.Object) {
                symbols.observe(NamedLocationIdentity.getArrayLocation(kind));
            }
        }
    }

    public static PlatformGraphCache open(boolean retainLocals) {
        String write = System.getProperty(PROPERTY + ".write");
        String read = System.getProperty(PROPERTY + ".read");
        if (write != null && read != null) {
            throw new IllegalArgumentException("Choose a single platform graph cache mode");
        }
        if (write != null) {
            return new PlatformGraphCache(Path.of(write));
        }
        if (!Boolean.parseBoolean(System.getProperty(PROPERTY, "true"))) {
            return null;
        }
        Path path = read == null ? Path.of(System.getProperty("java.home"), "lib", "svm", "rote", retainLocals ? "parser-locals.bin" : "parser.bin") : Path.of(read);
        if (read == null && !Files.isRegularFile(path)) {
            return null;
        }
        try {
            if (Files.size(path) > LIMIT) {
                throw new IOException("Oversized platform graph archive");
            }
            long start = System.nanoTime();
            var cache = new PlatformGraphCache(null);
            try (var in = new GZIPInputStream(Files.newInputStream(path))) {
                cache.load(in.readNBytes(LIMIT + 1));
            }
            if (cache.trace) {
                System.out.printf("Platform graph archive %s loaded in %d ms%n", path, (System.nanoTime() - start) / 1_000_000);
            }
            return cache;
        } catch (IOException | IllegalArgumentException e) {
            System.out.println("Platform graph cache ignored (" + e.getMessage() + ")");
            return null;
        }
    }

    static boolean supportedCode(byte[] code) {
        // Resolve instance fields and primitive literals separately. Never allow calls, class
        // initialization, allocation, monitors, exception handlers or jsr/ret.
        BytecodeStream stream = new BytecodeStream(code);
        while (stream.currentBCI() < code.length) {
            int op = stream.currentBC();
            if (!(op <= Bytecodes.GOTO || op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD ||
                            op >= Bytecodes.TABLESWITCH && op <= Bytecodes.RETURN || op == Bytecodes.ARRAYLENGTH ||
                            op == Bytecodes.IFNULL || op == Bytecodes.IFNONNULL || op == Bytecodes.GOTO_W)) {
                return false;
            }
            stream.next();
        }
        return code.length > 0;
    }

    private static boolean eligible(PointsToAnalysis bb, AnalysisMethod method) {
        if (!method.isOriginalMethod() || method.isConstructor() || method.isClassInitializer() || method.isSynchronized() ||
                        method.getWrapped() != OriginalMethodProvider.getOriginalMethod(method) || method.getExceptionHandlers().length != 0) {
            return false;
        }
        var owner = method.getWrapped().getDeclaringClass();
        var guest = GuestAccess.get();
        var module = guest.getModule(owner);
        String name = module.getName();
        if (name == null || owner.isHidden()) {
            return false;
        }
        return ((name.startsWith("java.") || name.startsWith("jdk.")) && guest.bootModuleLayer().findModule(name).filter(module::equals).isPresent()) ||
                        bb.getHostVM().isCoreType(owner);
    }

    private static void plugins(StringBuilder settings, Object[] plugins) {
        settings.append('|');
        for (Object plugin : plugins) {
            settings.append(plugin.getClass().getName()).append(';');
        }
    }

    private String config(StructuredGraph graph, AnalysisMethod method, GraphBuilderConfiguration config, byte[] code) {
        StringBuilder settings = new StringBuilder();
        settings.append(method.getModifiers()).append('/').append(method.getMaxLocals()).append('/').append(method.getMaxStackSize()).append('/');
        settings.append(graph.isRecordingInlinedMethods()).append('/').append(config.retainLocalVariables()).append('/').append(config.trackNodeSourcePosition());
        settings.append('/').append(config.getBytecodeExceptionMode()).append('/').append(config.omitAssertions()).append('/').append(config.eagerResolving());
        plugins(settings, config.getPlugins().getNodePlugins());
        plugins(settings, config.getPlugins().getParameterPlugins());
        plugins(settings, config.getPlugins().getTypePlugins());
        // Bytecode indices alone do not identify pool entries. Resolve through the live analysis
        // pool, preserving eager resolution and comparing every field and constant in order.
        var pool = method.getConstantPool();
        try {
            for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
                int op = stream.currentBC();
                if (op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD) {
                    int index = stream.readCPI();
                    if (config.eagerResolving()) {
                        pool.loadReferencedType(index, op);
                    }
                    if (!(pool.lookupField(index, method, op) instanceof AnalysisField field) || field.isStatic() ||
                                    field.getWrapped() != OriginalFieldProvider.getOriginalField(field)) {
                        return null;
                    }
                    settings.append('|').append(GraphSymbols.key(field)).append('/').append(field.getModifiers());
                    if (output == null) {
                        symbols.register(field);
                        symbols.register(field.getDeclaringClass());
                        symbols.register(field.getType());
                    }
                } else if (op == Bytecodes.LDC || op == Bytecodes.LDC_W || op == Bytecodes.LDC2_W) {
                    if (!(method.getWrapped().getConstantPool().lookupConstant(stream.readCPI(), false) instanceof PrimitiveConstant value)) {
                        return null;
                    }
                    settings.append('|').append(value.getJavaKind()).append('/').append(value.getRawValue());
                }
            }
        } catch (UnresolvedElementException | LinkageError e) {
            return null;
        }
        return settings.length() < 16000 ? settings.toString() : null;
    }

    private long cpuTime() {
        return time ? GraalServices.getCurrentThreadCpuTime() : 0;
    }

    public void parse(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, Runnable parser, Runnable onHit) {
        if (config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty() || (output == null && !owners.contains(method.getDeclaringClass().getName()))) {
            parser.run();
            return;
        }
        String key = GraphSymbols.key(method);
        Entry entry = entries.get(key);
        if ((entry == null && output == null) || !eligible(bb, method)) {
            parser.run();
            return;
        }
        long start = cpuTime();
        byte[] code = method.getCode();
        if (code == null || !supportedCode(code) || entry != null && output == null && !Arrays.equals(code, entry.code)) {
            parser.run();
            return;
        }
        eligible.increment();
        if (output != null) {
            parser.run();
            String settings = config(graph, method, config, code);
            if (settings != null) {
                Entry captured = capture(settings, code, graph, null);
                if (captured != null) {
                    entries.put(key, captured);
                }
            }
            return;
        }
        if (!entry.config.equals(config(graph, method, config, code))) {
            parser.run();
            return;
        }
        if (restore(bb, method, graph, entry, parser, onHit, start)) {
            return;
        }
        missing.increment();
        parser.run();
        // Seed commonly used exception stamps only after an ordinary parse has created them.
        for (Class<?> exception : List.of(NullPointerException.class, ArrayIndexOutOfBoundsException.class, ArrayStoreException.class)) {
            var existing = bb.getUniverse().optionalLookup(GuestAccess.get().lookupType(exception));
            if (existing != null) {
                symbols.register(existing);
            }
        }
        // Obtain comparison singletons from the live graph, never from a private compiler field.
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE);
        encoder.prepare(graph);
        encoder.finishPrepare();
        for (Object value : encoder.getObjects()) {
            symbols.observe(value);
        }
    }

    private boolean restore(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, Entry entry, Runnable parser, Runnable onHit, long start) {
        symbols.register(method);
        symbols.register(method.getDeclaringClass());
        symbols.register(bb.getObjectType());
        method.toParameterList().forEach(symbols::register);
        Object[] objects = symbols.bindComplete(entry.bindings, entry.count, verify);
        NodeClassMap classes = objects == null ? null : dictionaries.computeIfAbsent(entry.dictionary, PlatformGraphCache::dictionary);
        if (classes != null) {
            long bound = cpuTime();
            bindTime.add(bound - start);
            if (verify) {
                parser.run();
                parserTime.add(cpuTime() - bound);
                Entry fresh = capture(entry.config, entry.code, graph, objects);
                if (fresh == null || !entry.dictionary.equals(fresh.dictionary) || entry.offset != fresh.offset || entry.positions != fresh.positions ||
                                !Arrays.equals(entry.encoding, fresh.encoding)) {
                    throw new IllegalStateException("Platform parser graph mismatch for " + GraphSymbols.key(method));
                }
                verified.increment();
                return true;
            }
            var encoded = new EncodedGraph(entry.encoding, entry.offset, objects, classes, null, graph.isRecordingInlinedMethods() ? List.of() : null, false, entry.positions);
            if (entry.positions) {
                graph.setTrackNodeSourcePosition();
            }
            new GraphDecoder(AnalysisParsedGraph.HOST_ARCHITECTURE, graph).decode(encoded);
            onHit.run();
            decodeTime.add(cpuTime() - bound);
            hits.increment();
            bytes.add(entry.encoding.length);
            return true;
        }
        return false;
    }

    private static NodeClassMap dictionary(String dictionary) {
        NodeClassMap classes = new NodeClassMap();
        for (String name : dictionary.split("\n")) {
            Class<?> type = Class.forName(Node.class.getModule(), name);
            if (type == null || !Node.class.isAssignableFrom(type)) {
                return null;
            }
            classes.getId(NodeClass.get(type));
        }
        return classes;
    }

    private static Entry capture(String settings, byte[] code, StructuredGraph graph, Object[] expected) {
        if (graph.hasUnsafeAccess() || graph.getAssumptions() != null || graph.isRecordingInlinedMethods() && !graph.getInlinedMethods().isEmpty()) {
            return null;
        }
        int reads = 0;
        int writes = 0;
        for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
            if (stream.currentBC() == Bytecodes.GETFIELD) {
                reads++;
            } else if (stream.currentBC() == Bytecodes.PUTFIELD) {
                writes++;
            }
        }
        if (reads != graph.getNodes().filter(LoadFieldNode.class).count() || writes != graph.getNodes().filter(StoreFieldNode.class).count()) {
            return null;
        }
        NodeClassMap classes = new NodeClassMap();
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE, null, classes);
        encoder.prepare(graph);
        encoder.finishPrepare();
        int offset = encoder.encode(graph);
        Object[] objects = encoder.getObjects();
        if (expected != null && !GraphSymbols.matchesTable(expected, objects)) {
            return null;
        }
        byte[] bindings = GraphSymbols.describe(null, objects, graph.getGraphState().getStageFlags(), new TreeSet<>());
        if (bindings.length == 0) {
            return null;
        }
        StringBuilder dictionary = new StringBuilder();
        for (var node : classes) {
            if (node.getClazz().getModule() != Node.class.getModule()) {
                return null;
            }
            dictionary.append(node.getClazz().getName()).append('\n');
        }
        return new Entry(settings, code, objects.length, bindings, dictionary.toString(), offset, encoder.getEncoding(), graph.trackNodeSourcePosition());
    }

    private static String runtime() throws IOException {
        return Files.readString(Path.of(System.getProperty("java.home"), "release")) + System.getProperty("os.name") + "/" + System.getProperty("os.arch");
    }

    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > in.available()) {
            throw new IOException("Invalid platform graph record");
        }
        return in.readNBytes(size);
    }

    private byte[] archive() throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeUTF(FORMAT);
            out.writeUTF(runtime());
            out.writeInt(entries.size());
            for (var key : new TreeSet<>(entries.keySet())) {
                Entry entry = entries.get(key);
                out.writeUTF(key);
                out.writeUTF(entry.config);
                writeBytes(out, entry.code);
                out.writeInt(entry.count);
                writeBytes(out, entry.bindings);
                out.writeUTF(entry.dictionary);
                out.writeInt(entry.offset);
                writeBytes(out, entry.encoding);
                out.writeBoolean(entry.positions);
            }
            if (out.size() > LIMIT) {
                throw new IOException("Oversized platform graph archive");
            }
        }
        return buffer.toByteArray();
    }

    private void load(byte[] data) throws IOException {
        if (data.length < Integer.BYTES || data.length > LIMIT) {
            throw new IOException("Invalid platform graph archive size");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (!FORMAT.equals(in.readUTF()) || !runtime().equals(in.readUTF())) {
                throw new IOException("Incompatible platform graph archive");
            }
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                int separator = key.indexOf('.');
                if (separator < 1) {
                    throw new IOException("Invalid method key");
                }
                owners.add(key.substring(0, separator));
                Entry entry = new Entry(in.readUTF(), readBytes(in), in.readInt(), readBytes(in), in.readUTF(), in.readInt(), readBytes(in), in.readBoolean());
                if (entry.count <= 0 || entry.count > 1_000_000 || entry.offset < 0 || entry.offset >= entry.encoding.length || entries.put(key, entry) != null) {
                    throw new IOException("Invalid platform graph entry");
                }
            }
            if (count < 0 || in.available() != 0) {
                throw new IOException("Damaged platform graph archive");
            }
        }
    }

    public void finish() {
        if (output != null) {
            try {
                Files.write(output, archive());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (output != null || verify || trace) {
            System.out.printf("Platform graph cache entries=%d eligible=%d skipped=%d bytes=%d unresolved=%d verified=%d%n",
                            entries.size(), eligible.sum(), hits.sum(), bytes.sum(), missing.sum(), verified.sum());
        }
        if (time && output == null) {
            System.out.printf("Platform graph candidate CPU bind_ms=%d parse_ms=%d decode_ms=%d%n",
                            bindTime.sum() / 1_000_000, parserTime.sum() / 1_000_000, decodeTime.sum() / 1_000_000);
        }
        owners.clear();
        entries.clear();
        dictionaries.clear();
        symbols.clear();
    }
}
