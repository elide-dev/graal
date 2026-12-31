/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package probe;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.function.IntUnaryOperator;

import org.graalvm.nativeimage.MissingReflectionRegistrationError;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.struct.SizeOf;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeForeignAccess;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

/** Tests that build-time class initialization and image heap construction use the isolated guest. */
public final class GuestApplication {
    private static final FunctionDescriptor INT_UNARY = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
    private static final IntUnaryOperator INCREMENT = value -> value + 1;
    static final Class<?>[] NO_INTERFACES = {};
    private static final Object MARKER = new Object();
    private static final GuestLoader FIRST = new GuestLoader();
    private static final GuestLoader SECOND = new GuestLoader();
    private static final String INTERNED = (System.getProperty("java.vm.name") + Character.toString(0x1F426)).intern();
    private static final String COPY = new String(INTERNED);
    private static final Object[] VALUES = {MARKER, GuestApplication.class, MARKER};
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final String BUILD_VM = System.getProperty("java.vm.name");
    private static final WeakReference<Object> WEAK = new WeakReference<>(MARKER);
    private static final SoftReference<Object> SOFT = new SoftReference<>(MARKER);

    @Target(ElementType.FIELD)
    @Retention(RetentionPolicy.RUNTIME)
    private @interface InitialValue {
        long value();
    }

    private static final Field FIELD;
    private static final VarHandle COUNTER;
    private static final MethodHandle ADD;
    private static final AtomicIntegerFieldUpdater<GuestApplication> COUNT = AtomicIntegerFieldUpdater.newUpdater(GuestApplication.class, "count");
    private static final AtomicLongFieldUpdater<GuestApplication> TOTAL = AtomicLongFieldUpdater.newUpdater(GuestApplication.class, "total");
    private static final AtomicReferenceFieldUpdater<GuestApplication, Object> VALUE = AtomicReferenceFieldUpdater.newUpdater(GuestApplication.class, Object.class, "value");
    private static boolean registered;

    @InitialValue(41)
    private volatile long counter;
    private volatile int count;
    private volatile long total;
    private volatile Object value;

