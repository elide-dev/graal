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

import java.util.Arrays;

import org.junit.Test;

import com.oracle.truffle.tools.replay.recording.Recording;
import com.oracle.truffle.tools.replay.recording.Recording.Cursor;
import com.oracle.truffle.tools.replay.recording.Recording.Identity;
import com.oracle.truffle.tools.replay.recording.Recording.Writer;

public class RecordingTest {
    private static final Identity IDENTITY = new Identity("fixture", "source-v1", "runtime-v1");

    @Test
    public void independentCursorsAcrossChunks() {
        Writer writer = new Writer(IDENTITY, 100_000);
        byte[] input = new byte[]{1, 2, 3};
        writer.appendPayload(127, input);
        input[0] = 42;
        for (int i = 0; i < 4096; i++) {
            writer.append(0, Long.MIN_VALUE + i);
        }
        writer.appendPayload(3, new byte[0]);
        writer.append(1, Long.MAX_VALUE);
        Recording recording = writer.finish();
        assertThrows(IllegalStateException.class, () -> writer.append(0, 0));
        byte[] bytes = recording.toByteArray();
        Recording loaded = Recording.read(bytes, IDENTITY);
        assertArrayEquals(bytes, loaded.toByteArray());
        Arrays.fill(bytes, (byte) 0);
        Cursor first = loaded.cursor();
        Cursor second = loaded.cursor();
        first.nextPayload(127)[0] = 42;
        assertEquals(0, second.position());
        assertArrayEquals(new byte[]{1, 2, 3}, second.nextPayload(127));
        for (int i = 0; i < 4096; i++) {
            assertEquals(Long.MIN_VALUE + i, first.next(0));
        }
        assertArrayEquals(new byte[0], first.nextPayload(3));
        assertEquals(Long.MAX_VALUE, first.next(1));
        first.verifyComplete();
        assertThrows(IllegalStateException.class, () -> first.next(1));
        assertEquals(1, second.position());
    }

    @Test
    public void forkAtChunkBoundaryDoesNotSharePosition() {
        Writer writer = new Writer(IDENTITY, 16_384);
        for (int i = 0; i < 1024; i++) {
            writer.append(0, i);
        }
        writer.appendPayload(1, new byte[]{42});
        Cursor original = writer.finish().cursor();
        for (int i = 0; i < 1024; i++) {
            assertEquals(i, original.next(0));
        }
        Cursor branch = original.fork();
        branch.nextPayload(1)[0] = 12;
        branch.verifyComplete();
        branch.fork().verifyComplete();
        assertEquals(1024, original.position());
        assertArrayEquals(new byte[]{42}, original.nextPayload(1));
        original.verifyComplete();
    }

    @Test
    public void reportDivergenceWithoutAdvancing() {
        Writer writer = new Writer(IDENTITY, 128);
        writer.append(1, 23);
        writer.appendPayload(2, new byte[]{42});
        Cursor cursor = writer.finish().cursor();
        assertEquals(23, cursor.next(1));
        assertThrows(IllegalStateException.class, cursor::verifyComplete);
        IllegalStateException mismatch = assertThrows(IllegalStateException.class, () -> cursor.next(3));
        assertEquals("Replay diverged at event 1, expected scalar 3, recorded payload 2", mismatch.getMessage());
        assertEquals(1, cursor.position());
        assertArrayEquals(new byte[]{42}, cursor.nextPayload(2));
        cursor.verifyComplete();
    }

    @Test
    public void rejectIncompleteOrIncompatibleCaptures() {
        Writer writer = new Writer(IDENTITY, 256);
        writer.append(0, 1);
        writer.appendPayload(1, new byte[20]);
        byte[] bytes = writer.finish().toByteArray();
        for (int length = 0; length < bytes.length; length++) {
            byte[] truncated = Arrays.copyOf(bytes, length);
            assertThrows(IllegalArgumentException.class, () -> Recording.read(truncated, IDENTITY));
        }
        assertThrows(IllegalArgumentException.class, () -> Recording.read(Arrays.copyOf(bytes, bytes.length + 1), IDENTITY));
        assertThrows(IllegalArgumentException.class, () -> Recording.read(bytes, new Identity("fixture", "source-v1", "runtime-v2")));
        bytes[0]++;
        assertThrows(IllegalArgumentException.class, () -> Recording.read(bytes, IDENTITY));
    }

    @Test
    public void budgetFailureCannotPublishPartialLog() {
        byte[] empty = new Writer(IDENTITY, 128).finish().toByteArray();
        Recording.read(empty, IDENTITY).cursor().verifyComplete();
        Writer writer = new Writer(IDENTITY, empty.length + 9);
        writer.append(3, 7);
        assertThrows(IllegalStateException.class, () -> writer.appendPayload(4, new byte[1]));
        assertThrows(IllegalStateException.class, writer::finish);
    }
}
