/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.api.test.polyglot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.io.IOAccess;
import org.junit.Test;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;

public class PreloadedHostClassTest extends AbstractPolyglotTest {

    private static final InteropLibrary INTEROP = InteropLibrary.getFactory().getUncached();

    public static final class AllowedHostClass {
        private final int value;

        @HostAccess.Export
        public AllowedHostClass(int value) {
            this.value = value;
        }

        @HostAccess.Export
        public int value() {
            return value;
        }

        @HostAccess.Export
        public static String tag() {
            return "preloaded-ok";
        }
    }

    public static final class SecondaryAllowedClass {
        @HostAccess.Export
        public static int answer() {
            return 42;
        }
    }

    public static final class UnregisteredHostClass {
        @HostAccess.Export
        public static String secret() {
            return "unregistered";
        }
    }

    static final class PackagePrivateHostClass {
    }

    public PreloadedHostClassTest() {
        needsLanguageEnv = true;
    }

    private static void assertGuestException(Runnable action) {
        try {
            action.run();
            fail("Expected guest host exception");
        } catch (Exception e) {
            assertTrue(String.valueOf(e), INTEROP.isException(e));
        }
    }

    @Test
    public void testDefaultContextDisallowsPreloadedLookup() {
        setupEnv(Context.newBuilder().build());
        assertFalse(languageEnv.isHostLookupAllowed());
        assertFalse(languageEnv.isPreloadedHostLookupAllowed());
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupHostSymbol(AllowedHostClass.class.getName()));
    }

    @Test
    public void testAllowedPreloadedClassesWithoutDynamicClassLoading() throws InteropException {
        AtomicInteger loaderCalls = new AtomicInteger();
        ClassLoader failingLoader = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                loaderCalls.incrementAndGet();
                throw new ClassNotFoundException(name);
            }
        };

        setupEnv(Context.newBuilder().hostClassLoader(failingLoader).allowPreloadedHostClasses(AllowedHostClass.class, SecondaryAllowedClass.class).build());

        assertFalse(languageEnv.isHostLookupAllowed());
        assertTrue(languageEnv.isPreloadedHostLookupAllowed());

        // Dynamic lookup remains disabled when allowHostClassLookup was not enabled.
        assertGuestException(() -> languageEnv.lookupHostSymbol(AllowedHostClass.class.getName()));

        Object symbol = languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName());
        assertSame(AllowedHostClass.class, INTEROP.asHostObject(symbol));
        assertEquals("preloaded-ok", INTEROP.asString(INTEROP.invokeMember(symbol, "tag")));
        Object instance = INTEROP.instantiate(symbol, 7);
        assertEquals(7, INTEROP.asInt(INTEROP.invokeMember(instance, "value")));

        Object arraySymbol = languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName() + "[]");
        assertSame(AllowedHostClass[].class, INTEROP.asHostObject(arraySymbol));

        Object secondarySymbol = languageEnv.lookupPreloadedHostSymbol(SecondaryAllowedClass.class.getName());
        assertEquals(42, INTEROP.asInt(INTEROP.invokeMember(secondarySymbol, "answer")));

        // Unregistered and internal classes are rejected without touching the host class loader.
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(UnregisteredHostClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(UnregisteredHostClass.class.getName() + "[]"));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol("java.util.zip.ZipFile"));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol("com.oracle.truffle.api.Truffle"));
        assertEquals(0, loaderCalls.get());
    }

    @Test
    public void testPreloadedClassesWithExplicitHostClassFilter() throws InteropException {
        ClassLoader emptyLoader = new ClassLoader(null) {
        };

        setupEnv(Context.newBuilder().hostClassLoader(emptyLoader).allowPreloadedHostClasses(AllowedHostClass.class, SecondaryAllowedClass.class).allowHostClassLookup(
                        name -> name.equals(AllowedHostClass.class.getName())).build());

        assertTrue(languageEnv.isHostLookupAllowed());
        assertTrue(languageEnv.isPreloadedHostLookupAllowed());

        // Allowed by both preloaded registration and the class filter, without needing emptyLoader.
        assertSame(AllowedHostClass.class, INTEROP.asHostObject(languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName())));
        assertSame(AllowedHostClass.class, INTEROP.asHostObject(languageEnv.lookupHostSymbol(AllowedHostClass.class.getName())));

        // SecondaryAllowedClass is preloaded, but rejected by the explicit class filter.
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(SecondaryAllowedClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupHostSymbol(SecondaryAllowedClass.class.getName()));
    }

    @Test
    public void testSandboxedContextDeniesAllPreloadedClasses() {
        // ComptimeSandbox configuration: HostAccess.NONE + allowHostClassLookup(name -> false).
        setupEnv(Context.newBuilder().allowPreloadedHostClasses(AllowedHostClass.class).allowHostAccess(HostAccess.NONE).allowHostClassLookup(name -> false).allowIO(
                        IOAccess.NONE).allowCreateThread(false).allowNativeAccess(false).allowCreateProcess(false).allowEnvironmentAccess(EnvironmentAccess.NONE).build());
        assertFalse(languageEnv.isPreloadedHostLookupAllowed());
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupHostSymbol(AllowedHostClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(UnregisteredHostClass.class.getName()));

        // HostAccess.NONE before allowPreloadedHostClasses also denies preloaded lookup.
        setupEnv(Context.newBuilder().allowHostAccess(HostAccess.NONE).allowPreloadedHostClasses(AllowedHostClass.class).build());
        assertFalse(languageEnv.isHostLookupAllowed());
        assertFalse(languageEnv.isPreloadedHostLookupAllowed());
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));

        // Explicit allowHostClassLookup(name -> false) with HostAccess.EXPLICIT still denies.
        setupEnv(Context.newBuilder().allowPreloadedHostClasses(AllowedHostClass.class).allowHostAccess(HostAccess.EXPLICIT).allowHostClassLookup(name -> false).build());
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupHostSymbol(AllowedHostClass.class.getName()));

        // Explicit allowHostClassLookup(null) disables preloaded lookup too.
        setupEnv(Context.newBuilder().allowPreloadedHostClasses(AllowedHostClass.class).allowHostClassLookup(null).build());
        assertFalse(languageEnv.isHostLookupAllowed());
        assertFalse(languageEnv.isPreloadedHostLookupAllowed());
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
    }

    @Test
    public void testDenyAccessAndPackagePrivateRejection() throws InteropException {
        HostAccess policy = HostAccess.newBuilder(HostAccess.EXPLICIT).denyAccess(SecondaryAllowedClass.class).build();
        setupEnv(Context.newBuilder().allowHostAccess(policy).allowPreloadedHostClasses(AllowedHostClass.class, SecondaryAllowedClass.class, PackagePrivateHostClass.class).build());

        assertSame(AllowedHostClass.class, INTEROP.asHostObject(languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName())));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(SecondaryAllowedClass.class.getName()));
        assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(PackagePrivateHostClass.class.getName()));
    }

    @Test
    public void testSharedEngineIsolatesPerContextPreloadedClasses() throws InteropException {
        try (Engine engine = Engine.create()) {
            setupEnv(Context.newBuilder().engine(engine).allowHostAccess(HostAccess.EXPLICIT).allowPreloadedHostClasses(AllowedHostClass.class).build());
            assertTrue(languageEnv.isPreloadedHostLookupAllowed());
            assertSame(AllowedHostClass.class, INTEROP.asHostObject(languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName())));

            setupEnv(Context.newBuilder().engine(engine).allowHostAccess(HostAccess.EXPLICIT).build());
            assertFalse(languageEnv.isPreloadedHostLookupAllowed());
            assertGuestException(() -> languageEnv.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
        }
    }

    @Test
    public void testInnerContextInheritanceAndRestriction() throws InteropException {
        setupEnv(Context.newBuilder().allowAllAccess(true).allowPreloadedHostClasses(AllowedHostClass.class).build());

        AtomicInteger checks = new AtomicInteger();
        ProxyLanguage.setDelegate(new ProxyLanguage() {
            @Override
            protected LanguageContext createContext(Env env) {
                LanguageContext ctx = super.createContext(env);
                if (env.getContext().getParent() != null) {
                    int step = checks.incrementAndGet();
                    if (step <= 2) {
                        assertFalse(env.isPreloadedHostLookupAllowed());
                        assertGuestException(() -> env.lookupPreloadedHostSymbol(AllowedHostClass.class.getName()));
                    } else {
                        assertTrue(env.isPreloadedHostLookupAllowed());
                        try {
                            assertSame(AllowedHostClass.class, INTEROP.asHostObject(env.lookupPreloadedHostSymbol(AllowedHostClass.class.getName())));
                        } catch (InteropException e) {
                            throw new AssertionError(e);
                        }
                    }
                }
                return ctx;
            }
        });
        try {
            try (TruffleContext restricted = languageEnv.newInnerContextBuilder(ProxyLanguage.ID).inheritAllAccess(false).build()) {
                restricted.initializePublic(null, ProxyLanguage.ID);
            }
            try (TruffleContext restricted = languageEnv.newInnerContextBuilder(ProxyLanguage.ID).inheritAllAccess(true).allowHostClassLookup(false).build()) {
                restricted.initializePublic(null, ProxyLanguage.ID);
            }
            try (TruffleContext inherited = languageEnv.newInnerContextBuilder(ProxyLanguage.ID).inheritAllAccess(true).build()) {
                inherited.initializePublic(null, ProxyLanguage.ID);
            }
            assertEquals(3, checks.get());
        } finally {
            ProxyLanguage.setDelegate(new ProxyLanguage());
        }
    }

    @Test
    public void testBuilderValidationAndReset() {
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses((Class<?>[]) null), NullPointerException.class);
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses((Collection<Class<?>>) null), NullPointerException.class);
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses(new Class<?>[]{null}), NullPointerException.class);
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses(int.class), IllegalArgumentException.class);
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses(void.class), IllegalArgumentException.class);
        assertFails(() -> Context.newBuilder().allowPreloadedHostClasses(String[].class), IllegalArgumentException.class);

        Context.Builder builder = Context.newBuilder("js").allowPreloadedHostClasses(List.of(AllowedHostClass.class));
        assertTrue(builder.toString(), builder.toString().contains("allowPreloadedHostClasses(AllowedHostClass.class)"));

        // Passing empty varargs or empty collection resets previously registered preloaded classes.
        builder.allowPreloadedHostClasses(Collections.emptyList());
        assertFalse(builder.toString().contains("allowPreloadedHostClasses"));

        setupEnv(Context.newBuilder().allowPreloadedHostClasses(AllowedHostClass.class).allowPreloadedHostClasses().build());
        assertFalse(languageEnv.isPreloadedHostLookupAllowed());
        assertFails(() -> languageEnv.lookupPreloadedHostSymbol(null), NullPointerException.class);
    }
}
