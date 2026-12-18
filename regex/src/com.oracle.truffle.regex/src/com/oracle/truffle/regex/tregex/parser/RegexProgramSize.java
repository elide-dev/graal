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
package com.oracle.truffle.regex.tregex.parser;

import java.util.List;

import com.oracle.truffle.regex.tregex.parser.ast.AtomicGroup;
import com.oracle.truffle.regex.tregex.parser.ast.Group;
import com.oracle.truffle.regex.tregex.parser.ast.QuantifiableTerm;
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
 * the matcher TRegex eventually selects. It is defined as follows ({@value #VERSION version 1}):
 * <ul>
 * <li>The program has two instructions besides the expression: a failure and a match
 * instruction.</li>
 * <li>A character class (including a single character, a case-insensitive character, {@code .} and
 * Unicode property classes) is one instruction.</li>
 * <li>An assertion ({@code ^}, {@code $}, {@code \A}, {@code \z}, {@code \b}, {@code \B}) is one
 * instruction, as is a non-capturing group that consists only of assertions (TRegex expands word
 * boundaries into such groups).</li>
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
        return add(2, groupSize(ast.getRoot(), true));
    }

    private static long termSize(Term term) {
        long size;
        if (term.isCharacterClass() || term.isPositionAssertion() || term.isLookAroundAssertion() || term.isBackReference() || term.isSubexpressionCall()) {
            size = 1;
        } else if (term.isAtomicGroup()) {
            AtomicGroup atomicGroup = term.asAtomicGroup();
            size = groupSize(atomicGroup.getGroup(), false);
        } else if (term.isGroup()) {
            size = groupSize(term.asGroup(), false);
        } else {
            size = 1;
        }
        if (term.isQuantifiableTerm()) {
            QuantifiableTerm quantifiable = term.asQuantifiableTerm();
            if (quantifiable.hasQuantifier()) {
                return quantified(size, quantifiable.getQuantifier());
            }
        }
        return size;
    }

    private static long groupSize(Group group, boolean isRoot) {
        if (!isRoot && !group.isCapturing() && !group.hasQuantifier() && isAssertionGroup(group)) {
            return 1;
        }
        List<Sequence> alternatives = group.getAlternatives();
        if (alternatives.size() > 1 && isSingleCharacterAlternation(alternatives)) {
            // RE2's parser merges alternatives of single characters into one character class.
            long size = 1;
            return group.isCapturing() && !isRoot ? add(size, 2) : size;
        }
        long size = alternatives.size() - 1;
        for (Sequence sequence : alternatives) {
            size = add(size, sequenceSize(sequence));
        }
        if (group.isCapturing() && !isRoot) {
            size = add(size, 2);
        }
        return size;
    }

    private static long sequenceSize(Sequence sequence) {
        if (sequence.isEmpty()) {
            return 1;
        }
        long size = 0;
        for (Term term : sequence.getTerms()) {
            size = add(size, termSize(term));
        }
        return size;
    }

    private static boolean isSingleCharacterAlternation(List<Sequence> alternatives) {
        for (Sequence sequence : alternatives) {
            if (sequence.size() != 1) {
                return false;
            }
            Term term = sequence.getFirstTerm();
            if (!term.isCharacterClass() || term.asCharacterClass().hasQuantifier()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAssertionGroup(Group group) {
        for (Sequence sequence : group.getAlternatives()) {
            if (sequence.isEmpty()) {
                return false;
            }
            for (Term term : sequence.getTerms()) {
                if (term.isPositionAssertion() || term.isLookAroundAssertion()) {
                    continue;
                }
                if (term.isGroup() && !term.asGroup().isCapturing() && !term.asGroup().hasQuantifier() && isAssertionGroup(term.asGroup())) {
                    continue;
                }
                return false;
            }
        }
        return true;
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
