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

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.oracle.truffle.api.memory.ByteArraySupport;

/**
 * Immutable input log for same-build developer sessions. Each event is a seven-bit kind and
 * one payload flag, followed by a little-endian scalar or a payload index and length. Variable
 * data follows the event table in order. Statement ordinals are independent of input positions.
 */
public final class Recording {
    private static final ByteArraySupport BYTES = ByteArraySupport.littleEndian();
    private static final int FORMAT = 0x014C5052; // RPL, version 1
    private static final int EVENTS_PER_CHUNK = 1024;
    private static final int EVENT_BYTES = 1 + Long.BYTES;
    private static final int PAYLOAD = 0x80;

    private final byte[] header;
    private final List<byte[]> chunks;
    private final List<byte[]> payloads;
    private final int count;
    private final int size;

    private Recording(Writer writer) {
        header = writer.header;
        chunks = writer.chunks;
        payloads = writer.payloads;
        count = writer.count;
        size = writer.size;
    }

    /** Callers supply stable program, source revision and runtime build identifiers. */
    public record Identity(String program, String source, String runtime) {
        public Identity {
            var encoder = StandardCharsets.UTF_8.newEncoder();
            if (!encoder.canEncode(program) || !encoder.canEncode(source) || !encoder.canEncode(runtime)) {
                throw new IllegalArgumentException("Invalid recording identity");
            }
        }

        private byte[] header() {
            byte[] programBytes = program.getBytes(StandardCharsets.UTF_8);
            byte[] sourceBytes = source.getBytes(StandardCharsets.UTF_8);
            byte[] runtimeBytes = runtime.getBytes(StandardCharsets.UTF_8);
            ByteBuffer buffer = ByteBuffer.allocate(4 * Integer.BYTES + programBytes.length + sourceBytes.length + runtimeBytes.length).order(ByteOrder.LITTLE_ENDIAN);
            buffer.putInt(FORMAT);
            buffer.putInt(programBytes.length).put(programBytes);
            buffer.putInt(sourceBytes.length).put(sourceBytes);
            buffer.putInt(runtimeBytes.length).put(runtimeBytes);
            return buffer.array();
        }
    }

    private static void checkKind(int kind) {
        if (kind < 0 || kind >= PAYLOAD) {
            throw new IllegalArgumentException("Event kind must be in [0, 127]");
        }
    }

    /** A single guest thread owns the writer. The byte budget includes the serialized header. */
    public static final class Writer {
        private final byte[] header;
        private final int maxBytes;
        private final List<byte[]> chunks = new ArrayList<>();
        private final List<byte[]> payloads = new ArrayList<>();
        private int size;
        private int count;
        private boolean closed;
        private boolean failed;

        public Writer(Identity identity, int maxBytes) {
            header = identity.header();
            this.maxBytes = maxBytes;
            size = header.length + Integer.BYTES;
            if (size > maxBytes) {
                throw new IllegalArgumentException("Recording header exceeds byte budget");
            }
        }

        public void append(int kind, long value) {
            checkKind(kind);
            appendEvent(kind, value, 0);
        }

        public void appendPayload(int kind, byte[] payload) {
            requireCapacity(1, payload.length);
            appendOwnedPayload(kind, payload.clone());
        }

        // Only for fresh arrays owned exclusively by the recorder.
        void appendOwnedPayload(int kind, byte[] payload) {
            checkKind(kind);
            long reference = ((long) payload.length << Integer.SIZE) | payloads.size();
            appendEvent(kind | PAYLOAD, reference, payload.length);
            payloads.add(payload);
        }

        void requireCapacity(int eventCount, int payloadLength) {
            checkOpen();
            if (payloadLength < 0 || maxBytes - size - eventCount * EVENT_BYTES < payloadLength) {
                abort();
                throw new IllegalStateException("Recording budget exhausted at event " + count);
            }
        }

        void abort() {
            closed = true;
            failed = true;
        }

        int position() {
            return count;
        }

        void verifyComplete() {
            if (failed) {
                throw new IllegalStateException("Recording failed at event " + count);
            }
        }

