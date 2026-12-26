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
package com.oracle.truffle.regex.tregex.parser;

import com.oracle.truffle.regex.tregex.parser.ast.Group;
import com.oracle.truffle.regex.tregex.parser.ast.RegexAST;
import com.oracle.truffle.regex.tregex.parser.ast.Sequence;
import com.oracle.truffle.regex.tregex.parser.ast.Term;

/**
 * A deterministic size metric for a parsed regular expression, modeled on the instruction count of
 * an RE2 program ({@code Prog.numInst()} in RE2 and RE2/J), for callers that enforce a complexity
 * budget.
 * <p>
 * The size is computed from the parser tree, before any quantifier unrolling or automaton
 * construction, so it is the same in boolean and capture-group matching modes, and independent of
 * the matcher TRegex eventually selects. It is defined as follows (version {@value #VERSION}):
 * <ul>
 * <li>The program has two instructions besides the expression: a failure and a match
 * instruction.</li>
 * <li>A character class (including a single character, a case-insensitive character, {@code .} and
 * Unicode property classes) is one instruction.</li>
 * <li>An assertion ({@code ^}, {@code $}, {@code \A}, {@code \z}, {@code \b}, {@code \B}) is one
 * instruction. This includes word boundaries and multiline anchors that TRegex expands into groups
 * containing lookarounds.</li>
 * <li>A sequence is the sum of its terms; an empty sequence is one (no-op) instruction.</li>
 * <li>A group with {@code n} alternatives is the sum of its alternatives plus {@code n - 1} split
 * instructions, except that alternatives which are all single, unquantified characters or character
 * classes ({@code a|b|[0-9]}) count as one character class, as RE2's parser merges them. A
 * capturing group adds two instructions (except the implicit group 0).</li>
 * <li>A term of size {@code s} with quantifier {@code {min,max}} is {@code min * s + (max - min) * (s + 1)}
 * (one split per optional iteration); with an infinite {@code max}, it is {@code s + 1} if
 * {@code min == 0} and {@code min * s + 1} otherwise. {@code x{0}} is one instruction.</li>
 * </ul>
 * This matches RE2/J's {@code Pattern.programSize()} for common patterns: literals, character
 * classes, alternations of single characters, alternations with common prefixes (both parsers
 * factor them), captures, assertions and counted repetitions. It can differ where RE2's and
 * TRegex's parsers simplify an expression differently. The definition only changes together with
 * {@link #VERSION}.
 */
public final class RegexProgramSize {

    /**
     * Version of the metric's definition. Incremented whenever the size of any regex changes.
     */
    public static final int VERSION = 1;

    private RegexProgramSize() {
    }

    /**
     * Computes the program size of the given parser tree, saturating at {@link Long#MAX_VALUE}.
     * Must be called before {@link RegexASTPostProcessor} modifies the tree.
     */
    public static long compute(RegexAST ast) {
        // Keep the traversal iterative. Analysis runs on user input before matcher limits apply.
        Frame current = new Frame(null, ast.getRoot());
        while (true) {
            Term term = current.next();
            if (term == null) {
                long size = current.singleCharacterAlternation ? 1 : current.size;
                if (current.parent == null) {
                    return add(2, size);
                }
                Group group = current.group;
                // RE2 has no explicit lookarounds. Only the parser's expansions of word
                // boundaries and multiline anchors contain them directly.
                boolean assertion = current.hasDirectLookAround && !group.isCapturing() && !group.hasQuantifier();
                if (group.isCapturing()) {
                    size = add(size, 2);
                }
                current = current.parent;
                current.accept(group, assertion ? 1 : size);
            } else if (term.isGroup()) {
                current = new Frame(current, term.asGroup());
            } else {
                assert term.isCharacterClass() || term.isPositionAssertion() || term.isLookAroundAssertion();
                current.accept(term, 1);
            }
        }
    }

    private static final class Frame {
        private final Frame parent;
        private final Group group;
        private int alternativeIndex;
        private int termIndex;
        private long size;
        private boolean hasDirectLookAround;
        private boolean singleCharacterAlternation;

        Frame(Frame parent, Group group) {
            this.parent = parent;
            this.group = group;
            size = group.getAlternatives().size() - 1;
            singleCharacterAlternation = size > 0;
        }

        Term next() {
            while (alternativeIndex < group.getAlternatives().size()) {
                Sequence sequence = group.getAlternatives().get(alternativeIndex);
                if (termIndex < sequence.size()) {
                    return sequence.getTerms().get(termIndex++);
                }
                if (sequence.isEmpty()) {
                    size = add(size, 1);
                }
                singleCharacterAlternation &= sequence.size() == 1;
                alternativeIndex++;
                termIndex = 0;
            }
            return null;
        }

        void accept(Term term, long termSize) {
            hasDirectLookAround |= term.isLookAroundAssertion();
            singleCharacterAlternation &= term.isCharacterClass() && !term.asCharacterClass().hasQuantifier();
            if (term.isQuantifiableTerm() && term.asQuantifiableTerm().hasQuantifier()) {
                size = add(size, quantified(termSize, term.asQuantifiableTerm().getQuantifier()));
            } else {
                size = add(size, termSize);
            }
        }
    }

    private static long quantified(long size, Token.Quantifier quantifier) {
        int min = quantifier.getMin();
        if (quantifier.isInfiniteLoop()) {
            return min == 0 ? add(size, 1) : add(mul(min, size), 1);
        }
        int max = quantifier.getMax();
        if (max == 0) {
            return 1;
        }
        return add(mul(min, size), mul((long) max - min, add(size, 1)));
    }

    private static long add(long a, long b) {
        long r = a + b;
        return ((a ^ r) & (b ^ r)) < 0 ? Long.MAX_VALUE : r;
    }

    private static long mul(long a, long b) {
        long hi = Math.multiplyHigh(a, b);
        long lo = a * b;
        return (hi != 0 || lo < 0) ? Long.MAX_VALUE : lo;
    }
}
