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
package com.oracle.truffle.regex;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ExceptionType;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.regex.tregex.parser.RegexProgramSize;
import com.oracle.truffle.regex.util.TruffleReadOnlyKeysArray;

/**
 * Thrown when a regular expression's {@linkplain RegexProgramSize program size} exceeds the limit
 * set with {@link RegexOptions#MaxProgramSize}. This happens after parsing and before any matcher
 * is generated. Through interop, its {@linkplain InteropLibrary#getExceptionType(Object) exception
 * type} is {@link ExceptionType#RUNTIME_ERROR}, which distinguishes it from syntax errors
 * ({@link RegexSyntaxException}, {@link ExceptionType#PARSE_ERROR}) and from valid regexes that
 * TRegex cannot execute under the given options (interop {@code null}).
 */
@ExportLibrary(InteropLibrary.class)
public final class RegexProgramSizeException extends AbstractTruffleException {

    private static final long serialVersionUID = 1L;

    private static final TruffleReadOnlyKeysArray KEYS = new TruffleReadOnlyKeysArray("errorCode", "programSize", "programSizeVersion", "maxProgramSize");

    private final long programSize;
    private final int maxProgramSize;

    @TruffleBoundary
    private RegexProgramSizeException(long programSize, int maxProgramSize) {
        super(String.format("regex program size %d exceeds the limit of %d (program size version %d)", programSize, maxProgramSize, RegexProgramSize.VERSION));
        this.programSize = programSize;
        this.maxProgramSize = maxProgramSize;
    }

    @ExportMessage
    @SuppressWarnings("static-method")
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    @SuppressWarnings("static-method")
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal) {
        return KEYS;
    }

    @ExportMessage
    @SuppressWarnings("static-method")
    boolean isMemberReadable(String member) {
        return switch (member) {
            case "errorCode", "programSize", "programSizeVersion", "maxProgramSize" -> true;
            default -> false;
        };
    }

    @ExportMessage
    Object readMember(String member) throws UnknownIdentifierException {
        return switch (member) {
            case "errorCode" -> "MAX_PROGRAM_SIZE";
            case "programSize" -> programSize;
            case "programSizeVersion" -> RegexProgramSize.VERSION;
            case "maxProgramSize" -> maxProgramSize;
            default -> throw UnknownIdentifierException.create(member);
        };
    }

    /**
     * Checks the given program size against the limit in {@code options}.
     */
    public static void check(long programSize, RegexOptions options) {
        int max = options.getMaxProgramSize();
        if (max > 0 && programSize > max) {
            throw new RegexProgramSizeException(programSize, max);
        }
    }

    @ExportMessage
    @SuppressWarnings("static-method")
    ExceptionType getExceptionType() {
        return ExceptionType.RUNTIME_ERROR;
    }
}
