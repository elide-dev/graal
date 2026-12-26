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
package org.graalvm.regex.re2;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.regex.PatternSyntaxException;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Instrument;

import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.regex.RE2Instrument;
import com.oracle.truffle.regex.RegexProgramSizeException;
import com.oracle.truffle.regex.RegexSyntaxException;

/**
 * A closeable owner for the RE2 dialect of Truffle regular expressions. Each runtime owns a private
 * polyglot context and its engine. Share a runtime across Java threads and close it when its patterns
 * are no longer needed. Calls temporarily enter the owner, restoring any previous context on return.
 */
public final class RE2Runtime implements AutoCloseable {
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final Context context;
    private final RE2Instrument parser;

    private RE2Runtime(Context context, RE2Instrument parser) {
        this.context = context;
        this.parser = parser;
    }

    /** Creates an independent runtime without requiring an entered context. */
    public static RE2Runtime create() {
        Context context = Context.create();
        try {
            Instrument instrument = context.getEngine().getInstruments().get(RE2Instrument.ID);
            if (instrument == null) {
                throw new IllegalStateException("Missing Truffle regular expression instrument");
            }
            return new RE2Runtime(context, Objects.requireNonNull(instrument.lookup(RE2Instrument.class)));
        } catch (RuntimeException | Error e) {
            context.close();
            throw e;
        }
    }

    /** Compiles a pattern with no program size budget. See {@link #compile(String, int)}. */
    public RE2Pattern compile(String pattern) {
        return compile(pattern, 0);
    }

    /**
     * Compiles an RE2 expression, including any inline RE2 flags. No compiled-pattern cache is kept.
     *
     * @param pattern the expression without delimiters
     * @param maxProgramSize maximum program size, or zero for no limit
     * @throws PatternSyntaxException for invalid RE2 syntax
     * @throws RE2ResourceException if the program exceeds the requested limit
     * @throws UnsupportedOperationException if the linear-time engine cannot execute the pattern
     * @throws IllegalStateException if this runtime is closed
     */
    public RE2Pattern compile(String pattern, int maxProgramSize) {
        Objects.requireNonNull(pattern);
        if (maxProgramSize < 0) {
            throw new IllegalArgumentException("Negative maximum program size");
        }
        return use(() -> compileEntered(pattern, maxProgramSize));
    }

    private RE2Pattern compileEntered(String pattern, int maxProgramSize) {
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            try {
                Object compiled = parser.compile(pattern, maxProgramSize);
                if (interop.isNull(compiled)) {
                    throw new UnsupportedOperationException("RE2 cannot execute this pattern with linear-time matching");
                }
                return new RE2Pattern(this, compiled, interop.asInt(interop.readMember(compiled, "groupCount")),
                                interop.asLong(interop.readMember(compiled, "programSize")), interop.asInt(interop.readMember(compiled, "programSizeVersion")));
            } catch (RegexSyntaxException e) {
                throw new PatternSyntaxException(e.getMessage(), pattern, interop.getSourceLocation(e).getCharIndex());
            } catch (RegexProgramSizeException e) {
                throw new RE2ResourceException(e.getMessage(), interop.asLong(interop.readMember(e, "programSize")), maxProgramSize, interop.asInt(interop.readMember(e, "programSizeVersion")));
            }
        } catch (InteropException e) {
            throw new IllegalStateException(e);
        }
    }

    <T> T use(Supplier<T> operation) {
        lifecycle.readLock().lock();
        try {
            context.enter();
            try {
                return operation.get();
            } finally {
                context.leave();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /**
     * Waits for active calls and closes this runtime. Further compilation and matching throw
     * {@link IllegalStateException}. Calling this method more than once has no effect.
     */
    @Override
    public void close() {
        if (lifecycle.getReadHoldCount() != 0) {
            throw new IllegalStateException("Cannot close an active RE2 runtime from its own call");
        }
        lifecycle.writeLock().lock();
        try {
            context.close();
        } finally {
            lifecycle.writeLock().unlock();
        }
    }
}
