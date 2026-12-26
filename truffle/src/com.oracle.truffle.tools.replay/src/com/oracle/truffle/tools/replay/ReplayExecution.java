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

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.debug.SuspendAnchor;
import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.api.source.SourceSection;
import com.oracle.truffle.tools.replay.recording.HostEffects;

/**
 * Re-executes a deterministic guest from entry on a single guest thread. Create before opening
 * the debugger session, and filter its callbacks through {@link #shouldStop}. The embedder owns
 * the engine and must supply replayable inputs and isolate external effects on each attempt.
 */
public final class ReplayExecution {
    private static final CheckpointStats EMPTY = new CheckpointStats(0, 0, 0, 0, 0, 0);

    /**
     * Counts for one execution. The peak charge includes guest bytes, input markers, depth
     * indexes and cache metadata. The fixed timeline and the host recording are separate.
     *
     * @since 25.7
     */
    public record CheckpointStats(long captures, long evictions, long restores, long entrySeeks, long skippedStatements, long peakBytes) {
    }

    private final Engine engine;
    private final TimelineInstrument instrument;
    private final int capacity;
    private final AtomicBoolean running = new AtomicBoolean();
    private long lastHit;
    private long precedingHit;
    private long arrivedAt;
    private HostEffects host;
    private ReplayCheckpoints checkpoints;
    private CheckpointStats stats = EMPTY;
    private Thread guestThread;
    private SourceSection expectedSource;
    private int expectedInput;
    private Timeline timeline;
    private DebuggerSession session;
    private long target;
    private long lastPosition;
    private boolean restarting;

    public ReplayExecution(Engine engine, int capacity) {
        if (capacity < 2) {
            throw new IllegalArgumentException("History must hold at least two statements");
        }
        this.engine = engine;
        this.instrument = engine.getInstruments().get(TimelineInstrument.ID).lookup(TimelineInstrument.class);
        this.capacity = capacity;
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
        execute(null, sharedEngine -> {
            Context.Builder builder = Context.newBuilder(source.getLanguage()).engine(sharedEngine);
            configure.accept(builder);
            return builder.build();
        }, null, (context, state) -> context.eval(source));
    }

    /**
     * Rewind an active recording before each attempt, including effects consumed by language
     * initialization. The factory must return a fresh context on the supplied engine. It may
     * initialize languages and install guest clocks or seed providers. Evaluate the program and
     * drain guest callbacks in the guest action. This execution closes each returned context and
     * verifies the recording after normal completion.
     */
    public void runWithContextFactory(HostEffects effects, Function<Engine, Context> factory, Consumer<Context> guest) {
        execute(Objects.requireNonNull(effects), factory, null, (context, state) -> guest.accept(context));
    }

    /**
     * Run a deterministic guest with optional in-memory checkpoints between turns. The factory
     * must initialize the same program in a fresh context on every attempt. The guest receives
     * null for entry, otherwise a private copy of the most recent state before the target.
     * Restore all mutable guest and scheduler state before dispatching the next turn. Use
     * {@link #checkpoint} at safe boundaries. Zero budget always replays from entry.
     *
     * @since 25.7
     */
    public void runWithCheckpoints(HostEffects effects, Function<Engine, Context> factory, long interval, long maxBytes, BiConsumer<Context, byte[]> guest) {
        execute(Objects.requireNonNull(effects), factory, new ReplayCheckpoints(interval, maxBytes), guest);
    }

    /**
     * Offer a cooperative boundary between top-level guest calls. Capture only when due.
     * The supplier must encode independent state without executing guest code or host effects.
     * The cache copies the bytes and rejects oversized entries without evicting useful ones.
     *
     * @since 25.7
     */
    public boolean checkpoint(Supplier<byte[]> capture) {
        if (Thread.currentThread() != guestThread || timeline == null || !timeline.atBoundary() || restarting) {
            throw new IllegalStateException("Expected a checkpoint between guest turns on the replay thread");
        }
        return checkpoints != null && target == 0 && checkpoints.offer(timeline, host, lastHit, capture);
    }

    /**
     * Return statistics after execution. Checkpoint data is released on every exit path.
     *
     * @since 25.7
     */
    public CheckpointStats checkpointStats() {
        return stats;
    }

