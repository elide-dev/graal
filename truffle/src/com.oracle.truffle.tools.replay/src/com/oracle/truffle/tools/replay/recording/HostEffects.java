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

package com.oracle.truffle.tools.replay.recording;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

import com.oracle.truffle.tools.replay.recording.Recording.Cursor;
import com.oracle.truffle.tools.replay.recording.Recording.Writer;

/**
 * Explicit host boundary for one guest thread. Embedder adapters must route all supported effects
 * here, including completion delivery. Encode the operation and all arguments in each request,
 * including bytes sent to external sinks. Direct host calls and guest intrinsics bypass this API.
 * Live callbacks must be leaf operations. Only IOExceptions are captured, by message.
 */
public final class HostEffects {
    private static final int READ = 64;
    private static final int WRITE = 65;
    private static final int COMPLETION = 66;
    private static final int RESULT = 67;
    private static final int ERROR = 68;
    private static final int COMPLETION_ERROR = 69;
    private static final int INPUT = 70;
    private static final int OUTPUT = 71;
    private static final int CHECKPOINT = 72;
    private static final int SUBMIT = 73;
    private static final int FLUSH = 74;
    private static final LongSupplier NO_STATEMENT = () -> 0L;

    private final Writer writer;
    private final Cursor start;
    private final Object session = new Object();
    private Cursor cursor;
    private Set<Long> pending;
    private LongSupplier statementPosition = NO_STATEMENT;
    private long frontier;
    private long attempt;
    private boolean invoking;

    @FunctionalInterface
    public interface HostCall<T> {
        T invoke() throws IOException;
    }

    /**
     * Session-local, immutable position between host calls. Contains no guest or recording buffers.
     *
     * @since 25.7
     */
    public static final class Marker {
        private final Object session;
        private final long statement;
        private final int position;
        private final long[] requests;

        private Marker(HostEffects effects, long statement) {
            this.session = effects.session;
            this.statement = statement;
            this.position = effects.position();
            if (effects.pending == null) {
                this.requests = null;
            } else {
                this.requests = new long[effects.pending.size()];
                int index = 0;
                for (long request : effects.pending) {
                    requests[index++] = request;
                }
            }
        }

        /** The guest statement ordinal when the marker was captured. */
        public long statement() {
            return statement;
        }

        /** The next unread event. */
        public int position() {
            return position;
        }

        /** Conservative cache charge including the outstanding request IDs. */
        public int retainedBytes() {
            return requests == null ? 48 : 72 + requests.length * Long.BYTES;
        }
    }

    /** Exactly one of result and error is present. */
    public record Completion(long requestId, byte[] result, String error) {
        public Completion {
            if ((result == null) == (error == null)) {
                throw new IllegalArgumentException("Expected a completion result or an error");
            }
        }
    }

    private HostEffects(Writer writer, Cursor cursor) {
        this.writer = writer;
        this.start = writer == null && cursor != null ? cursor.fork() : null;
        this.cursor = cursor;
    }

    public static HostEffects live() {
        return new HostEffects(null, null);
    }

    public static HostEffects record(Writer writer) {
        return new HostEffects(Objects.requireNonNull(writer), null);
    }

    public static HostEffects replay(Cursor cursor) {
        return new HostEffects(null, Objects.requireNonNull(cursor));
    }

    /**
     * Reconstruct a cooperative checkpoint by running the same deterministic guest from entry.
     * Validate the entire file before creating the guest. The last checkpoint must match before
     * any new host effects are allowed. Each restore owns an independent recording.
     */
    public static HostEffects restore(Path path, Recording.Identity expected, int maxBytes) throws IOException {
        Writer writer = CheckpointStore.load(path, maxBytes, (input, size) -> Recording.read(input, size, expected, maxBytes));
        if (!writer.endsWith(CHECKPOINT)) {
            throw new IllegalArgumentException("Recording does not end at a checkpoint");
        }
        return new HostEffects(writer, writer.prefix());
    }

    /**
     * Save the current input prefix, then request new input. Use a stable marker ID at each
     * cooperative boundary. Restoring the prefix repeats neither earlier saves nor earlier
     * callbacks. The embedder owns any effects after the boundary, including retries.
     */
    public long checkpoint(long id, Path path, LongSupplier onResume) throws IOException {
        verifyNoPending();
        if (replaying()) {
            int first = cursor.position();
            try {
                cursor.expectScalar(CHECKPOINT, id);
                if (cursor.hasNext() || writer == null) {
                    return cursor.next(RESULT);
                }
                checkFrontier();
            } catch (IllegalStateException e) {
                throw rollback(first, e);
            }
            cursor = null;
        } else {
            if (writer == null) {
                throw new IllegalStateException("Checkpoint requires an active recording");
            }
            writer.requireCapacity(2, 0);
            writer.append(CHECKPOINT, id);
            try {
                CheckpointStore.save(path, writer::writeTo);
            } catch (IOException | RuntimeException | Error e) {
                writer.abort();
                throw e;
            }
        }
        return recordScalar(RESULT, onResume);
    }

