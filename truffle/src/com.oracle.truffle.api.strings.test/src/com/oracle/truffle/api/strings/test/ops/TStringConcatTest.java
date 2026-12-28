/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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

package com.oracle.truffle.api.strings.test.ops;

import static com.oracle.truffle.api.strings.TruffleString.Encoding.UTF_16;
import static org.junit.runners.Parameterized.Parameter;

import java.util.Arrays;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import com.oracle.truffle.api.strings.MutableTruffleString;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.api.strings.TruffleStringIterator;
import com.oracle.truffle.api.strings.test.TStringTestBase;
import com.oracle.truffle.api.strings.test.TStringTestUtil;

@RunWith(Parameterized.class)
public class TStringConcatTest extends TStringTestBase {

    @Parameter public TruffleString.ConcatNode node;
    @Parameter(1) public MutableTruffleString.ConcatNode nodeMutable;

    @Parameters(name = "{0}, {1}")
    public static Iterable<Object[]> data() {
        return Arrays.asList(
                        new Object[]{TruffleString.ConcatNode.create(), MutableTruffleString.ConcatNode.create()},
                        new Object[]{TruffleString.ConcatNode.getUncached(), MutableTruffleString.ConcatNode.getUncached()});
    }

    @Test
    public void testAll() throws Exception {
        forAllStrings(true, (a, arrayA, codeRangeA, isValidA, encodingA, codepointsA, byteIndicesA) -> {
            forAllStrings(new TruffleString.Encoding[]{encodingA}, true, (b, arrayB, codeRangeB, isValidB, encodingB, codepointsB, byteIndicesB) -> {
                byte[] expected = TStringTestUtil.concat(arrayA, arrayB);
                assertBytesEqual(node.execute(a, b, encodingA, true), encodingA, expected);
                assertBytesEqual(node.execute(a, b, encodingA, false), encodingA, expected);
                assertBytesEqual(nodeMutable.execute(a, b, encodingA), encodingA, expected);
            });
        });
    }

    @Test
    public void testLazyBrokenUTF16() {
        String chunk = "\u0100".repeat(40) + "\ud800\udc00";
        checkUTF16Concat("\udc00", chunk, false, true);
        checkUTF16Concat(chunk, "\ud800", false, true);
        // A pair can form across the join even when another unpaired surrogate remains.
        checkUTF16Concat(chunk + "\ud800", "\udc00", true, false);
        checkUTF16Concat("\udc00" + chunk + "\ud800", "\udc00", false, false);
    }

    private void checkUTF16Concat(String left, String right, boolean valid, boolean lazy) {
        String expected = left + right;
        TruffleString result = node.execute(TruffleString.fromJavaStringUncached(left, UTF_16), TruffleString.fromJavaStringUncached(right, UTF_16), UTF_16, true);
        Assert.assertEquals(valid, result.isValidUncached(UTF_16));
        Assert.assertEquals(expected.codePointCount(0, expected.length()), result.codePointLengthUncached(UTF_16));
        if (!Boolean.getBoolean("truffle.strings.debug-always-create-java-string")) {
            Assert.assertEquals(lazy, result.toStringDebug().contains("Concat("));
        }
        result.materializeUncached(UTF_16);
        Assert.assertEquals(expected, result.toJavaStringUncached());
        TruffleStringIterator it = result.createCodePointIteratorUncached(UTF_16);
        for (int i = 0; i < expected.length();) {
            int cp = expected.codePointAt(i);
            Assert.assertEquals(cp, it.nextUncached(UTF_16));
            i += Character.charCount(cp);
        }
        Assert.assertFalse(it.hasNext());
    }

    @Test
    public void testNull() throws Exception {
        checkNullSSE((s1, s2, e) -> node.execute(s1, s2, e, true));
        checkNullSSE((s1, s2, e) -> node.execute(s1, s2, e, false));
        checkNullSSE((s1, s2, e) -> nodeMutable.execute(s1, s2, e));
    }
}
