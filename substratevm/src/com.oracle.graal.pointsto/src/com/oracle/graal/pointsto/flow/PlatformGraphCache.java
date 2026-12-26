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
package com.oracle.graal.pointsto.flow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipFile;

import org.graalvm.collections.Equivalence;

import com.oracle.graal.pointsto.PointsToAnalysis;
import com.oracle.graal.pointsto.api.HostVM;
import com.oracle.graal.pointsto.constraints.UnresolvedElementException;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.HostModuleUtil;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalFieldProvider;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.graal.compiler.bytecode.BytecodeStream;
import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.core.common.type.ObjectStamp;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeClass;
import jdk.graal.compiler.java.BytecodeParserOptions;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.GraphDecoder;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.graal.compiler.nodes.NodeClassMap;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.NodePlugin;
import jdk.graal.compiler.nodes.java.LoadFieldNode;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.StoreFieldNode;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.serviceprovider.GraalServices;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.PrimitiveConstant;

/**
 * Experimental SDK-local cache of parser output or optimized analysis graphs. Only for trusted
 * archives produced by the same builder. Optimized hits replay the supported host effects and
 * defer decoding to the ordinary analysis consumer.
 */
public final class PlatformGraphCache {
    private static final String FORMAT = "svm.platform.parser.3";
    private static final String PROPERTY = "svm.graphCache";
    private static final int COMPRESSED_LIMIT = 64 * 1024 * 1024;
    private static final int EXPANDED_LIMIT = 128 * 1024 * 1024;
    private static final int ENTRY_LIMIT = 250_000;
    private static final int DEPENDENCY_OWNER_LIMIT = 100_000;
    private static final int DEPENDENCY_ARCHIVE_LIMIT = 1024;
    private static final String FINAL_FORMAT = "svm.platform.optimized.1";
    private static final String LOCAL_FORMAT = "svm.dependency.optimized.3";
    private final Path output;
    private Path verifiedOutput;
    private Set<String> verifiedMethods;
    private final Map<String, PlatformGraphCache> dependencies = new HashMap<>();
    private record Artifact(RoteDependency index, String binding) {
    }

