import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import com.oracle.graal.python.runtime.PythonClock;
import com.oracle.truffle.api.debug.Breakpoint;
import com.oracle.truffle.api.debug.Debugger;
import com.oracle.truffle.js.api.JSClock;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

/** Run with java -cp "$CLASSPATH" ci/elide/GuestReplay.java using matching GraalJS, GraalPy and Truffle builds. */
public final class GuestReplay {
    private static final long EPOCH = 1_700_000_000_000_000_000L;

    private static Context create(Engine engine, HostEffects effects, AtomicInteger seeds, ByteArrayOutputStream output) {
        // A live read on restart would give a different answer. Journal the origin once.
        long origin = effects.scalar(0, () -> EPOCH + seeds.get() * 1_000_000_000L);
        AtomicLong elapsed = new AtomicLong();
        JSClock js = new JSClock() {
            public long epochNanos() {
                return origin + elapsed.get();
            }

            public long monotonicNanos() {
                return elapsed.get();
            }
        };
        PythonClock python = new PythonClock() {
            public long epochNanos() {
                return js.epochNanos();
            }

            public long monotonicNanos() {
                return js.monotonicNanos();
            }

            public void sleepNanos(long nanos) {
                elapsed.addAndGet(nanos);
            }
        };
        var builder = Context.newBuilder("js", "python").engine(engine).allowAllAccess(true).out(effects.outputStream((byte) 1, output));
        return python.createContext(builder, () -> effects.scalar(2, seeds::incrementAndGet),
                        b -> js.createContext(b, () -> effects.scalar(1, seeds::incrementAndGet)));
    }

    private static void exercise(Engine engine, String language, String program) {
        Source source = Source.newBuilder(language, program, "rewind." + language).buildLiteral();
        var execution = new ReplayExecution(engine, 256);
        var identity = new Recording.Identity(source.getName(), "guest", engine.getVersion());
        var writer = new Recording.Writer(identity, 1024 * 1024);
        var effects = HostEffects.record(writer);
        var output = new ByteArrayOutputStream();
        var stops = new ArrayList<Integer>();
        var samples = new ArrayList<String>();
        var seeds = new AtomicInteger();
        var attempts = new AtomicInteger();
        var debugger = engine.getInstruments().get("debugger").lookup(Debugger.class);
        try (var session = debugger.startSession(event -> {
            if (!execution.shouldStop(event)) {
                return;
            }
            int line = event.getSourceSection().getStartLine();
            stops.add(line);
            if (line == 7) {
                samples.add(event.getTopStackFrame().getScope().getDeclaredValue("sample").toDisplayString());
            }
            if (stops.size() == 2 && !execution.stepBack(event)) {
                throw new AssertionError("Step back failed");
            }
            if (stops.size() == 3 && !execution.reverseContinue(event)) {
                throw new AssertionError("Reverse continue failed");
            }
        })) {
            for (int line : new int[]{5, 7}) {
                session.install(Breakpoint.newBuilder(source.getURI()).lineIs(line).build());
            }
            execution.runWithContextFactory(effects, shared -> {
                attempts.incrementAndGet();
                return create(shared, effects, seeds, output);
            }, context -> context.eval(source));
        }
        byte[] bytes = writer.finish().toByteArray();
        var playback = HostEffects.replay(Recording.read(bytes, identity).cursor());
        try (Context context = create(engine, playback, seeds, output)) {
            context.eval(source);
        }
        playback.verifyComplete();
        if (!stops.equals(List.of(5, 7, 6, 5, 7)) || attempts.get() != 3 || samples.size() != 2 || !samples.get(0).equals(samples.get(1)) ||
                        output.toString().lines().count() != 1 || !output.toString().startsWith("1700000000") || seeds.get() != (language.equals("js") ? 1 : 2)) {
            throw new AssertionError(language + " stops=" + stops + " samples=" + samples + " seeds=" + seeds + " output=" + output);
        }
        System.out.println(language + " stops=" + stops + " samples=" + samples + " bytes=" + bytes.length);
    }

