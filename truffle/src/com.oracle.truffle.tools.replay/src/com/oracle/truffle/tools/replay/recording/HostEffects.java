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
import java.util.Objects;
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

    private final Writer writer;
    private Cursor cursor;
    private LongSupplier position;
    private long frontier;

    @FunctionalInterface
    public interface HostCall<T> {
        T invoke() throws IOException;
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
        if (replaying()) {
            cursor.expectScalar(CHECKPOINT, id);
            if (cursor.hasNext() || writer == null) {
                return cursor.next(RESULT);
            }
            checkFrontier();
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
        writer.requireCapacity(1, 0);
        try {
            long value = onResume.getAsLong();
            writer.append(RESULT, value);
            return value;
        } catch (RuntimeException | Error e) {
            writer.abort();
            throw e;
        }
    }

    /**
     * Restart a deterministic guest from entry. Consume the recorded prefix, then resume live
     * recording at its end. Use {@link #replay} for strict playback that forbids new effects.
     */
    public void rewind() {
        rewind(() -> 0L);
    }

    /**
     * Sample the last attempted statement before restarting. Keep the furthest stop across
     * successive backward seeks, even if the guest has already consumed all recorded effects.
     */
    public void rewind(LongSupplier statementPosition) {
        if (writer == null) {
            throw new IllegalStateException("Rewind requires an active recording");
        }
        position = Objects.requireNonNull(statementPosition);
        // During restore the saved input history can extend beyond every stop seen so far.
        // The terminal marker guards the transition to live input until we reach it.
        if (!writer.endsWith(CHECKPOINT)) {
            frontier = Math.max(frontier, position.getAsLong());
        }
        cursor = writer.prefix();
    }

    /** Check after normal guest completion, while the final statement position is available. */
    public void verifyComplete() {
        if (cursor != null) {
            cursor.verifyComplete();
            checkFrontier();
        }
    }

    private void checkFrontier() {
        if (position != null && position.getAsLong() < frontier) {
            throw new IllegalStateException("Replay diverged before the previous stop at statement " + frontier);
        }
    }

    private boolean replaying() {
        if (cursor != null && writer != null) {
            if (!cursor.hasNext()) {
                checkFrontier();
                cursor = null;
            } else if (frontier > 0 && position.getAsLong() >= frontier) {
                cursor.verifyComplete();
            }
        }
        return cursor != null;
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
        writer.requireCapacity(1, 0);
        try {
            long value = live.getAsLong();
            writer.append(operation, value);
            return value;
        } catch (RuntimeException | Error e) {
            writer.abort();
            throw e;
        }
    }

    public byte[] read(byte[] request, HostCall<byte[]> live) throws IOException {
        if (replaying()) {
            cursor.expectPayload(READ, request);
            checkError();
            return cursor.nextPayload(RESULT);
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
        if (replaying()) {
            cursor.expectPayload(WRITE, request);
            checkError();
            return cursor.next(RESULT);
        }
        if (writer == null) {
            return live.invoke();
        }
        // Ensure the request and the write result both fit before invoking the external sink.
        writer.requireCapacity(2, request.length);
        writer.appendPayload(WRITE, request);
        long result = invoke(live);
        writer.append(RESULT, result);
        return result;
    }

    /** Dequeue the next completed request in delivery order on the guest thread. */
    public Completion completion(HostCall<Completion> live) throws IOException {
        if (replaying()) {
            cursor.next(COMPLETION);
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
                    cursor.expectScalar(INPUT, length);
                    checkError();
                    return cursor.copyInput(RESULT, buffer, offset, length);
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
            private boolean pendingFlush;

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
                    cursor.expectOutput(OUTPUT, channel, buffer, offset, length);
                    checkError();
                    cursor.expectScalar(RESULT, length);
                    return;
                }
                pendingFlush = true;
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
            }

            @Override
            public void flush() throws IOException {
                if (pendingFlush || (writer == null && cursor == null)) {
                    output.flush();
                    pendingFlush = false;
                }
            }
        };
    }

    private <T> T invoke(HostCall<T> live) throws IOException {
        try {
            return Objects.requireNonNull(live.invoke(), "Missing host result");
        } catch (IOException e) {
            writer.appendPayload(ERROR, Objects.toString(e.getMessage(), "").getBytes(StandardCharsets.UTF_8));
            throw e;
        } catch (RuntimeException | Error e) {
            writer.abort();
            throw e;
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
