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
package com.oracle.truffle.tools.replay.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.Test;

import com.oracle.truffle.api.debug.Breakpoint;
import com.oracle.truffle.api.debug.Debugger;
import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.instrumentation.test.InstrumentationTestLanguage;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.ReplayExecution.CheckpointStats;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

public class CheckpointReplayTest {
    private static final String LANGUAGE = InstrumentationTestLanguage.ID;
    private static final Source TURN = Source.newBuilder(LANGUAGE, "ROOT(STATEMENT,\nSTATEMENT)", "turn").buildLiteral();

    @Test
    public void nearestEarlierCheckpointAndEviction() {
        CheckpointStats disabled = play(0);
        assertEquals(0, disabled.captures());
        assertEquals(4, disabled.entrySeeks());
        CheckpointStats warm = play(4096);
        assertEquals(4, warm.restores());
        assertEquals(10 + 8 + 6 + 4, warm.skippedStatements());
        assertEquals(0, warm.evictions());
        CheckpointStats tiny = play(512);
        assertEquals(1, tiny.restores());
        assertEquals(10, tiny.skippedStatements());
        assertEquals(3, tiny.entrySeeks());
        assertEquals(5, tiny.evictions());
    }

    private static CheckpointStats play(int budget) {
        List<Long> stops = new ArrayList<>();
        List<Integer> cursors = new ArrayList<>();
        AtomicInteger inputs = new AtomicInteger();
        AtomicInteger captures = new AtomicInteger();
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 2);
            Recording.Writer writer = new Recording.Writer(new Recording.Identity("turn", "1", "test"), 4096);
            HostEffects effects = HostEffects.record(writer);
            try (DebuggerSession session = Debugger.find(engine).startSession(event -> {
                if (!execution.shouldStop(event)) {
                    return;
                }
                stops.add(execution.position());
                cursors.add(effects.position());
                switch (stops.size()) {
                    case 1 -> assertFalse(execution.reverseContinue(event));
                    case 6, 7 -> assertTrue(execution.stepBack(event));
                    case 8, 9 -> assertTrue(execution.reverseContinue(event));
                }
            })) {
                session.install(Breakpoint.newBuilder(TURN.getURI()).lineIs(2).build());
                execution.runWithCheckpoints(effects, shared -> {
                    assertEquals(1, effects.scalar(0, inputs::incrementAndGet));
                    return Context.newBuilder(LANGUAGE).engine(shared).build();
                }, 2, budget, (context, bytes) -> {
                    int start = bytes == null ? 0 : bytes[0];
                    if (bytes != null) {
                        bytes[0] = -1;
                    }
                    assertEquals(2L * start, execution.position());
                    assertEquals(1 + start, effects.position());
                    byte[] scratch = new byte[1];
                    for (int i = start; i < 6; i++) {
                        assertEquals(i + 2, effects.scalar(1, inputs::incrementAndGet));
                        context.eval(TURN);
                        scratch[0] = (byte) (i + 1);
                        execution.checkpoint(() -> {
                            captures.incrementAndGet();
                            return scratch;
                        });
                        scratch[0] = -1;
                    }
                });
            }
            assertEquals(List.of(2L, 4L, 6L, 8L, 10L, 12L, 11L, 10L, 8L, 6L, 8L, 10L, 12L), stops);
            assertEquals(List.of(2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 5, 6, 7), cursors);
            assertEquals(7, inputs.get());
            assertEquals(budget == 0 ? 0 : 6, captures.get());
            assertEquals(12, execution.position());
            assertTrue(execution.checkpointStats().peakBytes() <= budget);
            assertThrows(IllegalStateException.class, () -> execution.checkpoint(() -> new byte[1]));
            return execution.checkpointStats();
        }
    }

    @Test
    public void stepOverCalleeLargerThanWindow() {
        Source nested = Source.newBuilder(LANGUAGE, """
                        ROOT(
                          DEFINE(inner, ROOT(LOOP(100,STATEMENT))),
                          STATEMENT(CALL(inner)),
                          STATEMENT)
                        """, "nested").buildLiteral();
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 2);
            List<Long> stops = new ArrayList<>();
            try (DebuggerSession session = Debugger.find(engine).startSession(event -> {
                if (execution.shouldStop(event)) {
                    stops.add(execution.position());
                    if (stops.size() == 1) {
                        assertTrue(execution.stepBack(event));
                    } else if (stops.size() == 2) {
                        assertFalse(execution.stepBack(event));
                    }
                }
            })) {
                session.install(Breakpoint.newBuilder(nested.getURI()).lineIs(4).build());
                execution.run(nested);
            }
            assertEquals(List.of(102L, 1L, 102L), stops);
        }
    }

    @Test
    public void reverseAfterRemovingBreakpointSkipsRepeatedSetup() {
        Source setup = Source.newBuilder(LANGUAGE, "ROOT(STATEMENT)", "setup").buildLiteral();
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 2);
            HostEffects effects = HostEffects.record(new Recording.Writer(new Recording.Identity("turn", "1", "test"), 4096));
            List<Long> stops = new ArrayList<>();
            Breakpoint first = Breakpoint.newBuilder(TURN.getURI()).lineIs(1).build();
            try (DebuggerSession session = Debugger.find(engine).startSession(event -> {
                if (execution.shouldStop(event)) {
                    stops.add(execution.position());
                    if (stops.size() == 3) {
                        first.dispose();
                        assertTrue(execution.reverseContinue(event));
                    }
                }
            })) {
                session.install(Breakpoint.newBuilder(setup.getURI()).lineIs(1).build());
                session.install(first);
                session.install(Breakpoint.newBuilder(TURN.getURI()).lineIs(2).build());
                execution.runWithContextFactory(effects, shared -> {
                    Context context = Context.newBuilder(LANGUAGE).engine(shared).build();
                    context.eval(setup);
                    return context;
                }, context -> context.eval(TURN));
            }
            assertEquals(List.of(0L, 1L, 2L, 1L, 2L), stops);
        }
    }

    @Test
    public void checkpointCannotHideMissingInitializationInput() {
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 2);
            HostEffects effects = HostEffects.record(new Recording.Writer(new Recording.Identity("turn", "1", "test"), 4096));
            AtomicInteger attempt = new AtomicInteger();
            try (DebuggerSession session = Debugger.find(engine).startSession(event -> {
                if (execution.shouldStop(event) && execution.position() == 4) {
                    assertTrue(execution.stepBack(event));
                }
            })) {
                session.install(Breakpoint.newBuilder(TURN.getURI()).lineIs(2).build());
                IllegalStateException failure = assertThrows(IllegalStateException.class, () -> execution.runWithCheckpoints(effects, shared -> {
                    if (attempt.incrementAndGet() == 1) {
                        effects.scalar(0, () -> 42);
                    }
                    return Context.newBuilder(LANGUAGE).engine(shared).build();
                }, 1, 512, (context, state) -> {
                    if (state == null) {
                        context.eval(TURN);
                        assertTrue(execution.checkpoint(() -> new byte[1]));
                    }
                    context.eval(TURN);
                }));
                assertTrue(failure.getMessage(), failure.getMessage().contains("expected event 1 at statement 0"));
                assertEquals(2, attempt.get());
            }
        }
    }

    @Test
    public void oversizedAndInvalidSnapshots() {
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 2);
            HostEffects effects = HostEffects.record(new Recording.Writer(new Recording.Identity("turn", "1", "test"), 4096));
            execution.runWithCheckpoints(effects, shared -> Context.newBuilder(LANGUAGE).engine(shared).build(), 3, 512, (context, bytes) -> {
                context.eval(TURN);
                assertFalse(execution.checkpoint(() -> {
                    throw new AssertionError("Interval not reached");
                }));
                context.eval(TURN);
                assertTrue(execution.checkpoint(() -> new byte[10]));
                context.eval(TURN);
                context.eval(TURN);
                assertFalse(execution.checkpoint(() -> new byte[512]));
            });
            assertEquals(1, execution.checkpointStats().captures());
            assertEquals(0, execution.checkpointStats().evictions());
        }
    }

    @Test
    public void strictPlaybackRejectsEarlyGuestFailure() {
        try (Engine engine = Engine.create()) {
            Recording.Writer writer = new Recording.Writer(new Recording.Identity("oops", "1", "test"), 4096);
            writer.append(1, 41);
            Recording capture = writer.finish();
            ReplayExecution execution = new ReplayExecution(engine, 2);
            Source failure = Source.newBuilder(LANGUAGE, "ROOT(STATEMENT(THROW(Error, message)))", "fail").buildLiteral();
            HostEffects playback = HostEffects.replay(capture.cursor());
            assertThrows(IllegalStateException.class, () -> execution.runWithContextFactory(playback, shared -> Context.newBuilder(LANGUAGE).engine(shared).build(),
                            context -> context.eval(failure)));
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(PolyglotException.class, () -> execution.runWithContextFactory(playback, shared -> Context.newBuilder(LANGUAGE).engine(shared).build(), context -> {
                    assertEquals(41, playback.scalar(1, () -> {
                        throw new AssertionError();
                    }));
                    context.eval(failure);
                }));
            }
        }
    }
}
