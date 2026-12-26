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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.oracle.graal.python.runtime.ElidePythonSession;
import com.oracle.graal.python.runtime.PythonContext;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.source.Source;

import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * A host-side experiment for elide-dev/graalpython#54. A real C call reenters Python through
 * FFM and Python calls JS, which reenters C. A platform-thread control uses ctypes.
 * The bridge is specific to these synchronous, owner-initiated calls. It does not enable
 * C extensions on virtual threads or support callbacks from unrelated native threads.
 */
public final class NativeTwinProbe implements AutoCloseable {
    private static final Runnable STOP = () -> {};
    private static final int CANCELLED = -4;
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
    private FutureTask<Void> cancel;
    private TruffleContext parent;
    private int drained;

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
            if (level == 2 && cancel != null) {
                // Hold an actual nested C stack until another platform thread starts closing
                // Python. Do not dispatch a new callback into a cancelling guest.
                Thread.ofPlatform().daemon().start(cancel);
                long start = System.nanoTime();
                while (!parent.isCancelling()) {
                    require(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20));
                    Thread.sleep(1);
                }
                return CANCELLED;
            }
            return exchange(() -> {
                require(Thread.currentThread() == owner);
                callbacks++;
                return callback.execute(value, level).asInt();
            }, nativeCalls, guest);
        } catch (Throwable t) {
            // Java exceptions must never unwind across a C upcall stub.
            Throwable cause = t instanceof ExecutionException ? t.getCause() : t;
            if (cancel != null && cause instanceof PolyglotException pe && pe.isCancelled()) {
                return CANCELLED;
            }
            failure = cause;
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
                    int status = (int) downcall.invokeExact(upcall, cookie, value, level);
                    if (cancel != null && status == CANCELLED) {
                        drained++;
                    }
                    return status;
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

    private void test(Context python, boolean inner, Path ctypes, ElidePythonSession session) {
        require(Thread.currentThread() == owner);
        ProxyExecutable nested = args -> {
            require(Thread.currentThread() == owner);
            int value = args[0].asInt();
            if (session != null) {
                return session.call(context -> context.getBindings("python").getMember("native_call").execute(value, 2).asInt());
            }
            return call(value, 2);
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
        try (TruffleContext local = inner && session == null ? PythonContext.get(null).getEnv().newInnerContextBuilder("js")
                        .inheritAllAccess(true).initializeCreatorContext(false).build() : null) {
            TruffleContext child = inner && session != null ? session.javaScript() : local;
            if (cancel != null) {
                parent = PythonContext.get(null).getEnv().getContext();
            }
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
            if (cancel != null) {
                // Cancellation is cooperative. A short callback can unwind all the way
                // to the host before the next safepoint. Only accept the C abort sentinel.
                require(run.execute(40).asInt() == CANCELLED);
                return;
            }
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

    private static void run(Path path, boolean inner, int cookie) throws Exception {
        try (Arena arena = Arena.ofShared();
                        NativeTwinProbe bridge = new NativeTwinProbe(path, arena, cookie);
                        Context python = Context.newBuilder("python", "js").allowAllAccess(true).build()) {
            bridge.test(python, inner, null, null);
        }
    }

    private static void cancelDuringNestedCall(Path library) throws Exception {
        try (Arena arena = Arena.ofShared();
                        NativeTwinProbe bridge = new NativeTwinProbe(library, arena, 3)) {
            try (Context python = Context.newBuilder("python", "js").allowAllAccess(true).build()) {
                bridge.cancel = new FutureTask<>(() -> {
                    python.close(true);
                    return null;
                });
                bridge.test(python, true, null, null);
            } catch (PolyglotException ex) {
                if (!ex.isCancelled()) {
                    throw ex;
                }
                // Closing the already cancelled context can itself report cancellation.
                for (Throwable suppressed : ex.getSuppressed()) {
                    if (!(suppressed instanceof PolyglotException pe && pe.isCancelled())) {
                        throw ex;
                    }
                }
            }
            bridge.cancel.get(30, TimeUnit.SECONDS);
            require(bridge.drained == 2 && bridge.failure == null && bridge.callbacks == 1 && bridge.parent.isClosed());
            System.out.println("cancelled=true innerJS=true drained=true");
        }
    }

    private static void onVirtualThread(Callable<Void> test) throws Exception {
        FutureTask<Void> request = new FutureTask<>(test);
        Thread.startVirtualThread(request);
        request.get(120, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        Path library = Path.of(args[0]).toAbsolutePath();
        if (args.length > 1) {
            // Each ctypes run gets a fresh process because GraalPy owns process-wide native state.
            onVirtualThread(() -> {
                boolean inner = Boolean.parseBoolean(args[1]);
                try (ElidePythonSession session = ElidePythonSession.open(() -> Context.newBuilder("python", "js").allowAllAccess(true).build())) {
                    Thread owner = session.call(context -> {
                        require(!Thread.currentThread().isVirtual());
                        try (Arena arena = Arena.ofShared();
                                        NativeTwinProbe bridge = new NativeTwinProbe(library, arena, 1)) {
                            bridge.test(context, inner, library, session);
                            if (inner) {
                                session.javaScript().evalPublic(null, Source.newBuilder("js", "globalThis.cookie = 41", "first.js").build());
                            }
                        } catch (ReflectiveOperationException e) {
                            throw new AssertionError(e);
                        }
                        return Thread.currentThread();
                    });
                    session.call(context -> {
                        require(Thread.currentThread() == owner);
                        if (inner) {
                            Object value = session.javaScript().evalPublic(null, Source.newBuilder("js", "cookie + 1", "second.js").build());
                            require(context.asValue(value).asInt() == 42);
                        }
                        require(context.eval("python", "run(40)").asInt() == 42);
                        return null;
                    });
                }
                return null;
            });
            return;
        }
        for (boolean inner : new boolean[]{false, true}) {
            run(library, inner, 1);
            onVirtualThread(() -> {
                run(library, inner, 2);
                return null;
            });
        }
        onVirtualThread(() -> {
            cancelDuringNestedCall(library);
            return null;
        });
    }
}
