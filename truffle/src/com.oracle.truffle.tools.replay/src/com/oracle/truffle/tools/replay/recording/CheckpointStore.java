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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

/**
 * Atomic local storage for trusted developer checkpoints. Codecs own the format version and
 * compatibility checks. The store appends a CRC32C to detect accidental damage. It does not
 * authenticate data. Only use a directory controlled by the embedder.
 */
public final class CheckpointStore {
    private CheckpointStore() {
    }

    @FunctionalInterface
    public interface Encoder {
        /** Write the entire payload without closing the stream. */
        void write(DataOutputStream output) throws IOException;
    }

    @FunctionalInterface
    public interface Decoder<T> {
        /** Construct inert state. The store checks integrity before returning it to the caller. */
        T read(DataInputStream input, int size) throws IOException;
    }

    /**
     * Force a sibling file before atomically replacing the destination. Fail on file systems
     * without atomic moves. This does not guarantee directory durability across power loss.
     *
     * @return bytes written, including the four-byte checksum
     */
    public static long save(Path destination, Encoder encoder) throws IOException {
        Path path = destination.toAbsolutePath();
        Path staging = Files.createTempFile(path.getParent(), ".replay-", ".tmp");
        try {
            long size;
            try (FileChannel file = FileChannel.open(staging, StandardOpenOption.WRITE)) {
                CRC32C checksum = new CRC32C();
                DataOutputStream output = new DataOutputStream(new CheckedOutputStream(new BufferedOutputStream(Channels.newOutputStream(file)), checksum));
                encoder.write(output);
                output.writeInt((int) checksum.getValue());
                output.flush();
                file.force(true);
                size = file.position();
            }
            Files.move(staging, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return size;
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    /** Read one complete payload bounded by maxBytes, excluding the checksum. */
    public static <T> T load(Path path, int maxBytes, Decoder<T> decoder) throws IOException {
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = file.size() - Integer.BYTES;
            if (size < 0 || size > maxBytes) {
                throw new IOException("Invalid checkpoint size " + size);
            }
            CRC32C checksum = new CRC32C();
            DataInputStream input = new DataInputStream(new CheckedInputStream(new BufferedInputStream(Channels.newInputStream(file)), checksum));
            T state = decoder.read(input, (int) size);
            int actual = (int) checksum.getValue();
            if (input.readInt() != actual || input.read() != -1) {
                throw new IOException("Corrupt checkpoint");
            }
            return state;
        }
    }
}
