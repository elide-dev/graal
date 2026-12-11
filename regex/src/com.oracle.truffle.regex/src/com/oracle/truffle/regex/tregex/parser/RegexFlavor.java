/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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

import com.oracle.truffle.regex.RegexLanguage;
import com.oracle.truffle.regex.RegexSource;
import com.oracle.truffle.regex.tregex.buffer.CompilationBuffer;
import com.oracle.truffle.regex.tregex.parser.ast.RegexAST;

/**
 * An implementation of a dialect (flavor) of regular expressions other than ECMAScript. It provides
 * support for validating and parsing (building the AST) of regular expressions.
 */
public abstract class RegexFlavor {

    protected static final int BACKREFERENCES_TO_UNMATCHED_GROUPS_FAIL = 1 << 0;
    protected static final int EMPTY_CHECKS_MONITOR_CAPTURE_GROUPS = 1 << 1;
    protected static final int NESTED_CAPTURE_GROUPS_KEPT_ON_LOOP_REENTRY = 1 << 2;
    protected static final int FAILING_EMPTY_CHECKS_DONT_BACKTRACK = 1 << 3;
    protected static final int USES_LAST_GROUP_RESULT_FIELD = 1 << 4;
    protected static final int LOOKBEHINDS_RUN_LEFT_TO_RIGHT = 1 << 5;
    protected static final int NEEDS_GROUP_START_POSITIONS = 1 << 6;
    protected static final int HAS_CONDITIONAL_BACKREFERENCES = 1 << 7;
    protected static final int SUPPORTS_RECURSIVE_BACKREFERENCES = 1 << 8;
    protected static final int EMPTY_CHECKS_ON_MANDATORY_LOOP_ITERATIONS = 1 << 9;
    protected static final int BACKREFERENCE_IGNORE_CASE_MULTI_CHAR_EXPANSION = 1 << 10;
    protected static final int LOOKBEHINDS_REQUIRE_FIXED_WIDTH_PATTERN = 1 << 11;
    protected static final int FROM_INDEX_INSIDE_SURROGATE_PAIR_MOVES_FORWARD = 1 << 12;
    protected static final int RE2_EMPTY_CHECKS = 1 << 13;
    protected static final int UNROLLS_LARGE_COUNTED_REPETITIONS = 1 << 14;

    private final int traits;

    protected RegexFlavor(int traits) {
        this.traits = traits;
    }

    public abstract String getName();

    public abstract RegexLexer createLexer(RegexSource source, CompilationBuffer compilationBuffer);

    public abstract RegexParser createParser(RegexLanguage language, RegexSource source, CompilationBuffer compilationBuffer);

    public abstract RegexValidator createValidator(RegexLanguage language, RegexSource source, CompilationBuffer compilationBuffer);

    @FunctionalInterface
    public interface EqualsIgnoreCasePredicate {
        boolean test(int a, int b, boolean alternativeMode);
    }

    public abstract EqualsIgnoreCasePredicate getEqualsIgnoreCasePredicate(RegexAST ast);

    public abstract CaseFoldData.CaseFoldAlgorithm getCaseFoldAlgorithm(RegexAST ast);

    private boolean hasTrait(int traitMask) {
        return (traits & traitMask) != 0;
    }

    public boolean backreferencesToUnmatchedGroupsFail() {
        return hasTrait(BACKREFERENCES_TO_UNMATCHED_GROUPS_FAIL);
    }

    public boolean supportsRecursiveBackreferences() {
        return hasTrait(SUPPORTS_RECURSIVE_BACKREFERENCES);
    }

    public boolean emptyChecksMonitorCaptureGroups() {
        return hasTrait(EMPTY_CHECKS_MONITOR_CAPTURE_GROUPS);
    }

    public boolean nestedCaptureGroupsKeptOnLoopReentry() {
        return hasTrait(NESTED_CAPTURE_GROUPS_KEPT_ON_LOOP_REENTRY);
    }

    public boolean failingEmptyChecksDontBacktrack() {
        return hasTrait(FAILING_EMPTY_CHECKS_DONT_BACKTRACK);
    }

    public boolean canHaveEmptyLoopIterations() {
        return emptyChecksMonitorCaptureGroups() || failingEmptyChecksDontBacktrack();
    }

    public boolean usesLastGroupResultField() {
        return hasTrait(USES_LAST_GROUP_RESULT_FIELD);
    }

