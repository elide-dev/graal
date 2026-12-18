# TRegex Changelog

This changelog summarizes major changes between TRegex versions relevant to language implementors integrating TRegex into their language. This document will focus on API changes relevant to integrators of TRegex.

## Version 25.6.0-elide.4
* `RE2` flavor: counted repetitions up to RE2's limit of 1000, such as `.{0,1000}x` or `[a-z]{1,1000}`, no longer exceed TRegex's automaton size limits, and compile to a matcher in both normal and `BooleanMatch` mode instead of returning null. RE2 regexes get larger automaton size limits. A large repetition of an expression that can match the empty string, such as `(a?){1000}`, can still exceed them.
* `RE2` flavor: equal successive counted repetitions are no longer merged beyond RE2's limit of 1000, so `x{1000}x{1000}` compiles like in RE2 instead of returning null.
* Added the `Analyze` option, which returns an analysis object (`programSize`, `programSizeVersion`, `groupCount`) instead of a matcher, and the `MaxProgramSize` option, which rejects regexes whose program size exceeds the limit with a `RUNTIME_ERROR` interop exception before generating a matcher. Compiled regex objects have new `programSize` and `programSizeVersion` members. The program size is an RE2-style instruction count, the same in boolean and capture-group mode, see `RegexProgramSize` and [docs/README.md](docs/README.md#program-size).

## Version 25.5.5-elide.28
* `RE2` flavor: loop iterations that match the empty string now follow RE2. An empty first iteration of an unbounded loop ends the loop, and iterations of bounded loops are not subject to empty checks. For example, `(|a)*` now matches the empty string at the start of `aaa`, as in RE2, instead of `aaa`.
* `RE2` flavor: with `Encoding=UTF-16`, a `fromIndex` that points to the low surrogate of a valid surrogate pair now starts the search after the pair, so a match never starts before `fromIndex`. Previously, the search started at the pair's high surrogate.

## Version 25.5.5-elide.27
* Added the `RE2` regex flavor (`Flavor=RE2`), which implements the syntax and leftmost-first semantics of [RE2](https://github.com/google/re2/wiki/Syntax). The flavor always implies `ForceLinearExecution`. `\C` and RE2's leftmost-longest matching mode are not supported. See [docs/README.md](docs/README.md#re2-flavor) for details.

## Version 25.1.3
* Updated JS and Python regex flavors to Unicode 17.0.

## Version 25.0.0

* Added support for bounded quantifiers in DFA matchers in boolean match mode. Nested bounded quantifiers and some interplay with lookarounds remain unsupported.
* Added support for Truffle Source Options. Options embedded into the regex source string are now deprecated, but flags remain as they are, i.e. the expected source format changes from `options/regex/flags` to `/regex/flags`. See `RegexOptions` for details.
* Added a new option `ForceLinearExecution`, which causes a bailout on all regexes that TRegex cannot execute in linear time.

## Version 24.2.0

* Implemented the [Regular Expression Pattern Modifiers](https://github.com/tc39/proposal-regexp-modifiers) proposal for ECMAScript regular expressions.

## Version 24.0.0

* Added support for atomic groups and possessive quantifiers in Python regular expressions.

## Version 23.1.0

* Added support for Unicode sets mode (`v` flag) in ECMAScript regular expressions.
* Added support for duplicate named capturing groups in ECMAScript regular expressions.

## Version 23.0.0

* Updated Unicode data (case-folding, character properties) to version 15 of the Unicode standard.
* Dropped `Flavor=PythonStr` and `Flavor=PythonBytes` in favor of `Flavor=Python,Encoding=UTF-32` and `Flavor=Python,Encoding=LATIN-1`.
* Dropped support for the `execBytes(byte[] input, int fromIndex)` entrypoint.
* Dropped support for `TruffleObject`s with characters/code points as array elements.
* Added support for conditional back-references (e.g. `(foo)(?(1)bar|no_foo)`) in Python and Ruby regular expressions.
* Added support for case-insensitive back-references in Python and Ruby regular expressions.
* Added support for locale-sensitive Python regular expressions.
* TRegex is no longer included by default in the GraalVM download and needs to be installed as a component using gu install regex.

## Version 22.2.0

* Added support for atomic groups and possessive quantifiers in Ruby regular expressions by using the backtracking.

## Version 22.1.0

* Added a `lastGroup` field to regex results. Its value is tracked when using the Python regex dialect and it indicates the last capture group to have been matched.
* Added boolean matching mode (`execBoolean`), which allows omitting `RegexResult` objects in cases where capture groups are known to never be queried.
* Added `MustAdvance` and `PythonMode` options for better Python support.
* Support for named character escapes in Python regular expressions.
* Limited support for \G anchors in Ruby regular expressions.
* Dropped sticky flag from Python regular expressions.
* Added support for non-recursive subexpression calls in Ruby regular expressions.

## Version 22.0.0

* Added new `ASCII` encoding that callers can use when compiling a regex to limit the range of code point matches to [0x00, 0x7f].
* Updated Unicode data (case-folding, character properties) to version 14 of the Unicode standard.

## Version 21.3.0

* Support for case-insensitive matching in Ruby regular expressions.
* Added Regexp option IgnoreAtomicGroups for treating atomic groups as ordinary groups.
* Compiled regular expressions export the `isBacktracking` boolean member, which can be used to determine if the regexp can backtrack and potentially lead to exponential runtime.

## Version 21.2.0

* Added support for the `hasIndices` (`d`) flag in ECMAScript regular expressions.

## Version 20.2.0

* Introduced on-the-fly decoding for UTF-16 strings.

## Version 20.1.0

* Completed feature support for EcmaScript 2020 regular expressions via a new built-in back-tracking engine.

## Version 1.0.0 RC15

* Removed properties `regex`, `input`, `start`, and `end` from result objects.
* Introduced methods `getStart(groupNumber)` and `getEnd(groupNumber)` as a replacement for `start` and `end` in result objects.
* Regex syntax exceptions are now to be treated as plain `TruffleException`s - languages using TRegex should not introduce any source code dependency on TRegex.
* Moved `groupCount` property from regex result to compiled regex objects.

## Version 1.0.0 RC10

* Added the possibility to log the actions of the compiler.
     * Introduced the `regex` loggers `SwitchToEager`, `TotalCompilationTime`, `Phases`, `BailoutMessages`, `AutomatonSizes`, `CompilerFallback`, `InternalErrors` and `TRegexCompilations`. These can be enabled in your launchers by setting, e.g., `--log.regex.Phases.level=ALL`.
