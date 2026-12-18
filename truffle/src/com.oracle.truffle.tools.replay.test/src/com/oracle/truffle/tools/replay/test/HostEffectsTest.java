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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.HostEffects.Completion;
import com.oracle.truffle.tools.replay.recording.HostEffects.Marker;
import com.oracle.truffle.tools.replay.recording.Recording;
import com.oracle.truffle.tools.replay.recording.Recording.Cursor;
import com.oracle.truffle.tools.replay.recording.Recording.Identity;
import com.oracle.truffle.tools.replay.recording.Recording.Writer;

public class HostEffectsTest {
    private static final Identity IDENTITY = new Identity("test", "fixture", "dev");

    private static <T> T forbidden() {
        throw new AssertionError("Unexpected live host call");
    }

    @Test
    public void replayOutOfOrderCompletionsAndWrites() throws IOException {
        Writer writer = new Writer(IDENTITY, 2048);
        HostEffects effects = HostEffects.record(writer);
        effects.scalar(0, () -> 1234);
        effects.scalar(1, () -> 5678);
        effects.write(new byte[]{1}, () -> 100L);
        effects.write(new byte[]{2}, () -> 101L);
        effects.completion(() -> new Completion(101, new byte[]{42}, null));
        effects.completion(() -> new Completion(100, null, "timed out"));
        effects.read(new byte[]{3}, () -> new byte[]{4});
        assertThrows(IOException.class, () -> effects.write(new byte[]{5}, () -> {
            throw new IOException("full");
        }));

        Cursor cursor = Recording.read(writer.finish().toByteArray(), IDENTITY).cursor();
        HostEffects replay = HostEffects.replay(cursor);
        assertEquals(1234, replay.scalar(0, HostEffectsTest::forbidden));
        assertEquals(5678, replay.scalar(1, HostEffectsTest::forbidden));
        assertEquals(100, replay.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertEquals(101, replay.write(new byte[]{2}, HostEffectsTest::forbidden));
        Completion first = replay.completion(HostEffectsTest::forbidden);
        assertEquals(101, first.requestId());
        assertArrayEquals(new byte[]{42}, first.result());
        Completion second = replay.completion(HostEffectsTest::forbidden);
        assertEquals(100, second.requestId());
        assertEquals("timed out", second.error());
        assertArrayEquals(new byte[]{4}, replay.read(new byte[]{3}, HostEffectsTest::forbidden));
        IOException failure = assertThrows(IOException.class, () -> replay.write(new byte[]{5}, HostEffectsTest::forbidden));
        assertEquals("full", failure.getMessage());
        cursor.verifyComplete();
        assertThrows(IllegalStateException.class, () -> replay.scalar(0, HostEffectsTest::forbidden));
    }

    @Test
    public void restoreOutstandingRequestsAcrossMultipleBackwardSeeks() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects effects = HostEffects.record(writer);
        AtomicLong statement = new AtomicLong();
        effects.rewind(statement::get);
        effects.scalar(0, () -> 17);
        Marker initial = effects.mark(statement.incrementAndGet());
        effects.submit(new byte[]{1}, () -> 100L);
        effects.submit(new byte[]{2}, () -> 101L);
        Marker both = effects.mark(statement.incrementAndGet());
        assertEquals(5, both.position());
        assertTrue(both.retainedBytes() >= initial.retainedBytes() + 2 * Long.BYTES);
        effects.completion(() -> new Completion(101, new byte[]{42}, null));
        Marker one = effects.mark(statement.incrementAndGet());
        effects.completion(() -> new Completion(100, null, "timeout"));
        statement.set(10);
        assertThrows(IllegalStateException.class, () -> effects.restore(one));

        for (Marker marker : new Marker[]{one, both, one, both}) {
            effects.rewind(statement::get);
            statement.set(0);
            assertEquals(17, effects.scalar(0, HostEffectsTest::forbidden));
            assertThrows(IllegalStateException.class, () -> effects.verifyPosition(marker));
            effects.restore(marker);
            statement.set(marker.statement());
            effects.verifyPosition(marker);
            assertThrows(IllegalStateException.class, () -> effects.restore(initial));
            if (marker == both) {
                assertArrayEquals(new byte[]{42}, effects.completion(HostEffectsTest::forbidden).result());
                statement.set(one.statement());
                effects.verifyPosition(one);
            }
        }
        assertEquals("timeout", effects.completion(HostEffectsTest::forbidden).error());
        assertThrows(IllegalStateException.class, () -> effects.scalar(1, HostEffectsTest::forbidden));
        statement.set(10);
        assertEquals(22, effects.scalar(1, () -> 22));
        effects.verifyComplete();
        HostEffects strict = HostEffects.replay(writer.finish().cursor());
        assertThrows(IllegalArgumentException.class, () -> strict.restore(both));
    }

