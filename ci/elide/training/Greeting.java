// The released Crema launchers load this exact class and call Supplier.get().
public final class Greeting implements java.util.function.Supplier<String> {
    private final int[][] ring = new int[256][];

    private int packet(int index, int state) {
        int[] payload = new int[128];
        for (int i = 0; i < payload.length; i++) {
            state = state * 1664525 + 1013904223;
            payload[i] = state >>> 8;
        }
        int slot = index & 255;
        int[] old = ring[slot];
        ring[slot] = payload;
        return state ^ (old == null ? 0 : old[index >>> 8 & 127]);
    }

    private int batch() {
        for (int i = 0; i < ring.length; i++) {
            ring[i] = null;
        }
        int state = 42;
        for (int i = 0; i < 8192; i++) {
            state = packet(i, state);
        }
        return state;
    }

    public String get() {
        String mode = System.getProperty("workload");
        int seconds = "soak".equals(mode) ? 30 : "trace".equals(mode) ? 1 : 0;
        long start = System.nanoTime();
        int batches = 0;
        do {
            if (batch() != 1665432001) {
                return "invalid";
            }
            batches++;
        } while (seconds == 0 ? batches < 8 : System.nanoTime() - start < seconds * 1000000000L);
        return Integer.toString(batches);
    }
}
