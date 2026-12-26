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
package com.oracle.truffle.regex.tregex.test;

import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.truffle.regex.tregex.string.Encoding;

public class RE2ProgramSizeTest extends RegexTestBase {

    @Override
    Map<String, String> getEngineOptions() {
        return RE2Tests.ENGINE_OPTIONS;
    }

    @Override
    Encoding getTRegexEncoding() {
        return Encoding.UTF_16;
    }

    private Value compileWith(String pattern, Map<String, String> extraOptions) {
        return compileRegex(context, pattern, "", options(extraOptions), getTRegexEncoding());
    }

    private long programSize(String pattern) {
        Value compiled = compileRegex(pattern, "");
        Assert.assertEquals(1, compiled.getMember("programSizeVersion").asInt());
        long size = compiled.getMember("programSize").asLong();
        Value booleanRegex = compileRegexBoolean(context, pattern, "", options(), getTRegexEncoding());
        Assert.assertEquals(pattern + " (boolean match)", size, booleanRegex.getMember("programSize").asLong());
        Value analysis = compileWith(pattern, Map.of("regexDummyLang.Analyze", "true"));
        Assert.assertEquals(pattern + " (analysis)", size, analysis.getMember("programSize").asLong());
        Assert.assertEquals(1, analysis.getMember("programSizeVersion").asInt());
        return size;
    }

    @Test
    public void programSize() {
        // elide-dev/graal#208. Where RE2's parser does not simplify the expression further, the
        // size is RE2/J's Pattern.programSize(): a fail and a match instruction plus the
        // expression's instructions.
        Assert.assertEquals(3, programSize(""));
        Assert.assertEquals(3, programSize("a"));
        Assert.assertEquals(5, programSize("abc"));
        Assert.assertEquals(3, programSize("a|b|c"));
        Assert.assertEquals(3, programSize("[a-z]"));
        Assert.assertEquals(3, programSize("\\p{L}"));
        Assert.assertEquals(3, programSize("(?i)k"));
        Assert.assertEquals(3, programSize("."));
        Assert.assertEquals(5, programSize("(a)"));
        Assert.assertEquals(4, programSize("a*"));
        Assert.assertEquals(4, programSize("a+"));
        Assert.assertEquals(4, programSize("a?"));
        Assert.assertEquals(10, programSize("a{2,5}"));
        Assert.assertEquals(6, programSize("a{3,}"));
        Assert.assertEquals(7, programSize("ab|cd"));
        Assert.assertEquals(5, programSize("(?:ab)*"));
        Assert.assertEquals(3, programSize("\\b"));
        Assert.assertEquals(3, programSize("\\B"));
        Assert.assertEquals(4, programSize("^$"));
        Assert.assertEquals(4, programSize("(?:^$)"));
        Assert.assertEquals(4, programSize("(?m)^$"));
        Assert.assertEquals(4, programSize("(?:\\b\\B)"));
        Assert.assertEquals(7, programSize("(a|)"));
        Assert.assertEquals(2003, programSize(".{0,1000}x"));
        Assert.assertEquals(3, programSize("a{0}"));
        // Like RE2, the parser factors the common prefix: ab(?:c|d) -> ab[cd].
        Assert.assertEquals(5, programSize("abc|abd"));
        // Version 1 uses TRegex simplifications, which can differ in either direction from
        // RE2/J 1.8 (respectively 6 and 8).
        Assert.assertEquals(4, programSize("a*a*"));
        Assert.assertEquals(9, programSize("(a?)*"));
        // The group count is reported by analysis without compiling.
        Value analysis = compileWith("(a)(?:b)(c)", Map.of("regexDummyLang.Analyze", "true"));
        Assert.assertEquals(3, analysis.getMember("groupCount").asInt());
        // Analysis does not need a matcher: this regex has no linear-time matcher outside boolean
        // match mode (see largeRepetitions), but its size is known.
        Assert.assertTrue(compileRegex("(a?){1000}", "").isNull());
        Assert.assertEquals(4002, compileWith("(a?){1000}", Map.of("regexDummyLang.Analyze", "true")).getMember("programSize").asLong());
    }

    @Test
    public void maxProgramSize() {
        // elide-dev/graal#208: a limit equal to the size accepts, one less rejects, before any
        // matcher is generated, and the rejection is not a syntax error.
        for (String pattern : new String[]{"abc", "(a|b)+c", "[a-z]{1,1000}", "(?i)\\w+@\\w+\\.com"}) {
            long size = programSize(pattern);
            String limit = String.valueOf(size);
            String below = String.valueOf(size - 1);
            Assert.assertFalse(compileWith(pattern, Map.of("regexDummyLang.MaxProgramSize", limit)).isNull());
            Assert.assertEquals(size, compileWith(pattern, Map.of("regexDummyLang.MaxProgramSize", limit, "regexDummyLang.Analyze", "true")).getMember("programSize").asLong());
            for (Map<String, String> extra : List.of(Map.of("regexDummyLang.MaxProgramSize", below), Map.of("regexDummyLang.MaxProgramSize", below, "regexDummyLang.Analyze", "true"),
                            Map.of("regexDummyLang.MaxProgramSize", below, "regexDummyLang.BooleanMatch", "true"))) {
                try {
                    compileWith(pattern, extra);
                    Assert.fail(pattern + " " + extra);
                } catch (PolyglotException e) {
                    Assert.assertTrue(e.getMessage(), e.isGuestException());
                    Assert.assertFalse(e.getMessage(), e.isSyntaxError());
                    Value exception = e.getGuestObject();
                    Assert.assertEquals("MAX_PROGRAM_SIZE", exception.getMember("errorCode").asString());
                    Assert.assertEquals(size, exception.getMember("programSize").asLong());
                    Assert.assertEquals(size - 1, exception.getMember("maxProgramSize").asLong());
                    Assert.assertEquals(1, exception.getMember("programSizeVersion").asInt());
                }
            }
        }
        // Syntax errors stay syntax errors, whatever the limit.
        try {
            compileWith("[", Map.of("regexDummyLang.MaxProgramSize", "1"));
            Assert.fail();
        } catch (PolyglotException e) {
            Assert.assertTrue(e.getMessage(), e.isSyntaxError());
        }
        // A valid regex without a matcher (an execution bailout) is still interop null when it is
        // within the limit, and a resource rejection when it is not.
        Assert.assertTrue(compileWith("(a?){1000}", Map.of("regexDummyLang.MaxProgramSize", "100000")).isNull());
        try {
            compileWith("(a?){1000}", Map.of("regexDummyLang.MaxProgramSize", "100"));
            Assert.fail();
        } catch (PolyglotException e) {
            Assert.assertFalse(e.getMessage(), e.isSyntaxError());
        }
    }

