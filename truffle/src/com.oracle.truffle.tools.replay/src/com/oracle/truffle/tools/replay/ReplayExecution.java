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
package com.oracle.truffle.tools.replay;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.debug.SuspendedEvent;

/**
 * Re-executes a deterministic guest from entry on a single guest thread. Create before opening
 * the debugger session, and filter its callbacks through {@link #shouldStop}. The embedder owns
 * the engine and must supply replayable inputs and isolate external effects on each attempt.
 */
public final class ReplayExecution {
    private final Engine engine;
    private final TimelineInstrument instrument;
    private final int capacity;
    private final long[] hits;
    private final AtomicBoolean running = new AtomicBoolean();
    private long hitCount;
    private Timeline timeline;
    private DebuggerSession session;
    private long target;
    private long lastPosition;
    private boolean restarting;
    private boolean awaitBreakpoint;

    public ReplayExecution(Engine engine, int capacity) {
        if (capacity < 2) {
            throw new IllegalArgumentException("History must hold at least two statements");
        }
        this.engine = engine;
        this.instrument = engine.getInstruments().get(TimelineInstrument.ID).lookup(TimelineInstrument.class);
        this.capacity = capacity;
        this.hits = new long[capacity];
    }

    /** Statement ordinal of the current attempt, or the final position after completion. */
    public long position() {
        return timeline == null ? lastPosition : timeline.position();
    }

    public void run(Source source) {
        run(source, builder -> {
        });
    }

    /** Configure guest I/O on every attempt, rewinding any recorded inputs before guest entry. */
    public void run(Source source, Consumer<Context.Builder> configure) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Replay is already running");
        }
        lastPosition = 0;
        try {
            do {
                restarting = false;
                hitCount = 0;
                Context.Builder builder = Context.newBuilder(source.getLanguage()).engine(engine);
                configure.accept(builder);
                try (Context context = builder.build()) {
                    context.enter();
                    try {
                        timeline = instrument.current();
                        timeline.start(capacity);
                        if (target != 0 && !awaitBreakpoint) {
                            timeline.suspendAt(target, session);
                        }
                    } finally {
                        context.leave();
                    }
                    context.eval(source);
                    if (target != 0) {
                        throw new IllegalStateException("Replay ended before statement " + target);
                    }
                } catch (PolyglotException ex) {
                    if (!restarting || !ex.isCancelled()) {
                        throw ex;
                    }
                }
            } while (restarting);
        } finally {
            session = null;
            lastPosition = position();
            timeline = null;
            target = 0;
            running.set(false);
        }
    }

    /** Filter intermediate stops and remember observed breakpoint hits for reverse continue. */
    public boolean shouldStop(SuspendedEvent event) {
        if (timeline == null || instrument.current() != timeline) {
            return true;
        }
        long position = timeline.position();
        if (event.isBreakpointHit() && position > 0 && (hitCount == 0 || hits[(int) ((hitCount - 1) % capacity)] != position)) {
            hits[(int) (hitCount++ % capacity)] = position;
        }
        if (target == 0) {
            return true;
        }
        if (position != target) {
            return false;
        }
        target = 0;
        return true;
    }

    public boolean stepBack(SuspendedEvent event) {
        if (timeline == null || instrument.current() != timeline) {
            return false;
        }
        long previous = timeline.previousStep(timeline.position());
        return seek(event, previous, previous != 0 && previous == previousHit());
    }

    private long previousHit() {
        for (long i = hitCount - 1; i >= Math.max(0, hitCount - capacity); i--) {
            long hit = hits[(int) (i % capacity)];
            if (hit < timeline.position()) {
                return hit;
            }
        }
        return 0;
    }

    public boolean reverseContinue(SuspendedEvent event) {
        return timeline != null && instrument.current() == timeline && seek(event, previousHit(), true);
    }

    private boolean seek(SuspendedEvent event, long ordinal, boolean breakpoint) {
        if (ordinal == 0 || restarting) {
            return false;
        }
        // Let the guest thread unwind completely before entering the replacement context.
        event.prepareKill();
        session = event.getSession();
        target = ordinal;
        awaitBreakpoint = breakpoint;
        restarting = true;
        return true;
    }
}