    static {
        try {
            FIELD = GuestApplication.class.getDeclaredField("counter");
            COUNTER = MethodHandles.lookup().unreflectVarHandle(FIELD);
            ADD = MethodHandles.lookup().findVirtual(GuestApplication.class, "add", INT_UNARY.toMethodType());
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static final class Trigger {
        static final int VALUE = Integer.parseInt("42");
    }

    private static final class ConditionalTarget {
    }

    private static class Plugin {
    }

    // Removed from the module by the gate after compilation.
    private static class OptionalPlugin extends Plugin {
    }

    // Loading this class fails before its members can be queried.
    private static final class BrokenPlugin extends OptionalPlugin {
    }

    private static final class PluginFactory {
        Plugin create() {
            // Verification needs the missing class to check the return type.
            return new OptionalPlugin();
        }
    }

    /** Exercises both registration windows from a user feature loaded only in the guest. */
    public static final class Registration implements Feature {
        @Override
        public void afterRegistration(AfterRegistrationAccess access) {
            if (!System.getProperty("java.vm.name").contains("Espresso") || access.findClassByName(GuestApplication.class.getName()) != GuestApplication.class) {
                throw new AssertionError("User feature did not run in the guest");
            }
            if (!"".equals(System.getProperty("terminus.test.flag")) || !"second = last".equals(System.getProperty("terminus.test.value")) ||
                            System.getProperty("terminus.test.private") != null) {
                throw new AssertionError("Incorrect build-time properties in the guest");
            }
            Path log = Path.of(System.getProperty("terminus.test.shutdown"));
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    Files.writeString(log, "closed", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }));
            var whenActive = AccessCondition.typeReached(Trigger.class);
            access.getReflectiveAccess().register(whenActive, ConditionalTarget.class);
            access.getReflectiveAccess().register(AccessCondition.unconditional(), PluginFactory.class);
            GuestRegistrations.register(access.getReflectiveAccess(), access.getResourceAccess(), whenActive);
            var foreign = access.getForeignAccess();
            foreign.registerForDowncall(whenActive, INT_UNARY);
            foreign.registerForDirectUpcall(AccessCondition.unconditional(), ADD, INT_UNARY);
        }

        @Override
        public void duringSetup(DuringSetupAccess access) {
            RuntimeForeignAccess.registerForDowncall(FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), Linker.Option.critical(false));
            RuntimeForeignAccess.registerForUpcall(INT_UNARY);
            registered = true;
        }

        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            GuestAliases.register(access);
            // Exercise both a default method on the legacy SDK registry and a negative lookup.
            RuntimeReflection.register(Plugin.class);
            RuntimeReflection.registerClassLookup("probe.GuestApplication$OptionalPlugin");
        }
    }

    private int add(int value) {
        return (int) counter + value;
    }

    private static long increment(long value) {
        return value + 1;
    }

    private static void verifyConditionalRegistration(String name) throws ClassNotFoundException {
        try {
            Class.forName(name);
            throw new AssertionError("Reflection allowed before the trigger was reached");
        } catch (MissingReflectionRegistrationError expected) {
            // Exact metadata must enforce the condition registered by the guest feature.
        }
        if (Trigger.VALUE != 42 || Class.forName(name) != ConditionalTarget.class) {
            throw new AssertionError("Incorrect guest type after the trigger was reached");
        }
    }

    private static void verifyFailedLookups(String absent, String broken) throws ClassNotFoundException {
        try {
            Class.forName(absent);
            throw new AssertionError("Missing plugin was found");
        } catch (ClassNotFoundException expected) {
            // A registered name with no class must not produce a missing registration error.
        }
        try {
            Class.forName(broken);
            throw new AssertionError("Loaded a class with a missing superclass");
        } catch (NoClassDefFoundError expected) {
            // HotSpot names the missing superclass directly. Espresso can report it as the cause.
            String message = String.valueOf(expected.getMessage()).replace('/', '.');
            if (!message.equals(absent) && !(message.equals(broken) && expected.getCause() instanceof ClassNotFoundException cause && absent.equals(cause.getMessage()))) {
                throw expected;
            }
        }
    }

    private static void verifyLinkageError(String name) throws ClassNotFoundException {
        Class<?> factory = Class.forName(name, false, GuestApplication.class.getClassLoader());
        try {
            factory.getDeclaredFields();
            throw new AssertionError("Expected a linkage error for the missing plugin");
        } catch (NoClassDefFoundError expected) {
            if (!expected.getMessage().contains("GuestApplication$OptionalPlugin")) {
                throw expected;
            }
        }
    }

    private void verifyForeignCalls() throws Throwable {
        // Link the callbacks at run time using the guest feature's registrations.
        Linker linker = Linker.nativeLinker();
        var target = MethodHandles.lookup().findVirtual(IntUnaryOperator.class, "applyAsInt", MethodType.methodType(int.class, int.class));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment callback = linker.upcallStub(target.bindTo(INCREMENT), INT_UNARY, arena);
            MemorySegment bound = linker.upcallStub(ADD.bindTo(this), INT_UNARY, arena);
            var call = linker.downcallHandle(INT_UNARY);
            MemorySegment abs = linker.defaultLookup().find("abs").orElseThrow();
            if ((int) call.invokeExact(abs, -42) != 42) {
                throw new AssertionError("Incorrect result from the platform C library");
            }
            if ((int) call.invokeExact(callback, 41) != 42 || (int) call.invokeExact(bound, 3) != 45) {
                throw new AssertionError("Unexpected result from the native callback");
            }

            // This signature is registered only in the module's reachability metadata.
            var descriptor = FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG);
            var increment = MethodHandles.lookup().findStatic(GuestApplication.class, "increment", descriptor.toMethodType());
            MemorySegment configured = linker.upcallStub(increment, descriptor, arena);
            if ((long) linker.downcallHandle(descriptor).invokeExact(configured, 41L) != 42L) {
                throw new AssertionError("Unexpected result from the configured callback");
            }
        }
    }

    private static void verifyVirtualThreadStackCheck() throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> {
            try {
                StackValue.get(Integer.BYTES);
                throw new AssertionError("Virtual thread accepted a stack allocation");
            } catch (IllegalThreadStateException expected) {
                return null;
            }
        });
        Thread.startVirtualThread(check);
        check.get();
    }

    private static int recurse(int depth) {
        return depth == 0 ? 0 : 1 + recurse(depth - 1);
    }

    private static void verifyStackBoundary() throws Exception {
        FutureTask<Void> check = new FutureTask<>(() -> {
            /* Verify both the initial boundary and its restoration after unwinding. */
            for (int i = 0; i < 2; i++) {
                try {
                    throw new AssertionError("No stack overflow at depth " + recurse(1_000_000));
                } catch (StackOverflowError expected) {
                    if (recurse(16) != 16) {
                        throw new AssertionError("Incorrect stack recovery");
                    }
                }
            }
            return null;
        });
        Thread.ofPlatform().stackSize(512 * 1024).start(check);
        check.get();
    }

    private static void verifyManagement() throws InterruptedException {
        if (THREADS != ManagementFactory.getThreadMXBean() || ManagementFactory.getOperatingSystemMXBean().getAvailableProcessors() <= 0) {
            throw new AssertionError("Invalid platform management bean");
        }
        long started = THREADS.getTotalStartedThreadCount();
        Thread.ofPlatform().start(() -> {
        }).join();
        if (started < 1 || THREADS.getTotalStartedThreadCount() <= started) {
            throw new AssertionError("Thread listener did not update the cached bean");
        }
    }

    private static void verifySegmentCopies() {
        // The JDK caches primitive array offsets in the build VM. The executable uses its own offsets.
        try (Arena arena = Arena.ofConfined()) {
            var text = arena.allocateFrom("guest-segment");
            if (text.get(ValueLayout.JAVA_BYTE, 0) != 'g' || !text.getString(0).equals("guest-segment")) {
                throw new AssertionError("Incorrect byte array base offset");
            }
            var ints = arena.allocateFrom(ValueLayout.JAVA_INT, 731, 42);
            if (ints.getAtIndex(ValueLayout.JAVA_INT, 0) != 731 || ints.getAtIndex(ValueLayout.JAVA_INT, 1) != 42) {
                throw new AssertionError("Incorrect int array base offset");
            }
        }
    }

    private static void verifySharedArena() {
        MemorySegment segment;
        try (Arena arena = Arena.ofShared()) {
            segment = arena.allocate(ValueLayout.JAVA_INT);
            segment.set(ValueLayout.JAVA_INT, 0, 42);
            if (segment.get(ValueLayout.JAVA_INT, 0) != 42) {
                throw new AssertionError("Incorrect shared memory contents");
            }
        }
        if (segment.scope().isAlive()) {
            throw new AssertionError("Shared scope still alive after closing the arena");
        }
    }

    public static void main(String[] args) throws Throwable {
        GuestAliases.check();
        if (!BUILD_VM.contains("Espresso")) {
            throw new AssertionError("Application did not initialize in Espresso");
        }
        if (!registered || INCREMENT.applyAsInt(41) != 42) {
            throw new AssertionError("Lost guest feature state or lambda");
        }
        if (VALUES[0] != MARKER || VALUES[2] != MARKER || VALUES[1] != GuestApplication.class) {
            throw new AssertionError("Lost guest heap identity");
        }
        if (COPY == INTERNED || COPY.intern() != INTERNED || new String(INTERNED.toCharArray()).intern() != INTERNED) {
            throw new AssertionError("Lost interned string identity or merged a non-interned copy");
        }
        if (WEAK.get() != MARKER || SOFT.get() != MARKER) {
            throw new AssertionError("Lost a reference to a live guest object");
        }
        GuestApplication instance = new GuestApplication();
        instance.counter = FIELD.getAnnotation(InitialValue.class).value();
        if ((long) COUNTER.getAndAdd(instance, 1L) != 41L || instance.counter != 42L) {
            throw new AssertionError("Incorrect guest annotation or field offset");
        }
        // Updaters created in the guest store its field offsets. Exercise their translated
        // offsets against direct field reads and check the adjacent counter for aliasing.
        COUNT.incrementAndGet(instance);
        TOTAL.set(instance, 12345678901L);
        VALUE.compareAndSet(instance, null, MARKER);
        if (instance.count != 1 || instance.total != 12345678901L || instance.value != MARKER || instance.counter != 42L) {
            throw new AssertionError("Incorrect atomic field updater offsets");
        }
        if (Runtime.getRuntime().maxMemory() <= 0) {
            throw new AssertionError("Invalid maximum heap size");
        }
        FIRST.verify(SECOND);
        SECOND.verify(FIRST);
        Module self = GuestApplication.class.getModule();
        if (self != ModuleLayer.boot().findModule("terminus.probe").orElseThrow() || !self.isNativeAccessEnabled() ||
                        ClassLoader.getSystemClassLoader().getUnnamedModule().isNativeAccessEnabled()) {
            throw new AssertionError("Incorrect application module or unexpected native access");
        }
        if (StackValue.class.getModule().isExported("org.graalvm.nativeimage.impl", self)) {
            throw new AssertionError("SDK registry export leaked into the application");
        }
        Module javaBase = Object.class.getModule();
        for (String pkg : new String[]{"sun.reflect.annotation", "jdk.internal.foreign.abi.x64.sysv", "sun.security.util", "sun.security.provider", "sun.security.rsa", "sun.security.ssl",
                        "com.sun.crypto.provider"}) {
            if (javaBase.isExported(pkg, self)) {
                throw new AssertionError("Builder export leaked into the application: " + pkg);
            }
        }
        GuestLayouts.Data data = StackValue.get(GuestLayouts.Data.class);
        data.setX(GuestLayouts.value());
        if (data.getX() != 731 || SizeOf.get(GuestLayouts.Data.class) != 2 * Integer.BYTES) {
            throw new AssertionError("Incorrect guest C constant or raw structure layout");
        }
        GuestRegistrations.verifyInferredProxies();
        GuestRegistrations.verifyProxy(args[2], false);
        GuestRegistrations.verifyResource(args[6], false);
        GuestRegistrations.verifyBundle(args[7], self, false);
        GuestRegistrations.verifySerializationUnavailable();
        verifyConditionalRegistration(args[0]);
        GuestRegistrations.verifyProxy(args[2], true);
        GuestRegistrations.verifyResource(args[6], true);
        GuestRegistrations.verifyBundle(args[7], self, true);
        GuestRegistrations.verifyBundle(args[7], javaBase, false);
        GuestRegistrations.verifyMetadata(args[3]);
        GuestRegistrations.verifySerialization();
        verifyLinkageError(args[1]);
        verifyFailedLookups(args[4], args[5]);
        instance.verifyForeignCalls();
        verifyVirtualThreadStackCheck();
        verifyStackBoundary();
        verifyManagement();
        verifySegmentCopies();
        verifySharedArena();
        System.out.println("Guest application checks passed");
    }
}
