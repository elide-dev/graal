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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.PatternSyntaxException;

import org.graalvm.polyglot.Context;
import org.graalvm.regex.re2.RE2Match;
import org.graalvm.regex.re2.RE2Pattern;
import org.graalvm.regex.re2.RE2ResourceException;
import org.graalvm.regex.re2.RE2Runtime;
import org.junit.Assert;
import org.junit.Test;

/** Exercises host ownership without entering the regex dummy language. */
public class RE2HostTest {
    @Test
    public void concurrentFirstUse() throws Exception {
        try (RE2Runtime runtime = RE2Runtime.create()) {
            RE2Pattern pattern = runtime.compile("(a+)(b)?");
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                CountDownLatch ready = new CountDownLatch(8);
                List<Future<Void>> workers = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    int index = i;
                    workers.add(pool.submit(() -> {
                        String input = "x".repeat(index) + "aaab";
                        ready.countDown();
                        Assert.assertTrue(ready.await(30, TimeUnit.SECONDS));
                        for (int j = 0; j < 100; j++) {
                            RE2Match match = pattern.find(input);
                            Assert.assertEquals(index, match.start(0));
                            Assert.assertEquals(index + 3, match.end(1));
                            Assert.assertEquals(index + 4, match.end(2));
                            Assert.assertTrue(pattern.matches(input, index));
                        }
                        Assert.assertTrue(runtime.compile("a{" + (index + 1) + "}").matches("aaaaaaaa"));
                        return null;
                    }));
                }
                for (Future<Void> worker : workers) {
                    worker.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    public void nestedAndClosedOwners() {
        RE2Pattern pattern;
        RE2Match match;
        RE2Runtime runtime = RE2Runtime.create();
        try (runtime) {
            pattern = runtime.compile("(a/b)(c)?");
            RE2Pattern nested;
            try (Context unrelated = Context.create()) {
                unrelated.enter();
                try {
                    Assert.assertFalse(unrelated.getEngine().getLanguages().containsKey("regex"));
                    Assert.assertTrue(pattern.matches("a/b"));
                    nested = runtime.compile("(?i)xyz");
                    Assert.assertThrows(PatternSyntaxException.class, () -> runtime.compile("(?=a)"));
                    Assert.assertEquals(unrelated, Context.getCurrent());
                } finally {
                    unrelated.leave();
                }
            }
            Assert.assertTrue(nested.matches("XYZ"));
            match = pattern.find("x a/b");
            Assert.assertEquals(3, pattern.groupCount());
        }
        runtime.close();
        Assert.assertThrows(IllegalStateException.class, () -> runtime.compile("a"));
        Assert.assertThrows(IllegalStateException.class, () -> pattern.matches("a/b"));
        Assert.assertThrows(IllegalStateException.class, () -> pattern.find("a/b"));
        Assert.assertEquals(3, match.groupCount());
        Assert.assertEquals(2, match.start(1));
        Assert.assertEquals(5, match.end(1));
        Assert.assertEquals(-1, match.start(2));
        Assert.assertEquals(-1, match.end(2));
        Assert.assertThrows(IndexOutOfBoundsException.class, () -> match.start(-1));
        Assert.assertThrows(IndexOutOfBoundsException.class, () -> match.end(3));
    }

    @Test
    public void utf16Search() {
        try (RE2Runtime runtime = RE2Runtime.create()) {
            String input = "\uD83D\uDE00x";
            RE2Pattern any = runtime.compile(".");
            Assert.assertEquals(2, any.find(input).end(0));
            Assert.assertEquals(2, any.find(input, 1).start(0));
            Assert.assertFalse(any.matches(input, 3));
            Assert.assertNull(any.find(input, 3));
            Assert.assertEquals(2, runtime.compile("").find(input, 1).start(0));
            Assert.assertEquals(3, runtime.compile("").find(input, 3).end(0));
            Assert.assertFalse(runtime.compile("^x").matches(input, 2));
            Assert.assertThrows(IndexOutOfBoundsException.class, () -> any.find(input, -1));
            Assert.assertThrows(IndexOutOfBoundsException.class, () -> any.matches(input, 4));
        }
    }

    @Test
    public void compileOutcomes() {
        try (RE2Runtime runtime = RE2Runtime.create()) {
            Assert.assertThrows(IllegalArgumentException.class, () -> runtime.compile("a", -1));
            Assert.assertTrue(runtime.compile("a/b/").matches("x a/b/"));
            String invalid = "\uD83D\uDE00/a(?=b)";
            PatternSyntaxException syntax = Assert.assertThrows(PatternSyntaxException.class, () -> runtime.compile(invalid, 1));
            Assert.assertEquals(invalid, syntax.getPattern());
            Assert.assertEquals(4, syntax.getIndex());
            RE2Pattern pattern = runtime.compile("a{2,5}", 10);
            Assert.assertEquals(10, pattern.programSize());
            Assert.assertEquals(1, pattern.programSizeVersion());
            RE2ResourceException limit = Assert.assertThrows(RE2ResourceException.class, () -> runtime.compile("a{2,5}", 9));
            Assert.assertEquals(pattern.programSize(), limit.programSize());
            Assert.assertEquals(pattern.programSizeVersion(), limit.programSizeVersion());
            Assert.assertEquals(9, limit.maxProgramSize());
            Assert.assertThrows(UnsupportedOperationException.class, () -> runtime.compile("(a?){1000}"));
        }
    }
}
