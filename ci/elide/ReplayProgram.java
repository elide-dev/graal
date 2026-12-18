import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import com.oracle.graal.python.runtime.PythonClock;
import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.js.api.JSClock;
import com.oracle.truffle.tools.dap.replay.ReplayController;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.recording.CheckpointStore;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

/** Development launcher for a trusted, single-threaded guest. Run with replay-program.sh. */
public final class ReplayProgram {
    private static final int LIMIT = 64 * 1024 * 1024;
    private static final int HISTORY = 65_536;
    private static final int DIGEST_SIZE = 32;

    private record Capture(byte[] outcome, Recording recording) {
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static void fingerprint(MessageDigest build, Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Expected a regular file in the launcher or classpath: " + file);
        }
        try (var input = new DigestInputStream(Files.newInputStream(file), digest())) {
            input.transferTo(OutputStream.nullOutputStream());
            build.update(input.getMessageDigest().digest());
        }
    }

    private static Recording.Identity identity(Engine engine, Path path, String code) throws IOException {
        // Fork revisions can share the engine version string. Match the actual ordered artifacts.
        MessageDigest build = digest();
        fingerprint(build, Path.of(System.getProperty("jdk.launcher.sourcefile")));
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            fingerprint(build, Path.of(entry));
        }
        String runtime = engine.getVersion() + "/" + Runtime.version() + "/" + HexFormat.of().formatHex(build.digest());
        return new Recording.Identity(path.toString(), HexFormat.of().formatHex(digest().digest(code.getBytes(StandardCharsets.UTF_8))), runtime);
    }

    private static Context context(Engine engine, String language, HostEffects effects, boolean record) {
        InputStream input = effects.inputStream(record ? System.in : InputStream.nullInputStream());
        var builder = Context.newBuilder(language).engine(engine).allowHostAccess(HostAccess.NONE).allowIO(IOAccess.NONE)
                        .in(input)
                        .out(effects.outputStream((byte) 1, record ? System.out : OutputStream.nullOutputStream()))
                        .err(effects.outputStream((byte) 2, record ? System.err : OutputStream.nullOutputStream()));
        LongSupplier seed = () -> effects.scalar(0, () -> ThreadLocalRandom.current().nextLong());
        JSClock clock = new JSClock() {
            public long epochNanos() {
                return effects.scalar(1, () -> System.currentTimeMillis() * 1_000_000L);
            }

            public long monotonicNanos() {
                return effects.scalar(2, System::nanoTime);
            }
        };
        if (language.equals("js")) {
            Context context = clock.createContext(builder.option("js.unhandled-rejections", "throw"), seed);
            try {
                // Expose only the captured input stream, without enabling shell builtins.
                var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                context.getBindings("js").putMember("readline", (ProxyExecutable) args -> {
                    try {
                        return reader.readLine();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                return context;
            } catch (RuntimeException | Error failure) {
                context.close();
                throw failure;
            }
        }
        PythonClock python = new PythonClock() {
            private long elapsed;

            public long epochNanos() {
                return clock.epochNanos() + elapsed;
            }

            public long monotonicNanos() {
                return clock.monotonicNanos() + elapsed;
            }

            public void sleepNanos(long nanos) {
                elapsed = Math.addExact(elapsed, nanos);
            }
        };
        return python.createContext(builder, seed);
    }

    private static void debug(Engine engine, ReplayExecution execution, int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid loopback port " + port);
        }
        engine.getInstruments().get("dap").lookup(ReplayController.Launcher.class).start("127.0.0.1:" + port, new ReplayController() {
            @Override
            public boolean prepareSeek(Command command, int threadId, SuspendedEvent event) {
                return command == Command.STEP_BACK ? execution.stepBack(event) : execution.reverseContinue(event);
            }

            @Override
            public boolean shouldStop(SuspendedEvent event) {
                return execution.shouldStop(event);
            }
        });
    }

    private static int run(String[] args) throws IOException {
        boolean record = args.length > 0 && args[0].equals("record");
        boolean debug = args.length > 0 && args[0].equals("debug");
        if ((args.length != 3 && !(debug && args.length == 4)) || !(record || debug || args[0].equals("replay"))) {
            throw new IllegalArgumentException("Use replay-program.sh record|replay|debug FILE.js|FILE.py CAPTURE [debug-port]");
        }
        Path path = Path.of(args[1]).toRealPath();
        Path file = Path.of(args[2]);
        if (record && Files.exists(file)) {
            throw new IOException("Choose a new capture path. File already exists: " + file);
        }
        String name = path.getFileName().toString();
        String language = name.endsWith(".js") ? "js" : name.endsWith(".py") ? "python" : null;
        if (language == null) {
            throw new IllegalArgumentException("Use a .js or .py source file");
        }
        String code = Files.readString(path);
        Source source = Source.newBuilder(language, path.toFile()).content(code).build();
        try (Engine engine = Engine.newBuilder(language).useSystemProperties(false).option("engine.WarnInterpreterOnly", "false").build()) {
            var identity = identity(engine, path, code);
            var writer = record ? new Recording.Writer(identity, LIMIT) : null;
            Capture capture = record ? null : CheckpointStore.load(file, LIMIT + DIGEST_SIZE, (input, size) -> {
                if (size < DIGEST_SIZE) {
                    throw new IOException("Missing capture outcome");
                }
                return new Capture(input.readNBytes(DIGEST_SIZE), Recording.read(input.readNBytes(size - DIGEST_SIZE), identity));
            });
            var effects = record ? HostEffects.record(writer) : HostEffects.replay(capture.recording().cursor());
            var execution = new ReplayExecution(engine, HISTORY);
            if (debug) {
                debug(engine, execution, args.length == 4 ? Integer.parseInt(args[3]) : 0);
            }
            String failure = null;
            try {
                execution.runWithContextFactory(effects, shared -> context(shared, language, effects, record), context -> context.eval(source));
            } catch (PolyglotException e) {
                if (!e.isGuestException() || e.isCancelled() || e.isInterrupted()) {
                    throw e;
                }
                var location = e.getSourceLocation();
                for (var frame : e.getPolyglotStackTrace()) {
                    var section = frame.getSourceLocation();
                    if (frame.isGuestFrame() && section != null && name.equals(section.getSource().getName())) {
                        location = section;
                        break;
                    }
                }
                failure = name + (location == null ? "" : ":" + location.getStartLine()) + ": " + e.getMessage();
            }
            effects.verifyComplete();
            byte[] outcome = digest().digest((failure == null ? "success" : failure).getBytes(StandardCharsets.UTF_8));
            if (record) {
                Recording recording = writer.finish();
                CheckpointStore.save(file, output -> {
                    output.write(outcome);
                    output.write(recording.toByteArray());
                });
                System.err.println("Recorded " + file + " (" + effects.position() + " events)");
            } else if (!Arrays.equals(capture.outcome(), outcome)) {
                throw new IllegalStateException("Replay outcome differs from capture");
            }
            if (failure != null) {
                System.err.println(failure);
                return 1;
            }
            return 0;
        }
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (IOException | RuntimeException e) {
            System.err.println("Replay launcher: " + e.getMessage());
            System.exit(2);
        }
    }
}
