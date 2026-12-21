import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** A timed stream per virtual thread, with two generations of state live across parks. */
public final class Sessions {
    static final int CLIENTS = 4096;
    static final int WARMUP = 8;
    static final long PERIOD = 50_000_000L;
    static final int WORDS = 2048;

    private final CountDownLatch ready = new CountDownLatch(CLIENTS);
    private final CountDownLatch go = new CountDownLatch(1);
    private final CountDownLatch done = new CountDownLatch(CLIENTS);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final long[] latencies;
    private final int rounds;
    private long start;

    Sessions(int rounds) {
        this.rounds = rounds;
        latencies = new long[CLIENTS * rounds];
    }

    private void serve(int id) {
        ready.countDown();
        try {
            if (!Thread.currentThread().isVirtual()) {
                throw new AssertionError("expected a virtual thread");
            }
            go.await();
            int[][] history = new int[2][];
            long due = start + PERIOD * id / CLIENTS;
            for (int tick = 0; tick < WARMUP + rounds; tick++, due += PERIOD) {
                long remaining;
                while ((remaining = due - System.nanoTime()) > 0) {
                    LockSupport.parkNanos(remaining);
                }
                int seq = tick * CLIENTS + id;
                int slot = tick & 1;
                if (tick >= 2) {
                    check(history[slot], seq - 2 * CLIENTS);
                }
                int[] update = new int[WORDS];
                Arrays.fill(update, seq);
                history[slot] = update;
                if (tick >= WARMUP) {
                    latencies[seq - WARMUP * CLIENTS] = System.nanoTime() - due;
                }
            }
            for (int tick = WARMUP + rounds - 2; tick < WARMUP + rounds; tick++) {
                check(history[tick & 1], tick * CLIENTS + id);
            }
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        } finally {
            done.countDown();
        }
    }

    private static void check(int[] data, int expected) {
        for (int i = 0; i < WORDS; i += 16) {
            if (data[i] != expected) {
                throw new AssertionError("corrupt session state");
            }
        }
    }

    private long percentile(int percent) {
        return latencies[(int) ((latencies.length * (long) percent + 99) / 100) - 1];
    }

    private void run(boolean training) throws InterruptedException {
        for (int i = 0; i < CLIENTS; i++) {
            int id = i;
            Thread.startVirtualThread(() -> serve(id));
        }
        ready.await();
        start = System.nanoTime() + PERIOD;
        go.countDown();
        done.await();
        long elapsed = System.nanoTime() - (start + WARMUP * PERIOD);
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        if (training) {
            System.out.println("sessions ok");
            return;
        }
        Arrays.sort(latencies);
        int missed = 0;
        for (long ns : latencies) {
            if (ns >= PERIOD) {
                missed++;
            }
        }
        System.out.println("{\"sessions\":" + CLIENTS + ",\"updates\":" + latencies.length +
                        ",\"elapsed_ns\":" + elapsed + ",\"period_ns\":" + PERIOD +
                        ",\"p50_ns\":" + percentile(50) + ",\"p99_ns\":" + percentile(99) +
                        ",\"max_ns\":" + latencies[latencies.length - 1] + ",\"missed\":" + missed + "}");
    }

    public static void main(String[] args) throws Exception {
        boolean training = Boolean.getBoolean("sessions.training");
        new Sessions(training ? 8 : 48).run(training);
        RssProbe.afterWork();
    }
}
