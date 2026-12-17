/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.truffle.checkpoint;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;

import com.oracle.svm.core.auximage.AuxiliaryImageBuilder;
import com.oracle.svm.core.auximage.AuxiliaryImageLoader;
import com.oracle.svm.core.auximage.MaximumAuxiliaryImageSizeExceededException;
import com.oracle.svm.core.os.VirtualMemoryProvider;
import com.oracle.truffle.tools.replay.recording.CheckpointStore;

import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;

/**
 * One cooperative, single-threaded Native Image development session. Only save quiescent
 * application-owned state. Only restore a trusted file produced by the same executable, once per
 * fresh isolate. Keep the path stable and exclusively owned during validation and mapping.
 */
public final class GuestCheckpoint implements AutoCloseable {
    private static final int FORMAT = 0x47435001; // GCP, version 1

    @FunctionalInterface
    public interface Program {
        /** Calling pause with a marker suspends execution and returns the next resume input. */
        long run(Context context, LongUnaryOperator pause);
    }

    private enum State {
        NEW, RUNNING, PAUSED, DONE, FAILED, CLOSED
    }

    private final Engine engine;
    private final Context context;
    private final ContinuationScope scope = new ContinuationScope("guest");
    private final Continuation continuation;
    private State state = State.NEW;
    private long position;
    private long input;
    private long output;

    private GuestCheckpoint(Engine engine, Context context, Program program) {
        this.engine = engine;
        this.context = context;
        this.continuation = new Continuation(scope, () -> output = program.run(context, this::pause));
    }

    /**
     * Configure an isolated engine and initialize the supplied context builder with language-owned
     * facilities. The factory must use that builder unchanged apart from guest configuration.
     * A preinitialized realm lives in the primary image and cannot be part of the saved heap.
     * Synchronous compilation keeps compiler threads out of the reachable object graph.
     */
    public static GuestCheckpoint create(String language, Consumer<Engine.Builder> configure, Function<Context.Builder, Context> factory, Program program) {
        Objects.requireNonNull(program);
        Engine.Builder builder = Engine.newBuilder(language).allowExperimentalOptions(true);
        configure.accept(builder);
        Engine engine = builder.option("engine.ExplicitEngineUsesPreInitializedContext", "false").option("engine.BackgroundCompilation", "false").build();
        try {
            Context context = factory.apply(Context.newBuilder(language).engine(engine).allowExperimentalOptions(true).option("engine.UsePreInitializedContext", "false"));
            if (context.getEngine() != engine) {
                throw new IllegalArgumentException("Checkpoint requires the supplied engine");
            }
            return new GuestCheckpoint(engine, context, program);
        } catch (RuntimeException | Error e) {
            engine.close();
            throw e;
        }
    }

    private long pause(long marker) {
        if (state != State.RUNNING || Continuation.getCurrentContinuation(scope) != continuation) {
            throw new IllegalStateException("Pause outside the guest continuation");
        }
        output = marker;
        if (!Continuation.yield(scope)) {
            throw new IllegalStateException("Guest could not suspend at marker " + marker);
        }
        return input;
    }

    /**
     * Start the program or provide a suspended call with its result. The first input is ignored.
     * Return the marker, or the final result when {@link #isDone()} is true. Re-enter on the
     * current carrier outside the saved stack, including after a cross-process restore.
     */
    public long resume(long value) {
        if (state != State.NEW && state != State.PAUSED) {
            throw new IllegalStateException("Cannot resume " + state);
        }
        state = State.RUNNING;
        input = value;
        try {
            context.enter();
            try {
                continuation.run();
            } finally {
                context.leave();
            }
            if (continuation.isDone()) {
                state = State.DONE;
            } else {
                position++;
                state = State.PAUSED;
            }
            return output;
        } catch (RuntimeException | Error e) {
            state = State.FAILED;
            throw e;
        }
    }

    public boolean isDone() {
        return state == State.DONE;
    }

    /** Number of completed suspensions, independent of the application marker. */
    public long position() {
        return position;
    }

    public long marker() {
        requirePaused();
        return output;
    }

    private void requirePaused() {
        if (state != State.PAUSED) {
            throw new IllegalStateException("Expected a suspended guest, found " + state);
        }
    }

