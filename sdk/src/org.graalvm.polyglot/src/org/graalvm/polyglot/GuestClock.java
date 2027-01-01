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
package org.graalvm.polyglot;

/**
 * Supplies time to guest languages that support {@link Context.Builder#guestClock(GuestClock)}.
 * Implementations must be thread-safe and must not reenter the context. The same clock can serve
 * several languages, inner contexts and guest threads. Engine scheduling and host timeouts continue
 * to use host time.
 *
 * @since 25.7
 */
public interface GuestClock {
    /**
     * Returns wall time in nanoseconds since the Unix epoch.
     *
     * @since 25.7
     */
    long epochNanos();

    /**
     * Returns nondecreasing time in nanoseconds from an arbitrary origin.
     *
     * @since 25.7
     */
    long monotonicNanos();

    /**
     * Handles a guest request to sleep for a nonnegative number of nanoseconds. A virtual clock
     * can advance instead of blocking. Preserve the language's interruption and cancellation
     * semantics when implementing a blocking sleep.
     *
     * @since 25.7
     */
    void sleepNanos(long nanos);

    /**
     * Returns nondecreasing process CPU time in nanoseconds, or {@code -1} to use the language's
     * fallback. Use the same mode throughout the lifetime of a context.
     *
     * @since 25.7
     */
    default long processTimeNanos() {
        return -1;
    }

    /**
     * Returns thread CPU time in nanoseconds. The default follows the monotonic clock.
     *
     * @since 25.7
     */
    default long threadTimeNanos() {
        return monotonicNanos();
    }
}
