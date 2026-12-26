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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.core.common.type.IntegerStamp;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.GraphState.StageFlag;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.serviceprovider.GraalServices;

/**
 * Diagnostic only. Compare a prior build's graph stream to a fresh encoding before substitution.
 * Rebuild supported value objects and check all candidate slots against the live graph. The
 * current graph supplies node classes, assumptions and host metadata. A match establishes
 * structural stability only, never the safety of skipping a parser or host callback.
 */
public final class EncodedGraphProbe {
    private static final String VERSION = "svm.graph.probe.9";
    private static final int FLAGS = -2;
    private static final StageFlag[] STAGES = StageFlag.values();
    private final Path output;
    private final GraphSymbols symbols;
    private final boolean standalone = Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphProbe.early"));
    private final Totals earlyCoverage = new Totals();
    private final Totals earlyMatch = new Totals();
    private final LongAdder earlyTime = new LongAdder();
    private final LongAdder symbolicSlots = new LongAdder();

    record Attempt(EncodedGraphProbe probe, Object[] early, long start) {
    }

    Attempt begin(AnalysisMethod method) {
        Object[] early = null;
        if (standalone && symbols != null) {
            long start = now();
            Entry entry = records.get(GraphSymbols.key(method));
            if (entry != null) {
                early = symbols.bind(entry.standalone, entry.objects);
            }
            earlyTime.add(now() - start);
        }
        return new Attempt(this, early, now());
    }

    record Inputs(Object[] raw, Object[] resolved) {
    }

    public GraphSymbols symbols() {
        return symbols;
    }

    private final Map<String, Entry> records = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> lateMethods = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> equalOnly = new ConcurrentHashMap<>();
    private final Map<String, Totals> blockers = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> slots = new ConcurrentHashMap<>();
    private final boolean cpu = GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    private final Totals all = new Totals();
    private final Totals found = new Totals();
    private final Totals reused = new Totals();
    private final Totals bound = new Totals();
    private final Totals identical = new Totals();
    private final LongAdder prepareTime = new LongAdder();
    private final LongAdder bindTime = new LongAdder();
    private final LongAdder mapped = new LongAdder();

    private record Entry(byte[] bytes, int offset, int objects, String dictionary, int[] recipe, long flags, byte[] bindings, byte[] standalone) {
        boolean matches(Entry other) {
            return offset == other.offset && objects == other.objects && dictionary.equals(other.dictionary) && Arrays.equals(bytes, other.bytes);
        }
    }

    private static final class Totals {
        private final LongAdder count = new LongAdder();
        private final LongAdder size = new LongAdder();
        private final LongAdder objects = new LongAdder();
        private final LongAdder parse = new LongAdder();
        private final LongAdder hook = new LongAdder();
        private final LongAdder encode = new LongAdder();

        void add(Entry entry, long start, long parsed, long optimized, long encoded) {
            count.increment();
            size.add(entry.bytes.length);
            objects.add(entry.objects);
            parse.add(parsed - start);
            hook.add(optimized - parsed);
            encode.add(encoded - optimized);
        }

        void report(String label) {
            System.out.printf("Graph probe %s graphs=%d bytes=%d slots=%d parse_ms=%d hooks_ms=%d encode_ms=%d%n", label, count.sum(), size.sum(), objects.sum(),
                            parse.sum() / 1_000_000, hook.sum() / 1_000_000, encode.sum() / 1_000_000);
        }
    }

    public static EncodedGraphProbe open() {
        String read = GraalServices.getSavedProperty("svm.graphProbe.read");
        String write = GraalServices.getSavedProperty("svm.graphProbe.write");
        if (read == null && write == null) {
            return null;
        }
        if (read != null && write != null) {
            throw new IllegalArgumentException("Choose one graph probe mode");
        }
        return new EncodedGraphProbe(read == null ? null : Path.of(read), write == null ? null : Path.of(write));
    }