    /**
     * Atomically publish a bounded snapshot. The identity must cover the program, source revision,
     * and host configuration. The input budget includes file padding, metadata and checksum.
     */
    public long save(Path path, String identity, int maxBytes) throws IOException {
        requirePaused();
        requireLocalPath(path);
        byte[] id = encodeIdentity(identity);
        int page = Math.toIntExact(VirtualMemoryProvider.get().getGranularity().rawValue());
        int limit = imageLimit(maxBytes, id.length, page);
        AuxiliaryImageBuilder builder = new AuxiliaryImageBuilder();
        builder.setMaximumAllowedAuxiliaryImageSize(limit);
        builder.add(GuestCheckpoint.class, this);
        ByteBuffer image;
        try {
            image = builder.persist();
        } catch (MaximumAuxiliaryImageSizeExceededException e) {
            throw new IOException("Checkpoint exceeds byte budget", e);
        }
        if (image.remaining() > limit) {
            throw new IOException("Checkpoint exceeds byte budget");
        }
        // The loader maps the final partial page too. Keep the trailer out of its zero fill.
        int padding = Math.floorMod(-image.remaining(), page);
        return CheckpointStore.save(path, stream -> {
            if (image.hasArray()) {
                stream.write(image.array(), image.arrayOffset() + image.position(), image.remaining());
            } else {
                byte[] buffer = new byte[64 * 1024];
                while (image.hasRemaining()) {
                    int count = Math.min(buffer.length, image.remaining());
                    image.get(buffer, 0, count);
                    stream.write(buffer, 0, count);
                }
            }
            stream.write(new byte[padding]);
            stream.write(id);
            stream.writeInt(id.length);
            stream.writeInt(FORMAT);
        });
    }

    private static int imageLimit(int maxBytes, int idLength, int page) {
        long available = (long) maxBytes - idLength - 3 * Integer.BYTES;
        if (idLength == 0 || available < page) {
            throw new IllegalArgumentException("Missing checkpoint identity or insufficient budget");
        }
        return (int) (available / page * page);
    }

    private static void requireLocalPath(Path path) {
        // The native loader opens the file by OS path, independently of the NIO provider.
        if (path.getFileSystem() != FileSystems.getDefault()) {
            throw new IllegalArgumentException("Checkpoint requires a local file");
        }
    }

    private static byte[] encodeIdentity(String identity) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(identity)) {
            throw new IllegalArgumentException("Invalid checkpoint identity");
        }
        return identity.getBytes(StandardCharsets.UTF_8);
    }

    /** Verify the entire envelope before mapping any object or executing any guest code. */
    public static GuestCheckpoint restore(Path path, String identity, int maxBytes) throws IOException {
        requireLocalPath(path);
        byte[] id = encodeIdentity(identity);
        int page = Math.toIntExact(VirtualMemoryProvider.get().getGranularity().rawValue());
        int limit = imageLimit(maxBytes, id.length, page);
        CheckpointStore.load(path, maxBytes - Integer.BYTES, (stream, size) -> {
            int length = size - id.length - 2 * Integer.BYTES;
            if (length <= 0 || length > limit || length % page != 0) {
                throw new IOException("Invalid checkpoint size");
            }
            byte[] buffer = new byte[64 * 1024];
            while (length > 0) {
                int count = Math.min(buffer.length, length);
                stream.readFully(buffer, 0, count);
                length -= count;
            }
            if (!Arrays.equals(stream.readNBytes(id.length), id) || stream.readInt() != id.length || stream.readInt() != FORMAT) {
                throw new IOException("Incompatible checkpoint");
            }
            return Boolean.TRUE;
        });
        GuestCheckpoint guest = AuxiliaryImageLoader.load(path.toAbsolutePath().toString()).lookup(GuestCheckpoint.class);
        guest.requirePaused();
        return guest;
    }

    @Override
    public void close() {
        if (state == State.RUNNING) {
            throw new IllegalStateException("Cannot close a running guest");
        }
        if (state != State.CLOSED) {
            state = State.CLOSED;
            try {
                context.close();
            } finally {
                engine.close();
            }
        }
    }
}
