import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import com.oracle.truffle.api.debug.Breakpoint;
import com.oracle.truffle.api.debug.Debugger;
import com.oracle.truffle.api.debug.SuspendedEvent;
import com.oracle.truffle.tools.replay.ReplayExecution;
import com.oracle.truffle.tools.replay.recording.HostEffects;
import com.oracle.truffle.tools.replay.recording.Recording;

/** Compare entry replay and bounded checkpoints on the same guest turns and debugger actions. */
public final class ReplaySeek {
    private static final String JS = """
                    function turn(i, total, input, last) {
                        const alias = {value: total};
                        const state = alias;
                        alias.value += input;
                        if (i === 0 || i === last) {
                            const selected = state.value;
                        }
                        return state.value;
                    }
                    """;
    private static final String PYTHON = """
                    def turn(i, total, input, last):
                        alias = {'value': total}
                        state = alias
                        alias['value'] += input
                        if i == 0 or i == last:
                            selected = state['value']
                        return state['value']
                    """;

    private final Engine engine;
    private final Source source;
    private final ReplayExecution execution;
    private final int turns;
    private final int warmup;
    private final long[] seek;
    private final long[] restore;
    private final long[] save;
    private int samples;
    private int firstStops;
    private int saves;
    private long cold;
    private long started;
    private long firstPosition;
    private long lastPosition;
    private long restoredAt;
    private boolean reversing;

    private ReplaySeek(Engine engine, String language, int turns, int warmup, int count) {
        this.engine = engine;
        this.source = Source.newBuilder(language, language.equals("js") ? JS : PYTHON, "turn." + language).buildLiteral();
        this.execution = new ReplayExecution(engine, 16);
        this.turns = turns;
        this.warmup = warmup;
        this.seek = new long[count];
        this.restore = new long[count];
        this.save = new long[turns];
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private void stop(SuspendedEvent event) {
        if (!execution.shouldStop(event)) {
            return;
        }
        long now = System.nanoTime();
        int line = event.getSourceSection().getStartLine();
        var scope = event.getTopStackFrame().getScope();
        while (scope != null && scope.getDeclaredValue("i") == null) {
            scope = scope.getParent();
        }
        check(scope != null, "Missing locals at line " + line);
        int i = scope.getDeclaredValue("i").asInt();
        int value = scope.getDeclaredValue("total").asInt();
        check(value == i, "Stale state at turn " + i);
        if (i == 0) {
            check(line == 6 && firstStops++ < 2, line);
            if (firstStops == 1) {
                firstPosition = execution.position();
                check(!execution.reverseContinue(event), "invented an earlier breakpoint");
            } else {
                check(execution.position() == firstPosition, execution.position());
            }
            return;
        }
        check(i == turns - 1, i);
        if (line == 5) {
            check(reversing && execution.position() == lastPosition - 1, execution.position());
            if (samples == 0) {
                cold = now - started;
            } else if (samples > warmup) {
                int index = samples - warmup - 1;
                seek[index] = now - started;
                restore[index] = restoredAt - started;
            }
            samples++;
            reversing = false;
        } else {
            check(line == 6 && !reversing, line);
            if (lastPosition == 0) {
                lastPosition = execution.position();
            }
            check(lastPosition == execution.position(), execution.position());
            if (samples <= warmup + seek.length) {
                reversing = true;
                started = System.nanoTime();
                check(execution.stepBack(event), "stepBack failed");
            } else if (firstStops == 1) {
                check(execution.reverseContinue(event), "reverseContinue failed");
            }
        }
    }

    private void run(int interval, int budget) {
        var id = new Recording.Identity("turn", source.getLanguage(), engine.getVersion());
        var writer = new Recording.Writer(id, 1024 + Math.multiplyExact(turns, 9));
        var effects = HostEffects.record(writer);
        AtomicInteger reads = new AtomicInteger();
        try (var session = Debugger.find(engine).startSession(this::stop)) {
            session.install(Breakpoint.newBuilder(source.getURI()).lineIs(6).build());
            execution.runWithCheckpoints(effects, shared -> {
                Context context = Context.newBuilder(source.getLanguage()).engine(shared).build();
                try {
                    context.eval(source);
                    return context;
                } catch (Throwable failure) {
                    context.close();
                    throw failure;
                }
            }, Math.max(1, interval), budget, (context, bytes) -> {
                // This reducer has no hidden state between calls. Save the next turn and total.
                ByteBuffer state = bytes == null ? ByteBuffer.allocate(8) : ByteBuffer.wrap(bytes);
                Value turn = context.getBindings(source.getLanguage()).getMember("turn");
                int begin = state.getInt(0);
                int total = state.getInt(4);
                check(effects.position() == begin, effects.position());
                restoredAt = System.nanoTime();
                for (int i = begin; i < turns; i++) {
                    long input = effects.scalar(0, () -> {
                        reads.incrementAndGet();
                        return 1;
                    });
                    total = turn.execute(i, total, input, turns - 1).asInt();
                    check(total == i + 1, total);
                    state.putInt(0, i + 1).putInt(4, total);
                    long start = System.nanoTime();
                    if (execution.checkpoint(state::array)) {
                        save[saves++] = System.nanoTime() - start;
                    }
                }
            });
        }
        var stats = execution.checkpointStats();
        check(firstStops == 2 && samples == warmup + seek.length + 1, samples);
        check(reads.get() == turns && effects.position() == turns, reads);
        check(stats.peakBytes() <= budget && stats.captures() == saves, stats);
        check(stats.entrySeeks() + stats.restores() == samples + 1 && stats.entrySeeks() > 0, stats);
        if (budget > 0) {
            check(stats.restores() == samples && stats.skippedStatements() > 0, stats);
        }
        Arrays.sort(seek);
        Arrays.sort(restore);
        Arrays.sort(save, 0, saves);
        System.out.printf(Locale.ROOT, "%s turns=%d statements=%d interval=%d warmup=%d samples=%d trace=%d cold-us=%d seek-us-p50/p95=%d/%d setup-us-p50=%d capture-us-p50/p95=%d/%d %s%n",
                        source.getLanguage(), turns, execution.position(), interval, warmup, seek.length, writer.finish().toByteArray().length, cold / 1000,
                        micros(seek, seek.length, 50), micros(seek, seek.length, 95), micros(restore, restore.length, 50), micros(save, saves, 50), micros(save, saves, 95), stats);
    }

    private static long micros(long[] times, int size, int percentile) {
        return size == 0 ? 0 : times[(int) Math.ceil(size * (percentile / 100.0)) - 1] / 1000;
    }

    public static void main(String[] args) {
        int turns = Integer.getInteger("replay.turns", 256);
        int warmup = Integer.getInteger("replay.warmup", 0);
        int count = Integer.getInteger("replay.samples", 2);
        check(turns >= 256 && warmup >= 0 && count > 0, "Invalid workload");
        for (String language : args.length > 0 ? new String[]{args[0]} : new String[]{"js", "python"}) {
            for (int interval : args.length > 1 ? new int[]{Integer.parseInt(args[1])} : new int[]{0, 64, 512}) {
                try (Engine engine = Engine.create()) {
                    new ReplaySeek(engine, language, turns, warmup, count).run(interval, interval == 0 ? 0 : 4096);
                }
            }
        }
    }
}
