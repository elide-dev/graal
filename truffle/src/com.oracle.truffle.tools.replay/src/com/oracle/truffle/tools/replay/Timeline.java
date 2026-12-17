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
import java.util.function.Predicate;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.debug.DebuggerSession;
import com.oracle.truffle.api.instrumentation.EventContext;
import com.oracle.truffle.api.source.SourceSection;

/**
 * Single guest thread, statement-before timeline. Ordinals start at one. A lookup returns zero
 * when the caller must rescan an earlier window or has reached the beginning of execution.
 */
public final class Timeline {

    private boolean active;
    private int depth;
    private long position;
    private SourceSection sourceSection;
    private int[] depths;
    private int nextSlot;
    private SourceSection[] sections;
    private long target;
    private DebuggerSession session;

    Timeline() {
    }

    /** Start before guest entry. Zero capacity counts statements without indexing history. */
    public void start(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("Negative timeline capacity");
        }
        stop();
        if (capacity > 0) {
            depths = new int[capacity];
            sections = new SourceSection[capacity];
        }
        position = 0;
        nextSlot = 0;
        depth = 0;
        active = true;
    }

    public void stop() {
        active = false;
        target = 0;
        session = null;
        sourceSection = null;
        depths = null;
        sections = null;
    }

    public long position() {
        return position;
    }

    public SourceSection sourceSection() {
        return sourceSection;
    }

    /** Arm a single stop for the specified future statement in this context. */
    public void suspendAt(long ordinal, DebuggerSession debugger) {
        if (!active || ordinal <= position) {
            throw new IllegalArgumentException("Expected a future statement on an active timeline");
        }
        session = Objects.requireNonNull(debugger);
        target = ordinal;
    }

    void enterRoot() {
        if (active) {
            depth++;
        }
    }

    void leaveRoot() {
        if (active) {
            depth--;
        }
    }

    void enterStatement(EventContext context) {
        if (!active) {
            return;
        }
        sourceSection = context.getInstrumentedSourceSection();
        position++;
        if (depths != null) {
            // Keep division off the statement path. Only historical lookups need slot(ordinal).
            depths[nextSlot] = depth;
            sections[nextSlot] = sourceSection;
            if (++nextSlot == depths.length) {
                nextSlot = 0;
            }
        }
        if (position == target) {
            suspend();
        }
    }

    @TruffleBoundary
    private void suspend() {
        DebuggerSession debugger = session;
        session = null;
        target = 0;
        // The session probe follows this probe. Let it coalesce steps and breakpoints at this site.
        debugger.suspend(Thread.currentThread());
    }

    private int slot(long ordinal) {
        return (int) ((ordinal - 1) % depths.length);
    }

    /**
     * Find the preceding statement at the same or a shallower call depth. Passing position + 1
     * selects the last recorded statement even after execution has completed.
     */
    public long previousStep(long before) {
        if (depths == null || before <= 1 || before > position + 1) {
            return 0;
        }
        long oldest = Math.max(1, position - depths.length + 1);
        if (before <= oldest) {
            return 0;
        }
        if (before > position) {
            return position;
        }
        int limit = depths[slot(before)];
        for (long ordinal = before - 1; ordinal >= oldest; ordinal--) {
            if (depths[slot(ordinal)] <= limit) {
                return ordinal;
            }
        }
        return 0;
    }

    /** Match source coordinates against the current breakpoint set, including inside callees. */
    public long previousBreakpoint(long before, Predicate<SourceSection> matches) {
        if (sections == null || before <= 1 || before > position + 1) {
            return 0;
        }
        long oldest = Math.max(1, position - sections.length + 1);
        for (long ordinal = before - 1; ordinal >= oldest; ordinal--) {
            if (matches.test(sections[slot(ordinal)])) {
                return ordinal;
            }
        }
        return 0;
    }
}
