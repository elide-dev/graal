import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.concurrent.FutureTask;
import java.util.function.IntUnaryOperator;

/** Exercise Java, reflection and indirect native dispatch on the same three receivers. */
@SuppressWarnings("restricted")
public final class ForeignDispatch {
    private static int invoke(MethodHandle call, MemorySegment address, int value) {
        try {
            return (int) call.invokeExact(address, value);
        } catch (Throwable t) {
            throw new AssertionError("Native call failed", t);
        }
    }

    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        var descriptor = FunctionDescriptor.of(JAVA_INT, JAVA_INT);
        MethodHandle call = linker.downcallHandle(descriptor);
        MemorySegment abs = linker.defaultLookup().find("abs").orElseThrow();
        int input = invoke(call, abs, -7);
        if (input != 7) {
            throw new AssertionError("libc abs returned " + input);
        }

        var method = IntUnaryOperator.class.getMethod("applyAsInt", int.class);
        MethodHandle target = MethodHandles.lookup().unreflect(method);
        IntUnaryOperator[] operations = {x -> x + 1, x -> x * 2, x -> x * x};
        int[] expected = {8, 14, 49};
        MemorySegment value;
        try (Arena arena = Arena.ofShared()) {
            // close(-1) deterministically sets EBADF on Linux. This needs the injected
            // NativeEntryPoint.captureMask even when the generator was compiled ahead of time.
            var stateLayout = Linker.Option.captureStateLayout();
            MemorySegment state = arena.allocate(stateLayout);
            MethodHandle close = linker.downcallHandle(linker.defaultLookup().find("close").orElseThrow(),
                            descriptor, Linker.Option.captureCallState("errno"));
            int result = (int) close.invokeExact(state, -1);
            int errno = state.get(JAVA_INT, stateLayout.byteOffset(MemoryLayout.PathElement.groupElement("errno")));
            if (result != -1 || errno != 9) {
                throw new AssertionError("Expected close(-1) to set EBADF, got " + result + " with errno " + errno);
            }

            value = arena.allocate(JAVA_INT);
            for (int i = 0; i < operations.length; i++) {
                int index = (args.length + i) % operations.length;
                IntUnaryOperator operation = operations[index];
                MemorySegment callback = linker.upcallStub(target.bindTo(operation), descriptor, arena);
                value.set(JAVA_INT, 0, input);
                // The worker enters Java through the callback using its own thread's code base.
                FutureTask<Void> worker = new FutureTask<>(() -> {
                    value.set(JAVA_INT, 0, invoke(call, callback, value.get(JAVA_INT, 0)));
                    return null;
                });
                new Thread(worker).start();
                worker.get();
                int direct = operation.applyAsInt(input);
                int reflected = (int) method.invoke(operation, input);
                int nativeResult = value.get(JAVA_INT, 0);
                if (direct != expected[index] || reflected != direct || nativeResult != direct) {
                    throw new AssertionError("Operation " + index + " returned " + direct + ", " + reflected + ", " + nativeResult);
                }
            }
        }
        try {
            value.get(JAVA_INT, 0);
            throw new AssertionError("Read from closed shared arena succeeded");
        } catch (IllegalStateException expectedClosure) {
            System.out.println("Foreign dispatch passed");
        }
    }
}
