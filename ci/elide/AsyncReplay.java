import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.tools.dap.replay.ReplayController;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.TimelineInstrument;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

/** Deterministic async failure for check-async-replay.sh. Source lines 6–14 are DAP test locations. */
public final class AsyncReplay {
    private static final String JS = """
                    async function run(start, write, turns) {
                        const state = {value: 10};
                        const alias = state;
                        const first = new Promise(resolve => start(1, resolve));
                        const second = new Promise(resolve => start(2, resolve));
                        const later = await second;
                        alias.value += later;
                        const earlier = await first;
                        state.value += earlier;
                        for (let i = 0; i < turns; i++) {
                            alias.value++;
                        }
                        write(alias.value);
                        throw new Error("fixture failure " + state.value);
                    }
                    """;
    private static final String PYTHON = """
                    async def run(start, write, turns):
                        state = State()
                        alias = state
                        first = Request(start(1))
                        second = Request(start(2))
                        later = await second
                        alias.value += later
                        earlier = await first
                        state.value += earlier
                        for i in range(turns):
                            alias.value += 1

                        write(alias.value)
                        raise RuntimeError("fixture failure " + str(state.value))

                    def begin(task):
                        return task.send(None)

                    class State:
                        def __init__(self):
                            self.value = 10

                    class Request:
                        def __init__(self, request):
                            self.request = request
                        def __await__(self):
                            return (yield self.request)
                    """;
    private static final int LIMIT = 1 << 20;
    private static final int HISTORY = 4096;
    private static final com.sun.management.ThreadMXBean ALLOCATIONS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private final Source source;
    private final boolean js;
    private final int turns;
    private final Recording.Identity identity;

    private AsyncReplay(Engine engine, String language, int turns) {
        this.js = language.equals("js");
        this.turns = turns;
        String name = js ? "failure.js" : "failure.py";
        String code = js ? JS : PYTHON;
        source = Source.newBuilder(language, code, name).uri(URI.create("file:///fixture/" + name)).buildLiteral();
        String build = System.getProperty("replay.build");
        check(build != null && !build.isBlank(), "Missing replay.build fingerprint");
        identity = new Recording.Identity(name + "#" + turns, code, engine.getVersion() + "/" + build);
    }

    private Context context(Engine engine) {
        var builder = Context.newBuilder(source.getLanguage()).engine(engine);
        if (js) {
            builder.option("js.unhandled-rejections", "throw");
        }
        return builder.build();
    }

    private static void check(boolean ok, Object details) {
        if (!ok) {
            throw new AssertionError(details);
        }
    }

    private static long allocated() {
        return ALLOCATIONS.getCurrentThreadAllocatedBytes();
    }

    private static final class Host {
        final List<String> calls = new ArrayList<>();
        final ArrayDeque<HostEffects.Completion> pending = new ArrayDeque<>();
        final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        final boolean live;
        long effectBytes;

        Host(boolean live) {
            this.live = live;
        }

        void call(String action) {
            calls.add(action);
            check(live, "Unexpected live effect " + action);
        }
    }

