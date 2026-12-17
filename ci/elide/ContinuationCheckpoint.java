import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import com.oracle.svm.core.auximage.AuxiliaryImageBuilder;
import com.oracle.svm.core.auximage.AuxiliaryImageLoader;

import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;

/**
 * Native Image smoke test for three successive saves and resumes in separate processes of the
 * same executable. Run with arguments "new a", "a b", "b c", and "c" in an empty directory.
 */
public final class ContinuationCheckpoint implements Runnable {
    private static final ContinuationScope SCOPE = new ContinuationScope("checkpoint");
    private final Continuation continuation = new Continuation(SCOPE, this);
    private int value = 42;
    private int step;

    @Override
    public void run() {
        // The only reference to this mutable array across yields is in a suspended frame.
        int[] local = {value + 3};
        for (int i = 0; i < 3; i++) {
            value += 7;
            step++;
            if (!Continuation.yield(SCOPE) || step != i + 1) {
                throw new AssertionError("Failed to resume at step " + step);
            }
            value += local[0] + i;
            local[0] *= 2;
        }
    }

    public static void main(String[] args) throws Exception {
        var task = args[0].equals("new") ? new ContinuationCheckpoint() : AuxiliaryImageLoader.load(args[0]).lookup(ContinuationCheckpoint.class);
        System.gc();
        task.continuation.run();
        if (args.length == 1) {
            if (!task.continuation.isDone() || task.step != 3 || task.value != 381) {
                throw new AssertionError("Unexpected final value " + task.value);
            }
            System.out.println("Resumed all three checkpoints, value=" + task.value);
            return;
        }
        if (task.continuation.isDone()) {
            throw new AssertionError("Already finished");
        }
        var builder = new AuxiliaryImageBuilder();
        builder.add(ContinuationCheckpoint.class, task);
        var bytes = builder.persist();
        System.out.println("Saved step=" + task.step + " value=" + task.value + " bytes=" + bytes.remaining());
        try (var channel = FileChannel.open(Path.of(args[1]), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
        }
    }
}