    public boolean lookBehindsRunLeftToRight() {
        return hasTrait(LOOKBEHINDS_RUN_LEFT_TO_RIGHT);
    }

    public boolean lookBehindsRequireFixedWidthPattern() {
        return hasTrait(LOOKBEHINDS_REQUIRE_FIXED_WIDTH_PATTERN);
    }

    public boolean needsGroupStartPositions() {
        return hasTrait(NEEDS_GROUP_START_POSITIONS);
    }

    public boolean hasConditionalBackReferences() {
        return hasTrait(HAS_CONDITIONAL_BACKREFERENCES);
    }

    public boolean matchesTransitionsStepByStep() {
        return emptyChecksMonitorCaptureGroups() || hasConditionalBackReferences() || failingEmptyChecksDontBacktrack();
    }

    /**
     * Regex flavors with this feature perform on empty-check on all iterations of a loop, including
     * on mandatory iterations. As such, a loop can terminate before having been executed the
     * required number of times.
     */
    public boolean emptyChecksOnMandatoryLoopIterations() {
        return hasTrait(EMPTY_CHECKS_ON_MANDATORY_LOOP_ITERATIONS);
    }

    /**
     * Regex flavors with this feature check empty loop iterations like RE2, which expands
     * {@code x{n,m}} into nested copies of {@code x} and {@code x{n,}} into {@code n-1} copies of
     * {@code x} followed by {@code x+}, and whose NFA simulation stops a thread when it revisits
     * a state at the same position. For a quantified expression that can match the empty string,
     * this means:
     * <ul>
     * <li>Iterations of bounded quantifiers are never subject to empty checks.</li>
     * <li>In an unbounded quantifier, the last mandatory iteration (the first iteration of
     * {@code x+}) may match the empty string, but then the loop ends: the empty check fails and the
     * matcher continues after the loop instead of backtracking. For example, {@code (?:|a)+}
     * matches {@code ""} on {@code "aaa"}.</li>
     * <li>Optional iterations of an unbounded quantifier must not match the empty string, as in
     * ECMAScript.</li>
     * </ul>
     * The flavor's parser must rewrite {@code x*} with a nullable {@code x} to {@code (?:x+|)} (or
     * {@code (?:|x+)} if non-greedy), so that the first iteration of every unbounded loop is
     * mandatory.
     */
    public boolean usesRE2EmptyChecks() {
        return hasTrait(RE2_EMPTY_CHECKS);
    }

    /**
     * Regex flavors with this feature unroll bounded quantifiers as long as the resulting parser
     * tree stays within
     * {@link com.oracle.truffle.regex.tregex.TRegexOptions#TRegexMaxParseTreeSizeForDFALargeCountedRepetitions},
     * and use that limit and
     * {@link com.oracle.truffle.regex.tregex.TRegexOptions#TRegexMaxNFASizeLargeCountedRepetitions}
     * in place of the default parser tree and NFA size limits for automaton-based matchers. Except
     * in boolean match mode, quantified groups are unrolled regardless of their size. This is meant
     * for flavors that force linear execution and allow large counted repetitions, like RE2: except
     * in boolean match mode, a regex with a bounded quantifier that is not unrolled has no matcher
     * at all.
     */
    public boolean unrollsLargeCountedRepetitions() {
        return hasTrait(UNROLLS_LARGE_COUNTED_REPETITIONS);
    }

    /**
     * Regex flavors with this feature perform full multi-character expansion on back-references in
     * ignore-case mode, allowing backreferences to match more or less characters than the
     * referenced group. For example, regex {@code (\uFB00)\\1} matches {@code "FF\uFB00"} in
     * ignore-case mode.
     */
    public boolean backreferenceIgnoreCaseMultiCharExpansion() {
        return hasTrait(BACKREFERENCE_IGNORE_CASE_MULTI_CHAR_EXPANSION);
    }

    /**
     * Regex flavors with this feature never report a match starting before {@code fromIndex}: in
     * UTF-16 mode, a {@code fromIndex} pointing to the low surrogate of a valid surrogate pair is
     * moved forward past the pair, to the next code point boundary. Without this feature, such a
     * {@code fromIndex} is moved back to the pair's high surrogate, as required by ECMAScript.
     */
    public boolean fromIndexInsideSurrogatePairMovesForward() {
        return hasTrait(FROM_INDEX_INSIDE_SURROGATE_PAIR_MOVES_FORWARD);
    }
}
