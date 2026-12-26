/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.interpreter.ristretto;

import static com.oracle.svm.interpreter.ristretto.RistrettoUtils.INVOCATION_ENTRY_BCI;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.interpreter.metadata.CremaResolvedObjectType;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.ristretto.meta.RistrettoMethod;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoCompilationManager;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoProfileSupport;

import jdk.graal.compiler.util.Digest;

/** Per-isolate index of scalar profiles. Neither a class loader nor a resolved method escapes into the index. */
public final class RistrettoWarmStart {
    private static final int FORMAT = 0x52505301;
    private static final String SUFFIX = ".rprofile";
    private static final String BUILD_ID = buildId();
    private static final int MAX_FILES = 8192;
    private static final int MAX_FILE_BYTES = RistrettoWarmProfile.MAX_PAYLOAD_BYTES + (4 << 16);
    private static final long MAX_INDEX_BYTES = 64L << 20;

    private static volatile RistrettoWarmStart active;

    private final Path output;
    private final Map<String, List<Capture>> index = new HashMap<>();
    private long loaded;
    private final AtomicLong applied = new AtomicLong();
    private final AtomicLong stale = new AtomicLong();
    private final AtomicLong compiledEarly = new AtomicLong();
    private final AtomicLong captured = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    /** The SDK revision is fixed in the image. No release file is needed by the application. */
    @Platforms(Platform.HOSTED_ONLY.class)
    private static String buildId() {
        Properties release = new Properties();
        try (var in = Files.newInputStream(Path.of(System.getProperty("java.home"), "release"))) {
            release.load(in);
        } catch (IOException e) {
            // A development JDK may not include release metadata.
        }
        return release.getProperty("ELIDE_GRAALVM", release.getProperty("GRAALVM_VERSION", "") + " " + release.getProperty("SOURCE", "")) + " " + Runtime.version();
    }

    /** Initialize on the isolate startup thread. Never open a file or start a worker inside class linking. */
    static void initialize() {
        RistrettoWarmStart state = new RistrettoWarmStart(RistrettoOptions.JITProfileCaptureDir.getValue(), RistrettoOptions.JITProfileReplayDir.getValue());
        if (!state.index.isEmpty()) {
            RistrettoCompilationManager.get();
        }
        active = state;
    }

    private RistrettoWarmStart(String captureDir, String replayDir) {
        Path directory = null;
        if (!captureDir.isEmpty()) {
            try {
                Path target = Files.createDirectories(Path.of(captureDir));
                // Check writability and initialize temporary file support off compiler workers.
                Files.delete(Files.createTempFile(target, "ristretto-", ".tmp"));
                directory = target;
            } catch (IOException | RuntimeException e) {
                errors.incrementAndGet();
            }
        }
        output = directory;
        if (!replayDir.isEmpty() && !RistrettoOptions.useBlockingCompilation() && RistrettoOptions.useDeoptimization()) {
            try {
                load(Path.of(replayDir));
            } catch (IOException | RuntimeException e) {
                errors.incrementAndGet();
            }
        }
    }

    public static boolean enabled() {
        RistrettoWarmStart state = active;
        return state != null && (state.output != null || !state.index.isEmpty());
    }

    /** Holds only an encoded root profile and its exact class-file and method identity. */
    public record Capture(String owner, String digest, String name, String descriptor, byte[] payload) {
        private String fileName() {
            return Digest.digestAsHex(owner + "\n" + digest + "\n" + name + "\n" + descriptor) + SUFFIX;
        }
    }

    public static Capture capture(RistrettoMethod root) {
        RistrettoWarmStart state = active;
        if (state == null || state.output == null || Thread.currentThread() instanceof RuntimeClassLoading.NoClassLoadingThread) {
            return null;
        }
        InterpreterResolvedJavaMethod method = root.getInterpreterMethod();
        if (method == null || !(method.getDeclaringClass() instanceof CremaResolvedObjectType type) || type.getClassFileDigest() == null) {
            return null;
        }
        try {
            return new Capture(type.toClassName(), type.getClassFileDigest(), method.getName(), method.getSymbolicSignature().toString(), RistrettoWarmProfile.capture(root, INVOCATION_ENTRY_BCI));
        } catch (RuntimeException e) {
            state.errors.incrementAndGet();
            return null;
        }
    }