    @Test
    public void strictRewindsNeverGoLiveAndPreserveHistory() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects capture = HostEffects.record(writer);
        capture.scalar(0, () -> 17);
        capture.submit(new byte[]{1}, () -> 100L);
        capture.completion(() -> new Completion(100, new byte[]{9}, null));
        capture.write(new byte[]{3}, () -> 4L);
        Recording history = writer.finish();
        byte[] bytes = history.toByteArray();
        Cursor source = history.cursor();
        HostEffects strict = HostEffects.replay(source);
        AtomicLong statement = new AtomicLong();
        strict.rewind(statement::get);
        strict.scalar(0, HostEffectsTest::forbidden);
        strict.submit(new byte[]{1}, HostEffectsTest::forbidden);
        Marker paused = strict.mark(statement.incrementAndGet());
        for (int i = 0; i < 2; i++) {
            strict.rewind(statement::get);
            statement.set(0);
            assertEquals(17, strict.scalar(0, HostEffectsTest::forbidden));
            strict.restore(paused);
            statement.set(1);
            strict.verifyPosition(paused);
            assertThrows(IllegalStateException.class, strict::verifyComplete);
            assertEquals(100, strict.completion(HostEffectsTest::forbidden).requestId());
            statement.set(2);
            assertEquals(4, strict.write(new byte[]{3}, HostEffectsTest::forbidden));
            strict.verifyComplete();
            assertThrows(IllegalStateException.class, () -> strict.scalar(0, HostEffectsTest::forbidden));
            assertEquals(8, strict.position());
        }
        assertEquals(0, source.position());
        assertArrayEquals(bytes, history.toByteArray());
    }

    @Test
    public void trackedCompletionsRequireOneOutstandingSubmission() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects effects = HostEffects.record(writer);
        effects.submit(new byte[]{1}, () -> 91L);
        assertThrows(IllegalStateException.class, effects::verifyComplete);
        assertThrows(IllegalStateException.class, () -> effects.completion(() -> new Completion(92, new byte[0], null)));
        assertThrows(IllegalStateException.class, writer::finish);

        Writer duplicate = new Writer(IDENTITY, 1024);
        HostEffects invalid = HostEffects.record(duplicate);
        invalid.submit(new byte[]{2}, () -> 91L);
        assertThrows(IllegalStateException.class, () -> invalid.submit(new byte[]{3}, () -> 91L));
        assertThrows(IllegalStateException.class, duplicate::finish);

        Writer missing = new Writer(IDENTITY, 1024);
        HostEffects.record(missing).submit(new byte[]{3}, () -> 11L);
        HostEffects strict = HostEffects.replay(missing.finish().cursor());
        strict.submit(new byte[]{3}, HostEffectsTest::forbidden);
        assertThrows(IllegalStateException.class, strict::verifyComplete);
    }

    @Test
    public void malformedDeliveryDoesNotConsumeOutstandingRequest() throws IOException {
        Writer writer = new Writer(IDENTITY, 256);
        HostEffects.record(writer).submit(new byte[]{1}, () -> 100L);
        // A legacy host can produce a delivery for an unrelated request.
        HostEffects.record(writer).completion(() -> new Completion(101, new byte[]{7}, null));
        HostEffects strict = HostEffects.replay(writer.finish().cursor());
        strict.submit(new byte[]{1}, HostEffectsTest::forbidden);
        Marker awaiting = strict.mark(2);
        strict.rewind();
        strict.restore(awaiting);
        assertThrows(IllegalStateException.class, () -> strict.completion(HostEffectsTest::forbidden));
        strict.verifyPosition(awaiting);
        assertThrows(IllegalStateException.class, strict::verifyComplete);
    }

    @Test
    public void malformedCompoundEventsLeaveTheRequestUnread() {
        Writer writer = new Writer(IDENTITY, 256);
        writer.appendPayload(65, new byte[]{1}); // WRITE without a result
        HostEffects replay = HostEffects.replay(writer.finish().cursor());
        assertThrows(IllegalStateException.class, () -> replay.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertEquals(0, replay.position());
        assertThrows(IllegalStateException.class, replay::verifyComplete);

        Writer invalid = new Writer(IDENTITY, 256);
        invalid.append(70, 1); // INPUT requests a single byte
        invalid.appendPayload(67, new byte[]{1, 2});
        HostEffects input = HostEffects.replay(invalid.finish().cursor());
        assertThrows(IllegalStateException.class, () -> input.inputStream(InputStream.nullInputStream()).read());
        assertEquals(0, input.position());
        assertThrows(IllegalStateException.class, input::verifyComplete);
    }

    @Test
    public void liveCallbacksCannotReenterTheRecorder() {
        Writer writer = new Writer(IDENTITY, 256);
        HostEffects effects = HostEffects.record(writer);
        assertThrows(IllegalStateException.class, () -> effects.write(new byte[]{1}, () -> effects.scalar(0, HostEffectsTest::forbidden)));
        assertThrows(IllegalStateException.class, effects::verifyComplete);
        assertThrows(IllegalStateException.class, writer::finish);
    }

    @Test
    public void flushErrorsReplayWithoutTouchingTheSink() throws IOException {
        Writer writer = new Writer(IDENTITY, 512);
        HostEffects effects = HostEffects.record(writer);
        AtomicLong flushes = new AtomicLong();
        ByteArrayOutputStream sink = new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                if (flushes.getAndIncrement() == 0) {
                    throw new IOException("sink failed");
                }
            }
        };
        OutputStream output = effects.outputStream((byte) 1, sink);
        output.write(41);
        assertThrows(IOException.class, output::flush);
        output.flush();
        output.write(42);
        effects.rewind();
        output.write(41);
        assertEquals("sink failed", assertThrows(IOException.class, output::flush).getMessage());
        output.flush();
        output.write(42);
        output.flush();
        effects.verifyComplete();
        assertEquals(2, flushes.get());
        assertArrayEquals(new byte[]{41, 42}, sink.toByteArray());
    }

    @Test
    public void mismatchedRequestDoesNotConsumeInput() throws IOException {
        Writer writer = new Writer(IDENTITY, 256);
        HostEffects.record(writer).write(new byte[]{1}, () -> 2L);
        Cursor cursor = writer.finish().cursor();
        HostEffects effects = HostEffects.replay(cursor);
        assertThrows(IllegalStateException.class, () -> effects.read(new byte[]{1}, HostEffectsTest::forbidden));
        assertThrows(IllegalStateException.class, () -> effects.write(new byte[]{2}, HostEffectsTest::forbidden));
        assertEquals(0, cursor.position());
        assertEquals(2, effects.write(new byte[]{1}, HostEffectsTest::forbidden));
        cursor.verifyComplete();
    }

    @Test
    public void readBeforeExceptionAtSameStatement() {
        HostEffects effects = HostEffects.record(new Writer(IDENTITY, 1024));
        AtomicLong statement = new AtomicLong();
        effects.rewind(statement::get);
        statement.set(2);
        effects.scalar(0, () -> 17);
        effects.rewind(statement::get);
        assertEquals(17, effects.scalar(0, HostEffectsTest::forbidden));
        effects.verifyComplete();
        effects.rewind(statement::get);
        statement.incrementAndGet();
        assertThrows(IllegalStateException.class, () -> effects.scalar(0, HostEffectsTest::forbidden));
    }

    @Test
    public void rewoundWritesRequireTheOriginalStop() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects effects = HostEffects.record(writer);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        OutputStream out = effects.outputStream((byte) 1, sink);
        AtomicLong position = new AtomicLong();
        effects.rewind(position::get);
        out.write(12);
        position.set(8);
        effects.rewind(position::get);
        position.set(1);
        out.write(12);
        assertThrows(IllegalStateException.class, () -> out.write(12));
        assertThrows(IllegalStateException.class, effects::verifyComplete);
        position.set(3);
        effects.rewind(position::get);
        position.set(1);
        out.write(12);
        position.set(7);
        assertThrows(IllegalStateException.class, () -> out.write(13));
        position.set(8);
        out.write(13);
        effects.verifyComplete();
        assertArrayEquals(new byte[]{12, 13}, sink.toByteArray());
    }

    @Test
    public void streamDivergenceEscapesPrintStream() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects effects = HostEffects.record(writer);
        effects.outputStream((byte) 1, OutputStream.nullOutputStream()).write(new byte[]{0, 5, 6}, 1, 2);
        Cursor cursor = writer.finish().cursor();
        HostEffects replay = HostEffects.replay(cursor);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (PrintStream output = new PrintStream(replay.outputStream((byte) 1, sink))) {
            assertThrows(IllegalStateException.class, () -> output.write(5));
            assertThrows(IllegalStateException.class, () -> replay.outputStream((byte) 2, sink).write(new byte[]{5, 6}));
            assertEquals(0, cursor.position());
            output.write(new byte[]{5, 6});
            assertThrows(IllegalStateException.class, () -> output.write(7));
            replay.verifyComplete();
        }
        assertEquals(0, sink.size());
    }

    @Test
    public void inputShapeAndEofAreDeterministic() throws IOException {
        Writer writer = new Writer(IDENTITY, 1024);
        HostEffects effects = HostEffects.record(writer);
        InputStream input = effects.inputStream(new ByteArrayInputStream(new byte[]{-1, 2, 3}));
        assertEquals(255, input.read());
        assertEquals(2, input.read(new byte[8], 2, 4));
        assertEquals(-1, input.read());
        Cursor cursor = writer.finish().cursor();
        InputStream replay = HostEffects.replay(cursor).inputStream(InputStream.nullInputStream());
        byte[] buffer = new byte[4];
        assertThrows(IllegalStateException.class, () -> replay.read(buffer));
        assertEquals(0, cursor.position());
        assertEquals(255, replay.read());
        assertEquals(2, replay.read(buffer));
        assertArrayEquals(new byte[]{2, 3, 0, 0}, buffer);
        assertEquals(-1, replay.read());
        cursor.verifyComplete();
    }

    @Test
    public void partialFailuresCannotPublish() {
        int headerSize = new Writer(IDENTITY, 128).finish().toByteArray().length;
        Writer tooSmall = new Writer(IDENTITY, headerSize + 10);
        HostEffects effects = HostEffects.record(tooSmall);
        assertThrows(IllegalStateException.class, () -> effects.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertThrows(IllegalStateException.class, tooSmall::finish);

        Writer writer = new Writer(IDENTITY, 256);
        HostEffects failing = HostEffects.record(writer);
        assertThrows(UnsupportedOperationException.class, () -> failing.read(new byte[]{1}, () -> {
            throw new UnsupportedOperationException();
        }));
        assertThrows(IllegalStateException.class, writer::finish);
        assertThrows(IllegalStateException.class, failing::rewind);
    }

    @Test
    public void rewindMultipleTimesBeforeResumingLive() throws IOException {
        Writer writer = new Writer(IDENTITY, 256);
        HostEffects effects = HostEffects.record(writer);
        effects.scalar(0, () -> 10);
        effects.write(new byte[]{1}, () -> 1L);
        effects.rewind();
        assertEquals(10, effects.scalar(0, HostEffectsTest::forbidden));
        effects.rewind();
        assertEquals(10, effects.scalar(0, HostEffectsTest::forbidden));
        assertEquals(1, effects.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertEquals(11, effects.scalar(0, () -> 11));
        effects.rewind();
        assertEquals(10, effects.scalar(0, HostEffectsTest::forbidden));
        assertEquals(1, effects.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertEquals(11, effects.scalar(0, HostEffectsTest::forbidden));
        Cursor cursor = writer.finish().cursor();
        HostEffects replay = HostEffects.replay(cursor);
        assertEquals(10, replay.scalar(0, HostEffectsTest::forbidden));
        assertEquals(1, replay.write(new byte[]{1}, HostEffectsTest::forbidden));
        assertEquals(11, replay.scalar(0, HostEffectsTest::forbidden));
        cursor.verifyComplete();
    }
}
