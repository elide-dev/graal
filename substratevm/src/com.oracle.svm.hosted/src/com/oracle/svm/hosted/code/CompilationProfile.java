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
package com.oracle.svm.hosted.code;

import java.io.PrintWriter;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.reports.MethodFlowProfile;
import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.serviceprovider.GraalServices;

/**
 * Measures individual compile queue tasks on their executing workers. Compilation includes cache
 * lookup, verification and fallback work. Attributing the whole task to its final outcome keeps
 * misses visible without charging any time twice.
 */
final class CompilationProfile {
    private record Origin(String name, String source) {
    }

    private record Key(Origin origin, String phase, String outcome) {
    }

    private static final class Totals {
        final LongAdder tasks = new LongAdder();
        final LongAdder nanos = new LongAdder();
        final LongAdder lookup = new LongAdder();
        final LongAdder prefix = new LongAdder();
        final LongAdder compiler = new LongAdder();
        final LongAdder capture = new LongAdder();
    }

    private final boolean cpuTime = GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    private final ConcurrentHashMap<AnalysisType, Origin> origins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, Totals> totals = new ConcurrentHashMap<>();

    private long time() {
        return cpuTime ? GraalServices.getCurrentThreadCpuTime() : System.nanoTime();
    }

    Sample start(HostedMethod method, String phase) {
        var origin = origins.computeIfAbsent(method.getWrapped().getDeclaringClass(), type -> {
            var location = JVMCIReflectionUtil.getOrigin(type);
            return new Origin(MethodFlowProfile.origin(method.getWrapped()), location == null ? "" : location.toExternalForm());
        });
        return new Sample(origin, phase);
    }

    final class Sample implements AutoCloseable {
        private final Origin origin;
        private final String phase;
        private String outcome = "";
        private final long start;
        private long lookup;
        private long prefix;
        private long compiler;
        private long capture;

        long now() {
            return time();
        }

        void lookupSince(long begin) {
            lookup += time() - begin;
        }

        void prefixSince(long begin) {
            long elapsed = time() - begin;
            prefix += elapsed;
            // lookupSince accounts for the enclosing interval.
            lookup -= elapsed;
        }

        void compilerSince(long begin) {
            compiler += time() - begin;
        }

        void captureSince(long begin) {
            capture += time() - begin;
        }

        private Sample(Origin origin, String phase) {
            this.origin = origin;
            this.phase = phase;
            start = time();
        }

        void outcome(String value) {
            outcome = value;
        }

        @Override
        public void close() {
            long nanos = time() - start;
            var row = totals.computeIfAbsent(new Key(origin, phase, outcome), key -> new Totals());
            row.tasks.increment();
            row.nanos.add(nanos);
            row.lookup.add(lookup);
            row.prefix.add(prefix);
            row.compiler.add(compiler);
            row.capture.add(capture);
        }
    }

    void print(String reportsPath, String imageName) {
        origins.clear();
        ReportUtils.report("method compilation profile", reportsPath, "method_compilation_profile_" + ReportUtils.extractImageName(imageName), "csv", this::write);
    }

    private void write(PrintWriter out) {
        String clock = cpuTime ? "cpu_ns" : "worker_ns";
        out.println("origin,source,phase,outcome,tasks," + clock + ",lookup_" + clock + ",prefix_" + clock + ",compiler_" + clock + ",capture_" + clock);
        var order = Comparator.comparing((Key key) -> key.origin.name).thenComparing(key -> key.origin.source).thenComparing(Key::phase).thenComparing(Key::outcome);
        totals.keySet().stream().sorted(order).forEach(key -> {
            var row = totals.get(key);
            out.printf(Locale.ROOT, "\"%s\",\"%s\",%s,\"%s\",%d,%d,%d,%d,%d,%d%n", key.origin.name.replace("\"", "\"\""), key.origin.source.replace("\"", "\"\""), key.phase,
                            key.outcome.replace("\"", "\"\""), row.tasks.sum(), row.nanos.sum(), row.lookup.sum(), row.prefix.sum(), row.compiler.sum(), row.capture.sum());
        });
    }
}