        private void appendEvent(int tag, long value, int payloadLength) {
            requireCapacity(1, payloadLength);
            int index = count % EVENTS_PER_CHUNK;
            if (index == 0) {
                chunks.add(new byte[Math.min(EVENTS_PER_CHUNK, (maxBytes - size) / EVENT_BYTES) * EVENT_BYTES]);
            }
            byte[] chunk = chunks.get(count / EVENTS_PER_CHUNK);
            int offset = index * EVENT_BYTES;
            chunk[offset] = (byte) tag;
            BYTES.putLong(chunk, offset + 1, value);
            count++;
            size += EVENT_BYTES + payloadLength;
        }

        private void checkOpen() {
            if (closed) {
                throw new IllegalStateException("Recording writer is closed");
            }
        }

        // Existing events are append-only. This guest-thread-only view pins the current count.
        Cursor prefix() {
            checkOpen();
            return new Recording(this).cursor();
        }

        void writeTo(DataOutputStream output) throws IOException {
            checkOpen();
            output.write(header);
            output.writeInt(Integer.reverseBytes(count));
            int remaining = count * EVENT_BYTES;
            for (byte[] chunk : chunks) {
                int length = Math.min(remaining, chunk.length);
                output.write(chunk, 0, length);
                remaining -= length;
            }
            for (byte[] payload : payloads) {
                output.write(payload);
            }
        }

        boolean endsWith(int kind) {
            if (count == 0) {
                return false;
            }
            int index = count - 1;
            return Byte.toUnsignedInt(chunks.get(index / EVENTS_PER_CHUNK)[index % EVENTS_PER_CHUNK * EVENT_BYTES]) == kind;
        }

        /** Transfer ownership of the chunks. A failed recording cannot be published. */
        public Recording finish() {
            checkOpen();
            closed = true;
            return new Recording(this);
        }
    }

    public byte[] toByteArray() {
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(header).putInt(count);
        int remaining = count * EVENT_BYTES;
        for (byte[] chunk : chunks) {
            int length = Math.min(remaining, chunk.length);
            buffer.put(chunk, 0, length);
            remaining -= length;
        }
        for (byte[] payload : payloads) {
            buffer.put(payload);
        }
        return buffer.array();
    }

    public static Recording read(byte[] bytes, Identity expected) {
        try {
            return read(new DataInputStream(new ByteArrayInputStream(bytes)), bytes.length, expected, bytes.length).finish();
        } catch (IOException e) {
            throw new IllegalArgumentException("Incomplete recording", e);
        }
    }

    // Read chunks directly into the resumed writer. Only the last chunk may have unused space.
    static Writer read(DataInputStream input, int size, Identity expected, int maxBytes) throws IOException {
        Writer writer = new Writer(expected, maxBytes);
        if (size < writer.size || !Arrays.equals(writer.header, input.readNBytes(writer.header.length))) {
            throw new IllegalArgumentException("Incompatible recording version or identity");
        }
        int count = Integer.reverseBytes(input.readInt());
        int remaining = size - writer.size;
        if (count < 0 || count > remaining / EVENT_BYTES) {
            throw new IllegalArgumentException("Invalid recording event count");
        }
        for (int first = 0; first < count; first += EVENTS_PER_CHUNK) {
            int length = Math.min(count - first, EVENTS_PER_CHUNK) * EVENT_BYTES;
            int capacity = Math.min(EVENTS_PER_CHUNK, (maxBytes - writer.size) / EVENT_BYTES) * EVENT_BYTES;
            byte[] chunk = new byte[capacity];
            input.readFully(chunk, 0, length);
            writer.chunks.add(chunk);
            writer.size += length;
        }
        writer.count = count;
        remaining -= count * EVENT_BYTES;
        for (int i = 0; i < count; i++) {
            byte[] chunk = writer.chunks.get(i / EVENTS_PER_CHUNK);
            int offset = i % EVENTS_PER_CHUNK * EVENT_BYTES;
            if ((chunk[offset] & PAYLOAD) != 0) {
                long value = BYTES.getLong(chunk, offset + 1);
                int length = (int) (value >>> Integer.SIZE);
                if ((int) value != writer.payloads.size() || length < 0 || length > remaining) {
                    throw new IllegalArgumentException("Invalid recording payload at event " + i);
                }
                byte[] payload = new byte[length];
                input.readFully(payload);
                writer.payloads.add(payload);
                writer.size += length;
                remaining -= length;
            }
        }
        if (remaining != 0) {
            throw new IllegalArgumentException("Trailing recording data");
        }
        return writer;
    }

