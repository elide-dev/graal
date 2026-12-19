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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.OriginalFieldProvider;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.bytecode.BytecodeStream;
import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.core.common.type.ObjectStamp;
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
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

/**
 * Experimental SDK-local cache of parser output or optimized analysis graphs. Only for trusted
 * archives produced by the same builder. Optimized hits replay the supported host effects and
 * defer decoding to the ordinary analysis consumer.
 */
public final class PlatformGraphCache {
    private static final String FORMAT = "svm.platform.parser.3";
    private static final String PROPERTY = "svm.graphCache";
    private static final int COMPRESSED_LIMIT = 64 * 1024 * 1024;
    private static final int EXPANDED_LIMIT = 128 * 1024 * 1024;
    private static final String FINAL_FORMAT = "svm.platform.optimized.1";
    private final Path output;
    private final boolean finalGraphs;
    private final Set<String> owners = new HashSet<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, NodeClassMap> dictionaries = new ConcurrentHashMap<>();
    private final GraphSymbols symbols = new GraphSymbols(false);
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

    private record Entry(String config, byte[] code, int count, byte[] bindings, String dictionary, int offset, byte[] encoding, boolean positions, boolean trivial) {
    }

    private PlatformGraphCache(Path output, boolean finalGraphs) {
        this.output = output;
        this.finalGraphs = finalGraphs;
        symbols.observe(NamedLocationIdentity.ARRAY_LENGTH_LOCATION);
        for (var kind : JavaKind.values()) {
            if (kind.isPrimitive() || kind == JavaKind.Object) {
                symbols.observe(NamedLocationIdentity.getArrayLocation(kind));
            }
        }
    }

