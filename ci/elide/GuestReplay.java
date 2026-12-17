import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;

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

    public static void main(String[] args) {
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build()) {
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
