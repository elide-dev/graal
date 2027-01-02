import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;

/** Exercise the native boundary, including the lifetime of callbacks sharing a signature. */
@SuppressWarnings("restricted")
public final class LinkedUpcalls {
    private static final FunctionDescriptor DESC = FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG);
    private static final MethodType TYPE = MethodType.methodType(long.class, long.class);
    private static final int SLOTS = 16;

    public record Receiver(long bias) {
        public long apply(long value) {
            return value + bias;
        }
    }

    public static long twice(long value) {
        return value * 2;
    }

    // Equal String hashes and identical descriptors must still resolve distinct direct targets.
    public static long scaleAa(long value) {
        return value * 3;
    }

    public static long scaleBB(long value) {
        return value * 4;
    }

    private static MethodHandle scale(String name) throws ReflectiveOperationException {
        return MethodHandles.lookup().findStatic(LinkedUpcalls.class, name, TYPE);
    }

    private static MethodHandle receiver() throws ReflectiveOperationException {
        return MethodHandles.lookup().findVirtual(Receiver.class, "apply", TYPE);
    }

    private static MethodHandle direct() throws ReflectiveOperationException {
        return MethodHandles.lookup().findStatic(LinkedUpcalls.class, "twice", TYPE);
    }

    public static final class Registration implements Feature {
        @Override
        public void afterRegistration(AfterRegistrationAccess access) {
            var foreign = access.getForeignAccess();
            var condition = AccessCondition.unconditional();
            foreign.registerForDowncall(condition, DESC);
            try {
                foreign.registerForDirectUpcall(condition, direct(), DESC);
                foreign.registerForDirectUpcall(condition, scale("scaleAa"), DESC);
                foreign.registerForDirectUpcall(condition, scale("scaleBB"), DESC);
                foreign.registerForDirectUpcall(condition, receiver(), DESC);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static void check(MethodHandle call, MemorySegment entry, long expected) throws Throwable {
        long result = (long) call.invokeExact(entry, 17L);
        if (result != expected) {
            throw new AssertionError("Expected " + expected + ", got " + result);
        }
    }

    private static List<String> executableMaps() throws IOException {
        Path maps = Path.of("/proc/self/maps");
        if (!Files.exists(maps)) {
            return List.of();
        }
        return Files.readAllLines(maps).stream().filter(line -> line.charAt(line.indexOf(' ') + 3) == 'x').toList();
    }

    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        MethodHandle call = linker.downcallHandle(DESC);
        MethodHandle instance = receiver();
        MethodHandle target = direct();
        try (Arena collision = Arena.ofConfined()) {
            MemorySegment a = linker.upcallStub(scale("scaleAa"), DESC, collision);
            MemorySegment b = linker.upcallStub(scale("scaleBB"), DESC, collision);
            check(call, a, 51);
            check(call, b, 68);
        }
        List<String> before = executableMaps();
        try (Arena persistent = Arena.ofShared()) {
            MemorySegment first = linker.upcallStub(target, DESC, persistent);
            check(call, first, 34);
            Set<Long> addresses = new HashSet<>();
            for (int round = 0; round < 4; round++) {
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment[] entries = new MemorySegment[SLOTS];
                    entries[0] = first;
                    entries[1] = linker.upcallStub(MethodHandles.filterReturnValue(target, target), DESC, arena);
                    for (int i = 2; i < SLOTS; i++) {
                        entries[i] = linker.upcallStub(instance.bindTo(new Receiver(i + round)), DESC, arena);
                    }
                    try {
                        linker.upcallStub(target, DESC, arena);
                        throw new AssertionError("Allocated beyond the linked capacity");
                    } catch (OutOfMemoryError expected) {
                        if (!expected.getMessage().contains("ForeignUpcallSlots")) {
                            throw expected;
                        }
                    }
                    System.gc();
                    check(call, entries[0], 34);
                    check(call, entries[1], 68);
                    for (int i = 2; i < SLOTS; i++) {
                        check(call, entries[i], 17L + i + round);
                    }
                    for (var entry : entries) {
                        addresses.add(entry.address());
                    }
                    if (addresses.size() != SLOTS || !before.equals(executableMaps())) {
                        throw new AssertionError("Unexpected slot addresses or executable mappings");
                    }
                }
            }

            try (var executor = Executors.newFixedThreadPool(4)) {
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < 4; i++) {
                    int bias = i;
                    tasks.add(executor.submit(() -> {
                        for (int n = 0; n < 100; n++) {
                            try (Arena arena = Arena.ofConfined()) {
                                check(call, linker.upcallStub(instance.bindTo(new Receiver(bias)), DESC, arena), 17 + bias);
                            } catch (Throwable e) {
                                throw new AssertionError(e);
                            }
                        }
                    }));
                }
                for (var task : tasks) {
                    task.get();
                }
            }
            check(call, first, 34);
        }
        System.out.println("Linked FFM upcalls passed");
    }
}