    private final Map<String, Artifact> artifacts = new HashMap<>();
    private final Map<AnalysisType, String> boundArtifacts = new ConcurrentHashMap<>();
    private final Map<AnalysisMethod, FlowBinding> flowBindings = new ConcurrentHashMap<>();
    private final Map<AnalysisMethod, LocalAnalysis> localMethods = new ConcurrentHashMap<>();
    private final Map<String, Long> localSummaries = new ConcurrentHashMap<>();
    private final LongAdder localReplays = new LongAdder();
    private final LongAdder flowBound = new LongAdder();
    private final LongAdder flowRejected = new LongAdder();
    private final LongAdder flowVerified = new LongAdder();
    private final LongAdder flowReplayed = new LongAdder();
    private final LongAdder flowChanged = new LongAdder();
    private final LongAdder flowCalls = new LongAdder();
    private final LongAdder flowAllocations = new LongAdder();
    private final LongAdder flowFields = new LongAdder();
    private final LongAdder flowBindTime = new LongAdder();
    private RoteDependency dependency;
    private RoteMethodPack methods;
    private final Set<AnalysisMethod> scalarMethods = ConcurrentHashMap.newKeySet();
    private final LongAdder summaries = new LongAdder();
    private final LongAdder scalarHits = new LongAdder();
    private final LongAdder scalarMisses = new LongAdder();
    private final LongAdder scalarVerified = new LongAdder();
    private final LongAdder accessHits = new LongAdder();
    private final LongAdder loopHits = new LongAdder();
    private final LongAdder templateMisses = new LongAdder();
    private final LongAdder templateVerified = new LongAdder();
    private final LongAdder accessSummaries = new LongAdder();
    private final Set<AnalysisMethod> accessMethods = ConcurrentHashMap.newKeySet();
    private Path localArchive;
    private InstalledIndex installedIndex;
    private AtomicLong localBudget;
    private int initialSize;
    private final boolean finalGraphs;
    private final Set<String> owners = new HashSet<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, NodeClassMap> dictionaries = new ConcurrentHashMap<>();
    private final GraphSymbols symbols = new GraphSymbols(false);
    private final boolean verify = Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY + ".verify"));
    private final boolean trace = Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY + ".trace"));
    private final boolean time = trace && GraalServices.isCurrentThreadCpuTimeSupported() && GraalServices.getCurrentThreadCpuTime() >= 0;
    private final LongAdder parserTime = new LongAdder();
    private final LongAdder bindTime = new LongAdder();
    private final LongAdder decodeTime = new LongAdder();
    private final LongAdder verified = new LongAdder();
    private final LongAdder eligible = new LongAdder();
    private final LongAdder hits = new LongAdder();
    private final LongAdder bytes = new LongAdder();
    private final LongAdder missing = new LongAdder();
    private final LongAdder hostMismatches = new LongAdder();
    private final LongAdder parserMismatches = new LongAdder();

    private record Entry(String config, byte[] code, int count, byte[] bindings, String dictionary, int offset, byte[] encoding, boolean positions, boolean trivial) {
    }

    private static final String TRUFFLE_RUNTIME = "lib/truffle/builder/truffle-runtime-svm.jar";
    private String truffleRuntimeBinding;

    private record InstalledIndex(String catalog, byte[] contents, String truffleRuntime) {
    }

    private PlatformGraphCache(Path output, boolean finalGraphs) {
        this.output = output;
        this.finalGraphs = finalGraphs;
        symbols.observe(NamedLocationIdentity.ARRAY_LENGTH_LOCATION);
        for (var kind : JavaKind.values()) {
            if (kind.isPrimitive() || kind == JavaKind.Object) {
                symbols.observe(NamedLocationIdentity.getArrayLocation(kind));
            }
        }
    }

    public static PlatformGraphCache open(boolean retainLocals, HostVM host) {
        String write = GraalServices.getSavedProperty(PROPERTY + ".write");
        String read = GraalServices.getSavedProperty(PROPERTY + ".read");
        String verifiedOutput = GraalServices.getSavedProperty(PROPERTY + ".verifiedOutput");
        if (verifiedOutput != null && (read == null || !Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY + ".verify")))) {
            throw new IllegalArgumentException("Saving verified graphs requires an explicit input and verification");
        }
        if (write != null && read != null) {
            throw new IllegalArgumentException("Choose a single platform graph cache mode");
        }
        // Do not probe the SDK or enumerate application dependencies on ordinary builds.
        boolean explicit = read != null || write != null;
        if (!Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY, Boolean.toString(explicit)))) {
            return null;
        }
        var home = Path.of(GraalServices.getSavedProperty("java.home"));
        var directory = home.resolve("lib/svm/rote");
        String suffix = host.platformGraphProfile(retainLocals) + ".bin";
        Path optimized = directory.resolve("encoded" + suffix);
        boolean installed = !explicit && Files.isRegularFile(optimized);
        boolean finalGraphs = Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY + ".optimized", Boolean.toString(installed)));
        if (write != null) {
            var cache = new PlatformGraphCache(Path.of(write), finalGraphs);
            String declarations = GraalServices.getSavedProperty(PROPERTY + ".owners");
            if (declarations != null) {
                try {
                    cache.owners.addAll(Files.readAllLines(Path.of(declarations)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (cache.owners.isEmpty()) {
                    throw new IllegalArgumentException("Empty Rote platform declaration set");
                }
            }
            return cache;
        }
        Path path = read != null ? Path.of(read) : finalGraphs ? optimized : directory.resolve("parser" + suffix);
        try {
            // Never substitute another platform profile for an absent one.
            if (read == null && !installed && !Files.isRegularFile(path)) {
                if (host.buildingImageLayer() || !Boolean.parseBoolean(GraalServices.getSavedProperty(PROPERTY + ".optimized", "true")) ||
                                !Files.isRegularFile(directory.resolve("platform.properties"))) {
                    return null;
                }
                return openDependencies(home, suffix, host.graphCacheDependencies());
            }
            if (read == null && !Files.isRegularFile(path)) {
                return null;
            }
            if (Files.size(path) > COMPRESSED_LIMIT) {
                throw new IOException("Oversized platform graph archive");
            }
            var installedIndex = read == null ? validatedIndex(home, path, false) : null;
            long start = System.nanoTime();
            var cache = new PlatformGraphCache(null, finalGraphs);
            try (var in = new GZIPInputStream(Files.newInputStream(path))) {
                cache.load(in.readNBytes(EXPANDED_LIMIT + 1));
            }
            if (verifiedOutput != null) {
                cache.verifiedOutput = Path.of(verifiedOutput);
                cache.verifiedMethods = ConcurrentHashMap.newKeySet();
            }
            if (installedIndex != null && finalGraphs && !host.buildingImageLayer()) {
                cache.discover(host.graphCacheDependencies(), home, installedIndex, suffix, new AtomicLong(EXPANDED_LIMIT));
            }
            if (cache.trace) {
                System.out.printf("Platform graph archive %s loaded in %d ms%n", path, (System.nanoTime() - start) / 1_000_000);
            }
            return cache;
        } catch (IOException | IllegalArgumentException e) {
            System.out.println("Platform graph cache ignored (" + e.getMessage() + ")");
            return null;
        }
    }

    static PlatformGraphCache openDependencies(Path home, String profile, List<Path> paths) throws IOException {
        Path pack = home.resolve("lib/svm/rote/sdk-methods.zip");
        boolean hasPack = Files.isRegularFile(pack);
        if (paths.isEmpty() && !hasPack) {
            return null;
        }
        var cache = new PlatformGraphCache(null, true);
        var budget = new AtomicLong(EXPANDED_LIMIT);
        InstalledIndex platform = null;
        if (hasPack) {
            platform = validatedIndex(home, home.resolve("lib/svm/rote/encoded" + profile), true);
            cache.loadMethods(pack, platform.catalog, true, budget);
            if (cache.methods != null) {
                cache.openLocal(platform, budget, "sdk" + profile);
            }
        }
        cache.discover(paths, home, platform, profile, budget);
        return cache.dependencies.isEmpty() && cache.methods == null ? null : cache;
    }

    private void loadMethods(Path pack, String binding, boolean sdk, AtomicLong budget) {
        try {
            methods = pack == null ? null : RoteMethodPack.read(pack, binding, sdk, budget);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            if (trace) {
                System.out.printf("Rote methods ignored %s (%s)%n", pack, e.getMessage());
            }
        }
    }

    private void openLocal(InstalledIndex platform, AtomicLong budget, String filename) {
        installedIndex = platform;
        localBudget = budget;
        String defaultRoot = System.getenv().getOrDefault("XDG_CACHE_HOME", GraalServices.getSavedProperty("user.home") + "/.cache");
        var root = Path.of(GraalServices.getSavedProperty("svm.rote.cacheDir", defaultRoot));
        localArchive = root.resolve("graalvm/native-image/rote-v2").resolve(platform.catalog).resolve(filename);
        loadLocal();
    }

    private void discover(List<Path> paths, Path home, InstalledIndex platform, String profile, AtomicLong budget) throws IOException {
        var classifiers = new RoteClassifiers(paths, home.resolve("lib/svm/rote/maven"));
        var ambiguous = new HashSet<String>();
        int ownersLeft = DEPENDENCY_OWNER_LIMIT;
        int archivesLeft = DEPENDENCY_ARCHIVE_LIMIT;
        for (Path path : new HashSet<>(paths)) {
            RoteDependency index;
            Path methodsPath;
            RoteMethodPack standalone = null;
            try {
                index = RoteDependency.read(path, classifiers);
                methodsPath = Files.isRegularFile(path) ? classifiers.find(path, RoteClassifiers.METHODS) : null;
                if (index == null && methodsPath != null) {
                    String artifact = RoteDependency.binaryDigest(path);
                    standalone = RoteMethodPack.read(methodsPath, artifact, false, budget);
                    if (standalone != null) {
                        index = standalone.dependency(path, artifact);
                    }
                }
            } catch (IOException | RuntimeException | StackOverflowError e) {
                // Facts are optional. Malformed JSON, including pathological nesting, is a miss.
                if (trace) {
                    System.out.printf("Rote dependency ignored %s (%s)%n", path, e.getMessage());
                }
                continue;
            }
            if (index == null) {
                continue;
            }
            if (platform == null) {
                // With no matching platform archive, defer hashing the SDK until a JAR actually
                // supplies facts. Validate before using the private cache, even for cold captures.
                platform = validatedIndex(home, home.resolve("lib/svm/rote/encoded" + profile), true);
            }
            try {
                ownersLeft -= index.owners().size();
                if (ownersLeft < 0 || --archivesLeft < 0) {
                    // We cannot determine which of the remaining owners would be ambiguous.
                    dependencies.clear();
                    return;
                }
                var cache = new PlatformGraphCache(null, true);
                cache.dependency = index;
                cache.owners.addAll(index.owners());
                if (standalone != null) {
                    // No declaration projection, so do not populate a broader local cache.
                    cache.methods = standalone;
                } else {
                    cache.loadMethods(methodsPath, index.artifact(), false, budget);
                    cache.openLocal(platform, budget, index.key() + profile);
                }
                for (String owner : index.owners()) {
                    if (dependencies.putIfAbsent(owner, cache) != null) {
                        ambiguous.add(owner);
                    }
                }
                if (trace) {
                    System.out.printf("Rote dependency %s owners=%d loaded=%d%n", path, index.owners().size(), cache.initialSize);
                }
            } catch (RuntimeException e) {
                if (trace) {
                    System.out.printf("Rote dependency ignored %s (%s)%n", path, e.getMessage());
                }
            }
        }
        ambiguous.forEach(dependencies::remove);
        if (platform != null && (GraalServices.getSavedProperty("svm.roteCode.read") != null || GraalServices.getSavedProperty("svm.roteCode.write") != null)) {
            // Keep only the verified JAR bindings after the graph cache closes. Directories and
            // owners supplied by multiple inputs cannot participate in native code reuse.
            String sdk = HexFormat.of().formatHex(RoteDependency.sha256().digest(platform.contents));
            if (platform.truffleRuntime != null) {
                truffleRuntimeBinding = sdk + "/" + platform.truffleRuntime;
            }
            var bindings = new HashMap<Path, Artifact>();
            dependencies.forEach((owner, cache) -> {
                RoteDependency index = cache.dependency;
                if (index.artifact() != null) {
                    artifacts.put(owner, bindings.computeIfAbsent(index.binary(), path -> new Artifact(index, sdk + "/" + index.artifact())));
                }
            });
        }
    }

    public String artifact(AnalysisType owner) {
        return artifacts.isEmpty() ? null : boundArtifacts.computeIfAbsent(owner, this::bindArtifact);
    }

    private String bindArtifact(AnalysisType owner) {
        if (!owner.getWrapped().isHidden()) {
            var input = artifacts.get(JVMCIReflectionUtil.getTypeDescriptor(owner));
            if (input != null && input.index.matches(GuestAccess.get().getCodeSourceLocation(owner.getWrapped()))) {
                return input.binding;
            }
            // Truffle stamps can narrow to an implementation supplied by the builder itself.
            // Bind it only when validatedIndex checked this exact SDK JAR.
            if (input == null && truffleRuntimeBinding != null && "org.graalvm.truffle.runtime.svm".equals(GuestAccess.get().getModule(owner.getWrapped()).getName()) &&
                            RoteMethodPack.matchesSDKJar(TRUFFLE_RUNTIME, GuestAccess.get().getCodeSourceLocation(owner.getWrapped()))) {
                return truffleRuntimeBinding;
            }
        }
        return null;
    }

    private void loadLocal() {
        if (!Files.isRegularFile(localArchive, LinkOption.NOFOLLOW_LINKS) || localBudget.get() <= 0) {
            return;
        }
        try {
            if (Files.size(localArchive) > COMPRESSED_LIMIT) {
                throw new IOException("Oversized Rote graph archive");
            }
            try (var stream = Files.newInputStream(localArchive, LinkOption.NOFOLLOW_LINKS); var in = new GZIPInputStream(stream)) {
                int remaining = (int) localBudget.get();
                byte[] data = in.readNBytes(remaining + 1);
                if (data.length > remaining) {
                    throw new IOException("Oversized Rote dependency cache");
                }
                load(data);
                localBudget.addAndGet(-data.length);
                initialSize = entries.size();
            }
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException e) {
            entries.clear();
            localSummaries.clear();
        }
    }

    private void saveLocal() {
        if (entries.size() == initialSize) {
            return;
        }
        try {
            Path directory = Files.createDirectories(localArchive.getParent());
            Path temp = Files.createTempFile(directory, "graphs", ".tmp");
            try {
                Files.write(temp, archive());
                Files.move(temp, localArchive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | UnsupportedOperationException e) {
            if (trace) {
                System.out.println("Rote graph cache write skipped (" + e.getMessage() + ")");
            }
        }
    }

    /** Share one budget across both previously cached and newly captured dependency graphs. */
    private boolean reserve(String key, Entry entry) {
        long bytesNeeded = 64L + Long.BYTES + entry.code.length + entry.bindings.length + entry.encoding.length +
                        3L * (key.length() + entry.config.length() + entry.dictionary.length());
        if (entries.size() >= ENTRY_LIMIT || localBudget.get() < bytesNeeded) {
            return false;
        }
        if (localBudget.addAndGet(-bytesNeeded) < 0) {
            localBudget.addAndGet(bytesNeeded);
            return false;
        }
        return true;
    }

    public static void validateInstalledArchive(Path home, Path archive) throws IOException {
        validatedIndex(home, archive, false);
    }

    private static InstalledIndex validatedIndex(Path home, Path archive, boolean dependencyOnly) throws IOException {
        Path directory = home.resolve("lib/svm/rote");
        var index = new Properties();
        byte[] contents;
        try (var in = Files.newInputStream(directory.resolve("platform.properties"))) {
            contents = in.readNBytes(65537);
            if (contents.length > 65536) {
                throw new IOException("Oversized Rote platform index");
            }
            index.load(new ByteArrayInputStream(contents));
        }
        String catalog = Files.readString(directory.resolve("platform")).strip();
        if (!catalog.matches("[a-f0-9]{64}") || !catalog.equals(index.getProperty("platform"))) {
            throw new IOException("Invalid Rote platform catalog");
        }
        validateFile(directory.resolve("objects").resolve(catalog), catalog);
        String expected = index.getProperty(archive.getFileName().toString());
        if (dependencyOnly) {
            if (expected != null || !Files.notExists(archive, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Invalid or missing Rote platform archive " + archive);
            }
        } else {
            validateFile(archive, expected);
        }
        validateFile(home.resolve("release"), index.getProperty("release"));
        validateFile(home.resolve("lib/modules"), index.getProperty("lib/modules"));
        if (!index.containsKey("lib/svm/builder/pointsto.jar") || !index.containsKey("lib/svm/builder/svm.jar")) {
            throw new IOException("Incomplete Rote platform index");
        }
        for (String name : index.stringPropertyNames()) {
            if (name.startsWith("lib/") && name.endsWith(".jar") && !name.contains("..")) {
                validateFile(home.resolve(name), index.getProperty(name));
            }
        }
        return new InstalledIndex(catalog, contents, index.getProperty(TRUFFLE_RUNTIME));
    }

    private static void validateFile(Path path, String expected) throws IOException {
        try (var in = Files.newInputStream(path)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int size; (size = in.read(buffer)) != -1;) {
                hash.update(buffer, 0, size);
            }
            if (!HexFormat.of().formatHex(hash.digest()).equals(expected)) {
                throw new IOException("Stale platform input " + path);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private boolean includesOwner(AnalysisMethod method) {
        return (localArchive != null && dependency == null) || (output != null && owners.isEmpty()) || owners.contains(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()));
    }

    static boolean supportedCode(byte[] code) {
        return supportedCode(code, false);
    }

    private static boolean ordinaryInvoke(int op) {
        return op == Bytecodes.INVOKEINTERFACE || op == Bytecodes.INVOKEVIRTUAL || op == Bytecodes.INVOKESTATIC;
    }

    static boolean supportedCode(byte[] code, boolean optimized) {
        // Calls need an additional check against every surviving call site in the final graph.
        // No dynamic linkage, allocation, static fields, monitors or jsr/ret.
        BytecodeStream stream = new BytecodeStream(code);
        while (stream.currentBCI() < code.length) {
            int op = stream.currentBC();
            if (!(op <= Bytecodes.GOTO || op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD ||
                            op >= Bytecodes.TABLESWITCH && op <= Bytecodes.RETURN || op == Bytecodes.ARRAYLENGTH ||
                            op == Bytecodes.IFNULL || op == Bytecodes.IFNONNULL || op == Bytecodes.GOTO_W || optimized && ordinaryInvoke(op))) {
                return false;
            }
            stream.next();
        }
        return code.length > 0;
    }

    /**
     * A dependency cache is keyed by the owning JAR and SDK, not by the application's other
     * dependencies. Permit leaves and indexed static calls subject to the same-class checks in
     * plainTarget. Fixed-width instructions let this check reject truncated bytecode.
     */
    static boolean supportedDependencyCode(byte[] code) {
        return supportedDependencyCode(code, false);
    }

    static boolean supportedDependencyCode(byte[] code, boolean withFlow) {
        if (code.length == 0 || code.length > 65535) {
            return false;
        }
        for (int bci = 0; bci < code.length;) {
            int op = Byte.toUnsignedInt(code[bci]);
            int length = Bytecodes.lengthOf(op);
            if (length == 0 || length > code.length - bci ||
                            !(op < Bytecodes.LDC || op > Bytecodes.LDC2_W && op <= Bytecodes.GOTO ||
                                            op >= Bytecodes.IRETURN && op <= Bytecodes.RETURN || op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD ||
                                            op == Bytecodes.IFNULL || op == Bytecodes.IFNONNULL || op == Bytecodes.GOTO_W || withFlow && op == Bytecodes.INVOKESTATIC)) {
                return false;
            }
            bci += length;
        }
        return true;
    }

    private boolean indexedFlow(AnalysisMethod method) {
        return dependency != null && methods != null && methods.flow(GraphSymbols.key(method)) != null;
    }

    private static boolean selfContained(PointsToAnalysis bb, AnalysisMethod method, boolean allowObject) {
        var type = method.getDeclaringClass();
        var signature = method.getSignature();
        if (type.isInterface() || !bb.getObjectType().equals(type.getSuperclass()) || type.getInterfaces().length != 0 ||
                        signature.getReturnKind().isObject() && !(allowObject && signature.getReturnType().equals(bb.getObjectType()))) {
            return false;
        }
        for (int i = 0; i < signature.getParameterCount(false); i++) {
            if (!signature.getParameterKind(i).isPrimitive() && !(allowObject && signature.getParameterType(i).equals(bb.getObjectType()))) {
                return false;
            }
        }
        return true;
    }

    private boolean eligible(PointsToAnalysis bb, AnalysisMethod method) {
        return eligible(bb, method, false, false);
    }

    private boolean eligible(PointsToAnalysis bb, AnalysisMethod method, boolean template, boolean flow) {
        // A substitution wrapper must never pass as the original, even if it compares equal.
        if (!method.isOriginalMethod() || !flow && method.isConstructor() || method.isClassInitializer() || method.isSynchronized() ||
                        !Equivalence.IDENTITY.equals(method.getWrapped(), OriginalMethodProvider.getOriginalMethod(method)) || method.getExceptionHandlers().length != 0) {
            return false;
        }
        if (dependency != null) {
            var owner = method.getWrapped().getDeclaringClass();
            // Templates validate their own operands, including any field references, before binding.
            return !owner.isHidden() && (template || selfContained(bb, method, indexedFlow(method))) && dependency.matches(GuestAccess.get().getCodeSourceLocation(owner));
        }
        return platformMethod(bb, method);
    }

    private static boolean platformMethod(PointsToAnalysis bb, AnalysisMethod method) {
        var owner = method.getWrapped().getDeclaringClass();
        var guest = GuestAccess.get();
        var module = guest.getModule(owner);
        String name = module.getName();
        if (name == null || owner.isHidden()) {
            return false;
        }
        return ((name.startsWith("java.") || name.startsWith("jdk.")) && guest.bootModuleLayer().findModule(name).filter(module::equals).isPresent()) ||
                        bb.getHostVM().isCoreType(owner);
    }

    private static void plugins(StringBuilder settings, Object[] plugins, FinalGraphSupport support) {
        settings.append('|');
        for (Object plugin : plugins) {
            if (support != null && plugin instanceof NodePlugin nodePlugin && support.isInactiveNodePlugin(nodePlugin)) {
                continue;
            }
            settings.append(plugin.getClass().getName()).append(';');
        }
    }

    static void appendParserOptions(StringBuilder settings, OptionValues options) {
        // BytecodeParser reads these directly, independently of GraphBuilderConfiguration.
        settings.append('/').append(BytecodeParserOptions.ParserCreateProxies.getValue(options)).append('/').append(GraalOptions.DeoptALot.getValue(options));
    }

    private String config(PointsToAnalysis bb, StructuredGraph graph, AnalysisMethod method, GraphBuilderConfiguration config, byte[] code, FinalGraphSupport support) {
        StringBuilder settings = new StringBuilder();
        settings.append(method.getModifiers()).append('/').append(method.getMaxLocals()).append('/').append(method.getMaxStackSize()).append('/');
        settings.append(graph.isRecordingInlinedMethods()).append('/').append(config.retainLocalVariables()).append('/').append(config.trackNodeSourcePosition());
        settings.append('/').append(config.getBytecodeExceptionMode()).append('/').append(config.omitAssertions()).append('/').append(config.eagerResolving());
        appendParserOptions(settings, graph.getOptions());
        plugins(settings, config.getPlugins().getNodePlugins(), support);
        plugins(settings, config.getPlugins().getParameterPlugins(), null);
        plugins(settings, config.getPlugins().getTypePlugins(), null);
        // Bytecode indices alone do not identify pool entries. Resolve through the live analysis
        // pool, preserving eager resolution and comparing every field and constant in order.
        var pool = method.getConstantPool();
        try {
            for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
                int op = stream.currentBC();
                if (op == Bytecodes.GETFIELD || op == Bytecodes.PUTFIELD) {
                    int index = stream.readCPI();
                    if (config.eagerResolving()) {
                        pool.loadReferencedType(index, op);
                    }
                    if (!(pool.lookupField(index, method, op) instanceof AnalysisField field) || field.isStatic() ||
                                    !Equivalence.IDENTITY.equals(field.getWrapped(), OriginalFieldProvider.getOriginalField(field)) ||
                                    dependency != null && (!field.getDeclaringClass().equals(method.getDeclaringClass()) || !field.getType().isPrimitive())) {
                        return null;
                    }
                    settings.append('|').append(GraphSymbols.key(field)).append('/').append(field.getModifiers());
                    if (output == null) {
                        symbols.register(field);
                        symbols.register(field.getDeclaringClass());
                        symbols.register(field.getType());
                    }
                } else if (ordinaryInvoke(op)) {
                    int index = stream.readCPI();
                    if (config.eagerResolving()) {
                        pool.loadReferencedType(index, op);
                    }
                    if (!(pool.lookupMethod(index, op, method) instanceof AnalysisMethod target) || !plainTarget(bb, method, target, op, config, graph)) {
                        return null;
                    }
                    settings.append('|').append(GraphSymbols.key(target)).append('/').append(target.getModifiers());
                    if (output == null) {
                        symbols.register(target);
                        symbols.register(target.getDeclaringClass());
                        target.toParameterList().forEach(symbols::register);
                        symbols.register(target.getSignature().getReturnType());
                        if (dependency != null) {
                            // An invoke with an unwind edge also refers to the exception object's
                            // stamp. A private JAR dictionary never sees the JDK's exception graphs.
                            symbols.register(bb.getMetaAccess().lookupJavaType(Throwable.class));
                        }
                    }
                } else if (op == Bytecodes.LDC || op == Bytecodes.LDC_W || op == Bytecodes.LDC2_W) {
                    if (!(method.getWrapped().getConstantPool().lookupConstant(stream.readCPI(), false) instanceof PrimitiveConstant value)) {
                        return null;
                    }
                    settings.append('|').append(value.getJavaKind()).append('/').append(value.getRawValue());
                }
            }
        } catch (UnresolvedElementException | LinkageError e) {
            return null;
        }
        return settings.length() < 16000 ? settings.toString() : null;
    }

    private boolean plainTarget(PointsToAnalysis bb, AnalysisMethod caller, AnalysisMethod target, int op, GraphBuilderConfiguration config, StructuredGraph graph) {
        // A static call outside the declaring class may require class initialization. Plugins can
        // register effects that are not represented in the graph, even if a call survives.
        // A dependency call needs no further class path assumption when the callee is a static
        // member of the same class, with only primitive or java.lang.Object boundary values.
        boolean local = dependency != null && op == Bytecodes.INVOKESTATIC && indexedFlow(caller) && caller.getDeclaringClass().equals(target.getDeclaringClass()) &&
                        selfContained(bb, target, true);
        return target.isOriginalMethod() && Equivalence.IDENTITY.equals(target.getWrapped(), OriginalMethodProvider.getOriginalMethod(target)) && (local || platformMethod(bb, target)) &&
                        (op == Bytecodes.INVOKESTATIC ? caller.getDeclaringClass().equals(target.getDeclaringClass()) && target.isStatic() : !target.isStatic()) &&
                        !JVMCIReflectionUtil.getTypeDescriptor(target.getDeclaringClass()).startsWith("Ljava/lang/invoke/") &&
                        config.getPlugins().getInvocationPlugins().lookupInvocation(target, true, false, graph.getOptions()) == null;
    }

    private static boolean matchingCalls(StructuredGraph graph, byte[] code, AnalysisMethod method) {
        Map<Integer, AnalysisMethod> targets = new HashMap<>();
        for (var invoke : graph.getInvokes()) {
            if (!(invoke.callTarget() instanceof MethodCallTargetNode) || !(invoke.getTargetMethod() instanceof AnalysisMethod target) ||
                            targets.put(invoke.bci(), target) != null) {
                return false;
            }
        }
        for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
            int op = stream.currentBC();
            if (ordinaryInvoke(op)) {
                AnalysisMethod target = targets.remove(stream.currentBCI());
                try {
                    if (target == null || !target.equals(method.getConstantPool().lookupMethod(stream.readCPI(), op, method))) {
                        return false;
                    }
                } catch (UnresolvedElementException | LinkageError e) {
                    return false;
                }
            }
        }
        return targets.isEmpty();
    }

    private long cpuTime() {
        return time ? GraalServices.getCurrentThreadCpuTime() : 0;
    }

    public boolean isFinalGraphCache() {
        return finalGraphs;
    }

    /** A target module is read only if the host elects to compile one of its live functions. */
    public record Bitcode(Path pack, Map<String, String> digests, Set<String> symbols) {
        public byte[] read(String target) throws IOException {
            String expected = digests.get(target);
            if (expected == null || Files.size(pack) > 128 * 1024 * 1024) {
                throw new IOException("Missing Rote target " + target);
            }
            try (var zip = new ZipFile(pack.toFile())) {
                byte[] data = RoteDependency.member(zip, "META-INF/rote/" + target + ".bc", 4 * 1024 * 1024);
                if (!HexFormat.of().formatHex(RoteDependency.sha256().digest(data)).equals(expected)) {
                    throw new IOException("Damaged Rote target " + target);
                }
                return data;
            }
        }
    }

    /** Only hosts which can restore all effects of a supported parse may opt in. */
    public interface FinalGraphSupport {
        String configuration(PointsToAnalysis analysis, AnalysisMethod method);

        /** Called only for methods which passed the host's configuration checks. */
        boolean isInactiveNodePlugin(NodePlugin plugin);

        NodeClass<?> callTargetClass();

        boolean canReplay(StructuredGraph graph);

        boolean isTrivial(AnalysisMethod method);

        void replay(AnalysisMethod method, boolean trivial);

        default void registerBitcode(AnalysisMethod method, Bitcode module, String symbol) {
        }
    }

    final class Request {
        private final PointsToAnalysis analysis;
        private final AnalysisMethod method;
        private final FinalGraphSupport support;
        private final String host;
        private final GraphBuilderConfiguration builderConfig;
        private final Entry prior;
        private final EncodedGraph hit;
        private final Object[] expected;
        private final long start;

        Request(PointsToAnalysis analysis, AnalysisMethod method, FinalGraphSupport support, String host, GraphBuilderConfiguration builderConfig,
                        Entry prior, EncodedGraph hit, Object[] expected) {
            this.analysis = analysis;
            this.method = method;
            this.support = support;
            this.host = host;
            this.builderConfig = builderConfig;
            this.prior = prior;
            this.hit = hit;
            this.expected = expected;
            start = cpuTime();
        }

        EncodedGraph hit() {
            return hit;
        }

        void complete(StructuredGraph graph, AnalysisParsedGraph parsed) {
            long end = cpuTime();
            if (prior != null && expected == null) {
                observe(analysis, parsed.getEncodedGraph().getObjects());
                return;
            }
            byte[] code = method.getCode();
            boolean allowed = parsed.getMetadata().closedFieldWrites().isEmpty() && support.canReplay(graph) && matchingCalls(graph, code, method);
            // A producer must let the live parser resolve calls first. Even looking up a target
            // in unreachable bytecode can otherwise introduce types into the analysis universe.
            String settings = prior == null ? null : prior.config;
            if (allowed && prior == null) {
                String inputs = config(analysis, graph, method, builderConfig, code, support);
                if (inputs != null) {
                    settings = host + "|" + inputs;
                }
            }
            Entry fresh = allowed && settings != null ? capture(settings, code, graph, expected, support.isTrivial(method), support.callTargetClass()) : null;
            if (prior == null) {
                if (fresh != null) {
                    String key = GraphSymbols.key(method);
                    if (localArchive == null) {
                        entries.put(key, fresh);
                    } else {
                        if (entries.computeIfAbsent(key, ignored -> reserve(key, fresh) ? fresh : null) == fresh && !verify) {
                            analysis.flowCache().localMethods.put(method, new LocalAnalysis(PlatformGraphCache.this, key, 0));
                        }
                    }
                }
            } else {
                if (fresh == null || prior.trivial != fresh.trivial || prior.positions != fresh.positions || prior.offset != fresh.offset ||
                                !prior.dictionary.equals(fresh.dictionary) || !Arrays.equals(prior.encoding, fresh.encoding)) {
                    throw new IllegalStateException("Platform optimized graph mismatch for " + GraphSymbols.key(method));
                }
                parserTime.add(end - start);
                recordVerification(method);
            }
        }
    }

    static boolean matchesHost(String recorded, String host) {
        return recorded.length() > host.length() && recorded.charAt(host.length()) == '|' && recorded.startsWith(host);
    }

    /** Called with live parameters, after the host has had a chance to supply a graph or intrinsic. */
    public boolean restoreMethodGraph(PointsToAnalysis analysis, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, FinalGraphSupport support,
                    FrameStateBuilder frame, RoteAccessGraph.Access access) {
        if (!finalGraphs || method.getCodeSize() > 256 || GraalOptions.DeoptALot.getValue(graph.getOptions()) ||
                        config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty()) {
            return false;
        }
        var cache = dependencies.getOrDefault(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()), this);
        if (cache.methods == null) {
            return false;
        }
        String key = GraphSymbols.key(method);
        var expression = cache.methods.lookup(key);
        var template = cache.methods.template(key);
        var flow = cache.methods.flow(key);
        if ((expression != null ? 1 : 0) + (template != null ? 1 : 0) + (flow != null ? 1 : 0) != 1 ||
                        !cache.eligible(analysis, method, true, flow != null) || support.configuration(analysis, method) == null) {
            return false;
        }
        if (cache.dependency == null) {
            var owner = method.getWrapped().getDeclaringClass();
            String source = expression != null ? expression.source() : template != null ? template.source() : flow.source();
            if (!source.equals(GuestAccess.get().getModule(owner).getName()) && !RoteMethodPack.matchesSDKJar(source, GuestAccess.get().getCodeSourceLocation(owner))) {
                return false;
            }
        }
        if (flow != null) {
            // Use the normal host block map for calls and exceptional exits. The block builder
            // and the flow builder consume the same validated def-use edges.
            bindFlow(cache, flow, method);
            return false;
        }
        if (template != null) {
            boolean matched = template.loop() ? method.isStatic() && RoteLoopGraph.restore(method, graph, frame, template.recipe(), verify) :
                            RoteAccessGraph.restore(analysis, method, graph, frame, template.recipe(), verify, access);
            if (!matched) {
                cache.templateMisses.increment();
            } else if (verify) {
                cache.templateVerified.increment();
            } else if (template.loop()) {
                cache.loopHits.increment();
            } else {
                accessMethods.add(method);
                cache.accessHits.increment();
            }
            return matched && !verify;
        }
        if (!method.isStatic()) {
            return false;
        }
        var scalar = new RoteScalarGraph(expression);
        if (!scalar.matches(method)) {
            cache.scalarMisses.increment();
            return false;
        }
        if (verify) {
            cache.scalarVerified.increment();
            return false;
        }
        scalar.restore(graph, frame);
        scalarMethods.add(method);
        if (expression.symbol() != null) {
            support.registerBitcode(method, cache.methods.bitcode(), expression.symbol());
        }
        cache.scalarHits.increment();
        return true;
    }

    record FlowBinding(PlatformGraphCache origin, RoteFlowRecipe recipe) {
        void replayed(int calls, int allocations, int fields) {
            origin.flowReplayed.increment();
            origin.flowCalls.add(calls);
            origin.flowAllocations.add(allocations);
            origin.flowFields.add(fields);
        }

        void changed() {
            origin.flowChanged.increment();
        }
    }

    FlowBinding flow(AnalysisMethod method) {
        return flowBindings.get(method);
    }

    private static String className(String descriptor) {
        return descriptor.startsWith("L") && descriptor.endsWith(";") ? descriptor.substring(1, descriptor.length() - 1) : descriptor;
    }

    private static String reference(AnalysisMethod method, BytecodeStream stream, int bci, int op) {
        // Query the original pool, without creating analysis entities or initializing classes.
        // The live parser still handles substitutions, dispatch, linkage and exception edges.
        var original = method.getWrapped();
        var pool = original.getConstantPool();
        stream.setBCI(bci);
        int index = stream.readCPI();
        if (op == Bytecodes.NEW) {
            return className(JVMCIReflectionUtil.getTypeDescriptor(pool.lookupType(index, op)));
        }
        if (op >= Bytecodes.GETSTATIC && op <= Bytecodes.PUTFIELD) {
            var field = pool.lookupField(index, original, op);
            return className(JVMCIReflectionUtil.getTypeDescriptor(field.getDeclaringClass())) + "." + field.getName() + ":" + JVMCIReflectionUtil.getTypeDescriptor(field.getType());
        }
        var target = pool.lookupMethod(index, op, original);
        return className(JVMCIReflectionUtil.getTypeDescriptor(target.getDeclaringClass())) + "." + target.getName() + ":" + target.getSignature().toMethodDescriptor();
    }

    private void bindFlow(PlatformGraphCache cache, RoteMethodPack.Flow flow, AnalysisMethod method) {
        long start = cache.cpuTime();
        try {
            var recipe = flow.decode();
            byte[] bytes = method.getCode();
            var stream = new BytecodeStream(bytes);
            if (!recipe.matches(bytes, method.getSignature().toMethodDescriptor(), method.isStatic(), (bci, op) -> reference(method, stream, bci, op))) {
                cache.flowRejected.increment();
            } else if (verify) {
                cache.flowVerified.increment();
            } else {
                flowBindings.put(method, new FlowBinding(cache, recipe));
                cache.flowBound.increment();
            }
        } catch (IOException | LinkageError | RuntimeException unavailable) {
            cache.flowRejected.increment();
        } finally {
            cache.flowBindTime.add(cache.cpuTime() - start);
        }
    }

    public RoteFlowRecipe boundFlow(AnalysisMethod method) {
        var binding = flowBindings.get(method);
        return binding == null ? null : binding.recipe;
    }

    record LocalAnalysis(PlatformGraphCache cache, String key, long effects) {
        void record(StructuredGraph graph) {
            long summary = RoteAnalysisSummary.describe(graph);
            if (summary != 0) {
                cache.localSummaries.put(key, summary);
            }
        }

        void replayed() {
            cache.localReplays.increment();
        }
    }

    LocalAnalysis localAnalysis(AnalysisMethod method) {
        return localMethods.get(method);
    }

    public boolean hasSummary(AnalysisMethod method) {
        return scalarMethods.contains(method) || accessMethods.contains(method);
    }

    void usedSummary(AnalysisMethod method) {
        (accessMethods.contains(method) ? accessSummaries : summaries).increment();
    }

    Request prepare(PointsToAnalysis analysis, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, FinalGraphSupport support) {
        if (!dependencies.isEmpty()) {
            PlatformGraphCache cache = dependencies.get(JVMCIReflectionUtil.getTypeDescriptor(method.getDeclaringClass()));
            if (cache != null) {
                return cache.prepare(analysis, method, graph, config, support);
            }
        }
        if (config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty() || !includesOwner(method)) {
            return null;
        }
        String key = output == null ? GraphSymbols.key(method) : null;
        // Shipped graphs are rebound directly on every build. Keep their graph encodings
        // out of the local cache, which is verified against the ordinary bytecode parser.
        if (methods != null && (methods.lookup(key) != null || methods.template(key) != null)) {
            return null;
        }
        Entry prior = output == null ? entries.get(key) : null;
        if ((output == null && localArchive == null && prior == null) || !eligible(analysis, method)) {
            return null;
        }
        long start = cpuTime();
        byte[] code = method.getCode();
        if (code == null || !(dependency == null ? supportedCode(code, true) : supportedDependencyCode(code, indexedFlow(method))) || prior != null && !Arrays.equals(code, prior.code)) {
            return null;
        }
        String host = support.configuration(analysis, method);
        if (host == null) {
            return null;
        }
        eligible.increment();
        if (prior == null) {
            return new Request(analysis, method, support, host, config, null, null, null);
        }
        // Reject a different host configuration before resolving the method's constant pool.
        if (!matchesHost(prior.config, host)) {
            if (trace) {
                hostMismatches.increment();
            }
            return null;
        }
        String settings = config(analysis, graph, method, config, code, support);
        int offset = host.length() + 1;
        if (settings == null || prior.config.length() - offset != settings.length() || !prior.config.startsWith(settings, offset)) {
            if (trace) {
                parserMismatches.increment();
            }
            return null;
        }
        Object[] objects = bind(analysis, method, prior);
        NodeClassMap classes = objects == null ? null : dictionaries.computeIfAbsent(prior.dictionary, name -> dictionary(name, support.callTargetClass()));
        if (classes == null) {
            missing.increment();
            return new Request(analysis, method, support, host, config, prior, null, null);
        }
        long bound = cpuTime();
        bindTime.add(bound - start);
        if (verify) {
            return new Request(analysis, method, support, host, config, prior, null, objects);
        }
        var encoded = new EncodedGraph(prior.encoding, prior.offset, objects, classes, null, graph.isRecordingInlinedMethods() ? List.of() : null, false, prior.positions);
        support.replay(method, prior.trivial);
        if (localArchive != null) {
            Long effects = localSummaries.get(key);
            if (effects != null) {
                analysis.flowCache().localMethods.put(method, new LocalAnalysis(this, key, effects));
            }
        }
        decodeTime.add(cpuTime() - bound);
        hits.increment();
        bytes.add(prior.encoding.length);
        return new Request(analysis, method, support, host, config, prior, encoded, null);
    }

    public void parse(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, GraphBuilderConfiguration config, Runnable parser, Runnable onHit) {
        if (config.insertFullInfopoints() || !config.getSkippedExceptionTypes().isEmpty() || !includesOwner(method)) {
            parser.run();
            return;
        }
        String key = GraphSymbols.key(method);
        Entry entry = entries.get(key);
        if ((entry == null && output == null) || !eligible(bb, method)) {
            parser.run();
            return;
        }
        long start = cpuTime();
        byte[] code = method.getCode();
        if (code == null || !supportedCode(code) || entry != null && output == null && !Arrays.equals(code, entry.code)) {
            parser.run();
            return;
        }
        eligible.increment();
        if (output != null) {
            parser.run();
            String settings = config(bb, graph, method, config, code, null);
            if (settings != null) {
                Entry captured = capture(settings, code, graph, null, false, null);
                if (captured != null) {
                    entries.put(key, captured);
                }
            }
            return;
        }
        if (!entry.config.equals(config(bb, graph, method, config, code, null))) {
            parser.run();
            return;
        }
        if (restore(bb, method, graph, entry, parser, onHit, start)) {
            return;
        }
        missing.increment();
        parser.run();
        observe(bb, graph);
    }

    private void observe(PointsToAnalysis bb, StructuredGraph graph) {
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE);
        encoder.prepare(graph);
        encoder.finishPrepare();
        observe(bb, encoder.getObjects());
    }

    private void observe(PointsToAnalysis bb, Object[] objects) {
        // Seed commonly used exception stamps only after an ordinary parse has created them.
        for (Class<?> exception : List.of(NullPointerException.class, ArrayIndexOutOfBoundsException.class, ArrayStoreException.class)) {
            var existing = bb.getUniverse().optionalLookup(GuestAccess.get().lookupType(exception));
            if (existing != null) {
                symbols.register(existing);
            }
        }
        // Obtain comparison singletons from the live graph, never from a private compiler field.
        for (Object value : objects) {
            if (finalGraphs && value instanceof ObjectStamp stamp && stamp.type() instanceof AnalysisType type) {
                symbols.register(type);
            } else {
                symbols.observe(value);
            }
        }
    }

    private Object[] bind(PointsToAnalysis bb, AnalysisMethod method, Entry entry) {
        symbols.register(method);
        symbols.register(method.getDeclaringClass());
        symbols.register(bb.getObjectType());
        method.toParameterList().forEach(symbols::register);
        if (finalGraphs) {
            symbols.register(method.getSignature().getReturnType());
        }
        return symbols.bindComplete(entry.bindings, entry.count, verify);
    }

    private boolean restore(PointsToAnalysis bb, AnalysisMethod method, StructuredGraph graph, Entry entry, Runnable parser, Runnable onHit, long start) {
        Object[] objects = bind(bb, method, entry);
        NodeClassMap classes = objects == null ? null : dictionaries.computeIfAbsent(entry.dictionary, name -> dictionary(name, null));
        if (classes != null) {
            long bound = cpuTime();
            bindTime.add(bound - start);
            if (verify) {
                parser.run();
                parserTime.add(cpuTime() - bound);
                Entry fresh = capture(entry.config, entry.code, graph, objects, false, null);
                if (fresh == null || !entry.dictionary.equals(fresh.dictionary) || entry.offset != fresh.offset || entry.positions != fresh.positions ||
                                !Arrays.equals(entry.encoding, fresh.encoding)) {
                    throw new IllegalStateException("Platform parser graph mismatch for " + GraphSymbols.key(method));
                }
                recordVerification(method);
                return true;
            }
            var encoded = new EncodedGraph(entry.encoding, entry.offset, objects, classes, null, graph.isRecordingInlinedMethods() ? List.of() : null, false, entry.positions);
            if (entry.positions) {
                graph.setTrackNodeSourcePosition();
            }
            new GraphDecoder(AnalysisParsedGraph.HOST_ARCHITECTURE, graph).decode(encoded);
            onHit.run();
            decodeTime.add(cpuTime() - bound);
            hits.increment();
            bytes.add(entry.encoding.length);
            return true;
        }
        return false;
    }

    static NodeClassMap dictionary(String dictionary, NodeClass<?> callTarget) {
        NodeClassMap classes = new NodeClassMap();
        for (String name : dictionary.split("\n")) {
            if (callTarget != null && name.equals(callTarget.getClazz().getName())) {
                classes.getId(callTarget);
                continue;
            }
            var type = HostModuleUtil.findHostedSubclass(Node.class, name);
            if (type == null) {
                return null;
            }
            classes.getId(NodeClass.get(type));
        }
        return classes;
    }

    private static Entry capture(String settings, byte[] code, StructuredGraph graph, Object[] expected, boolean trivial, NodeClass<?> callTarget) {
        if (graph.hasUnsafeAccess() || graph.getAssumptions() != null || graph.isRecordingInlinedMethods() && !graph.getInlinedMethods().isEmpty()) {
            return null;
        }
        int reads = 0;
        int writes = 0;
        for (var stream = new BytecodeStream(code); stream.currentBCI() < code.length; stream.next()) {
            if (stream.currentBC() == Bytecodes.GETFIELD) {
                reads++;
            } else if (stream.currentBC() == Bytecodes.PUTFIELD) {
                writes++;
            }
        }
        if (reads != graph.getNodes().filter(LoadFieldNode.class).count() || writes != graph.getNodes().filter(StoreFieldNode.class).count()) {
            return null;
        }
        NodeClassMap classes = new NodeClassMap();
        var encoder = new GraphEncoder(AnalysisParsedGraph.HOST_ARCHITECTURE, null, classes);
        encoder.prepare(graph);
        encoder.finishPrepare();
        int offset = encoder.encode(graph);
        Object[] objects = encoder.getObjects();
        if (expected != null && !GraphSymbols.matchesTable(expected, objects)) {
            return null;
        }
        byte[] bindings = GraphSymbols.describe(null, objects, graph.getGraphState().getStageFlags(), new TreeSet<>());
        if (bindings.length == 0) {
            return null;
        }
        StringBuilder dictionary = new StringBuilder();
        for (var node : classes) {
            if (node != callTarget && !HostModuleUtil.sameHostedModule(node.getClazz(), Node.class)) {
                return null;
            }
            dictionary.append(node.getClazz().getName()).append('\n');
        }
        return new Entry(settings, code, objects.length, bindings, dictionary.toString(), offset, encoder.getEncoding(), graph.trackNodeSourcePosition(), trivial);
    }

    private static String runtime() throws IOException {
        // The VM can save the host spelling before the JDK normalizes os.arch at startup.
        // Keep the descriptor stable across both spellings of the same architecture.
        String arch = GraalServices.getSavedProperty("os.arch");
        String normalized = switch (arch) {
            case "x86_64" -> "amd64";
            case "arm64" -> "aarch64";
            default -> arch;
        };
        return Files.readString(Path.of(GraalServices.getSavedProperty("java.home"), "release")) + GraalServices.getSavedProperty("os.name") + "/" + normalized;
    }

    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size <= 0 || size > in.available()) {
            throw new IOException("Invalid platform graph record");
        }
        return in.readNBytes(size);
    }

    private byte[] archive() throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            if (localArchive != null) {
                out.writeUTF(LOCAL_FORMAT);
                out.writeUTF(localArchive.getFileName().toString());
                writeBytes(out, installedIndex.contents);
            } else {
                out.writeUTF(finalGraphs ? FINAL_FORMAT : FORMAT);
            }
            out.writeUTF(runtime());
            if (entries.size() > ENTRY_LIMIT) {
                throw new IOException("Too many platform graph entries");
            }
            out.writeInt(entries.size());
            for (var key : new TreeSet<>(entries.keySet())) {
                Entry entry = entries.get(key);
                out.writeUTF(key);
                out.writeUTF(entry.config);
                writeBytes(out, entry.code);
                out.writeInt(entry.count);
                writeBytes(out, entry.bindings);
                out.writeUTF(entry.dictionary);
                out.writeInt(entry.offset);
                writeBytes(out, entry.encoding);
                out.writeBoolean(entry.positions);
                if (finalGraphs) {
                    out.writeBoolean(entry.trivial);
                }
                if (localArchive != null) {
                    out.writeLong(localSummaries.getOrDefault(key, 0L));
                }
                if (out.size() > EXPANDED_LIMIT || buffer.size() > COMPRESSED_LIMIT) {
                    throw new IOException("Oversized platform graph archive");
                }
            }
        }
        if (buffer.size() > COMPRESSED_LIMIT) {
            throw new IOException("Oversized compressed platform graph archive");
        }
        return buffer.toByteArray();
    }

    private void load(byte[] data) throws IOException {
        if (data.length < Integer.BYTES || data.length > EXPANDED_LIMIT) {
            throw new IOException("Invalid platform graph archive size");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (localArchive != null) {
                // Check the local archive key, selected profile and the exact validated SDK index.
                // A renamed archive or changed compiler JAR must miss even if runtime() matches.
                if (!LOCAL_FORMAT.equals(in.readUTF()) || !localArchive.getFileName().toString().equals(in.readUTF()) ||
                                in.readInt() != installedIndex.contents.length || !Arrays.equals(in.readNBytes(installedIndex.contents.length), installedIndex.contents)) {
                    throw new IOException("Incompatible dependency graph archive");
                }
            } else if (!(finalGraphs ? FINAL_FORMAT : FORMAT).equals(in.readUTF())) {
                throw new IOException("Incompatible platform graph format");
            }
            if (!runtime().equals(in.readUTF())) {
                throw new IOException("Incompatible platform graph archive");
            }
            int count = in.readInt();
            if (count < 0 || count > ENTRY_LIMIT) {
                throw new IOException("Invalid platform graph count");
            }
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                int separator = key.indexOf('.');
                if (separator < 1) {
                    throw new IOException("Invalid method key");
                }
                String owner = key.substring(0, separator);
                if (dependency == null) {
                    owners.add(owner);
                } else if (!dependency.owners().contains(owner)) {
                    throw new IOException("Undeclared dependency graph owner");
                }
                Entry entry = new Entry(in.readUTF(), readBytes(in), in.readInt(), readBytes(in), in.readUTF(), in.readInt(), readBytes(in), in.readBoolean(), finalGraphs && in.readBoolean());
                if (localArchive != null) {
                    long effects = in.readLong();
                    if (effects != 0) {
                        localSummaries.put(key, effects);
                    }
                }
                if (entry.count <= 0 || entry.count > 1_000_000 || entry.code.length > 65535 || entry.dictionary.isEmpty() ||
                                entry.offset < 0 || entry.offset >= entry.encoding.length || entries.put(key, entry) != null) {
                    throw new IOException("Invalid platform graph entry");
                }
            }
            if (in.available() != 0) {
                throw new IOException("Damaged platform graph archive");
            }
        }
    }

    private void recordVerification(AnalysisMethod method) {
        verified.increment();
        if (verifiedMethods != null) {
            verifiedMethods.add(GraphSymbols.key(method));
        }
    }

    public void finish() {
        if (verifiedOutput != null) {
            // Verification only visits reached methods with resolvable symbols. An unresolved
            // record could bind in another application, so never carry it into the SDK.
            entries.keySet().retainAll(verifiedMethods);
            verifiedMethods.clear();
        }
        if (output != null || verifiedOutput != null) {
            try {
                Files.write(verifiedOutput != null ? verifiedOutput : output, archive());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        for (var cache : new HashSet<>(dependencies.values())) {
            cache.finish();
        }
        dependencies.clear();
        if (localArchive != null) {
            saveLocal();
        }
        if (trace && methods != null) {
            System.out.printf("Rote methods %s indexed=%d restored=%d rejected=%d verified=%d%n", dependency == null ? "SDK" : dependency.binary(),
                            methods.size(), scalarHits.sum(), scalarMisses.sum(), scalarVerified.sum());
            System.out.printf("Rote graph templates %s indexed=%d access=%d loops=%d rejected=%d verified=%d%n", dependency == null ? "SDK" : dependency.binary(),
                            methods.templateCount(), accessHits.sum(), loopHits.sum(), templateMisses.sum(), templateVerified.sum());
            System.out.printf("Rote flows %s indexed=%d bound=%d rejected=%d verified=%d replayed=%d changed=%d calls=%d allocations=%d fields=%d bind_cpu_ns=%d%n",
                            dependency == null ? "SDK" : dependency.binary(), methods.flowCount(), flowBound.sum(), flowRejected.sum(), flowVerified.sum(), flowReplayed.sum(),
                            flowChanged.sum(), flowCalls.sum(), flowAllocations.sum(), flowFields.sum(), flowBindTime.sum());
        }
        if (dependency != null) {
            if (trace) {
                System.out.printf("Rote dependency %s captured=%d skipped=%d verified=%d%n", dependency.binary(), entries.size() - initialSize, hits.sum(), verified.sum());
            }
        } else if (output != null || verify || trace) {
            System.out.printf("Platform graph cache entries=%d eligible=%d skipped=%d bytes=%d unresolved=%d verified=%d stage=%s%n",
                            entries.size(), eligible.sum(), hits.sum(), bytes.sum(), missing.sum(), verified.sum(), finalGraphs ? "optimized" : "parser");
        }
        if (trace && dependency == null && (hostMismatches.sum() != 0 || parserMismatches.sum() != 0)) {
            System.out.printf("Platform graph configuration misses host=%d parser_or_bindings=%d%n", hostMismatches.sum(), parserMismatches.sum());
        }
        if (time && output == null && dependency == null) {
            String report = finalGraphs ? "Platform optimized graph CPU bind_ms=%d parse_optimize_encode_ms=%d replay_ms=%d%n" :
                            "Platform graph candidate CPU bind_ms=%d parse_ms=%d decode_ms=%d%n";
            System.out.printf(report,
                            bindTime.sum() / 1_000_000, parserTime.sum() / 1_000_000, decodeTime.sum() / 1_000_000);
        }
        if (trace && !scalarMethods.isEmpty()) {
            System.out.printf("Rote scalar analysis summaries=%d%n", summaries.sum());
        }
        if (trace && !accessMethods.isEmpty()) {
            System.out.printf("Rote access analysis summaries=%d%n", accessSummaries.sum());
        }
        if (trace && localArchive != null) {
            System.out.printf("Rote local analysis %s summaries=%d replayed=%d%n", dependency == null ? "SDK" : dependency.binary(), localSummaries.size(), localReplays.sum());
        }
        localMethods.clear();
        localSummaries.clear();
        flowBindings.clear();
        methods = null;
        accessMethods.clear();
        scalarMethods.clear();
        owners.clear();
        entries.clear();
        dictionaries.clear();
        symbols.clear();
    }
}