    private EncodedGraphProbe(Path input, Path output) {
        this.output = output;
        symbols = input != null && !Boolean.parseBoolean(GraalServices.getSavedProperty("svm.graphProbe.disableSymbols")) ? new GraphSymbols() : null;
        if (input != null) {
            long start = System.nanoTime();
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(input)))) {
                if (!VERSION.equals(in.readUTF())) {
                    throw new IOException("Incompatible graph archive");
                }
                int count = in.readInt();
                for (int i = 0; i < count; i++) {
                    String name = in.readUTF();
                    int offset = in.readInt();
                    int objects = in.readInt();
                    String dictionary = in.readUTF();
                    long flags = in.readLong();
                    if (objects < 0 || objects > 1_000_000) {
                        throw new IOException("Invalid graph object count");
                    }
                    int[] recipe = new int[objects];
                    for (int j = 0; j < objects; j++) {
                        recipe[j] = in.readInt();
                    }
                    int length = in.readInt();
                    if (length < 0 || length > 64 * 1024 * 1024) {
                        throw new IOException("Invalid graph binding length");
                    }
                    byte[] bindings = in.readNBytes(length);
                    int earlyLength = in.readInt();
                    if (earlyLength < 0 || earlyLength > 64 * 1024 * 1024) {
                        throw new IOException("Invalid standalone binding length");
                    }
                    byte[] early = in.readNBytes(earlyLength);
                    int size = in.readInt();
                    if (size < 0 || size > 64 * 1024 * 1024 || offset < 0 || offset >= size) {
                        throw new IOException("Invalid graph length or offset");
                    }
                    byte[] bytes = in.readNBytes(size);
                    if (bytes.length != size || records.put(name, new Entry(bytes, offset, objects, dictionary, recipe, flags, bindings, early)) != null) {
                        throw new IOException("Invalid graph record");
                    }
                }
                if (count < 0 || in.read() != -1) {
                    throw new IOException("Invalid graph count");
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            System.out.printf("Graph probe loaded %d graphs in %d ms%n", records.size(), (System.nanoTime() - start) / 1_000_000);
        }
    }

    long now() {
        return cpu ? GraalServices.getCurrentThreadCpuTime() : System.nanoTime();
    }

    Inputs inputs(StructuredGraph graph) {
        long start = now();
        GraphEncoder encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE);
        encoder.prepare(graph);
        encoder.finishPrepare();
        Object[] objects = encoder.getObjects();
        // The graph's flags are mutated in place. Snapshot their values at the binding boundary.
        for (int i = 0; i < objects.length; i++) {
            if (objects[i] == graph.getGraphState().getStageFlags()) {
                objects[i] = graph.getGraphState().getStageFlags().clone();
            } else if (standalone && symbols != null) {
                symbols.observe(objects[i]);
            }
        }
        Entry prior = symbols != null && graph.method() instanceof AnalysisMethod method ? records.get(GraphSymbols.key(method)) : null;
        Object[] resolved = prior == null ? null : symbols.bind(prior.bindings, prior.objects);
        prepareTime.add(now() - start);
        return new Inputs(objects, resolved);
    }

    static long encodeFlags(EnumSet<StageFlag> flags) {
        long bits = 0;
        for (StageFlag flag : flags) {
            if (flag.ordinal() >= Long.SIZE) {
                throw new IllegalArgumentException("Too many graph stages");
            }
            bits |= 1L << flag.ordinal();
        }
        return bits;
    }

    static EnumSet<StageFlag> decodeFlags(long bits) {
        var flags = EnumSet.noneOf(StageFlag.class);
        while (bits != 0) {
            int bit = Long.numberOfTrailingZeros(bits);
            if (bit >= STAGES.length) {
                throw new IllegalArgumentException("Unknown graph stage");
            }
            flags.add(STAGES[bit]);
            bits &= bits - 1;
        }
        return flags;
    }

    static int[] recipe(Object[] inputs, Object[] objects, EnumSet<StageFlag> flags) {
        Map<Object, Integer> index = new HashMap<>();
        for (int i = 0; i < inputs.length; i++) {
            index.put(inputs[i], i);
        }
        int[] result = new int[objects.length];
        for (int i = 0; i < objects.length; i++) {
            result[i] = objects[i] == flags ? FLAGS : index.getOrDefault(objects[i], -1);
        }
        return result;
    }

    EncodedGraph encode(AnalysisMethod method, StructuredGraph graph, Inputs snapshot, Object[] early, long start, long parsed) {
        long optimized = now();
        Object[] inputs = snapshot.raw;
        // The global dictionary allocates IDs in concurrent discovery order across methods.
        NodeClassMap classes = new NodeClassMap();
        GraphEncoder encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE, null, classes);
        encoder.prepare(graph);
        encoder.finishPrepare();
        int offset = encoder.encode(graph);
        Object[] objects = encoder.getObjects();
        byte[] bytes = encoder.getEncoding();
        long encoded = now();
        StringBuilder dictionary = new StringBuilder();
        for (var nodeClass : classes) {
            dictionary.append(nodeClass.getClazz().getName()).append('\n');
        }
        String key = GraphSymbols.key(method);
        var flags = graph.getGraphState().getStageFlags();
        int[] recipe = output == null ? null : recipe(inputs, objects, flags);
        var unsupported = output != null && standalone ? new TreeSet<String>() : null;
        byte[] standaloneTable = unsupported == null ? null : GraphSymbols.describe(recipe, objects, flags, unsupported);
        Entry current = new Entry(bytes, offset, objects.length, dictionary.toString(), recipe, encodeFlags(flags), output == null ? null : GraphSymbols.describe(recipe, objects), standaloneTable);
        if (unsupported != null && !unsupported.isEmpty()) {
            blockers.computeIfAbsent(String.join(",", unsupported), k -> new Totals()).add(current, start, parsed, optimized, encoded);
        }
        all.add(current, start, parsed, optimized, encoded);
        if (output != null) {
            records.put(key, current);
        } else {
            Entry prior = records.get(key);
            if (prior != null) {
                found.add(current, start, parsed, optimized, encoded);
                if (prior.matches(current)) {
                    reused.add(current, start, parsed, optimized, encoded);
                    bytes = prior.bytes;
                    if (early != null) {
                        earlyCoverage.add(current, start, parsed, optimized, encoded);
                        if (GraphSymbols.matchesTable(early, objects)) {
                            earlyMatch.add(current, start, parsed, optimized, encoded);
                        }
                    }
                    long bindStart = now();
                    Object[] rebound = new Object[objects.length];
                    boolean same = true;
                    boolean equal = true;
                    int matches = 0;
                    // Charge a graph once to the entire set of missing bindings. Counting each
                    // missing slot separately would overstate how much work any one fix unlocks.
                    var missing = new TreeSet<String>();
                    for (int i = 0; i < objects.length; i++) {
                        int slot = prior.recipe[i];
                        Object object = objects[i];
                        if (slot == FLAGS && object == flags && prior.flags == current.flags) {
                            rebound[i] = decodeFlags(prior.flags);
                            matches++;
                        } else if (slot == -1 && snapshot.resolved != null && i < snapshot.resolved.length && GraphSymbols.matches(snapshot.resolved[i], object)) {
                            rebound[i] = snapshot.resolved[i];
                            symbolicSlots.increment();
                            matches++;
                        } else if (slot < 0 || slot >= inputs.length || !Objects.equals(object, inputs[slot])) {
                            equal = false;
                            String type = object == null ? "null" : object.getClass().getName();
                            slots.computeIfAbsent(type, k -> new LongAdder()).increment();
                            missing.add(type);
                            if (symbols != null && object instanceof AnalysisMethod target) {
                                String name = GraphSymbols.key(target);
                                String owner = JVMCIReflectionUtil.getTypeDescriptor(target.getDeclaringClass());
                                String why = target.equals(symbols.resolve(name)) ? "late " : "unavailable ";
                                lateMethods.computeIfAbsent(why + owner, k -> new LongAdder()).increment();
                            }
                        } else {
                            matches++;
                            rebound[i] = inputs[slot];
                            // GraphEncoder interns these immutable descriptors with value equality.
                            if (object != rebound[i] && !(symbols != null && (object instanceof StampPair || object instanceof IntegerStamp ||
                                            object.getClass() == ObjectStamp.class) && GraphSymbols.matches(rebound[i], object))) {
                                same = false;
                                equalOnly.computeIfAbsent(object.getClass().getName(), k -> new LongAdder()).increment();
                            }
                        }
                    }
                    bindTime.add(now() - bindStart);
                    mapped.add(matches);
                    if (!equal) {
                        blockers.computeIfAbsent(String.join(",", missing), k -> new Totals()).add(current, start, parsed, optimized, encoded);
                    } else {
                        bound.add(current, start, parsed, optimized, encoded);
                        if (same) {
                            identical.add(current, start, parsed, optimized, encoded);
                            objects = rebound;
                        }
                    }
                }
            }
        }
        return new EncodedGraph(bytes, offset, objects, classes, graph);
    }

    public void finish() {
        all.report(cpu ? "all-cpu" : "all-worker");
        if (output != null) {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
                out.writeUTF(VERSION);
                out.writeInt(records.size());
                for (var record : records.entrySet()) {
                    Entry entry = record.getValue();
                    out.writeUTF(record.getKey());
                    out.writeInt(entry.offset);
                    out.writeInt(entry.objects);
                    out.writeUTF(entry.dictionary);
                    out.writeLong(entry.flags);
                    for (int slot : entry.recipe) {
                        out.writeInt(slot);
                    }
                    out.writeInt(entry.bindings.length);
                    out.write(entry.bindings);
                    out.writeInt(entry.standalone == null ? 0 : entry.standalone.length);
                    if (entry.standalone != null) {
                        out.write(entry.standalone);
                    }
                    out.writeInt(entry.bytes.length);
                    out.write(entry.bytes);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } else {
            if (symbols != null) {
                System.out.println("Graph probe symbol indexing ms=" + symbols.indexNanos() / 1_000_000);
                symbols.clear();
                System.out.println("Graph probe symbolic slots=" + symbolicSlots.sum());
            }
            lateMethods.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum())).limit(16)
                            .forEach(e -> System.out.println("Graph method " + e.getValue().sum() + " " + e.getKey()));
            equalOnly.forEach((k, v) -> System.out.println("Graph equal-only " + v.sum() + " " + k));
            if (standalone) {
                earlyCoverage.report("standalone-recipes");
                earlyMatch.report("before-parse");
                System.out.println("Graph probe early binding CPU or worker ms=" + earlyTime.sum() / 1_000_000);
            }
            found.report("found");
            reused.report("verified");
            bound.report("rebound");
            identical.report("replayed");
            System.out.printf("Graph probe mapped=%d prepare_ms=%d bind_ms=%d%n", mapped.sum(), prepareTime.sum() / 1_000_000, bindTime.sum() / 1_000_000);
            slots.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                            .forEach(e -> System.out.println("Graph slot " + e.getValue().sum() + " " + e.getKey()));
        }
        String label = output == null ? "blocked=" : "unsupported=";
        blockers.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().size.sum(), a.getValue().size.sum()))
                        .forEach(e -> e.getValue().report(label + e.getKey()));
        blockers.clear();
        records.clear();
    }
}