    public Cursor cursor() {
        return new Cursor(0);
    }

    /** Each replay attempt owns an independent cursor. Mismatches leave its position intact. */
    public final class Cursor {
        private int position;

        private Cursor(int position) {
            this.position = position;
        }

        /**
         * Start an independent cursor at the same next event without copying history.
         *
         * @since 25.7
         */
        public Cursor fork() {
            return new Cursor(position);
        }

        void moveTo(int next) {
            if (next < 0 || next > count) {
                throw new IllegalArgumentException("Invalid replay position " + next);
            }
            position = next;
        }

        /** Zero-based ordinal of the next unread input. */
        public int position() {
            return position;
        }

        boolean hasNext() {
            return position < count;
        }

        boolean hasPayload(int kind) {
            return hasNext() && tag() == (kind | PAYLOAD);
        }

        boolean hasScalar(int kind) {
            return hasNext() && tag() == kind;
        }

        void expectPayload(int kind, byte[] expected) {
            if (!Arrays.equals(consumePayload(kind), expected)) {
                throw argumentMismatch();
            }
        }

        void expectScalar(int kind, long expected) {
            if (consume(kind) != expected) {
                throw argumentMismatch();
            }
        }

        void expectOutput(int kind, byte channel, byte[] buffer, int offset, int length) {
            byte[] data = consumePayload(kind);
            if (data.length == 0 || data[0] != channel || !Arrays.equals(data, 1, data.length, buffer, offset, offset + length)) {
                throw argumentMismatch();
            }
        }

        int copyInput(int kind, byte[] buffer, int offset, int length) {
            byte[] data = consumePayload(kind);
            if (data.length > length) {
                throw argumentMismatch();
            }
            System.arraycopy(data, 0, buffer, offset, data.length);
            return data.length == 0 ? -1 : data.length;
        }

        private IllegalStateException argumentMismatch() {
            position--;
            return new IllegalStateException("Replay arguments diverged at event " + position);
        }

        private int tag() {
            return Byte.toUnsignedInt(chunks.get(position / EVENTS_PER_CHUNK)[position % EVENTS_PER_CHUNK * EVENT_BYTES]);
        }

        public long next(int kind) {
            checkKind(kind);
            return consume(kind);
        }

        public byte[] nextPayload(int kind) {
            checkKind(kind);
            return consumePayload(kind).clone();
        }

        private byte[] consumePayload(int kind) {
            return payloads.get((int) consume(kind | PAYLOAD));
        }

        private long consume(int expected) {
            if (position == count) {
                throw mismatch(expected, -1);
            }
            int observed = tag();
            if (expected != observed) {
                throw mismatch(expected, observed);
            }
            byte[] chunk = chunks.get(position / EVENTS_PER_CHUNK);
            int offset = position % EVENTS_PER_CHUNK * EVENT_BYTES;
            position++;
            return BYTES.getLong(chunk, offset + 1);
        }

        public void verifyComplete() {
            if (position != count) {
                throw mismatch(-1, tag());
            }
        }

        private IllegalStateException mismatch(int expected, int observed) {
            return new IllegalStateException("Replay diverged at event " + position + ", expected " + describe(expected) + ", recorded " + describe(observed));
        }

        private static String describe(int tag) {
            if (tag == -1) {
                return "end of recording";
            }
            return ((tag & PAYLOAD) == 0 ? "scalar " : "payload ") + (tag & (PAYLOAD - 1));
        }
    }
}
