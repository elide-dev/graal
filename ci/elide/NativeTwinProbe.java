import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.oracle.graal.python.runtime.PythonContext;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.source.Source;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * A host-side experiment for elide-dev/graalpython#54. A real C call reenters Python through
 * FFM and Python calls JS, which reenters C. A inner platform-thread control uses ctypes.
 * The bridge is specific to these synchronous, owner-initiated calls. It does not enable
 * C extensions on virtual threads or support callbacks from unrelated native threads.
 */
public final class NativeTwinProbe implements AutoCloseable {
    private static final Runnable STOP = () -> {};
    private static final FunctionDescriptor CALL = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT);
    private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT);

    public static final class Registration implements Feature {
        @Override
        public void afterRegistration(AfterRegistrationAccess access) {
            var foreign = access.getForeignAccess();
            var condition = AccessCondition.unconditional();
            foreign.registerForDowncall(condition, CALL);
            foreign.registerForUpcall(condition, CALLBACK);
        }
    }

    private final BlockingQueue<Runnable> guest = new LinkedBlockingQueue<>();
    private final BlockingQueue<Runnable> nativeCalls = new LinkedBlockingQueue<>();
    private final Thread owner = Thread.currentThread();
    private final Thread twin;
    private final MethodHandle downcall;
    private final MemorySegment upcall;
    private final int cookie;
    private Value callback;
    private Throwable failure;
    private int checkpoints;
    private boolean carrierChecked;
    private int callbacks;

    private NativeTwinProbe(Path library, Arena arena, int cookie) throws ReflectiveOperationException {
        this.cookie = cookie;
        Linker linker = Linker.nativeLinker();
        downcall = linker.downcallHandle(SymbolLookup.libraryLookup(library, arena).find("invoke_guest").orElseThrow(), CALL);
        MethodHandle entry = MethodHandles.lookup().findVirtual(NativeTwinProbe.class, "upcall", MethodType.methodType(int.class, int.class, int.class));
        upcall = linker.upcallStub(entry.bindTo(this), CALLBACK, arena);
        twin = owner.isVirtual() ? Thread.ofPlatform().name("twin-" + cookie).daemon().start(() -> pump(nativeCalls, STOP)) : owner;
    }

    // Keep servicing nested calls while waiting for the matching reply. Never abandon a live
    // native stack on interrupt or close the shared arena before the last downcall returns.
    private static void pump(BlockingQueue<Runnable> inbox, Runnable end) {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    Runnable next = inbox.take();
                    if (next == end) {
                        return;
                    }
                    next.run();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private int exchange(Callable<Integer> work, BlockingQueue<Runnable> inbox, BlockingQueue<Runnable> outbox) throws Exception {
        if (twin == owner) {
            return work.call();
        }
        FutureTask<Integer> task = new FutureTask<>(work);
        outbox.add(() -> {
            task.run();
            inbox.add(task);
        });
        pump(inbox, task);
        return task.get();
    }

    private int upcall(int value, int level) {
        try {
            require(Thread.currentThread() == twin && !twin.isVirtual());
            return exchange(() -> {
                require(Thread.currentThread() == owner);
                callbacks++;
                return callback.execute(value, level).asInt();
            }, nativeCalls, guest);
        } catch (Throwable t) {
            // Java exceptions must never unwind across a C upcall stub.
            failure = t;
            return -3;
        }
    }

    private int call(int value, int level) {
        require(Thread.currentThread() == owner);
        try {
            int result = exchange(() -> {
                require(Thread.currentThread() == twin && !twin.isVirtual());
                if (owner.isVirtual() && !carrierChecked) {
                    // With just one carrier, this can only complete if the owner actually unmounts.
                    FutureTask<Boolean> witness = new FutureTask<>(() -> Thread.currentThread().isVirtual());
                    Thread.startVirtualThread(witness);
                    require(witness.get(15, TimeUnit.SECONDS));
                    carrierChecked = true;
                }
                try {
                    return (int) downcall.invokeExact(upcall, cookie, value, level);
                } catch (Throwable t) {
                    throw new AssertionError(t);
                }
            }, guest, nativeCalls);
            if (failure != null) {
                throw new AssertionError(failure);
            }
            return result;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError();
        }
    }

    private void test(Context python, boolean inner, Path ctypes) {
        require(Thread.currentThread() == owner);
        ProxyExecutable nested = args -> {
            require(Thread.currentThread() == owner);
            int value = args[0].asInt();
            return ctypes == null ? call(value, 2) : python.getBindings("python").getMember("native_call").execute(value, 2).asInt();
        };
        ProxyExecutable checkpoint = args -> {
            require(Thread.currentThread() == owner);
            checkpoints++;
            return null;
        };
        String source = """
                        (n, nested, checkpoint) => {
                            Promise.resolve().then(checkpoint);
                            return nested(n + 1);
                        }
                        """;
        python.initialize("python");
        python.enter();
        try (TruffleContext child = inner ? PythonContext.get(null).getEnv().newInnerContextBuilder("js")
                        .inheritAllAccess(true).initializeCreatorContext(false).build() : null) {
            Value function = inner ? python.asValue(child.evalPublic(null, Source.newBuilder("js", source, "nested.js").build())) : python.eval("js", source);
            python.getBindings("python").putMember("native_call", (ProxyExecutable) args -> call(args[0].asInt(), 1));
            python.getBindings("python").putMember("enter_js", (ProxyExecutable) args -> {
                require(Thread.currentThread() == owner);
                return function.execute(args[0].asInt(), nested, checkpoint).asInt();
            });
            python.eval("python", """
                            import _thread
                            identity = _thread.get_ident()
                            tls = _thread._local()
                            tls.cookie = 42
                            lock = _thread.RLock()
                            count = 0
                            def callback(n, depth):
                                global count
                                count += 1
                                assert identity == _thread.get_ident() and tls.cookie == 42
                                assert lock._is_owned()
                                with lock:
                                    return enter_js(n) if depth == 1 else n + 1
                            def run(n):
                                with lock:
                                    return native_call(n)
                            """);
            if (ctypes != null) {
                python.getBindings("python").putMember("library", ctypes.toString());
                python.eval("python", """
                                import ctypes
                                c_int = ctypes.c_int32
                                fn = ctypes.CFUNCTYPE(c_int, c_int, c_int)(callback)
                                c = ctypes.CDLL(library)
                                c.invoke_guest.argtypes = [type(fn), c_int, c_int, c_int]
                                c.invoke_guest.restype = c_int
                                def native_call(value, level=1):
                                    return c.invoke_guest(fn, 1, value, level)
                                """);
            }
            callback = python.getBindings("python").getMember("callback");
            Value run = python.getBindings("python").getMember("run");
            for (int i = 0; i < 32; i++) {
                require(run.execute(40 + i).asInt() == 42 + i);
            }
            require(python.eval("python", "count").asInt() == 64 && checkpoints == 32);
            require(ctypes != null || callbacks == 64);
            System.out.printf("virtual=%s innerJS=%s ctypes=%s callbacks=64 checkpoints=%d%n", owner.isVirtual(), inner, ctypes != null, checkpoints);
        } finally {
            python.leave();
        }
    }

    @Override
    public void close() {
        if (twin != owner) {
            nativeCalls.add(STOP);
            boolean interrupted = false;
            while (twin.isAlive()) {
                try {
                    twin.join();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                owner.interrupt();
            }
        }
    }

    private static void run(Path path, boolean inner, int cookie, boolean ctypes) throws Exception {
        try (Arena arena = Arena.ofShared();
                        NativeTwinProbe bridge = new NativeTwinProbe(path, arena, cookie);
                        Context python = Context.newBuilder("python", "js").allowAllAccess(true).build()) {
            bridge.test(python, inner, ctypes ? path : null);
        }
    }

    public static void main(String[] args) throws Exception {
        Path library = Path.of(args[0]).toAbsolutePath();
        if (args.length > 1) {
            // Each ctypes run gets a fresh process because GraalPy owns process-wide native state.
            run(library, Boolean.parseBoolean(args[1]), 1, true);
            return;
        }
        for (boolean inner : new boolean[]{false, true}) {
            run(library, inner, 1, false);
            FutureTask<Void> probe = new FutureTask<>(() -> {
                run(library, inner, 2, false);
                return null;
            });
            Thread.startVirtualThread(probe);
            probe.get(90, TimeUnit.SECONDS);
        }
    }
}