    private static void durable(Engine engine, String[] args) throws IOException {
        if (args.length < 3 || args.length > 4 || !List.of("save", "resume").contains(args[0]) || !List.of("js", "python").contains(args[1])) {
            throw new IllegalArgumentException("Usage: GuestReplay [save|resume js|python path [input]]");
        }
        boolean save = args[0].equals("save");
        String language = args[1];
        boolean js = language.equals("js");
        Path file = Path.of(args[2]);
        int input = args.length == 4 ? Integer.parseInt(args[3]) : 2;
        String program = js ? """
                        const state = {};
                        state.self = state;
                        function outer(pause, sleep) {
                            const alias = state;
                            alias.value = pause(1);
                            function inner() {
                                sleep(1);
                                const before = Date.now(), sample = Math.random();
                                print("prefix");
                                const fresh = pause(2);
                                if (alias !== state || alias.self !== state) throw Error("broken alias");
                                alias.self.value += fresh;
                                sleep(2);
                                return [before, Date.now(), sample, Math.random()];
                            }
                            const result = inner();
                            print("suffix " + state.value);
                            return result;
                        }
                        """ : """
                        import random, time
                        state = {}
                        state['self'] = state
                        def outer(pause, sleep):
                            alias = state
                            alias['value'] = pause(1)
                            def inner():
                                sleep(1)
                                before, sample = time.time_ns() // 1_000_000, random.random()
                                print('prefix', flush=True)
                                fresh = pause(2)
                                assert alias is state and alias['self'] is state
                                alias['self']['value'] += fresh
                                sleep(2)
                                return [before, time.time_ns() // 1_000_000, sample, random.random()]
                            result = inner()
                            print('suffix', state['value'], flush=True)
                            return result
                        """;
        var identity = new Recording.Identity("durable." + language, program, engine.getVersion());
        int limit = 1024 * 1024;
        var effects = save ? HostEffects.record(new Recording.Writer(identity, limit)) : HostEffects.restore(file, identity, limit);
        var live = new ArrayList<Long>();
        ProxyExecutable pause = values -> {
            long id = values[0].asLong();
            try {
                return effects.checkpoint(id, file, () -> {
                    live.add(id);
                    return id == 1 ? 40 : input;
                });
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        // Poison live clock and seed reads on restore. Both must come from the recorded prefix.
        var seeds = new AtomicInteger(save ? 0 : 99);
        var output = new ByteArrayOutputStream();
        try (Context context = create(engine, effects, seeds, output)) {
            context.eval(language, program);
            var sleep = context.eval("python", "__import__('time').sleep");
            var result = context.getBindings(language).getMember("outer").execute(pause, sleep);
            var expectedJS = new SplittableRandom(1);
            var expectedPython = js ? null : context.eval("python", "random.Random(2).random");
            for (int i = 0; i < 2; i++) {
                double sample = js ? expectedJS.nextDouble() : expectedPython.execute().asDouble();
                if (result.getArrayElement(i).asLong() != EPOCH / 1_000_000 + 1000 + i * 2000 || result.getArrayElement(i + 2).asDouble() != sample) {
                    throw new AssertionError("Clock or random sequence diverged at sample " + i + ": " + result);
                }
            }
        }
        effects.verifyComplete();
        String suffix = "suffix " + (40L + input);
        if (!live.equals(save ? List.of(1L, 2L) : List.of(2L)) || seeds.get() != (save ? (js ? 1 : 2) : 99) ||
                        !output.toString().lines().toList().equals(save ? List.of("prefix", suffix) : List.of(suffix))) {
            throw new AssertionError(language + " live=" + live + " seeds=" + seeds + " output=" + output);
        }
        System.out.println(args[0] + " " + language + " " + suffix + " live=" + live);
    }

    public static void main(String[] args) throws IOException {
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build()) {
            if (args.length != 0) {
                durable(engine, args);
                return;
            }
            exercise(engine, "js", """
                            function main() {
                                let stamp = Date.now();
                                let sample = Math.random();
                                print(stamp, sample);
                                let again = Math.random();
                                let sum = sample + again;
                                let end = sum + 1;
                            }
                            main();
                            """);
            exercise(engine, "python", """
                            def main():
                                import random, time
                                sample = random.random()
                                print(time.time_ns(), sample, flush=True)
                                time.sleep(10)
                                again = random.random()
                                assert time.time_ns() == 1700000010000000000
                            main()
                            """);
        }
    }
}