    @SuppressWarnings("removal")
    private void execute(HostEffects effects, Function<Engine, Context> factory, ReplayCheckpoints cache, BiConsumer<Context, byte[]> guest) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Replay is already running");
        }
        lastPosition = 0;
        host = effects;
        checkpoints = cache;
        stats = EMPTY;
        HostEffects.Marker initialized = null;
        guestThread = Thread.currentThread();
        try {
            do {
                restarting = false;
                ReplayCheckpoints.Entry entry = cache == null || target == 0 ? null : cache.before(target);
                arrivedAt = 0;
                precedingHit = 0;
                lastHit = entry == null ? 0 : entry.lastHit();
                if (effects != null) {
                    // Remember the old stop before the new context consumes its first input.
                    effects.rewind(this::position);
                }
                timeline = null;
                try (Context context = factory.apply(engine)) {
                    if (context.getEngine() != engine) {
                        throw new IllegalArgumentException("Replay contexts must use the supplied engine");
                    }
                    if (effects != null) {
                        // Do not let restoring a later input cursor mask a missing seed or clock read.
                        if (initialized == null) {
                            initialized = effects.mark(0);
                        } else {
                            effects.verifyPosition(initialized);
                        }
                    }
                    context.enter();
                    try {
                        timeline = instrument.current();
                        if (entry == null) {
                            timeline.startReplay(capacity, effects, 0, null);
                        } else {
                            timeline.startReplay(capacity, effects, entry.inputs().statement(), entry.depths());
                            effects.restore(entry.inputs());
                            effects.verifyPosition(entry.inputs());
                        }
                        if (target != 0) {
                            timeline.suspendAt(target, session);
                        }
                    } finally {
                        context.leave();
                    }
                    guest.accept(context, entry == null ? null : entry.state().clone());
                    if (target != 0 && !restarting) {
                        throw new IllegalStateException("Replay ended before statement " + target);
                    }
                } catch (PolyglotException ex) {
                    if (!restarting || !ex.isCancelled()) {
                        if (ex.isGuestException() && !ex.isCancelled() && !ex.isInterrupted()) {
                            if (target != 0) {
                                throw new IllegalStateException("Replay failed before statement " + target, ex);
                            }
                            if (effects != null) {
                                effects.verifyComplete();
                            }
                        }
                        throw ex;
                    }
                } catch (ThreadDeath ex) {
                    // An event loop may dispatch directly through Truffle. In that case close()
                    // is the first Polyglot API boundary to report the debugger cancellation.
                    if (!restarting || !cancelledOnClose(ex)) {
                        throw ex;
                    }
                }
            } while (restarting);
            if (effects != null) {
                effects.verifyComplete();
            }
        } finally {
            session = null;
            guestThread = null;
            lastPosition = position();
            timeline = null;
            host = null;
            expectedSource = null;
            checkpoints = null;
            stats = cache == null ? EMPTY : cache.stats();
            target = 0;
            running.set(false);
        }
    }

    private static boolean cancelledOnClose(Throwable failure) {
        for (Throwable suppressed : failure.getSuppressed()) {
            if (suppressed instanceof PolyglotException polyglot && polyglot.isCancelled()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Exclude debugger code from the current context's statement positions and call depths.
     *
     * @since 25.7
     */
    public void beginEvaluation() {
        instrument.current().beginEvaluation();
    }

    /**
     * Resume the current timeline after a matching {@link #beginEvaluation()}.
     *
     * @since 25.7
     */
    public void endEvaluation() {
        instrument.current().endEvaluation();
    }

    /** Filter intermediate stops and remember observed breakpoint hits for reverse continue. */
    public boolean shouldStop(SuspendedEvent event) {
        return shouldStop(event, event.isBreakpointHit());
    }

    /**
     * Ignore filtered breakpoint hits without losing a coincident step or replay target.
     *
     * @since 25.7
     */
    public boolean shouldStop(SuspendedEvent event, boolean breakpointHit) {
        boolean visible = breakpointHit || !event.isBreakpointHit() || event.isStep();
        if (timeline == null) {
            // Initialization can itself execute guest code. Hide it while seeking.
            return visible && (target == 0 || Thread.currentThread() != guestThread);
        }
        if (instrument.current() != timeline) {
            return visible;
        }
        long position = timeline.position();
        if (breakpointHit && position > 0 && lastHit != position) {
            precedingHit = lastHit;
            lastHit = position;
        }
        if (target == 0) {
            // A breakpoint may fire just after the synthetic stop at the same statement.
            // Keep AFTER stops (in particular exceptions) visible.
            return visible && (arrivedAt == 0 || position != arrivedAt || event.getSuspendAnchor() != SuspendAnchor.BEFORE || !event.isBreakpointHit());
        }
        if (position != target) {
            return false;
        }
        if (expectedInput >= 0 && expectedInput != host.position()) {
            throw new IllegalStateException("Replay diverged at statement " + target + ": expected event " + expectedInput + ", observed " + host.position());
        }
        if (expectedSource != null && !sameLocation(expectedSource, timeline.sourceSection())) {
            throw new IllegalStateException("Replay diverged at statement " + target + ": expected " + expectedSource + ", observed " + timeline.sourceSection());
        }
        expectedSource = null;
        arrivedAt = target;
        target = 0;
        return true;
    }

    public boolean stepBack(SuspendedEvent event) {
        if (timeline == null || instrument.current() != timeline) {
            return false;
        }
        return seek(event, timeline.previousStep(timeline.position()));
    }

    private static boolean sameLocation(SourceSection expected, SourceSection actual) {
        return expected.equals(actual) || (actual != null && expected.getSource().getURI().equals(actual.getSource().getURI()) &&
                        expected.getCharIndex() == actual.getCharIndex() && expected.getCharLength() == actual.getCharLength());
    }

    private long previousHit() {
        return lastHit < timeline.position() ? lastHit : precedingHit;
    }

    public boolean reverseContinue(SuspendedEvent event) {
        return timeline != null && instrument.current() == timeline && seek(event, previousHit());
    }

    private boolean seek(SuspendedEvent event, long ordinal) {
        if (ordinal == 0 || restarting) {
            return false;
        }
        // Let the guest thread unwind completely before entering the replacement context.
        event.prepareKill();
        session = event.getSession();
        expectedInput = timeline.inputAt(ordinal);
        expectedSource = timeline.sectionAt(ordinal);
        target = ordinal;
        restarting = true;
        return true;
    }
}
