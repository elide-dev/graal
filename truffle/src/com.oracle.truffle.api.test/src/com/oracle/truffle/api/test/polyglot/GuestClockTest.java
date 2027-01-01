/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.GuestClock;
import org.junit.Before;
import org.junit.Test;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.tck.tests.TruffleTestAssumptions;

public class GuestClockTest extends AbstractPolyglotTest {

    @Before
    public void requireLanguageEnv() {
        TruffleTestAssumptions.assumeWeakEncapsulation();
        needsLanguageEnv = true;
    }

    static final class Clock implements GuestClock {
        private final AtomicLong elapsed = new AtomicLong();

        @Override
        public long epochNanos() {
            return 1234 + elapsed.get();
        }

        @Override
        public long monotonicNanos() {
            return elapsed.get();
        }

        @Override
        public void sleepNanos(long nanos) {
            elapsed.addAndGet(nanos);
        }
    }

    @Test
    public void independentSettingsOnSharedEngine() {
        Clock clock = new Clock();
        AtomicLong seeds = new AtomicLong(42);
        try (Engine engine = Engine.create()) {
            Context.Builder builder = Context.newBuilder().engine(engine).guestClock(clock);
            setupEnv(builder.build());
            assertSame(clock, languageEnv.getGuestClock());
            assertNull(languageEnv.getRandomSeedSupplier());
            languageEnv.getGuestClock().sleepNanos(17);
            assertEquals(1251, clock.epochNanos());
            assertEquals(17, clock.threadTimeNanos());
            assertEquals(-1, clock.processTimeNanos());

            setupEnv(builder.guestClock(null).randomSeedSupplier(seeds::getAndIncrement).build());
            assertNull(languageEnv.getGuestClock());
            assertEquals(42, seeds.get());
            assertEquals(42, languageEnv.getRandomSeedSupplier().getAsLong());
            assertEquals(43, languageEnv.getRandomSeedSupplier().getAsLong());

            setupEnv(builder.randomSeedSupplier(null).build());
            assertNull(languageEnv.getGuestClock());
            assertNull(languageEnv.getRandomSeedSupplier());
            cleanup();
        }
    }

    @Test
    public void innerContextInheritsBothServices() {
        Clock clock = new Clock();
        LongSupplier seeds = new AtomicLong()::getAndIncrement;
        setupEnv(Context.newBuilder().guestClock(clock).randomSeedSupplier(seeds).build());
        AtomicInteger checks = new AtomicInteger();
        ProxyLanguage.setDelegate(new ProxyLanguage() {
            @Override
            protected LanguageContext createContext(Env env) {
                assertSame(clock, env.getGuestClock());
                assertSame(seeds, env.getRandomSeedSupplier());
                checks.incrementAndGet();
                return super.createContext(env);
            }
        });
        try (TruffleContext inner = languageEnv.newInnerContextBuilder(ProxyLanguage.ID).initializeCreatorContext(true).build()) {
            assertEquals(languageEnv.getContext(), inner.getParent());
            assertEquals(1, checks.get());
        } finally {
            ProxyLanguage.setDelegate(new ProxyLanguage());
        }
    }
}