    private void guest(Context context, HostEffects effects, Host host, boolean mismatch) {
        context.eval(source);
        long seedStart = allocated();
        long seed = effects.scalar(0, () -> {
            host.call("seed");
            return 610;
        });
        host.effectBytes += allocated() - seedStart;
        var random = new SplittableRandom(seed);
        Value[] resolvers = new Value[3];
        ProxyExecutable start = args -> {
            int id = args[0].asInt();
            byte[] request = ("start " + id).getBytes(StandardCharsets.UTF_8);
            try {
                long before = allocated();
                long result = effects.submit(request, () -> {
                    host.call("start" + id);
                    byte[] response = {(byte) random.nextInt(1, 25)};
                    host.pending.addFirst(new HostEffects.Completion(id, response, null));
                    return (long) id;
                });
                host.effectBytes += allocated() - before;
                check(result == id, result);
                if (js) {
                    resolvers[id] = args[1];
                }
                return id;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        ProxyExecutable write = args -> {
            int value = args[0].asInt();
            byte[] payload = ("write " + (mismatch ? value + 1 : value)).getBytes(StandardCharsets.UTF_8);
            try {
                long before = allocated();
                long written = effects.write(payload, () -> {
                    host.call("write" + value);
                    host.sink.writeBytes(payload);
                    return (long) payload.length;
                });
                host.effectBytes += allocated() - before;
                check(written == payload.length && value == 42 + turns, value);
                return null;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        Value task = context.getBindings(source.getLanguage()).getMember("run").execute(start, write, turns);
        int awaited = js ? 2 : context.getBindings("python").getMember("begin").execute(task).asInt();
        for (int expected = 2; expected >= 1; expected--) {
            try {
                long before = allocated();
                var next = effects.completion(() -> {
                    var event = host.pending.removeFirst();
                    host.call("complete" + event.requestId());
                    return event;
                });
                host.effectBytes += allocated() - before;
                check(next.requestId() == expected && awaited == expected, next);
                int value = Byte.toUnsignedInt(next.result()[0]);
                if (js) {
                    resolvers[expected].executeVoid(value);
                    awaited--;
                } else {
                    awaited = task.invokeMember("send", value).asInt();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        throw new AssertionError("Expected guest failure");
    }

    private Host run(Engine engine, ReplayExecution execution, HostEffects effects, boolean live, boolean mismatch) {
        Host host = new Host(live);
        try {
            if (execution == null) {
                try (Context context = context(engine)) {
                    guest(context, effects, host, mismatch);
                }
            } else {
                execution.runWithContextFactory(effects, this::context, c -> guest(c, effects, host, mismatch));
            }
            throw new AssertionError("Missing guest failure");
        } catch (PolyglotException e) {
            if (mismatch && e.isHostException() && e.asHostException() instanceof IllegalStateException && e.getMessage().contains("diverged at event")) {
                check(host.calls.isEmpty() && host.sink.size() == 0 && effects.position() == 11, host.calls);
                System.out.println("DIVERGED " + e.getMessage());
                return host;
            }
            if (mismatch || !e.isGuestException() || !e.getMessage().contains("fixture failure " + (42 + turns))) {
                throw e;
            }
        }
        effects.verifyComplete();
        check(host.sink.toString(StandardCharsets.UTF_8).equals(live ? "write " + (42 + turns) : ""), host.sink);
        check(host.calls.equals(live ? List.of("seed", "start1", "start2", "complete2", "complete1", "write" + (42 + turns)) : List.of()), host.calls);
        return host;
    }

    private void launch(Engine engine, Recording capture) throws IOException {
        var execution = new ReplayExecution(engine, HISTORY);
        var effects = HostEffects.replay(capture.cursor());
        var launcher = engine.getInstruments().get("dap").lookup(ReplayController.Launcher.class);
        launcher.start("127.0.0.1:0", new ReplayController() {
            private long seekStart;

            @Override
            public boolean prepareSeek(Command command, int threadId, SuspendedEvent event) {
                seekStart = System.nanoTime();
                return command == Command.STEP_BACK ? execution.stepBack(event) : execution.reverseContinue(event);
            }

            @Override
            public boolean shouldStop(SuspendedEvent event) {
                if (!execution.shouldStop(event)) {
                    return false;
                }
                if (seekStart != 0) {
                    System.out.println("SEEK " + (System.nanoTime() - seekStart));
                    seekStart = 0;
                }
                System.out.println("STOP " + event.getSourceSection().getStartLine() + " " + effects.position());
                return true;
            }
        });
        check(System.in.read() == 'x', "Expected start");
        var host = run(engine, execution, effects, false, false);
        System.out.println("REPLAYED " + (42 + turns) + " host=" + host.calls);
        check(System.in.read() == 'y', "Expected disconnect");
    }

    // Each sample includes a fresh context, execution, exception validation and context close.
    // Measure allocations inside the six host operations separately from the rest of the run.
    private void benchmark(Engine engine, String mode, byte[] recorded, int warmup, int samples) {
        var capture = Recording.read(recorded, identity);
        if (mode.equals("disabled")) {
            engine.getInstruments().get(TimelineInstrument.ID).lookup(TimelineInstrument.class);
        }
        boolean recording = mode.equals("recording");
        boolean replay = mode.equals("indexed");
        var execution = recording || replay ? new ReplayExecution(engine, HISTORY) : null;
        long[] durations = new long[samples];
        long[] allocations = new long[samples];
        long[] effects = new long[samples];
        long cold = 0;
        for (int i = -warmup - 1; i < samples; i++) {
            long before = allocated();
            long start = System.nanoTime();
            var writer = recording ? new Recording.Writer(identity, LIMIT) : null;
            var boundary = recording ? HostEffects.record(writer) : replay ? HostEffects.replay(capture.cursor()) : HostEffects.live();
            var host = run(engine, execution, boundary, !replay, false);
            byte[] bytes = recording ? writer.finish().toByteArray() : null;
            long elapsed = System.nanoTime() - start;
            long total = allocated() - before;
            check(!recording || Arrays.equals(bytes, recorded), "Recording changed");
            if (i == -warmup - 1) {
                cold = elapsed;
            } else if (i >= 0) {
                durations[i] = elapsed;
                effects[i] = host.effectBytes;
                allocations[i] = total;
            }
        }
        // Count the same program only after collecting the uninstrumented samples.
        if (execution == null) {
            execution = new ReplayExecution(engine, HISTORY);
            run(engine, execution, HostEffects.replay(capture.cursor()), false, false);
        }
        long statements = execution.position();
        check(statements > 0, "No statements");
        Arrays.sort(durations);
        Arrays.sort(allocations);
        Arrays.sort(effects);
        System.out.printf(Locale.ROOT, "%s %s turns=%d warmup=%d samples=%d cold-us=%d p50-us=%d p95-us=%d statements=%d " +
                        "bytes/run=%d bytes/statement=%.2f bytes/host-event=%.2f capture-bytes=%d%n",
                        source.getLanguage(), mode, turns, warmup, samples, cold / 1000, durations[(samples - 1) / 2] / 1000,
                        durations[(int) Math.ceil(0.95 * samples) - 1] / 1000, statements, allocations[(samples - 1) / 2],
                        (double) allocations[(samples - 1) / 2] / statements, effects[(samples - 1) / 2] / 6.0, recorded.length);
    }

    public static void main(String[] args) throws IOException {
        String mode = args[0];
        String language = args[1];
        Path path = Path.of(args[2]);
        int turns = Integer.parseInt(args[3]);
        check(List.of("js", "python").contains(language) && turns > 0, "Invalid guest or loop count");
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build()) {
            var fixture = new AsyncReplay(engine, language, turns);
            if (mode.equals("record")) {
                var writer = new Recording.Writer(fixture.identity, LIMIT);
                var execution = new ReplayExecution(engine, HISTORY);
                var host = fixture.run(engine, execution, HostEffects.record(writer), true, false);
                byte[] bytes = writer.finish().toByteArray();
                Files.write(path, bytes, StandardOpenOption.CREATE_NEW);
                System.out.println(language + " recorded failure=" + (42 + turns) + " bytes=" + bytes.length + " host=" + host.calls);
                return;
            }
            byte[] bytes = Files.readAllBytes(path);
            switch (mode) {
                case "debug" -> fixture.launch(engine, Recording.read(bytes, fixture.identity));
                case "mismatch" -> fixture.run(engine, new ReplayExecution(engine, HISTORY), HostEffects.replay(Recording.read(bytes, fixture.identity).cursor()), false, true);
                case "plain", "disabled", "recording", "indexed" -> fixture.benchmark(engine, mode, bytes, Integer.parseInt(args[4]), Integer.parseInt(args[5]));
                default -> throw new IllegalArgumentException(mode);
            }
        }
    }
}
