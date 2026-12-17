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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.oracle.truffle.tools.replay.recording.CheckpointStore;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording.Identity;
import com.oracle.truffle.tools.replay.recording.Recording.Writer;

public class CheckpointTest {
    private static final Identity IDENTITY = new Identity("program", "revision", "build");
    private static final int LIMIT = 512 * 1024;

    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void restoreIndependentBranchesAcrossChunks() throws IOException {
        Path path = folder.newFile().toPath();
        HostEffects effects = HostEffects.record(new Writer(IDENTITY, LIMIT));
        byte[] request = new byte[128 * 1024];
        for (int i = 0; i < 2049; i++) {
            effects.scalar(1, () -> 17);
        }
        effects.write(request, () -> 7L);
        effects.checkpoint(1, path, () -> 31);
        effects.checkpoint(2, path, () -> 32);
        byte[] saved = Files.readAllBytes(path);
        for (int i = 0; i < 2; i++) {
            HostEffects branch = HostEffects.restore(path, IDENTITY, LIMIT);
            assertThrows(IllegalStateException.class, branch::verifyComplete);
            for (int j = 0; j < 2049; j++) {
                assertEquals(17, branch.scalar(1, () -> -1));
            }
            assertEquals(7, branch.write(request, () -> -1L));
            assertEquals(31, branch.checkpoint(1, path, () -> -1));
            assertThrows(IllegalStateException.class, () -> branch.scalar(1, () -> -1));
            assertThrows(IllegalStateException.class, () -> branch.checkpoint(3, path, () -> -1));
            int value = i;
            assertEquals(value, branch.checkpoint(2, path, () -> value));
            assertEquals(41, branch.scalar(1, () -> 41));
            branch.verifyComplete();
            assertArrayEquals(saved, Files.readAllBytes(path));
        }
    }

    @Test
    public void rewindBeforeRestoredMarker() throws IOException {
        Path path = folder.newFile().toPath();
        HostEffects effects = HostEffects.record(new Writer(IDENTITY, LIMIT));
        effects.scalar(1, () -> 17);
        effects.scalar(2, () -> 18);
        effects.checkpoint(3, path, () -> 19);
        HostEffects branch = HostEffects.restore(path, IDENTITY, LIMIT);
        assertEquals(17, branch.scalar(1, () -> -1));
        branch.rewind(() -> 2);
        assertEquals(17, branch.scalar(1, () -> -1));
        assertEquals(18, branch.scalar(2, () -> -1));
        assertEquals(20, branch.checkpoint(3, path, () -> 20));
        branch.verifyComplete();
    }

    @Test
    public void failedReplacementRetainsPreviousCommit() throws IOException {
        Path path = folder.newFile().toPath();
        assertEquals(8, CheckpointStore.save(path, output -> output.writeInt(17)));
        assertThrows(IOException.class, () -> CheckpointStore.save(path, output -> {
            output.write(new byte[100_000]);
            throw new IOException("Injected failure");
        }));
        assertEquals(Integer.valueOf(17), CheckpointStore.load(path, 4, (input, size) -> input.readInt()));
        assertEquals(1, folder.getRoot().list().length);
    }

    @Test
    public void rejectCorruptionIncompatibleBuildOrOverflow() throws IOException {
        Path path = folder.newFile().toPath();
        HostEffects effects = HostEffects.record(new Writer(IDENTITY, LIMIT));
        effects.checkpoint(1, path, () -> 2);
        assertThrows(IOException.class, () -> HostEffects.restore(path, IDENTITY, 2));
        Identity other = new Identity("program", "revision", "other");
        assertThrows(IllegalArgumentException.class, () -> HostEffects.restore(path, other, LIMIT));
        byte[] bytes = Files.readAllBytes(path);
        bytes[bytes.length - 5] ^= 1;
        Files.write(path, bytes);
        assertThrows(IOException.class, () -> HostEffects.restore(path, IDENTITY, LIMIT));
    }
}
