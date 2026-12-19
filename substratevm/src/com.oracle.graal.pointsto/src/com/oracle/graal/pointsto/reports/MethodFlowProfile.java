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
package com.oracle.graal.pointsto.reports;

import java.io.PrintWriter;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.serviceprovider.GraalServices;

/** Per-analysis measurements of the work performed to construct full method flows. */
public final class MethodFlowProfile {
    public enum Phase {
        GRAPH,
        PARSE,
        DECODE,
        OPTIMIZE,
        REGISTER,
        FLOWS,
        ENCODE
    }

    private static final Phase[] PHASES = Phase.values();
    private final boolean cpuTime = GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    private final boolean allocations = GraalServices.isThreadAllocatedMemorySupported() && GraalServices.getCurrentThreadAllocatedBytes() >= 0;
    private final ThreadLocal<Scope> current = new ThreadLocal<>();
    private final ConcurrentHashMap<String, Totals> origins = new ConcurrentHashMap<>();

    private static final class Totals {
        final LongAdder attempts = new LongAdder();
        final LongAdder built = new LongAdder();
        final LongAdder stored = new LongAdder();
        final LongAdder parses = new LongAdder();
        final LongAdder reparsed = new LongAdder();
        final LongAdder[] nanos = counters();
        final LongAdder[] bytes = counters();

        private static LongAdder[] counters() {
            LongAdder[] counters = new LongAdder[PHASES.length];
            for (int i = 0; i < counters.length; i++) {
                counters[i] = new LongAdder();
            }
            return counters;
        }
    }

    private static String origin(AnalysisMethod method) {
        var type = method.getDeclaringClass();
        String module = JVMCIReflectionUtil.getModule(type).getName();
        if (module != null) {
            return module;
        }
        var location = JVMCIReflectionUtil.getOrigin(type);
        return location == null ? "<unknown>" : location.toExternalForm();
    }

    public Scope start(AnalysisMethod method, boolean forceReparse) {
        return new Scope(method, Phase.GRAPH, forceReparse);
    }

    /** Attribute parsing inside a decode to the callee, even if it never gets its own flows. */
    public Scope startParse(AnalysisMethod method) {
        return current.get() == null ? null : new Scope(method, Phase.PARSE, false);
    }

    /** Suspend the enclosing measurement while the same worker builds another method's flows. */
    public final class Scope implements AutoCloseable {
        private final Scope parent;
        private final Totals totals;
        private Phase phase;
        private long startTime;
        private long startBytes;

        private Scope(AnalysisMethod method, Phase initialPhase, boolean forceReparse) {
            parent = current.get();
            if (parent != null) {
                parent.pause();
            }
            totals = origins.computeIfAbsent(origin(method), key -> new Totals());
            phase = initialPhase;
            if (phase == Phase.PARSE) {
                totals.parses.increment();
            } else {
                totals.attempts.increment();
                if (forceReparse) {
                    totals.reparsed.increment();
                }
            }
            current.set(this);
            resume();
        }

        private long time() {
            return cpuTime ? GraalServices.getCurrentThreadCpuTime() : System.nanoTime();
        }

        private void resume() {
            startBytes = allocations ? GraalServices.getCurrentThreadAllocatedBytes() : 0;
            startTime = time();
        }

        private void pause() {
            long elapsed = time() - startTime;
            long allocated = allocations ? GraalServices.getCurrentThreadAllocatedBytes() - startBytes : 0;
            totals.nanos[phase.ordinal()].add(elapsed);
            totals.bytes[phase.ordinal()].add(allocated);
        }

        public void enter(Phase next) {
            pause();
            phase = next;
            resume();
        }

        public void completed() {
            totals.built.increment();
            if (phase == Phase.ENCODE) {
                totals.stored.increment();
            }
        }

        @Override
        public void close() {
            pause();
            if (parent == null) {
                current.remove();
            } else {
                current.set(parent);
                parent.resume();
            }
        }
    }

    public void print(String reportsPath, String imageName) {
        ReportUtils.report("method flow profile", reportsPath, "method_flow_profile_" + imageName, "csv", this::write);
    }

    private void write(PrintWriter out) {
        out.print("origin,attempts,built,stored,forced_reparses,parses");
        for (Phase phase : PHASES) {
            String name = phase.name().toLowerCase(Locale.ROOT);
            out.print("," + name + (cpuTime ? "_cpu_ns" : "_worker_ns") + "," + name + "_bytes");
        }
        out.println();
        origins.keySet().stream().sorted().forEach(origin -> {
            Totals totals = origins.get(origin);
            out.printf(Locale.ROOT, "\"%s\",%d,%d,%d,%d,%d", origin.replace("\"", "\"\""), totals.attempts.sum(), totals.built.sum(), totals.stored.sum(),
                            totals.reparsed.sum(), totals.parses.sum());
            for (Phase phase : PHASES) {
                out.printf(Locale.ROOT, ",%d,%d", totals.nanos[phase.ordinal()].sum(), allocations ? totals.bytes[phase.ordinal()].sum() : -1);
            }
            out.println();
        });
    }
}
