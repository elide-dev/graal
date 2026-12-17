import java.io.IOException;
import java.nio.file.Path;
import java.util.function.LongUnaryOperator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import com.oracle.graal.python.runtime.PythonClock;
import com.oracle.svm.truffle.checkpoint.GuestCheckpoint;
import com.oracle.truffle.js.api.JSClock;

/** The executable runs each stage in a new process. The source must only run in the first one. */
public final class GuestCheckpointTest {
    private static final int BUDGET = 64 * 1024 * 1024;
    private static boolean restoring;

    private static final class Clock implements PythonClock {
        private long elapsed;

        public long epochNanos() {
            return 1_700_000_000_000_000_000L + elapsed;
        }

        public long monotonicNanos() {
            return elapsed;
        }

        public void sleepNanos(long nanos) {
            elapsed += nanos;
        }
    }

    private static GuestCheckpoint create(String language) {
        boolean python = language.equals("python");
        Clock clock = new Clock();
        JSClock js = new JSClock() {
            public long epochNanos() {
                return clock.epochNanos();
            }

            public long monotonicNanos() {
                return clock.monotonicNanos();
            }
        };
        return GuestCheckpoint.create(language, engine -> {
            if (python) {
                engine.option("python.PosixModuleBackend", "java");
            }
        }, builder -> python ? clock.createContext(builder.option("python.NoAsyncActions", "true").allowNativeAccess(false), () -> 42L)
                        : js.createContext(builder, () -> 42L),
                        (context, pause) -> execute(context, pause, language, clock));
    }

    private static long execute(Context context, LongUnaryOperator pause, String language, Clock clock) {
        if (restoring) {
            throw new AssertionError("Program restarted from entry");
        }
        context.getBindings(language).putMember("pause", (ProxyExecutable) arguments -> {
            long input = pause.applyAsLong(arguments[0].asLong());
            clock.sleepNanos(1_000_000_000L);
            return input;
        });
        long result;
        if (language.equals("js")) {
            result = context.eval(language, """
                            const state = {value: 42};
                            state.self = state;
                            function outer(alias) {
                                function inner() {
                                    const local = 17;
                                    if (Math.random() !== 0.7415648787718233) throw Error('first draw');
                                    alias.value += pause(alias.value);
                                    if (Math.random() !== 0.1599103928769201 || Date.now() !== 1700000001000) throw Error('second draw');
                                    alias.value += pause(alias.value);
                                    if (Date.now() !== 1700000002000 || alias.self !== state) throw Error('state');
                                    return state.value + local;
                                }
                                return inner();
                            }
                            outer(state);
                            """).asLong();
        } else {
            context.eval(language, """
                            import time, random
                            state = {'value': 42}
                            state['self'] = state
                            def outer(alias):
                                def inner():
                                    local = 17
                                    assert random.random() == 0.6394267984578837
                                    alias['value'] += pause(alias['value'])
                                    assert random.random() == 0.025010755222666936
                                    assert time.time_ns() == 1700000001000000000
                                    alias['value'] += pause(alias['value'])
                                    assert time.time_ns() == 1700000002000000000
                                    assert alias['self'] is state
                                    return state['value'] + local
                                return inner()
                            answer = outer(state)
                            """);
            result = context.getBindings(language).getMember("answer").asLong();
        }
        if (context.eval(language, "6 * 7").asInt() != 42) {
            throw new AssertionError("Unusable context");
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        String language = args[0];
        String id = "fixture-v1/" + language;
        restoring = !args[1].equals("new");
        long start = System.nanoTime();
        if (restoring) {
            try {
                GuestCheckpoint.restore(Path.of(args[1]), "fixture-v2/" + language, BUDGET);
                throw new AssertionError("Wrong program accepted");
            } catch (IOException expected) {
                // Check before mapping, so that a compatible file can still be loaded.
            }
        }
        try (GuestCheckpoint task = restoring ? GuestCheckpoint.restore(Path.of(args[1]), id, BUDGET) : create(language)) {
            long loaded = System.nanoTime();
            System.gc();
            long input = Long.parseLong(args[2]);
            long previous = restoring ? task.marker() : 42;
            long position = task.position();
            long result = task.resume(input);
            if (task.isDone()) {
                if (position != 2 || result != previous + input + 17) {
                    throw new AssertionError("Incorrect final result " + result);
                }
                System.out.println(language + " done=" + result + " loaded-us=" + (loaded - start) / 1000);
                return;
            }
            if (task.position() != position + 1 || result != previous + input || args.length != 4) {
                throw new AssertionError("Unexpected checkpoint " + result);
            }
            long saving = System.nanoTime();
            long bytes = task.save(Path.of(args[3]), id, BUDGET);
            long saved = System.nanoTime();
            if (position == 0) {
                try {
                    task.save(Path.of(args[3]), id, 128 * 1024);
                    throw new AssertionError("Accepted an oversized checkpoint");
                } catch (IOException expected) {
                    // The previously saved file must still be usable in a fresh process.
                }
            }
            // Mutate the original after capture. The new process must start from the saved state.
            if (task.resume(99) != result + 99 + (position == 1 ? 17 : 0)) {
                throw new AssertionError("Unexpected mutation");
            }
            System.out.println(language + " position=" + (position + 1) + " marker=" + result + " bytes=" + bytes +
                            " save-us=" + (saved - saving) / 1000 + " loaded-us=" + (loaded - start) / 1000);
        }
    }
}
