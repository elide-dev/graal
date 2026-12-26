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
 * A snapshot of capture offsets in Java UTF-16 code units. Group zero is the entire match. This
 * object retains neither the input nor the runtime and remains usable after the runtime closes.
 */
public final class RE2Match {
    private final int[] offsets;

    RE2Match(Object result, int groupCount) {
        offsets = new int[groupCount * 2];
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            for (int i = 0; i < groupCount; i++) {
                offsets[2 * i] = interop.asInt(interop.invokeMember(result, "getStart", i));
                offsets[2 * i + 1] = interop.asInt(interop.invokeMember(result, "getEnd", i));
            }
        } catch (InteropException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns the number of groups, including group zero. */
    public int groupCount() {
        return offsets.length / 2;
    }

    /** Returns the inclusive start of the group, or -1 for a group that did not participate. */
    public int start(int group) {
        return offsets[2 * Objects.checkIndex(group, groupCount())];
    }

    /** Returns the exclusive end of the group, or -1 for a group that did not participate. */
    public int end(int group) {
        return offsets[2 * Objects.checkIndex(group, groupCount()) + 1];
    }
}