    /**
     * Restart a deterministic guest from entry. Consume the recorded prefix, then resume live
     * recording at its end. Use {@link #replay} for strict playback that forbids new effects.
     */
    public void rewind() {
        rewind(NO_STATEMENT);
    }

    /**
     * Sample the last attempted statement before restarting. Keep the furthest stop across
     * successive backward seeks, even if the guest has already consumed all recorded effects.
     * Immutable playback restarts with a private cursor and never transitions to live recording.
     */
    public void rewind(LongSupplier statementPosition) {
        checkBoundary();
        if (writer == null && start == null) {
            throw new IllegalStateException("Rewind requires a recording");
        }
        this.statementPosition = Objects.requireNonNull(statementPosition);
        // During restore the saved input history can extend beyond every stop seen so far.
        // The terminal marker guards the transition to live input until we reach it.
        if (writer == null || !writer.endsWith(CHECKPOINT)) {
            frontier = Math.max(frontier, statementPosition.getAsLong());
        }
        cursor = writer == null ? start.fork() : writer.prefix();
        pending = null;
        attempt++;
    }

    /**
     * Return the next unread event, or the append position during recording.
     *
     * @since 25.7
     */
    public int position() {
        return cursor != null ? cursor.position() : writer != null ? writer.position() : 0;
    }

    /**
     * Capture the position and outstanding asynchronous requests without copying recording data.
     *
     * @since 25.7
     */
    public Marker mark(long statement) {
        checkBoundary();
        if (statement < 0) {
            throw new IllegalArgumentException("Invalid statement ordinal " + statement);
        }
        if (writer == null && cursor == null) {
            throw new IllegalStateException("A marker requires a recording");
        }
        return new Marker(this, statement);
    }

    /**
     * Restore a matching guest snapshot's host state after rewinding and initializing a new
     * context. Only advance past events already represented by the snapshot. Keep the complete
     * recorded history available for subsequent rewinds.
     *
     * @since 25.7
     */
    public void restore(Marker marker) {
        checkSession(marker);
        if (cursor == null || cursor.position() > marker.position) {
            throw new IllegalStateException("Cannot restore event " + marker.position + " from event " + position());
        }
        cursor.moveTo(marker.position);
        attempt++;
        pending = null;
        if (marker.requests != null) {
            pending = new HashSet<>();
            for (long request : marker.requests) {
                pending.add(request);
            }
        }
    }

    /**
     * Check that the replay reached the expected stop with exactly its recorded input prefix.
     *
     * @since 25.7
     */
    public void verifyPosition(Marker marker) {
        checkSession(marker);
        if (position() != marker.position || (statementPosition != NO_STATEMENT && statementPosition.getAsLong() != marker.statement)) {
            throw new IllegalStateException("Replay diverged at event " + position() + ", expected event " + marker.position + " at statement " + marker.statement);
        }
        if (marker.requests == null ? pending != null : pending == null || pending.size() != marker.requests.length) {
            throw new IllegalStateException("Pending requests diverged at event " + position());
        }
        if (marker.requests != null) {
            for (long request : marker.requests) {
                if (!pending.contains(request)) {
                    throw new IllegalStateException("Missing pending request " + request);
                }
            }
        }
    }

    private void checkSession(Marker marker) {
        checkBoundary();
        if (marker.session != session) {
            throw new IllegalArgumentException("Marker belongs to another host session");
        }
    }

    /** Check on guest return or exception, while the final statement position is available. */
    public void verifyComplete() {
        checkBoundary();
        if (writer != null) {
            writer.verifyComplete();
        }
        if (cursor != null) {
            cursor.verifyComplete();
        }
        checkFrontier();
        verifyNoPending();
    }

    private void verifyNoPending() {
        if (pending != null && !pending.isEmpty()) {
            throw new IllegalStateException("Unfinished asynchronous requests: " + pending.size());
        }
    }

    private void checkFrontier() {
        if (frontier > 0 && statementPosition.getAsLong() < frontier) {
            throw new IllegalStateException("Replay diverged before the previous stop at statement " + frontier);
        }
    }

    private boolean replaying() {
        checkBoundary();
        if (cursor != null && writer != null) {
            if (!cursor.hasNext()) {
                checkFrontier();
                cursor = null;
            } else if (frontier > 0 && statementPosition.getAsLong() > frontier) {
                // An exception stop can follow a host read in the very same statement.
                cursor.verifyComplete();
            }
        }
        return cursor != null;
    }

