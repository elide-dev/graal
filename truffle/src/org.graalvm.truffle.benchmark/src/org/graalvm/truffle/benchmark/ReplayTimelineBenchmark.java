/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.graalvm.truffle.benchmark;

import java.util.concurrent.TimeUnit;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import com.oracle.truffle.api.debug.Debugger;
import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.tools.replay.Timeline;
import com.oracle.truffle.tools.replay.TimelineInstrument;

public class ReplayTimelineBenchmark extends TruffleBenchmark {

    private static final int ITERATIONS = 1024;
    private static final int WINDOW = 256;
    private static final Source LOOP = Source.newBuilder("sl", """
                    function main(seed) {
                      i = 0;
                      while (i < %d) {
                        seed = seed * 3 + i;
                        if (seed >= 65536) {
                          seed = seed / 7;
                        }
                        i = i + 1;
                      }
                      return seed;
                    }
                    """.formatted(ITERATIONS), "loop.sl").buildLiteral();

    private static TimelineInstrument instrument(Engine engine) {
        return engine.getInstruments().get(TimelineInstrument.ID).lookup(TimelineInstrument.class);
    }

    @State(Scope.Thread)
    public static class LoopState {
        @Param({"disabled", "count", "indexed"}) public String mode;
        private Context context;
        private Value program;
        private int seed = 1;

        @Setup
        public void setup() {
            context = Context.create("sl");
            context.enter();
            if (!mode.equals("disabled")) {
                instrument(context.getEngine()).current().start(mode.equals("count") ? 0 : WINDOW);
            }
            program = context.parse(LOOP);
        }

        @TearDown
        public void tearDown() {
            context.leave();
            context.close();
        }
    }

    /** Cost per guest loop iteration, keeping parsing and context creation outside the hot path. */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @OperationsPerInvocation(ITERATIONS)
    public int loop(LoopState state) {
        // Feed the result into the next invocation so Graal cannot fold the loop to a constant.
        state.seed = state.program.execute(state.seed).asInt();
        return state.seed;
    }

    @State(Scope.Thread)
    public static class SeekState {
        private Engine engine;
        private TimelineInstrument instrument;
        private DebuggerSession session;
        private long target;
        private long stoppedAt;

        @Setup
        public void setup() {
            engine = Engine.create();
            instrument = instrument(engine);
            try (Context context = Context.newBuilder("sl").engine(engine).build()) {
                context.enter();
                try {
                    Timeline timeline = instrument.current();
                    timeline.start(0);
                    context.parse(LOOP).execute(1);
                    target = timeline.position();
                } finally {
                    context.leave();
                }
            }
            session = Debugger.find(engine).startSession(event -> stoppedAt = instrument.current().position());
        }

        @TearDown
        public void tearDown() {
            session.close();
            engine.close();
        }
    }

    /**
     * Seek from entry to the final statement on a warm engine. Includes fresh context creation,
     * indexing, debugger suspension, return and context disposal.
     */
    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public long seekFromEntry(SeekState state) {
        state.stoppedAt = 0;
        try (Context context = Context.newBuilder("sl").engine(state.engine).build()) {
            context.enter();
            try {
                Timeline timeline = state.instrument.current();
                timeline.start(WINDOW);
                timeline.suspendAt(state.target, state.session);
                context.parse(LOOP).execute(1);
            } finally {
                context.leave();
            }
        }
        if (state.stoppedAt != state.target) {
            throw new IllegalStateException("Replay missed the target statement");
        }
        return state.stoppedAt;
    }
}
