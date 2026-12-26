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

import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;

/**
 * An immutable RE2 pattern usable concurrently until its {@link RE2Runtime} is closed. Searches
 * cover the full input. Indices count UTF-16 code units. A search starting inside a surrogate pair
 * advances past that pair. All matching state is local to a call.
 */
public final class RE2Pattern {
    private final RE2Runtime owner;
    private final Object compiled;
    private final int groupCount;
    private final long programSize;
    private final int programSizeVersion;

    RE2Pattern(RE2Runtime owner, Object compiled, int groupCount, long programSize, int programSizeVersion) {
        this.owner = owner;
        this.compiled = compiled;
        this.groupCount = groupCount;
        this.programSize = programSize;
        this.programSizeVersion = programSizeVersion;
    }

    /** Returns the number of groups, including group zero for the whole match. */
    public int groupCount() {
        return groupCount;
    }

    /** Returns the size used for the program budget. */
    public long programSize() {
        return programSize;
    }

    /** Returns the version of the program size calculation. */
    public int programSizeVersion() {
        return programSizeVersion;
    }

    /** Returns whether a match occurs anywhere in the input. */
    public boolean matches(String input) {
        return matches(input, 0);
    }

    /** Returns whether a match starts at or after {@code fromIndex}. See {@link #find(String, int)}. */
    public boolean matches(String input, int fromIndex) {
        return owner.use(() -> execute(input, fromIndex) != null);
    }

    /** Finds the first leftmost match, or returns {@code null} when the search fails. */
    public RE2Match find(String input) {
        return find(input, 0);
    }

    /**
     * Returns the first match starting at or after {@code fromIndex}, or {@code null}. The search
     * start does not change the region used by anchors and word boundaries. To continue past an
     * empty match, advance by one Unicode code point, stopping at the end of the input.
     *
     * @throws IndexOutOfBoundsException if the index is negative or greater than the input length
     * @throws IllegalStateException if the owner is closed
     */
    public RE2Match find(String input, int fromIndex) {
        return owner.use(() -> {
            Object result = execute(input, fromIndex);
            return result == null ? null : new RE2Match(result, groupCount);
        });
    }

    private Object execute(String input, int fromIndex) {
        Objects.checkFromToIndex(fromIndex, fromIndex, input.length());
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            Object result = interop.invokeMember(compiled, "exec", input, fromIndex);
            return interop.asBoolean(interop.readMember(result, "isMatch")) ? result : null;
        } catch (InteropException e) {
            throw new IllegalStateException(e);
        }
    }
}
