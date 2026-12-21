import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Separate diagnostic launches only. Read the kernel's current RSS after completed work. */
final class RssProbe {
    private RssProbe() {
    }

    static void afterWork() throws IOException {
        if (!Boolean.getBoolean("bench.rss")) {
            return;
        }
        try (BufferedReader input = Files.newBufferedReader(Path.of("/proc/self/smaps_rollup"))) {
            System.gc();
            String line;
            while ((line = input.readLine()) != null) {
                if (line.startsWith("Rss:")) {
                    System.err.println("bench.rss " + line);
                    return;
                }
            }
            throw new IOException("No RSS in smaps_rollup");
        }
    }
}
