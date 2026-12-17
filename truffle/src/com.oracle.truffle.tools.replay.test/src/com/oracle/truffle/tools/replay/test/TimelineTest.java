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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.junit.Test;

import com.oracle.truffle.api.debug.Breakpoint;
import com.oracle.truffle.api.debug.Debugger;
import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.instrumentation.test.InstrumentationTestLanguage;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.Timeline;
import com.oracle.truffle.tools.replay.TimelineInstrument;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

public class TimelineTest {

    private static final Source LOOP = Source.newBuilder(InstrumentationTestLanguage.ID, "ROOT(LOOP(3,\nSTATEMENT),\nSTATEMENT)", "loop").buildLiteral();

    private static Timeline timeline(Context context) {
        TimelineInstrument instrument = context.getEngine().getInstruments().get(TimelineInstrument.ID).lookup(TimelineInstrument.class);
        context.enter();
        try {
            return instrument.current();
        } finally {
            context.leave();
        }
    }

    @Test
    public void boundedIndexAndRescan() {
        try (Context context = Context.create()) {
            Timeline timeline = timeline(context);
            timeline.start(2);
            context.eval(LOOP);
            assertEquals(4, timeline.position());
            assertEquals(4, timeline.previousStep(5));
            assertEquals(3, timeline.previousStep(4));
            assertEquals(0, timeline.previousStep(3));
            assertEquals(3, timeline.previousBreakpoint(4, section -> section.getStartLine() == 2));
            assertEquals(0, timeline.previousBreakpoint(3, section -> section.getStartLine() == 2));

            timeline.start(4);
            context.eval(LOOP);
            assertEquals(2, timeline.previousStep(3));
            assertEquals(1, timeline.previousBreakpoint(2, section -> section.getStartLine() == 2));
            assertEquals(0, timeline.previousStep(1));
        }
    }

    @Test
    public void stepOverNestedCalls() {
        try (Context context = Context.create()) {
            Timeline timeline = timeline(context);
            timeline.start(8);
            context.eval(InstrumentationTestLanguage.ID, """
                            ROOT(
                              DEFINE(inner, ROOT(STATEMENT)),
                              DEFINE(outer, ROOT(STATEMENT(CALL(inner)), STATEMENT)),
                              STATEMENT(CALL(outer)),
                              STATEMENT)
                            """);
            assertEquals(5, timeline.position());
            assertEquals(1, timeline.previousStep(5));
            assertEquals(2, timeline.previousStep(4));
            assertEquals(3, timeline.previousBreakpoint(5, section -> section.getStartLine() == 2));
        }
    }

    @Test
    public void recursiveCallAndExceptionalReturn() {
        try (Context context = Context.create()) {
            Timeline timeline = timeline(context);
            timeline.start(12);
            context.eval(InstrumentationTestLanguage.ID, """
                            ROOT(
                              DEFINE(recurse, ROOT(STATEMENT(RECURSIVE_CALL(recurse, 2)), STATEMENT)),
                              DEFINE(fail, ROOT(STATEMENT(THROW(Error, message)))),
                              STATEMENT(CALL(recurse)),
                              TRY(STATEMENT(CALL(fail)), CATCH(Error, ex, STATEMENT)))
                            """);
            assertEquals(10, timeline.position());
            assertEquals(8, timeline.previousStep(10));
            assertEquals(1, timeline.previousStep(8));
            assertEquals(2, timeline.previousStep(7));
            assertEquals(3, timeline.previousStep(6));
        }
    }

    @Test
    public void sharedEngineIsolatesTimelines() {
        try (Engine engine = Engine.create(); Context first = Context.newBuilder().engine(engine).build(); Context second = Context.newBuilder().engine(engine).build()) {
            Timeline recording = timeline(first);
            Timeline index = timeline(second);
            assertNotSame(recording, index);
            recording.start(0);
            first.eval(LOOP);
            assertEquals(4, recording.position());
            assertEquals(0, recording.previousStep(4));
            assertEquals(3, recording.sourceSection().getStartLine());
            assertEquals(0, index.position());
            index.start(4);
            second.eval(LOOP);
            assertEquals(3, index.previousStep(4));
            recording.stop();
            first.eval(LOOP);
            assertNull(recording.sourceSection());
            assertEquals(4, index.position());
        }
    }

    @Test
    public void replayIncludesContextInitialization() {
        replayIncludesContextInitialization(false);
    }

    @Test
    public void replayDirectCallTarget() {
        replayIncludesContextInitialization(true);
    }

    private static void replayIncludesContextInitialization(boolean direct) {
        try (Engine engine = Engine.create()) {
            ReplayExecution execution = new ReplayExecution(engine, 8);
            Recording.Identity identity = new Recording.Identity("loop", "1", engine.getVersion());
            HostEffects effects = HostEffects.record(new Recording.Writer(identity, 4096));
            AtomicInteger calls = new AtomicInteger();
            List<Long> stops = new ArrayList<>();
            List<Long> seeds = new ArrayList<>();
            Debugger debugger = engine.getInstruments().get("debugger").lookup(Debugger.class);
            try (DebuggerSession session = debugger.startSession(event -> {
                if (execution.shouldStop(event)) {
                    stops.add(execution.position());
                    if (stops.size() == 1) {
                        assertTrue(execution.stepBack(event));
                    }
                }
            })) {
                session.install(Breakpoint.newBuilder(LOOP.getURI()).lineIs(3).build());
                execution.runWithContextFactory(effects, shared -> {
                    assertEquals(0, execution.position());
                    seeds.add(effects.scalar(0, calls::incrementAndGet));
                    Context context = Context.newBuilder(LOOP.getLanguage()).engine(shared).build();
                    context.initialize(LOOP.getLanguage());
                    return context;
                }, context -> {
                    if (direct) {
                        context.enter();
                        try {
                            context.parse(LOOP);
                            InstrumentationTestLanguage.getLastParsedCalltarget().call();
                        } finally {
                            context.leave();
                        }
                    } else {
                        context.eval(LOOP);
                    }
                });
            }
            assertEquals(List.of(4L, 3L, 4L), stops);
            assertEquals(List.of(1L, 1L), seeds);
            assertEquals(1, calls.get());
        }
    }

    @Test
    public void debuggerObservesCurrentOrdinal() {
        try (Context context = Context.create()) {
            Timeline timeline = timeline(context);
            Debugger debugger = context.getEngine().getInstruments().get("debugger").lookup(Debugger.class);
            List<Long> positions = new ArrayList<>();
            try (DebuggerSession session = debugger.startSession(event -> {
                assertEquals(event.getSourceSection(), timeline.sourceSection());
                positions.add(timeline.position());
            })) {
                timeline.start(0);
                Breakpoint breakpoint = session.install(Breakpoint.newBuilder(LOOP.getURI()).lineIs(2).build());
                context.eval(LOOP);
                assertEquals(List.of(1L, 2L, 3L), positions);

                breakpoint.dispose();
                positions.clear();
                timeline.start(0);
                timeline.suspendAt(2, session);
                context.eval(LOOP);
                assertEquals(List.of(2L), positions);
            }
        }
    }
}
