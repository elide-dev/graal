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

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

import com.oracle.truffle.tools.replay.recording.HostEffects;

/** A single execution owns this cache. Never retain a context, guest value, frame, or supplier. */
final class ReplayCheckpoints {
    // Conservative charge for the tree node, boxed key, entry, array headers and alignment.
    private static final int ENTRY_BYTES = 256;

    record Entry(HostEffects.Marker inputs, long lastHit, long[] depths, byte[] state, long bytes) {
    }

    private final TreeMap<Long, Entry> entries = new TreeMap<>();
    private final long interval;
    private final long budget;
    private long lastAttempt;
    private long retained;
    private long peak;
    private long captures;
    private long evictions;
    private long restores;
    private long skipped;
    private long fallbacks;

    ReplayCheckpoints(long interval, long budget) {
        if (interval < 1 || budget < 0) {
            throw new IllegalArgumentException("Expected a positive statement interval and a nonnegative byte budget");
        }
        this.interval = interval;
        this.budget = budget;
    }

    boolean offer(Timeline timeline, HostEffects effects, long lastHit, Supplier<byte[]> capture) {
        long position = timeline.position();
        if (budget == 0 || position - lastAttempt < interval) {
            return false;
        }
        lastAttempt = position;
        long[] depths = timeline.depthIndex();
        long overhead = ENTRY_BYTES + (long) depths.length * Long.BYTES;
        if (overhead > budget) {
            return false;
        }
        HostEffects.Marker marker = effects.mark(position);
        overhead += marker.retainedBytes();
        if (overhead > budget) {
            return false;
        }
        byte[] state = Objects.requireNonNull(capture.get(), "Missing checkpoint state");
        effects.verifyPosition(marker);
        long bytes = overhead + state.length;
        if (bytes > budget) {
            return false;
        }
        while (retained > budget - bytes) {
            retained -= entries.pollFirstEntry().getValue().bytes;
            evictions++;
        }
        entries.put(position, new Entry(marker, lastHit, depths.clone(), state.clone(), bytes));
        captures++;
        retained += bytes;
        peak = Math.max(peak, retained);
        return true;
    }

    Entry before(long target) {
        // An entry at N contains the effects of statement N. Stops are BEFORE statements.
        Map.Entry<Long, Entry> earlier = entries.lowerEntry(target);
        if (earlier == null) {
            fallbacks++;
            return null;
        }
        Entry entry = earlier.getValue();
        restores++;
        skipped += entry.inputs.statement();
        return entry;
    }

    ReplayExecution.CheckpointStats stats() {
        return new ReplayExecution.CheckpointStats(captures, evictions, restores, fallbacks, skipped, peak);
    }
}
