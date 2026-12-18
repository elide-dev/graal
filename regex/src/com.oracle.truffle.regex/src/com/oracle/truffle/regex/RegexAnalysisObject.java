/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.regex;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.regex.tregex.parser.RegexProgramSize;
import com.oracle.truffle.regex.util.TruffleReadOnlyKeysArray;

/**
 * The result of parsing a regular expression with {@link RegexOptions#Analyze}: the regex is valid
 * (otherwise parsing throws a {@link RegexSyntaxException}), and no matcher was generated. Members:
 * <ul>
 * <li>{@code long programSize}: the {@linkplain RegexProgramSize program size}, the same value as
 * the {@code programSize} member of a compiled {@link RegexObject} for the same pattern and
 * flags.</li>
 * <li>{@code int programSizeVersion}: the version of the program size definition.</li>
 * <li>{@code int groupCount}: the number of capture groups, including group 0.</li>
 * </ul>
 * Whether TRegex can actually execute the regex under given options (e.g. in linear time) is only
 * known after compiling it; analysis does not build a matcher.
 */
public final class RegexAnalysisObject extends AbstractConstantKeysObject {

    private static final String PROP_PROGRAM_SIZE = "programSize";
    private static final String PROP_PROGRAM_SIZE_VERSION = "programSizeVersion";
    private static final String PROP_GROUP_COUNT = "groupCount";
    private static final TruffleReadOnlyKeysArray KEYS = new TruffleReadOnlyKeysArray(PROP_PROGRAM_SIZE, PROP_PROGRAM_SIZE_VERSION, PROP_GROUP_COUNT);

    private final long programSize;
    private final int groupCount;

    public RegexAnalysisObject(long programSize, int groupCount) {
        this.programSize = programSize;
        this.groupCount = groupCount;
    }

    public long getProgramSize() {
        return programSize;
    }

    public int getGroupCount() {
        return groupCount;
    }

    @Override
    public TruffleReadOnlyKeysArray getKeys() {
        return KEYS;
    }

    @Override
    public boolean isMemberReadableImpl(String symbol) {
        switch (symbol) {
            case PROP_PROGRAM_SIZE:
            case PROP_PROGRAM_SIZE_VERSION:
            case PROP_GROUP_COUNT:
                return true;
            default:
                return false;
        }
    }

    @Override
    public Object readMemberImpl(String symbol) throws UnknownIdentifierException {
        switch (symbol) {
            case PROP_PROGRAM_SIZE:
                return programSize;
            case PROP_PROGRAM_SIZE_VERSION:
                return RegexProgramSize.VERSION;
            case PROP_GROUP_COUNT:
                return groupCount;
            default:
                CompilerDirectives.transferToInterpreterAndInvalidate();
                throw UnknownIdentifierException.create(symbol);
        }
    }

    @Override
    public String toString() {
        return "RegexAnalysis{programSize=" + programSize + ", groupCount=" + groupCount + "}";
    }
}
