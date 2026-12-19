# Reusable Native Image Analysis

**Elide design draft for review.**
The proposal adds an opt-in analysis mode.
It introduces no command-line option or behavior change yet.

## Decision to Test

Produce reusable descriptions of individual methods when building the Java Development Kit (JDK) and publishing libraries.
When a method becomes reachable, bind its description to the current image and propagate types through it.
Keep the [analysis fixed point](04-STATIC-ANALYSIS.md), image heap, and final dispatch decisions local to each build.
A developer should be able to benefit on the first build of a new application, without a training run or a previous image.

Start with a pinned JDK 25 and a fixed set of hosted plugins.
Use the same consumer for JDK modules, GraalVM libraries, and application dependencies.
Keep the default analysis available throughout.
Measure the value of restricting application bytecode separately from the value of precomputation.

## Estimated Build Time

The [Linux AMD64 build](https://github.com/elide-dev/runtime/actions/runs/50393302380/job/155477463649) spent 150.9 seconds in analysis, 82.3 seconds creating images, and 57.9 seconds compiling methods across two `-Ob` invocations.
Together they took about 464 seconds.
Halving analysis would save 75 seconds, or 16% of total build time.
Even eliminating analysis entirely would give a maximum speedup of 1.48× with the other phases unchanged.

The first two time columns below are observations in seconds.
The last two are **modeled total build times** with the savings in parentheses.
The JDK case covers platform modules only.
The recursive case includes those modules and every transitive library, including GraalVM, Truffle, and language libraries.
Both assume that artifacts are already available locally and that application code still needs analysis.
Totals sum Native Image invocations and exclude other continuous integration (CI) steps.

| Workload at `-Ob` | Build | Analysis | JDK precomputed | JDK and all dependencies precomputed |
| --- | ---: | ---: | ---: | ---: |
| Local Linux AMD64 Hello World | 9.3 | 2.1 | 8.8 (5%) | 8.8 (5%) |
| Linux AMD64 Elide engine | 218 | 67.6 | 213 (2%) | 197 (10%) |
| Linux AMD64 `libjvmtools` | 246 | 83.3 | 234 (5%) | 220 (11%) |
| **Linux AMD64 combined** | **464** | **150.9** | **448 (3.5%)** | **416 (10.2%)** |
| [macOS AArch64 combined](https://github.com/elide-dev/runtime/actions/runs/50393302380/job/155477464099) | 341 | 108.6 | 329 (3.5%) | 307 (10.0%) |
| [Windows AMD64 engine only](https://github.com/elide-dev/runtime/actions/runs/50393302380/job/155477463925) | 329 | 109.0 | 321 (2.3%) | 295 (10.4%) |

The macOS inputs are 147 seconds with 47.0 in analysis for the engine and 194 seconds with 61.6 in analysis for `libjvmtools`.
The Windows job reported only an engine build for this comparison.
The local example has no third-party dependencies and uses the Linux development distribution at `7cb699e5d40` with 12 workers.
Rounding each result independently can change sums by a second.

### Assumptions and Sensitivity

Calculate seconds saved as `analysis seconds × share spent constructing method flows × share covered by artifacts × net fraction avoided`.
Subtract those seconds from both analysis and total build time.
Model only the effect of reusing method descriptions.
Assign no savings to class initialization, heap scanning, global propagation, compilation, or image writing.

* **Method work.** Assume 50% of analysis elapsed time is attributable to parsing, graph decoding, and constructing flows.
  A local Java Flight Recorder profile of a compiler and runtime class loading probe found `MethodTypeFlowBuilder` on 60.4% of 9,646 sampled analysis worker stacks.
  Parsing (24.2%) and graph decoding (26.2%) overlap with that work.
  These samples motivate the experiment but cannot establish elapsed time shares for Elide.
* **Coverage.** Assume the JDK accounts for 20% of method work in the engine, 40% in `libjvmtools`, and 65% in Hello World.
  The tools build includes the Java compiler, while the engine also analyzes large JavaScript and Python libraries.
  Assume 90% coverage for both Elide images with all dependencies available, leaving application code and unsupported methods.
  These are hypotheses about cost by origin, independent of class counts and generated code size.
* **Net savings.** Assume each hit avoids 70% of covered work after validation, reading, binding, and any later graph reconstruction.
  Charge artifact production and distribution separately when assessing total cost across builds.

| Linux combined scenario | Method work | Net fraction avoided | JDK seconds saved | Recursive seconds saved |
| --- | ---: | ---: | ---: | ---: |
| Lower reuse | 35% | 45% | 7 | 21 |
| Central estimate | 50% | 70% | 16 | 48 |
| Higher reuse | 60% | 80% | 22 | 65 |

These scenarios hold coverage fixed and apply the same assumptions on each platform.
They are sensitivity tests, with no measured lower bound on savings.
Poor hit rates or costly validation could slow builds.
The central recursive estimate reduces Linux analysis from 150.9 to 103.4 seconds.
Reaching half the original analysis time would require another 28 seconds of savings.
Measure repeated heap scans, feature iterations, and propagation next to identify where those seconds could come from.

## What JDK 25 Buys

Java 17 already standardizes [`PermittedSubclasses`](https://docs.oracle.com/javase/specs/jvms/se25/html/jvms-4.html#jvms-4.7.31).
Compiling the same sealed interface with one final and one non-sealed implementation using `javac --release 17` and `--release 25` produced the same two permitted names.
The [class file version](https://docs.oracle.com/javase/specs/jvms/se25/html/jvms-4.html#jvms-4.1) changed from 61.0 to 69.0.
Neither version closes an ordinary hierarchy or excludes reflection, native calls, generated classes, or custom bootstrap methods.

Pinning the producer and JDK build reduces the number of bytecode shapes, substitutions, and platform definitions to support.
A newer compiler can emit a recognized [`SwitchBootstraps.typeSwitch`](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/runtime/SwitchBootstraps.html) for pattern switches.
Inspect the actual bootstrap and arguments before applying a rule.
The JDK 25 [Class-File API](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/classfile/ClassFile.html) can also read Java 17 inputs.
Treat 69.0 as an optional pilot restriction and keep the schema independent of that restriction.

### Eligibility for the Pilot

| Local input | Inspected | Contains pre-17 bytecode | Contains pre-25 bytecode |
| --- | ---: | ---: | ---: |
| GraalVM development runtime modules, counted by class file | 33,476 | 233 | 6,657 |
| Historical Elide engine inputs, counted by JAR | 129 of 164 paths | 88 | 123 |
| Historical `libjvmtools` inputs, counted by JAR | 147 of 175 paths | 110 | 139 |

The scan used the Linux GraalVM 25.7.0 development distribution on JDK 25.0.5.1 and the readable JARs in a local November 2026 Elide argument snapshot using `25.5.5-elide.24`.
It selected the JDK 25 view of multi-release JARs and skipped module and package descriptors.
The snapshot is incomplete and predates the current release.
These counts measure compatibility risk only.
A blanket transitive minimum would exclude even the local distribution.

1. Pin the exact distribution contents, including older platform classes, using an explicit manifest.
   Classify by selected bytes and origin, never by package prefix.
2. Report violations on the effective application class path and module path before enforcing a minimum.
   In a strict pilot, require 69.0 for application classes and all selected dependencies outside that manifest, including shaded classes and generated or transformed definitions.
   Exclude unselected multi-release entries and tools used only by the builder.
   Reject preview classes in this pilot.
3. On a strict violation, identify the class, artifact, actual version, and dependency path when available.
   Offer a rebuild or the ordinary mode.
   A missing or incompatible summary for an eligible method simply triggers ordinary analysis of that method.
4. Check guest bytecode loaded later by Crema against its runtime extension contract separately.
   Compare identical sources targeting 17 and 25 on one JDK 25 host, with reuse on and off in each pair.
   Keep a transitive minimum only if it enables a measurable improvement or removes a concrete unsupported case.

## Reuse Contract

Use [Rote extensions](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L989-L1003) to publish an independently versioned, [linked layer of facts](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L1319-L1363).
Give the layer its own `SpecId`, producer recipe, coverage, dependencies, and conflict rules.
Keep [JVM release and multi-release selection](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L1611) separate from Native Image settings.
The current [`ReleaseIndex` prototype](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/jvm/src/rote/jvm/ReleaseIndex.java#L24-L38) targets Java 21 and exposes declaration, prefix, and reference queries.
Producing Java 25 facts and consuming method summaries both require new work.

| Stage | Reusable data | Work in each image |
| --- | --- | --- |
| Class extraction | Selected class bytes by digest, hierarchy, permitted names, descriptors, bytecode references, bootstrap arguments | Resolve the actual class, loader, module, access, and substitutions |
| Method analysis | Symbolic parameters, allocations, field operations, calls, returns, exception edges, conditions, and modeled effects | Bind fresh flows, register effects, connect current receivers and callees |
| Whole image | Explicit assumptions and dependencies for validation | Discover roots, run features, scan the heap, propagate to convergence, strengthen graphs, and compile |

For example, a library method that calls `consumer.accept(value)` records a virtual call from the consumer parameter with a flow from the value parameter.
An application can supply a new implementation without republishing the library.
The current solver discovers the actual targets and propagates exceptions and side effects.
If the producer inlined a helper or folded a missing-class lookup, record and recheck the exact helper body or absence that justified the decision.

Ship the platform layer with the distribution and library layers as attached artifacts or embedded resources indexed by the selected class bytes.
Read entries lazily from accepted producers.
Check the schema, compiler revision, relevant options, target assumptions, hosted plugin configuration, and every recorded dependency before installing effects.
Reject conflicting or incomplete entries and run ordinary analysis for the affected methods.
Never restore builder object identities, mutable flow state, application heap contents, or a previously solved set of virtual targets.
Keep an audit trail of hits, misses, validation time, and fallback reasons.

### Hosted Features and Runtime Extensions

Pin the ordered list, implementation versions, options, and substitutions of hosted features and graph builder plugins for each image.
Give the engine and `libjvmtools` separate configurations.
Keep essential intrinsics and feature callbacks active.
Represent deterministic registrations as conditional facts when possible.
Run application-dependent hooks on every build.
If a plugin reads untracked state or has effects the consumer cannot reproduce, bypass reuse for the affected scope, up to the entire image.
Fail a strict build if a required extension contract cannot be enforced.

For the engine, test a profile with no dynamic Java Native Interface (JNI) lookup or registration.
Inventory required JDK native methods, direct native links, foreign calls, callbacks, and exported library entry points separately.
For Crema, model guest loading and any required dynamic JNI access as explicit capabilities.
Leave a boundary open unless the runtime enforces the corresponding restrictions on loading, overriding, calling into the image, and writing fields.
A new class can introduce a callback without introducing a subtype of its argument.

### Hierarchy Closure

Follow the [partially open world analysis contract](PARTIALLY-OPEN-WORLD-ANALYSIS.md).
A sealed declaration restricts [direct subclasses](https://docs.oracle.com/javase/specs/jls/se25/html/jls-8.html#jls-8.1.1.2).
To prove a closed hierarchy, resolve every permitted name against the selected definitions and recursively verify all descendants.
Include concrete sealed parents as possible instances.
A missing definition, unresolved edge, non-sealed branch without another proof, or unenforced runtime assumption keeps the hierarchy open.
Apply the existing array rules.

[`AnalysisType`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/meta/AnalysisType.java) already checks some sealed classes for a unique implementation and can omit unresolved permitted subclasses during resolution.
Compare the resolved set against the original class file before using it as a completeness proof.
Keep type closure, field writes, method entry, and invoke results independent.
Measure how often a proof actually narrows a call or avoids a flow, particularly with Crema.
Ordinary closed-world builds already exclude future subtypes.

## Integration With Upstream

1. Keep the selection in [`PointsToAnalysis.createExtensionPolicy`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/PointsToAnalysis.java) as the default.
   Test recursive closure in [`PartiallyOpenWorldExtensionPolicy`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/PartiallyOpenWorldExtensionPolicy.java) under the existing `GR-59311` work.
   Introduce a small optional host factory only if Elide needs additional policy rules.
2. Use encoded graph reuse as a comparison.
   [`AnalysisMethod`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/meta/AnalysisMethod.java) already supports graphs from shared layers.
   Preserve [`SVMHost.parseGraph`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/SVMHost.java) and the runtime compilation feature's existing `SVMParsingSupport` registration.
   A parsing hook alone still leaves graph decoding and flow construction.
3. Prototype an optional method summary provider at [`MethodTypeFlowBuilder.apply`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/MethodTypeFlowBuilder.java).
   Preserve forced reparsing, graph strengthening, and node-to-flow mappings.
   Start with methods whose consumers can run without a stored analyzed graph.
   Where a later phase needs that graph, use the ordinary path until reconstruction is proven equivalent and cheaper.
   Keep Rote decoding and Elide policy outside the core solver.

## Experiments and Decision Points

1. **Measure the opportunity first.** Attribute exclusive method construction time and allocation by origin to JDK, GraalVM, each language, other libraries, and application code.
   Measure how much time belongs to methods requiring stored graphs or unmodeled plugins.
   Record feature iterations, rescans, queue work, and elapsed phase times separately.
   If eligible work is too small to meet the target, prioritize the largest remaining cost before building an artifact pipeline.
2. **Isolate the levers.** Compare ordinary analysis, hierarchy closure alone, encoded graphs, and method summaries.
   Try the JDK first, then include GraalVM and languages, then all recursive dependencies.
   Compare a first application build, a repeated build, and changes to a leaf, override, removed class, resource, or plugin.
   Report artifact creation time, transfer size, and the number of builds needed to recover that cost.
3. **Check equivalence.** Compare each reuse run to a clean analysis with the same policy.
   Check reachable methods, field states, dispatch targets, roots, registrations, and behavior.
   Exercise missing permitted types, changed class path order, new callbacks, heap changes, native entry points, and Crema loading.
   Require a safe fallback for stale facts and test the default path with the provider absent.
4. **Evaluate the outcome.** Report medians and spread for Hello World, the compiler probe, the Elide engine, and `libjvmtools` separately on Linux, macOS, and Windows where available.
   Test executables, shared libraries, and static libraries.
   Separate development time at `-Ob` from release time and size at `-O2`, `-O3`, `-Os`, and with profile-guided optimization.
   Track peak resident memory, allocation, garbage collection time, code size, and image heap size.
   Reuse alone should preserve the generated program and its size.
5. **Reassess scope.** Proposed research targets are 50% less analysis time on a first application build, 80% less on a repeat build, half the allocation, and 30% lower peak resident memory.
   These exceed the central estimate for library summaries alone.
   Consider incremental propagation only after measuring residual costs and defining how deletions retract facts.
   Decide whether a strict bytecode minimum, a fixed plugin set, and runtime restrictions each justify their compatibility cost independently.