    @Test
    public void cachedRegex() {
        String pattern = "(ab|cd)+";
        Source source = sourceBuilder(pattern, "", options(), getTRegexEncoding()).cached(true).buildLiteral();
        Value compiled = context.eval(source);
        long size = compiled.getMember("programSize").asLong();
        for (int i = 0; i < 100; i++) {
            Assert.assertTrue(execRegexBoolean(compiled, getTRegexEncoding(), "abcd", 0).asBoolean());
            Assert.assertTrue(execRegex(compiled, getTRegexEncoding(), "abcd", 0).getMember("isMatch").asBoolean());
        }
        Value cached = context.eval(source);
        Assert.assertEquals(compiled, cached);
        Assert.assertEquals(size, cached.getMember("programSize").asLong());
        PolyglotException error = Assert.assertThrows(PolyglotException.class, () -> compileWith(pattern, Map.of("regexDummyLang.MaxProgramSize", String.valueOf(size - 1))));
        Assert.assertEquals("MAX_PROGRAM_SIZE", error.getGuestObject().getMember("errorCode").asString());
        Assert.assertEquals(size, context.eval(source).getMember("programSize").asLong());
    }

    @Test
    public void re2Only() {
        for (String flavor : List.of("RE2", "ECMAScript", "RE2", "JavaUtilPattern")) {
            Value regex = compileWith("abc", Map.of("regexDummyLang.Flavor", flavor));
            Assert.assertEquals(flavor, flavor.equals("RE2"), regex.hasMember("programSize"));
            Assert.assertEquals(flavor, flavor.equals("RE2"), regex.getMemberKeys().contains("programSizeVersion"));
        }
        for (Map<String, String> invalid : List.of(
                        Map.of("regexDummyLang.Flavor", "ECMAScript", "regexDummyLang.Analyze", "true"),
                        Map.of("regexDummyLang.Flavor", "ECMAScript", "regexDummyLang.MaxProgramSize", "3"),
                        Map.of("regexDummyLang.MaxProgramSize", "-1"),
                        Map.of("regexDummyLang.Validate", "true", "regexDummyLang.MaxProgramSize", "3"),
                        Map.of("regexDummyLang.Validate", "true", "regexDummyLang.Analyze", "true"),
                        Map.of("regexDummyLang.GenerateInput", "true", "regexDummyLang.Analyze", "true"))) {
            PolyglotException error = Assert.assertThrows(PolyglotException.class, () -> compileWith("abc", invalid));
            Assert.assertTrue(error.getMessage(), error.isSyntaxError());
        }
        PolyglotException syntax = Assert.assertThrows(PolyglotException.class,
                        () -> compileWith("[", Map.of("regexDummyLang.Analyze", "true", "regexDummyLang.MaxProgramSize", "1")));
        Assert.assertTrue(syntax.getMessage(), syntax.isSyntaxError());
        Assert.assertTrue(compileWith("abc", Map.of("regexDummyLang.Validate", "true")).isNull());
        Assert.assertEquals(5, compileWith("abc", Map.of("regexDummyLang.MaxProgramSize", "0")).getMember("programSize").asLong());
    }

    @Test
    public void inlineOptions() {
        Value analysis = context.eval("regexDummyLang", "Flavor=RE2,Analyze=true,MaxProgramSize=5/abc/");
        Assert.assertFalse(analysis.hasMember("exec"));
        Assert.assertEquals(5, analysis.getMember("programSize").asLong());
        PolyglotException error = Assert.assertThrows(PolyglotException.class, () -> context.eval("regexDummyLang", "Flavor=RE2,MaxProgramSize=4/abc/"));
        Assert.assertEquals("MAX_PROGRAM_SIZE", error.getGuestObject().getMember("errorCode").asString());
    }

    @Test
    public void nestedGroups() {
        int depth = 8000;
        Value analysis = compileWith("(".repeat(depth) + "a" + ")".repeat(depth), Map.of("regexDummyLang.Analyze", "true"));
        Assert.assertEquals(2 * depth + 3, analysis.getMember("programSize").asLong());
        Assert.assertEquals(depth + 1, analysis.getMember("groupCount").asInt());
    }
}