    public static PlatformGraphCache open(boolean retainLocals, boolean runtimeJIT) {
        String write = System.getProperty(PROPERTY + ".write");
        String read = System.getProperty(PROPERTY + ".read");
        if (write != null && read != null) {
            throw new IllegalArgumentException("Choose a single platform graph cache mode");
        }
        var directory = Path.of(System.getProperty("java.home"), "lib", "svm", "rote");
        String suffix = runtimeJIT ? "-jit.bin" : retainLocals ? "-locals.bin" : ".bin";
        Path optimized = directory.resolve("encoded" + suffix);
        boolean installed = read == null && write == null && Files.isRegularFile(optimized);
        boolean finalGraphs = Boolean.parseBoolean(System.getProperty(PROPERTY + ".optimized", Boolean.toString(installed)));
        if (write != null) {
            var cache = new PlatformGraphCache(Path.of(write), finalGraphs);
            String declarations = System.getProperty(PROPERTY + ".owners");
            if (declarations != null) {
                try {
                    cache.owners.addAll(Files.readAllLines(Path.of(declarations)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (cache.owners.isEmpty()) {
                    throw new IllegalArgumentException("Empty Rote platform declaration set");
                }
            }
            return cache;
        }
        if (!Boolean.parseBoolean(System.getProperty(PROPERTY, Boolean.toString(read != null)))) {
            return null;
        }
        Path path = read != null ? Path.of(read) : finalGraphs ? optimized : directory.resolve("parser" + suffix);
        if (read == null && !Files.isRegularFile(path)) {
            return null;
        }
        try {
            if (read == null) {
                validateInstalledArchive(Path.of(System.getProperty("java.home")), path);
            }
            if (Files.size(path) > COMPRESSED_LIMIT) {
                throw new IOException("Oversized platform graph archive");
            }
            long start = System.nanoTime();
            var cache = new PlatformGraphCache(null, finalGraphs);
            try (var in = new GZIPInputStream(Files.newInputStream(path))) {
                cache.load(in.readNBytes(EXPANDED_LIMIT + 1));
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

    static void validateInstalledArchive(Path home, Path archive) throws IOException {
        Path directory = home.resolve("lib/svm/rote");
        var index = new Properties();
        try (var in = Files.newInputStream(directory.resolve("platform.properties"))) {
            index.load(in);
        }
        String catalog = Files.readString(directory.resolve("platform")).strip();
        if (!catalog.matches("[a-f0-9]{64}") || !catalog.equals(index.getProperty("platform"))) {
            throw new IOException("Invalid Rote platform catalog");
        }
        validateFile(directory.resolve("objects").resolve(catalog), catalog);
        validateFile(archive, index.getProperty(archive.getFileName().toString()));
        validateFile(home.resolve("release"), index.getProperty("release"));
        validateFile(home.resolve("lib/modules"), index.getProperty("lib/modules"));
        if (!index.containsKey("lib/svm/builder/pointsto.jar") || !index.containsKey("lib/svm/builder/svm.jar")) {
            throw new IOException("Incomplete Rote platform index");
        }
        for (String name : index.stringPropertyNames()) {
            if (name.startsWith("lib/") && name.endsWith(".jar") && !name.contains("..")) {
                validateFile(home.resolve(name), index.getProperty(name));
            }
        }
    }

    private static void validateFile(Path path, String expected) throws IOException {
        try (var in = Files.newInputStream(path)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int size; (size = in.read(buffer)) != -1;) {
                hash.update(buffer, 0, size);
            }
            if (!HexFormat.of().formatHex(hash.digest()).equals(expected)) {
                throw new IOException("Stale platform input " + path);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private boolean includesOwner(AnalysisMethod method) {
        return (output != null && owners.isEmpty()) || owners.contains(method.getDeclaringClass().getName());
    }

    static boolean supportedCode(byte[] code) {
        return supportedCode(code, false);
    }

    private static boolean ordinaryInvoke(int op) {
        return op == Bytecodes.INVOKEINTERFACE || op == Bytecodes.INVOKEVIRTUAL || op == Bytecodes.INVOKESTATIC;
    }

    static boolean supportedCode(byte[] code, boolean optimized) {
        // Calls need an additional check against every surviving call site in the final graph.
        // No dynamic linkage, allocation, static fields, monitors or jsr/ret.
        BytecodeStream stream = new BytecodeStream(code);
        while (stream.currentBCI() < code.length) {
            int op = stream.currentBC();
            if (!(op <= Bytecodes.GOTO || op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD ||
                            op >= Bytecodes.TABLESWITCH && op <= Bytecodes.RETURN || op == Bytecodes.ARRAYLENGTH ||
                            op == Bytecodes.IFNULL || op == Bytecodes.IFNONNULL || op == Bytecodes.GOTO_W || optimized && ordinaryInvoke(op))) {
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
        return platformMethod(bb, method);
    }

    private static boolean platformMethod(PointsToAnalysis bb, AnalysisMethod method) {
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

    private String config(PointsToAnalysis bb, StructuredGraph graph, AnalysisMethod method, GraphBuilderConfiguration config, byte[] code) {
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
                } else if (ordinaryInvoke(op)) {
                    int index = stream.readCPI();
                    if (config.eagerResolving()) {
                        pool.loadReferencedType(index, op);
                    }
                    if (!(pool.lookupMethod(index, op, method) instanceof AnalysisMethod target) || !plainTarget(bb, method, target, op, config, graph)) {
                        return null;
                    }
                    settings.append('|').append(GraphSymbols.key(target)).append('/').append(target.getModifiers());
                    if (output == null) {
                        symbols.register(target);
                        symbols.register(target.getDeclaringClass());
                        target.toParameterList().forEach(symbols::register);
                        symbols.register(target.getSignature().getReturnType());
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

    private static boolean plainTarget(PointsToAnalysis bb, AnalysisMethod caller, AnalysisMethod target, int op, GraphBuilderConfiguration config, StructuredGraph graph) {
        // A static call outside the declaring class may require class initialization. Plugins can
        // register effects that are not represented in the graph, even if a call survives.
        return target.isOriginalMethod() && target.getWrapped() == OriginalMethodProvider.getOriginalMethod(target) && platformMethod(bb, target) &&
                        (op == Bytecodes.INVOKESTATIC ? caller.getDeclaringClass() == target.getDeclaringClass() && target.isStatic() : !target.isStatic()) &&
                        !target.getDeclaringClass().getName().startsWith("Ljava/lang/invoke/") &&
                        config.getPlugins().getInvocationPlugins().lookupInvocation(target, true, false, graph.getOptions()) == null;
    }

    private static boolean matchingCalls(StructuredGraph graph, byte[] code, AnalysisMethod method) {
        Map<Integer, AnalysisMethod> targets = new HashMap<>();
        for (var invoke : graph.getInvokes()) {
            if (!(invoke.callTarget() instanceof MethodCallTargetNode) || !(invoke.getTargetMethod() instanceof AnalysisMethod target) ||
                            targets.put(invoke.bci(), target) != null) {
                return false;
            }
        }
        for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
            int op = stream.currentBC();
            if (ordinaryInvoke(op)) {
                AnalysisMethod target = targets.remove(stream.currentBCI());
                try {
                    if (target == null || method.getConstantPool().lookupMethod(stream.readCPI(), op, method) != target) {
                        return false;
                    }
                } catch (UnresolvedElementException | LinkageError e) {
                    return false;
                }
            }
        }
        return targets.isEmpty();
    }

    private long cpuTime() {
        return time ? GraalServices.getCurrentThreadCpuTime() : 0;
    }

    public boolean isFinalGraphCache() {
        return finalGraphs;
    }

    /** Only hosts which can restore all effects of a supported parse may opt in. */
    public interface FinalGraphSupport {
        String configuration(PointsToAnalysis analysis, AnalysisMethod method);

        NodeClass<?> callTargetClass();

        boolean canReplay(StructuredGraph graph);

        boolean isTrivial(AnalysisMethod method);

        void replay(AnalysisMethod method, boolean trivial);
    }

    final class Request {
        private final PointsToAnalysis analysis;
        private final AnalysisMethod method;
        private final FinalGraphSupport support;
        private final String host;
        private final GraphBuilderConfiguration builderConfig;
        private final Entry prior;
        private final EncodedGraph hit;
        private final Object[] expected;
        private final long start;

        Request(PointsToAnalysis analysis, AnalysisMethod method, FinalGraphSupport support, String host, GraphBuilderConfiguration builderConfig,
                        Entry prior, EncodedGraph hit, Object[] expected) {
            this.analysis = analysis;
            this.method = method;
            this.support = support;
            this.host = host;
            this.builderConfig = builderConfig;
            this.prior = prior;
            this.hit = hit;
            this.expected = expected;
            start = cpuTime();
        }

        EncodedGraph hit() {
            return hit;
        }

        void complete(StructuredGraph graph, AnalysisParsedGraph parsed) {
            long end = cpuTime();
            if (prior != null && expected == null) {
                observe(analysis, parsed.getEncodedGraph().getObjects());
                return;
            }
            byte[] code = method.getCode();
            boolean allowed = parsed.getMetadata().closedFieldWrites().isEmpty() && support.canReplay(graph) && matchingCalls(graph, code, method);
            // A producer must let the live parser resolve calls first. Even looking up a target
            // in unreachable bytecode can otherwise introduce types into the analysis universe.
            String settings = prior == null ? null : prior.config;
            if (allowed && prior == null) {
                String inputs = config(analysis, graph, method, builderConfig, code);
                if (inputs != null) {
                    settings = host + "|" + inputs;
                }
            }
            Entry fresh = allowed && settings != null ? capture(settings, code, graph, expected, support.isTrivial(method), support.callTargetClass()) : null;
            if (prior == null) {
                if (fresh != null) {
                    entries.put(GraphSymbols.key(method), fresh);
                }
            } else {
                if (fresh == null || prior.trivial != fresh.trivial || prior.positions != fresh.positions || prior.offset != fresh.offset ||
                                !prior.dictionary.equals(fresh.dictionary) || !Arrays.equals(prior.encoding, fresh.encoding)) {
                    throw new IllegalStateException("Platform optimized graph mismatch for " + GraphSymbols.key(method));
                }
                parserTime.add(end - start);
                verified.increment();
            }
        }
    }

    Request prepare(PointsToAnalysis analysis, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, FinalGraphSupport support) {
        if (config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty() || !includesOwner(method)) {
            return null;
        }
        Entry prior = output == null ? entries.get(GraphSymbols.key(method)) : null;
        if ((output == null && prior == null) || !eligible(analysis, method)) {
            return null;
        }
        long start = cpuTime();
        byte[] code = method.getCode();
        if (code == null || !supportedCode(code, true) || prior != null && !Arrays.equals(code, prior.code)) {
            return null;
        }
        String host = support.configuration(analysis, method);
        if (host == null) {
            return null;
        }
        eligible.increment();
        if (prior == null) {
            return new Request(analysis, method, support, host, config, null, null, null);
        }
        String settings = config(analysis, graph, method, config, code);
        if (settings == null || !prior.config.equals(host + "|" + settings)) {
            return null;
        }
        Object[] objects = bind(analysis, method, prior);
        NodeClassMap classes = objects == null ? null : dictionaries.computeIfAbsent(prior.dictionary, name -> dictionary(name, support.callTargetClass()));
        if (classes == null) {
            missing.increment();
            return new Request(analysis, method, support, host, config, prior, null, null);
        }
        long bound = cpuTime();
        bindTime.add(bound - start);
        if (verify) {
            return new Request(analysis, method, support, host, config, prior, null, objects);
        }
        var encoded = new EncodedGraph(prior.encoding, prior.offset, objects, classes, null, graph.isRecordingInlinedMethods() ? List.of() : null, false, prior.positions);
        support.replay(method, prior.trivial);
        decodeTime.add(cpuTime() - bound);
        hits.increment();
        bytes.add(prior.encoding.length);
        return new Request(analysis, method, support, host, config, prior, encoded, null);
    }

    public void parse(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, Runnable parser, Runnable onHit) {
        if (config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty() || !includesOwner(method)) {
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
            String settings = config(bb, graph, method, config, code);
            if (settings != null) {
                Entry captured = capture(settings, code, graph, null, false, null);
                if (captured != null) {
                    entries.put(key, captured);
                }
            }
            return;
        }
        if (!entry.config.equals(config(bb, graph, method, config, code))) {
            parser.run();
            return;
        }
        if (restore(bb, method, graph, entry, parser, onHit, start)) {
            return;
        }
        missing.increment();
        parser.run();
        observe(bb, graph);
    }

    private void observe(PointsToAnalysis bb, StructuredGraph graph) {
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE);
        encoder.prepare(graph);
        encoder.finishPrepare();
        observe(bb, encoder.getObjects());
    }

    private void observe(PointsToAnalysis bb, Object[] objects) {
        // Seed commonly used exception stamps only after an ordinary parse has created them.
        for (Class<?> exception : List.of(NullPointerException.class, ArrayIndexOutOfBoundsException.class, ArrayStoreException.class)) {
            var existing = bb.getUniverse().optionalLookup(GuestAccess.get().lookupType(exception));
            if (existing != null) {
                symbols.register(existing);
            }
        }
        // Obtain comparison singletons from the live graph, never from a private compiler field.
        for (Object value : objects) {
            if (finalGraphs && value instanceof ObjectStamp stamp && stamp.type() instanceof AnalysisType type) {
                symbols.register(type);
            } else {
                symbols.observe(value);
            }
        }
    }

    private Object[] bind(PointsToAnalysis bb, AnalysisMethod method, Entry entry) {
        symbols.register(method);
        symbols.register(method.getDeclaringClass());
        symbols.register(bb.getObjectType());
        method.toParameterList().forEach(symbols::register);
        if (finalGraphs) {
            symbols.register(method.getSignature().getReturnType());
        }
        return symbols.bindComplete(entry.bindings, entry.count, verify);
    }

    private boolean restore(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, Entry entry, Runnable parser, Runnable onHit, long start) {
        Object[] objects = bind(bb, method, entry);
        NodeClassMap classes = objects == null ? null : dictionaries.computeIfAbsent(entry.dictionary, name -> dictionary(name, null));
        if (classes != null) {
            long bound = cpuTime();
            bindTime.add(bound - start);
            if (verify) {
                parser.run();
                parserTime.add(cpuTime() - bound);
                Entry fresh = capture(entry.config, entry.code, graph, objects, false, null);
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

    static NodeClassMap dictionary(String dictionary, NodeClass<?> callTarget) {
        NodeClassMap classes = new NodeClassMap();
        for (String name : dictionary.split("\n")) {
            if (callTarget != null && name.equals(callTarget.getClazz().getName())) {
                classes.getId(callTarget);
                continue;
            }
            Class<?> type = Class.forName(Node.class.getModule(), name);
            if (type == null || !Node.class.isAssignableFrom(type)) {
                return null;
            }
            classes.getId(NodeClass.get(type));
        }
        return classes;
    }

    private static Entry capture(String settings, byte[] code, StructuredGraph graph, Object[] expected, boolean trivial, NodeClass<?> callTarget) {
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
            if (node != callTarget && node.getClazz().getModule() != Node.class.getModule()) {
                return null;
            }
            dictionary.append(node.getClazz().getName()).append('\n');
        }
        return new Entry(settings, code, objects.length, bindings, dictionary.toString(), offset, encoder.getEncoding(), graph.trackNodeSourcePosition(), trivial);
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
            out.writeUTF(finalGraphs ? FINAL_FORMAT : FORMAT);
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
                if (finalGraphs) {
                    out.writeBoolean(entry.trivial);
                }
            }
            if (out.size() > EXPANDED_LIMIT) {
                throw new IOException("Oversized platform graph archive");
            }
        }
        if (buffer.size() > COMPRESSED_LIMIT) {
            throw new IOException("Oversized compressed platform graph archive");
        }
        return buffer.toByteArray();
    }

    private void load(byte[] data) throws IOException {
        if (data.length < Integer.BYTES || data.length > EXPANDED_LIMIT) {
            throw new IOException("Invalid platform graph archive size");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (!(finalGraphs ? FINAL_FORMAT : FORMAT).equals(in.readUTF()) || !runtime().equals(in.readUTF())) {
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
                Entry entry = new Entry(in.readUTF(), readBytes(in), in.readInt(), readBytes(in), in.readUTF(), in.readInt(), readBytes(in), in.readBoolean(), finalGraphs && in.readBoolean());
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
            System.out.printf("Platform graph cache entries=%d eligible=%d skipped=%d bytes=%d unresolved=%d verified=%d stage=%s%n",
                            entries.size(), eligible.sum(), hits.sum(), bytes.sum(), missing.sum(), verified.sum(), finalGraphs ? "optimized" : "parser");
        }
        if (time && output == null) {
            String report = finalGraphs ? "Platform optimized graph CPU bind_ms=%d parse_optimize_encode_ms=%d replay_ms=%d%n" :
                            "Platform graph candidate CPU bind_ms=%d parse_ms=%d decode_ms=%d%n";
            System.out.printf(report,
                            bindTime.sum() / 1_000_000, parserTime.sum() / 1_000_000, decodeTime.sum() / 1_000_000);
        }
        owners.clear();
        entries.clear();
        dictionaries.clear();
        symbols.clear();
    }
}