    /** Called only for an installed warm request or a newly captured invocation profile. */
    public static void onInstalled(Capture capture) {
        RistrettoWarmStart state = active;
        if (capture == null) {
            state.compiledEarly.incrementAndGet();
            return;
        }
        try {
            state.save(capture);
            state.captured.incrementAndGet();
        } catch (IOException | RuntimeException e) {
            state.errors.incrementAndGet();
        }
    }

    private void save(Capture capture) throws IOException {
        Path temp = Files.createTempFile(output, "ristretto-", ".tmp");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                out.writeInt(FORMAT);
                out.writeUTF(BUILD_ID);
                out.writeUTF(capture.owner());
                out.writeUTF(capture.digest());
                out.writeUTF(capture.name());
                out.writeUTF(capture.descriptor());
                out.writeInt(capture.payload().length);
                out.write(capture.payload());
            }
            Files.move(temp, output.resolve(capture.fileName()), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void load(Path directory) throws IOException {
        long remaining = MAX_INDEX_BYTES;
        int count = 0;
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if (!file.getFileName().toString().endsWith(SUFFIX) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (++count > MAX_FILES) {
                    errors.incrementAndGet();
                    break;
                }
                try {
                    long size = Files.size(file);
                    if (size > MAX_FILE_BYTES || size > remaining) {
                        errors.incrementAndGet();
                        continue;
                    }
                    remaining -= size;
                    Capture profile = read(file, size);
                    if (profile == null) {
                        stale.incrementAndGet();
                    } else {
                        index.computeIfAbsent(profile.owner(), _ -> new ArrayList<>()).add(profile);
                        loaded++;
                    }
                } catch (IOException | IllegalArgumentException e) {
                    errors.incrementAndGet();
                }
            }
        }
    }

    private static Capture read(Path file, long size) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))) {
            if (in.readInt() != FORMAT || !BUILD_ID.equals(in.readUTF())) {
                return null;
            }
            String owner = in.readUTF();
            String digest = in.readUTF();
            String name = in.readUTF();
            String descriptor = in.readUTF();
            int length = in.readInt();
            if (length <= 0 || length > RistrettoWarmProfile.MAX_PAYLOAD_BYTES || length > size) {
                return null;
            }
            byte[] payload = new byte[length];
            in.readFully(payload);
            return in.read() == -1 ? new Capture(owner, digest, name, descriptor, payload) : null;
        }
    }

    /** Use only the methods declared by this particular class in its own loader. */
    public static void onLinked(CremaResolvedObjectType type) {
        RistrettoWarmStart state = active;
        if (state == null || state.index.isEmpty() || Thread.currentThread() instanceof RuntimeClassLoading.NoClassLoadingThread) {
            return;
        }
        List<Capture> profiles = state.index.get(type.toClassName());
        if (profiles == null) {
            return;
        }
        for (Capture candidate : profiles) {
            RistrettoWarmProfile profile;
            InterpreterResolvedJavaMethod method;
            try {
                if (!candidate.digest().equals(type.getClassFileDigest()) ||
                                !(type.lookupDeclaredMethod(candidate.name(), candidate.descriptor()) instanceof InterpreterResolvedJavaMethod declared) || !declared.hasBytecodes()) {
                    state.stale.incrementAndGet();
                    continue;
                }
                method = declared;
                profile = RistrettoWarmProfile.prepare(candidate.payload(), RistrettoMethod.getOrCreate(method), INVOCATION_ENTRY_BCI);
            } catch (IllegalArgumentException e) {
                state.stale.incrementAndGet();
                continue;
            }
            if (RistrettoProfileSupport.submitEarly(method, profile)) {
                state.applied.incrementAndGet();
            }
        }
    }

    public static String describeStatistics() {
        RistrettoWarmStart state = active;
        if (state == null) {
            return "[Ristretto Warm Profiles] disabled";
        }
        return "[Ristretto Warm Profiles] loaded=" + state.loaded + " applied=" + state.applied.get() + " stale=" + state.stale.get() + " compiledEarly=" + state.compiledEarly.get() +
                        " captured=" + state.captured.get() + " errors=" + state.errors.get();
    }
}
