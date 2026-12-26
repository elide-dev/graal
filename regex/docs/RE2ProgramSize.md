# RE2 Program Size

Use the experimental source options `regex.Analyze` and `regex.MaxProgramSize` to inspect or limit the complexity of an RE2 pattern.
Both options require [the RE2 flavor](README.md#re2-flavor).
You can combine them with each other and with `BooleanMatch`.
Use `Validate` and `GenerateInput` separately.

## Analyze a Pattern

This example requests the size of `a{2,5}` without building a matcher.
The result reports a size of 10, version 1, and one group, including group 0 for the whole match.

```java
Source source = Source.newBuilder("regex", "/a{2,5}/", "analysis")
                .internal(true)
                .option("regex.Flavor", "RE2")
                .option("regex.Encoding", "UTF-16")
                .option("regex.Analyze", "true")
                .option("regex.MaxProgramSize", "10")
                .build();
Object analysis = env.parseInternal(source).call();
InteropLibrary interop = InteropLibrary.getUncached();
if (!interop.isNull(analysis)) {
    long size = interop.asLong(interop.readMember(analysis, "programSize"));
    int version = interop.asInt(interop.readMember(analysis, "programSizeVersion"));
    int groups = interop.asInt(interop.readMember(analysis, "groupCount"));
}
```

Omit `regex.Analyze` to compile a matcher with the same budget.
Analysis can succeed even when TRegex cannot generate a matcher.
For example, `(a?){1000}` has size 4002 and can exceed the automaton limits in capture mode.

## Enforce a Budget

`MaxProgramSize` accepts a nonnegative 32-bit integer.
Zero disables the limit.
TRegex compares the size with a positive limit after parsing and before generating a matcher.
A size equal to the limit passes.
The limit applies to analysis and compilation.
It does not limit the time or memory needed to parse the input.

| Outcome | Interop result |
| --- | --- |
| Invalid syntax | Exception with type `PARSE_ERROR` |
| Size exceeds the budget | Exception with type `RUNTIME_ERROR` and member `errorCode` equal to `MAX_PROGRAM_SIZE` |
| TRegex cannot process the pattern under the selected engine limits | Interop `null` |

Use `InteropLibrary.getExceptionType` to identify the exception type.
The budget exception also exposes `programSize`, `programSizeVersion`, and `maxProgramSize`.
You can read these members without parsing the message.

Both analysis results and compiled RE2 objects expose `programSize` and `programSizeVersion`.
On every cache hit, check that the version matches your policy, then reject the entry if the current limit is positive and `programSize` exceeds it.
Use the same check for constant and dynamic patterns.
Include the pattern, flags, encoding, and matching options in your cache key.

## Program Size Version 1

TRegex counts instructions on its normalized RE2 parser tree before unrolling quantifiers or constructing automata.
The size is independent of `BooleanMatch`, matcher selection, and JIT warmup.

* Start with two instructions for failure and success.
* Count each literal character, character class, Unicode property, dot, or assertion as one.
  Word boundaries and multiline anchors each count as one, including their internal lookarounds.
* Sum the terms in a sequence.
  Count an empty sequence as one.
* Sum a group's alternatives and add one split per additional alternative.
  Alternatives consisting entirely of single unquantified character classes count as one class.
  Add two per capturing group except group 0.
* For a term of size `s`, count `{min,max}` as `min * s + (max - min) * (s + 1)`.
  Count `{0}` as one and `{min,}` as `max(1, min) * s + 1`.
* Saturate sums and products at `Long.MAX_VALUE`.

## Migrate From RE2/J

Version 1 models RE2 instructions and uses TRegex parser simplifications.
For example, `abc|abd` factors into `ab[cd]` and has size 5, matching RE2/J 1.8 `Pattern.programSize()`.
Other simplifications can change the count in either direction.
TRegex merges the repetitions in `a*a*`, reporting 4 where RE2/J 1.8 reports 6.
TRegex rewrites the nullable loop in `(a?)*`, reporting 9 where RE2/J 1.8 reports 8.

Compare both counts on your pattern corpus before choosing a version 1 limit.
If your policy requires exact RE2/J counts, retain the RE2/J check.
Store the metric version with persisted sizes and reanalyze entries when the version changes.