    private void checkBoundary() {
        if (invoking) {
            throw new IllegalStateException("A live host operation cannot reenter the recording");
        }
    }

    // Compound effects are indivisible. Leave the request unread on mismatches, including a
    // missing or malformed response. A recorded IOException consumes both events normally.
    private IllegalStateException rollback(int first, IllegalStateException failure) {
        cursor.moveTo(first);
        return failure;
    }

    /** Reserve a distinct stable operation ID in [0, 63] per scalar input, such as a clock. */
    public long scalar(int operation, LongSupplier live) {
        if (operation < 0 || operation >= READ) {
            throw new IllegalArgumentException("Scalar operation must be in [0, 63]");
        }
        if (replaying()) {
            return cursor.next(operation);
        }
        if (writer == null) {
            return live.getAsLong();
        }
        return recordScalar(operation, live);
    }

    private long recordScalar(int operation, LongSupplier live) {
        writer.requireCapacity(1, 0);
        invoking = true;
        try {
            long value = live.getAsLong();
            writer.append(operation, value);
            return value;
        } catch (RuntimeException | Error e) {
            writer.abort();
            throw e;
        } finally {
            invoking = false;
        }
    }

    public byte[] read(byte[] request, HostCall<byte[]> live) throws IOException {
        if (replaying()) {
            int first = cursor.position();
            try {
                cursor.expectPayload(READ, request);
                checkError();
                return cursor.nextPayload(RESULT);
            } catch (IllegalStateException e) {
                throw rollback(first, e);
            }
        }
        if (writer == null) {
            return live.invoke();
        }
        writer.requireCapacity(2, request.length);
        writer.appendPayload(READ, request);
        byte[] result = invoke(live);
        writer.appendPayload(RESULT, result);
        return result;
    }

    /** Return the write result, for example a byte count or an asynchronous request ID. */
    public long write(byte[] request, HostCall<Long> live) throws IOException {
        return write(WRITE, request, live);
    }

    /**
     * Record asynchronous submission and its host-assigned request ID. Once used, every
     * {@link #completion} must match one outstanding submission. Drain them before a durable
     * checkpoint or guest completion. Use ordinary {@link #write} for untracked legacy hosts.
     *
     * @since 25.7
     */
    public long submit(byte[] request, HostCall<Long> live) throws IOException {
        long id = write(SUBMIT, request, live);
        if (pending == null) {
            pending = new HashSet<>();
        }
        pending.add(id);
        return id;
    }

    private long write(int kind, byte[] request, HostCall<Long> live) throws IOException {
        if (replaying()) {
            int first = cursor.position();
            try {
                cursor.expectPayload(kind, request);
                checkError();
                long result = cursor.next(RESULT);
                checkRequestId(kind, result);
                return result;
            } catch (IllegalStateException e) {
                throw rollback(first, e);
            }
        }
        if (writer == null) {
            long result = live.invoke();
            checkRequestId(kind, result);
            return result;
        }
        // Ensure the request and the write result both fit before invoking the external sink.
        writer.requireCapacity(2, request.length);
        writer.appendPayload(kind, request);
        long result = invoke(live);
        checkRequestId(kind, result);
        writer.append(RESULT, result);
        return result;
    }

    private void checkRequestId(int kind, long id) {
        if (kind == SUBMIT && pending != null && pending.contains(id)) {
            throw invalidRequest("Duplicate asynchronous request ", id);
        }
    }

    /** Dequeue the next completed request in delivery order on the guest thread. */
    public Completion completion(HostCall<Completion> live) throws IOException {
        if (pending != null && pending.isEmpty()) {
            throw new IllegalStateException("No outstanding asynchronous requests");
        }
        int first = position();
        try {
            Completion result = dequeue(live);
            if (pending != null && !pending.remove(result.requestId())) {
                throw invalidRequest("Unexpected asynchronous completion ", result.requestId());
            }
            return result;
        } catch (IllegalStateException e) {
            if (cursor != null) {
                throw rollback(first, e);
            }
            throw e;
        }
    }

    private IllegalStateException invalidRequest(String message, long id) {
        if (writer != null && cursor == null) {
            writer.abort();
        }
        return new IllegalStateException(message + id);
    }

    private Completion dequeue(HostCall<Completion> live) throws IOException {
        if (replaying()) {
            cursor.expectScalar(COMPLETION, 0);
            checkError();
            long requestId = cursor.next(RESULT);
            if (cursor.hasPayload(COMPLETION_ERROR)) {
                return new Completion(requestId, null, message(COMPLETION_ERROR));
            }
            return new Completion(requestId, cursor.nextPayload(RESULT), null);
        }
        if (writer == null) {
            return live.invoke();
        }
        writer.requireCapacity(3, 0);
        writer.append(COMPLETION, 0);
        Completion completion = invoke(live);
        writer.append(RESULT, completion.requestId());
        if (completion.error() != null) {
            writer.appendPayload(COMPLETION_ERROR, completion.error().getBytes(StandardCharsets.UTF_8));
        } else {
            writer.appendPayload(RESULT, completion.result());
        }
        return completion;
    }

    /** Wrap an embedder-owned input stream. Record blocks in the order the guest requests them. */
    public InputStream inputStream(InputStream input) {
        return new InputStream() {
            private final byte[] single = new byte[1];

            @Override
            public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, buffer.length);
                if (length == 0) {
                    return 0;
                }
                if (replaying()) {
                    int first = cursor.position();
                    try {
                        cursor.expectScalar(INPUT, length);
                        checkError();
                        return cursor.copyInput(RESULT, buffer, offset, length);
                    } catch (IllegalStateException e) {
                        throw rollback(first, e);
                    }
                }
                if (writer == null) {
                    return input.read(buffer, offset, length);
                }
                writer.requireCapacity(2, 0);
                writer.append(INPUT, length);
                int count = invoke(() -> input.read(buffer, offset, length));
                if (count < -1 || count == 0 || count > length) {
                    writer.abort();
                    throw new IllegalStateException("Invalid host input length " + count);
                }
                int size = Math.max(0, count);
                writer.requireCapacity(1, size);
                writer.appendOwnedPayload(RESULT, Arrays.copyOfRange(buffer, offset, offset + size));
                return count;
            }
        };
    }

    /** Use distinct channel IDs for standard output and standard error. */
    public OutputStream outputStream(byte channel, OutputStream output) {
        return new OutputStream() {
            private final byte[] single = new byte[1];
            private long pendingFlush = -1;

            @Override
            public void write(int value) throws IOException {
                single[0] = (byte) value;
                write(single, 0, 1);
            }

            @Override
            public void write(byte[] buffer, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, buffer.length);
                if (length == 0) {
                    return;
                }
                if (replaying()) {
                    int first = cursor.position();
                    try {
                        cursor.expectOutput(OUTPUT, channel, buffer, offset, length);
                        checkError();
                        cursor.expectScalar(RESULT, length);
                    } catch (IllegalStateException e) {
                        throw rollback(first, e);
                    }
                    return;
                }
                if (writer == null) {
                    output.write(buffer, offset, length);
                    return;
                }
                writer.requireCapacity(2, length + 1);
                byte[] request = new byte[length + 1];
                request[0] = channel;
                System.arraycopy(buffer, offset, request, 1, length);
                writer.appendOwnedPayload(OUTPUT, request);
                invoke(() -> {
                    output.write(buffer, offset, length);
                    return Boolean.TRUE;
                });
                writer.append(RESULT, length);
                pendingFlush = attempt;
            }

            @Override
            public void flush() throws IOException {
                checkBoundary();
                if (cursor != null) {
                    // Older recordings do not contain flush events. Ignore redundant flushes,
                    // including cleanup of abandoned contexts, without going to the live sink.
                    if (cursor.hasScalar(FLUSH)) {
                        int first = cursor.position();
                        try {
                            cursor.expectScalar(FLUSH, channel);
                            checkError();
                            cursor.expectScalar(RESULT, 0);
                        } catch (IllegalStateException e) {
                            throw rollback(first, e);
                        }
                    }
                } else if (writer == null) {
                    output.flush();
                } else if (pendingFlush == attempt) {
                    writer.requireCapacity(2, 0);
                    writer.append(FLUSH, channel);
                    invoke(() -> {
                        output.flush();
                        return Boolean.TRUE;
                    });
                    writer.append(RESULT, 0);
                    pendingFlush = -1;
                }
            }
        };
    }

    private <T> T invoke(HostCall<T> live) throws IOException {
        invoking = true;
        try {
            return Objects.requireNonNull(live.invoke(), "Missing host result");
        } catch (IOException e) {
            writer.appendPayload(ERROR, Objects.toString(e.getMessage(), "").getBytes(StandardCharsets.UTF_8));
            throw e;
        } catch (RuntimeException | Error e) {
            writer.abort();
            throw e;
        } finally {
            invoking = false;
        }
    }

    private void checkError() throws IOException {
        if (cursor.hasPayload(ERROR)) {
            throw new IOException(message(ERROR));
        }
    }

    private String message(int kind) {
        return new String(cursor.nextPayload(kind), StandardCharsets.UTF_8);
    }
}
