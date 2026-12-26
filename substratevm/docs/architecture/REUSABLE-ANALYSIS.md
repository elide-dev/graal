# Reusable Native Image Analysis

Elide releases ship [portable method data](#portable-method-data) and leave Native Image reuse disabled by default.
In an experimental SDK, pass `-J-Dsvm.graphCache=true` to check for [installed JDK and software development kit (SDK) archives](#precomputed-jdk-and-sdk-facts).
It can reuse [optimized analysis graphs](#experimental-optimized-graph-cache), [local graphs for indexed dependencies](#dependency-graph-cache), and [compiled platform methods](#precompiled-platform-methods).
All three paths preserve ordinary image packaging and require no runtime companion library.
See [Rote Build-Time Reuse](../../../docs/reference-manual/native-image/RoteJavac.md) for usage and [verification and diagnostics](#verification-and-diagnostics) for release checks.

The first portable method summaries cover straight-line methods with field accesses, allocations, calls, and explicit throws.
General control-flow summaries and incremental propagation remain research proposals.
The [method flow profile](../../../docs/reference-manual/native-image/StaticAnalysisReports.md#method-flow-profile) measures that opportunity.
The [separate layer experiment](#separate-native-image-layer-experiment) changes deployment and runs only from a source checkout.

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

The following estimates model a future implementation that precomputes every library's method summaries.
The model projects a reduction of about 10% for both development and release builds.
Measure the installed graph and machine code paths independently before estimating their effect on a workload.
The proposed longer-term goal is **2× faster end-to-end Native Image builds** with the same output quality.
Achieving it requires savings outside analysis.

### Development and Release Comparison

The [development build](https://github.com/elide-dev/runtime/actions/runs/49919311818/job/153854855594) used `-Ob`.
The [release build](https://github.com/elide-dev/runtime/actions/runs/49939099615/job/153922373797) used `-O3` with profile-guided optimization (PGO).
Both built the Elide engine and `libjvmtools` on Linux AMD64 at Elide revision `d23b6c3384` using Oracle GraalVM 25.7.0-dev+4.1.
Development and release describe compiler settings.
First and repeat builds describe reuse state and apply to either setting.

Each column sums the two Native Image invocations in seconds, excluding other continuous integration (CI) steps.
The first row contains observed times from one run in each mode.
The remaining rows are independent scenarios relative to that baseline.
Percentages show reductions in total build time.

| Scenario | Development | Release |
| --- | ---: | ---: |
| Observed build | 466 | 825 |
| Estimate with JDK precomputed | 450 (3.5%) | 796 (3.6%) |
| Estimate with JDK and all dependencies precomputed | 419 (10.1%) | 745 (9.7%) |
| First-build goal with 50% less analysis | 391 (16.1%) | 698 (15.4%) |
| Repeat-build goal with 80% less analysis | 346 (25.8%) | 621 (24.7%) |
| Theoretical floor with zero analysis cost | 316 (32.2%) | 570 (30.9%) |
| **Proposed 2× whole-build goal** | **233 (50%)** | **412.5 (50%)** |

The JDK case covers platform modules only.
The recursive case includes those modules and every transitive library, including GraalVM, Truffle, and language libraries.
Both assume that artifacts are already available locally and that application code still needs analysis.
The analysis goals require additional techniques beyond method summaries.
The whole-build goal requires changes to other phases too.

### Where the Remaining Time Goes

| Measured Linux AMD64 cost in seconds | Development | Release |
| --- | ---: | ---: |
| Engine analysis | 67.1 | 88.2 |
| `libjvmtools` analysis | 83.0 | 166.4 |
| Compiling methods across both images | 57.8 | 198.6 |
| Laying out methods across both images | 59.1 | 79.5 |
| Creating both images | 80.3 | 154.5 |
| All other work and rounding | 118.7 | 137.8 |

Even after cutting analysis by 80%, the 2× goal requires another 113 seconds of development savings and 209 seconds of release savings.
For first builds, prioritize image creation and layout in development and compilation and image creation in release.
Measure the 116.4 seconds spent creating the release engine image across more runs before assuming it is typical.

For repeat builds, first check whether an engine-only edit leaves the complete `libjvmtools` build input unchanged.
Skipping that invocation would save up to 247 seconds in development or 445 seconds in release, before validation and retrieval costs.
That leaves 219 or 380 seconds respectively, even with ordinary engine analysis.
These are conditional upper bounds on savings for that edit, assuming the workflow would otherwise rebuild both images.
Verify current build-system caching, all shared inputs, target, toolchain, options, native libraries, profile data, and packaging requirements before counting any additional benefit.
An edit affecting both images gets no such saving.

### Platform and Workload Checks

The table uses seconds and the same cost model on each platform.
The two goal columns give total build times if analysis falls by 50% or 80%.

| Workload | Build | Analysis | JDK | Recursive | First goal | Repeat goal |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Linux AMD64 engine, development | 219 | 67.1 | 214 | 198 | 185 | 165 |
| Linux AMD64 `libjvmtools`, development | 247 | 83.0 | 235 | 221 | 206 | 181 |
| Linux AMD64 engine, release | 380 | 88.2 | 374 | 352 | 336 | 309 |
| Linux AMD64 `libjvmtools`, release | 445 | 166.4 | 422 | 393 | 362 | 312 |
| [Linux AArch64 development](https://github.com/elide-dev/runtime/actions/runs/49919311818/job/153854855930) | 598 | 170.7 | 579 | 544 | 513 | 461 |
| [Linux AArch64 release](https://github.com/elide-dev/runtime/actions/runs/49939099615/job/153922373568) | 828 | 236.0 | 802 | 754 | 710 | 639 |
| [macOS AArch64 development](https://github.com/elide-dev/runtime/actions/runs/49919311818/job/153854855834) | 339 | 106.1 | 327 | 306 | 286 | 254 |
| [macOS AArch64 release](https://github.com/elide-dev/runtime/actions/runs/49939099615/job/153922373824) | 489 | 144.6 | 473 | 443 | 417 | 373 |
| [Windows AMD64 engine, development](https://github.com/elide-dev/runtime/actions/runs/50393302380/job/155477463925) | 329 | 109.0 | 321 | 295 | 275 | 242 |
| [Windows AMD64 engine, release](https://github.com/elide-dev/runtime/actions/runs/49939099615/job/153922373761) | 460 | 132.4 | 451 | 418 | 394 | 354 |
| Local Hello World, `-Ob` | 9.4 | 2.1 | 8.9 | 8.9 | 8.4 | 7.7 |
| Local Hello World, `-O3` | 12.7 | 2.0 | 12.2 | 12.2 | 11.7 | 11.1 |

Linux AArch64 and macOS rows combine both images.
The [Windows development job at the matched revision](https://github.com/elide-dev/runtime/actions/runs/49919311818/job/153854855600) failed before producing timings.
The Windows comparison uses engine-only timings from different revisions, including development at `d0223d2d9b`.
The local example has no third-party dependencies and uses the Linux AMD64 development distribution at `7cb699e5d40` with 12 workers and no PGO.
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

| Linux AMD64 scenario | Method work | Net fraction avoided | JDK seconds saved, dev / release | Recursive seconds saved, dev / release |
| --- | ---: | ---: | ---: | ---: |
| Lower reuse | 35% | 45% | 7 / 13 | 21 / 36 |
| Central estimate | 50% | 70% | 16 / 29 | 47 / 80 |
| Higher reuse | 60% | 80% | 22 / 40 | 65 / 110 |

These sensitivity tests hold coverage fixed.
Poor hit rates or costly validation could slow builds.
The central recursive estimate reduces analysis from 150.1 to 102.8 seconds in development and from 254.6 to 174.4 seconds in release.
Reaching half the original analysis time would require another 28 seconds of savings in development and 47 seconds in release.
Measure repeated heap scans, feature iterations, and propagation next to identify where those seconds could come from.

## First Measurements of Method Flow Construction

The following measurements use the opt-in profiler on Linux AMD64 with a local GraalVM Community Edition build based on `25.7.0-elide.9`.
The compiler probe uses `ToolProvider.getSystemJavaCompiler()`, loads the result through a class loader, and invokes the compiled method.
It enables runtime class loading and runtime compilation and preserves `java.compiler` and `jdk.compiler`.
Each row represents one instrumented run.
Percentages refer to CPU time inside the measured method flow construction work.
They exclude subsequent global propagation, heap scans, and other build phases.

| Workload | Completed graphs | Stored graphs | Parser | Decode and inline | Optimize and validate | Construct flows |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Hello World `-Ob` | 7,438 | 7,438 | 50.0% | 21.0% | 14.1% | 7.7% |
| Hello World `-O3` | 7,429 | 7,429 | 49.5% | 21.6% | 14.3% | 7.7% |
| Compiler probe `-Ob` | 114,343 | 114,343 | 47.8% | 21.7% | 14.8% | 9.0% |

The remaining time covers graph lookup, registration of used elements, and final graph encoding.
The parser includes initial graph optimization and encoding, including work triggered by attempts to inline callees.
In the compiler probe it allocated about 13.2 GiB cumulatively.
Parsing methods from JDK modules accounted for 35.7% of the measured CPU time in that probe and 20.7% in the development Hello World build.
For this comparison, the JDK group includes `java.*` and `jdk.*` modules and excludes `jdk.graal.*` and generated `jdk.proxy*` modules.

Every completed build in these runs stored an analyzed graph.
Prioritize testing reuse of the encoded parser output, preserving current flow construction, graph strengthening, and host effects.
Measure decoding and rebinding costs before estimating avoided work.
Collect the same profile on both Elide images before replacing the coverage assumptions above.

## Encoded Graph Experiment

This local experiment measures how much of an optimized analysis graph survives a fresh Java VM.
It runs the parser, host callbacks, optimizations, and encoder on every build.
Use it to test compatibility and identify expensive misses.
Its verification path adds work to a build.

On an experimental SDK, pass `-J-Dsvm.graphProbe.write=/absolute/path/graphs.bin` to the producer build.
Pass `-J-Dsvm.graphProbe.read=/absolute/path/graphs.bin` to a second build.
Use a separate, trusted scratch file per producer.
The archive format is experimental, contains application information, and has no compatibility guarantee.
The probe defaults to off.

The probe covers direct final-stage parses of original methods in points-to analysis.
It takes a snapshot of the objects available after mandatory host checks and before graph optimization.
The producer records how to find each final object in that snapshot and stores completed graph stage flags by value.
It assigns node class IDs locally to each graph to avoid dependencies on parallel parsing order.

The reader uses the declaring type, method name, and descriptor to find a candidate.
This key cannot establish method identity across different class loaders.
The reader only uses previous bytes when they match the current encoding, start offset, node dictionary, and object count.
It checks analysis elements and heap objects by identity.
It checks supported value descriptors and reconstructed stage flags by value.
For example, an array of fields must preserve the order and identity of every field.
If any check fails, the graph retains its current object table.
The current build always supplies host metadata, assumptions, inlining information, and the node class dictionary.

### Positional Binding Measurements on Linux AMD64

The table shows graph counts from separate processes using a locally modified `25.7.0-elide.10` SDK.
The native `javac` build enabled runtime class loading and disabled Graal JIT compilation at run time.
The Hello World build used default settings unless specified.
All producers used `-Ob`.

| Producer | Consumer | Graphs | Matching streams | Equal object tables | Replayed tables |
| --- | --- | ---: | ---: | ---: | ---: |
| Hello World | Hello World | 9,440 | 9,416 | 7,197 | 6,173 |
| Hello World | Changed method body | 9,440 | 9,415 | 7,196 | 6,172 |
| Hello World | Hello World with `-O3` | 9,427 | 9,358 | 7,165 | 6,151 |
| Native `javac` | Native `javac` | 55,263 | 55,112 | 38,245 | 30,465 |
| Native `javac` | Hello World | 9,440 | 2,474 | 1,869 | 1,818 |
| Native `javac` | Hello World with matching class loading and JIT settings | 38,861 | 38,719 | 27,184 | 21,475 |

Changing the class-loading and JIT settings also changed the reachable program.
Keep measurements for these profiles separate.
The native `javac` archive took 105.5 MiB.
Its largest 10% of graphs accounted for 64.4% of encoded bytes.
Only 30.7% of the bytes in this group belonged to graphs with complete object recipes.
Across the archive, graphs that lacked at most ten object bindings accounted for 90.3% of bytes.
Prioritize missing bindings by the work they prevent the builder from reusing.

A further run grouped each structurally verified graph by its complete set of missing object types.
Five kinds of references accounted for all missing slots in 8,673 of the 16,867 graphs without an equal object table.
These were analysis methods, object stamps, stamp pairs, invocation kinds, and arrays of resolved fields.
Together those graphs held 16.58 MiB of encoded data and spent approximately 3.74 seconds of worker CPU time in host callbacks and encoding.
This identifies a target for symbolic binding experiments.
It does not imply that resolving those references would eliminate the callbacks or make all of those graphs safe to reuse.

The native `javac` consumer spent 15.91 seconds of aggregate worker CPU time parsing, 10.37 seconds in host callbacks and optimizations, and 2.82 seconds encoding.
The graphs with fully replayed tables accounted for 5.80, 2.61, and 0.88 seconds respectively.
Taking input snapshots cost 1.66 seconds and validating the object bindings cost 0.13 seconds.
The reader also spent 202 ms of elapsed time loading the archive.
These measurements do not establish a reduction in build time.
Even complete bindings still depend on the parser to create the input objects.
A fast path needs independently resolvable references and a way to preserve or replay build-specific effects before it can skip that work.

### Symbolic Graph Bindings

The reader indexes the types, methods, and fields that the current analysis has published.
It rejects ambiguous names and never loads a missing type to satisfy a recipe.
The writer describes supported objects that the initial parser snapshot cannot supply.
These include method references, stamps, source positions, and selected compiler metadata.
For the positional control, add `-J-Dsvm.graphProbe.disableSymbols=true` to the reader.

Add `-J-Dsvm.graphProbe.early=true` to both builds to test how much of the table the reader can reconstruct before parsing a method.
The writer then attempts to describe every slot, including nulls.
The reader can resolve class literals, integer comparison operators, and named memory locations only if an earlier parser snapshot supplied those objects.
The lookup never creates an image heap object.
The reader checks source positions frame by frame, including substitution and placeholder markers.
An invalid bytecode index for the current method prevents reuse.
The reader compares the early result against the fresh graph and counts complete matches separately.
The early result never replaces the live table.
A match still requires separate validation of the node dictionary, substitutions, plugin configuration, and build-specific effects before the builder could skip parsing.

#### Coverage Before Parsing

The following Linux AMD64 runs used a native `javac` producer and a separate `javac` consumer, both with `-Ob`.
Each row adds support for more references.
The last column measures the share of worker CPU time spent parsing, running host callbacks and optimizations, and encoding the matching graphs.
It excludes the cost of the probe's input snapshots and early binding.
Parallel discovery order can affect which objects are available before a given parse.

| Objects available to the reader | Matching tables | Share of graphs | Share of encoded bytes | Share of measured worker CPU time |
| --- | ---: | ---: | ---: | ---: |
| Published types and members, ordinary source positions, stamps, and simple values | 20,590 | 37.3% | 10.4% | 14.9% |
| Also observed class literals | 26,087 | 47.2% | 21.7% | 21.4% |
| Also comparison operators, named locations, and marked source positions | 34,315 | 62.1% | 37.0% | 32.5% |

Of 55,263 graphs, 39,777 had a complete standalone recipe and a matching stream.
The reader bound 34,315 of these tables before parsing and verified them against the fresh graphs afterward.
These graphs accounted for 3.38 seconds of parsing, 3.07 seconds of callbacks and optimizations, and 1.01 seconds of encoding across worker threads.
Symbol indexing cost 388 ms of worker CPU time and early binding cost 985 ms.
With access to the current parser snapshot, the symbolic reader replayed 47,750 tables covering 65.5% of encoded bytes.
The positional control read the same archive and replayed 30,465 tables covering 22.7% of encoded bytes.
The 204.7 MiB diagnostic archive took 181 ms of elapsed time to load.
The archive includes both positional and standalone recipes.
These figures measure opportunities for reuse and cannot predict elapsed build time savings.

Two other consumers read the same `-Ob` archive with matching class-loading and JIT settings.

| Consumer | Matching tables before parsing | Share of encoded bytes | Share of measured worker CPU time |
| --- | ---: | ---: | ---: |
| Native `javac` with `-O3` | 34,153 of 55,249 | 36.7% | 32.1% |
| Hello World with `-Ob` | 22,269 of 38,861 | 34.5% | 29.4% |

The cross-application result measures one pair of programs.
It does not establish the coverage of a JDK-only archive or a full Elide build.
In a separate check, the reader consumed a Hello World archive after a method body changed without a signature change.
The resulting executable printed the new result.

In the producer, string objects in the image heap were the only unsupported references for 4,600 graphs.
Those graphs contained 9.03 MiB of encoded bytes and accounted for 3.62 seconds of worker CPU time.
Equal string contents alone cannot establish heap object identity.
Measure how often a previously observed constant can supply the required identity before expanding the format.

## Portable Method Data

The [release workflow](../../../.github/workflows/elide-release.yml) runs the platform producer in declarations-only mode with `--release-methods`.
[RoteMethods](../../../ci/elide/RoteMethods.java) reads each SDK on its native platform and the merged Maven JARs once at assembly time.
It uses the JDK 25 class file API and never invokes application code.
The SDK manifest binds the platform catalog and each Maven manifest binds the final binary JAR.
Each version 2 scalar symbol contains a digest of the internal owner, method name, descriptor, and canonical value graph, followed by the zero-based method table index.
The class record separately retains the digest of the complete class file.
Class names and owners use JVM internal names.
The SDK records the module or SDK-relative JAR as the source.

In `rote-jvm-methods-v1`, each class has a superclass, interfaces, and a list of methods with names, descriptors, and flags.
Methods with bytecode include the following data.

* `sites` records the bytecode index and opcode of calls, field operations, allocations, type checks, symbolic constants, explicit throws, and monitor operations.
  A constant pool reference adds the pool index, tag, and symbolic target.
  Dynamic invocations retain the bootstrap handle and argument indices and tags, with direct class, handle, and method type references expanded.
* `handlers` records the protected interval with an exclusive end, handler offset, and catch type or `*` for a catch-all.
* `graph` names an optional scalar expression.
  These observations do not establish reachability or resolve indirect calls.

In `graal-scalar-v2`, each tab-separated row starts with a symbol and method descriptor.
Value nodes have implicit zero-based IDs in definition order.
`Parameter` records a parameter index, `Int` and `Long` carry signed constants, and arithmetic nodes reference earlier IDs.
`SelectLT` and `SelectEQ` record the comparison operands and the values for both outcomes.
`Return` selects one value.
[RoteValueGraph](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteValueGraph.java) walks forward branches with separate locals and operand stacks.
It merges pure results with conditional values, including early returns.
It limits a method to 256 bytes of bytecode, eight branch visits, and 256 nodes.
The signature can have up to eight `int` or `long` parameters and an `int`, `long`, or `boolean` result.
A boolean return keeps the low bit of the 32-bit result.
For example, `Parameter:0`, `Int:1`, `Add:0:1`, and `Return:2` describe an increment.
[RoteGraphs](../../../ci/elide/RoteGraphs.java) reconstructs a fresh Graal `StructuredGraph` and checks that serialization reproduces the original row before emitting LLVM IR.
The portable module uses fixed-width integers, wrapping operations, masked shifts, and no pointers, target triple, or data layout.
[Release assembly](../../../ci/elide/package-rote.py) applies the LLVM target and optimization pipeline independently to each copy.

The compact _functions.jsonl_ index maps a source, internal owner, name, and descriptor to a scalar symbol.
Identical classes in multiple SDK JARs share a definition.
The reader checks the selected module and index against their manifest digests without scanning _methods.jsonl_.
These checks detect inconsistency within a trusted distribution.
The manifest lists the optimized target triples in `thinLTO`.
Their modules include summaries and hashes for LLVM's ThinLTO linker.
The functions have `weak_odr` linkage and hidden visibility so overlapping modules can link together without exporting the entire pack.
A native caller must reference the selected symbol and use the C calling convention with 32-bit or 64-bit integer types.
The [link benchmark](../../../ci/elide/benchmark-rote-link.py) exercises an explicit Native Image binding and reports signature overlap for existing method histograms.

### Reuse High-Level Graphs

With `-J-Dsvm.graphCache=true`, [RoteMethodPack](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteMethodPack.java) checks the SDK catalog or binary JAR binding and the graph, symbol index, and portable bitcode digests.
The `scalar-return-v2` summary describes an integer expression with a single merged return and no calls, heap accesses, or exceptional edges.
The same symbol identifies the expression in _graphs.tsv_ and the corresponding bitcode definition.
Analysis leaves target-specific modules compressed.
The reader also accepts version 1 scalar graphs for analysis alone.

The `graal-method-v1` index in _templates.bin_ stores a version byte followed by records with a kind byte, source, method key, and graph description.
The three strings use the `DataOutput.writeUTF` encoding.
These graphs are independent of the scalar calling convention.
They can appear in a pack without any LLVM modules.

* [RoteAccessGraph](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteAccessGraph.java) restores parameter returns, empty bodies, getters, and setters, including reference values.
  It resolves the current field at the recorded bytecode position and uses the host's field and return handlers.
  Volatile fields, final stores, replaced fields, and unsupported plugins require ordinary parsing.
* [RoteLoopGraph](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteLoopGraph.java) restores a counted integer loop with an accumulator and an index that starts at zero and increments by one.
  It reconstructs the two phi nodes, signed bound test, backedge, frame states, and loop exit.
  It leaves optimization and flow traversal to the ordinary analysis.
* The [flow recipe](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteFlowRecipe.java) records parameters, definitions, and use edges for straight-line Java methods with effects.
  The builder retains the application's exception handling and dispatch decisions.
  Methods with local exception handlers remain outside this format.

[RoteScalarGraph](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteScalarGraph.java) validates the definition order, operands, constants, locals, and return against the live bytecode before modifying the graph.
Only the builder selects node classes.
The analysis parser supplies the parameters, frame state, and source positions.
Host configuration checks exclude substitutions, deoptimization targets, and other unsupported parses.
The host still runs its parsing hooks and validates the resulting graph.
If the control path consists of a start, at most one field access, and a return, the flow builder can skip escape analysis, conditional elimination, and general control traversal.
It canonicalizes the graph, checks the resulting shape again, and links live field and return flows using the ordinary handlers.
The application determines reachability and the analysis fixed point.

The builder rebinds shipped graphs on every build.
It keeps these graphs separate from locally cached encodings because the two graph construction paths can produce different node orderings.
For other eligible SDK methods the first application build can populate a local optimized graph cache under the validated SDK catalog.
Each entry uses the same code, compiler configuration, and binding checks as the optimized archive reader.
In verification mode the builder checks graph descriptions against live bytecode, uses ordinary parsing, and compares local cache candidates with fresh encodings.

### Bind Published Type Flows

The `graal-flow-v1` entry _flows.bin_ has a version byte and a sequence of records.
Each record has a source and method key encoded with `DataOutput.writeUTF`, an unsigned 16-bit length, and a graph of at most 8,192 bytes.
The producer bounds each index at 32 MiB and 150,000 records.
It skips builder implementation JARs for this entry.
The reader checks the archive binding, format, size, and digest, then indexes byte ranges.
It decodes individual graphs only for reached methods.

The first nodes describe parameters by local slot.
Subsequent nodes carry the bytecode position, operation, stack kind, any literal or symbolic reference, and an ordered list of producer IDs.
Transport operations such as a load or a duplicate preserve the original producer.
For instance, a method that calls `callback.apply(value)` records the receiver, the incoming value, and the symbolic interface member.
It cannot assume which class implements that interface.

The consumer compares the operation stream, types, operands, and use edges with live bytecode.
It looks up symbols at the recorded bytecode positions because the VM can rewrite constant pool indexes.
After validation, the analysis parser uses the published order with the live block map and host handlers.
It still performs linking, initialization checks, instrumentation, and plugin expansion.
This path incurs validation and parsing costs.
It does not skip a complete parse.

After optimization, [RoteFlowPlan](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteFlowPlan.java) checks all remaining fixed operations and value identities before installing any solver state.
For a match the builder uses the recorded dependencies with live field, allocation, invocation, and return handlers.
It can fork the predicate state for a direct exceptional exit.
For an inlined call, a folded field, a virtualized allocation, or more complex control flow, the ordinary iterator processes the graph.
Reachability, heap scanning, and propagation to convergence remain local to the application.

Trace output distinguishes bytecode matches (`bound`), verification-only checks (`verified`), bytecode mismatches (`rejected`), direct flow installations (`replayed`), and changed optimized graphs (`changed`).
An inlined method may never need separate flows.
Consequently, `bound` can exceed the sum of `replayed` and `changed`.
`bind_cpu_ns` measures only the work of decoding and checking the flow descriptions on supporting hosts.

Run the [flow integration test](../../../ci/elide/check-rote-flows.py) with a staged SDK and the LLVM tools directory.
It checks changed call targets, application-provided dispatch, thrown exceptions, reference fields, wide values, and retained allocations against a JVM reference.

### Compile Surviving Scalar Methods

The `-J-Dsvm.graphCache=true` option also enables [RoteBitcode](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteBitcode.java) for trusted SDK and application method packs.
External bitcode is executable input.
A matching digest and symbol table cannot authenticate the publisher or prove the behavior of the bitcode.
Use `-J-Dsvm.roteBitcode=false` to disable automatic linkage independently.
Graph verification mode also disables it.

The Graal compiler retains the Java body through inlining.
For an eligible standalone method with an `int` or `long` result, the builder can use a native call without a thread transition.
Entry points, deoptimization targets, specialized arguments, uninterruptible methods, and builds with control-flow integrity use ordinary compilation.
An active machine code archive takes precedence.

The builder selects the Linux AMD64, Linux AArch64, or macOS AArch64 module and checks its digest before invoking the configured Clang.
It compiles the selected module once to a position-independent object with separate function sections.
It uses the adjacent `llvm-nm` to check that the external symbols match the function index and that the object has no undefined dependencies.
It changes a compilation graph only after these checks pass.
The builder adds the objects to the final linker invocation in digest order.
A missing tool, unsupported platform, or failed preflight leaves the Java body in place.
The packaged Windows AMD64 module remains available for explicit linkage.

Run the [paired analysis test](../../../ci/elide/check-rote-analysis.py) against a staged Linux x86-64 SDK and matching LLVM tools.
It compares ordinary Java calls with a JVM reference across automatic linkage, explicit linkage, graph-only reuse, verification, and GCC fallback.
It also exercises swapped symbols, altered graphs with recomputed digests, damaged bitcode, and class path and module path discovery.
This test runs separately from release assembly.

```shell
python3 ci/elide/check-rote-analysis.py "$JAVA_HOME" "$LLVM_BIN"
```

## Precomputed JDK and SDK Facts

The release workflow skips application-specific graph recording and machine code generation for Rote.
You can run [the platform producer](../../../ci/elide/platform-facts.py) separately on a staged GraalVM Community Edition or Oracle GraalVM home.
The platform producer uses Rote's pinned `ImageDeclarations` producer to enumerate the system image and the Java 25 view of each SDK JAR.
The _lib/svm/rote/platform_ file names a content-addressed catalog in _objects/_.
Its module and JAR tables point to JSON declaration pages.
The producer projects declaring types from those pages into _owners_ to restrict graph recording to platform types.
The catalog also lists private Native Image archives produced while building a native `javac` and a Truffle application.
The workload limits coverage to a subset of platform methods.
An application can use these archives on its first build without generating any dependency metadata.

| Build profile | Optimized analysis graphs | Machine code by optimization level |
| --- | --- | --- |
| Default | _encoded.bin_ | _code-Ob.bin_, _code-O2.bin_, _code-O3.bin_ |
| Runtime class loading without runtime compilation | _encoded-locals.bin_ | _code-Ob-locals.bin_ |
| Ristretto just-in-time (JIT) compilation | _encoded-jit.bin_ | _code-Ob-jit.bin_, _code-O2-jit.bin_ |
| Truffle runtime compilation without runtime class loading | _encoded-truffle.bin_ | _code-Ob-truffle.bin_, _code-O2-truffle.bin_ |

For each machine code archive, the full SDK includes a variant with the suffix _-fp.bin_, such as _code-Ob-truffle-fp.bin_.
The variant uses `-H:+PreserveFramePointer` and targets Haswell on AMD64 and Armv8.1-A on AArch64.
The two variants share the optimized analysis archive.
The machine code stays separate because the prologue, epilogue, and stack metadata must agree.

The builder selects the profile from the image configuration before looking up individual methods.
This keeps parallel parse order from changing the selected files under _lib/svm/rote_.
The Truffle runtime can change optimized AOT graphs even when the application disables runtime class loading.
The builder therefore keeps those graphs separate and checks the compilation profile in each graph key.
The SDK checks Truffle bodies across builds with and without ICU4J.
It checks runtime compilation profiles with and without continuation support.
The builder binds the ordered list of compiler extensions from the JDK and SDK.
An application compiler extension outside those locations disables machine code reuse.
Resources, reflection registrations, and temporary paths can vary independently of the compiler inputs.
The builder also checks each method's parser settings, including whether to retain local variables.
It never substitutes code from another optimization level.
Missing or incompatible installed archives leave the corresponding build stage on the ordinary path.
If the catalog omits the platform graph profile, Native Image can still use dependency declarations to build a local cache for that profile.
The reader rejects an installation that advertises the profile but lacks its archive.

The builder validates the installed catalog, selected archive, release file, module image, and indexed JARs against _platform.properties_.
File digests detect stale inputs but cannot authenticate the producer.
Use a trusted SDK and protect your local cache from writes by other users.
The explicit archive paths used by the producer bypass installed-index validation and must refer only to trusted files.

To prepare an SDK locally, use a fresh home and a checkout of the Rote revision pinned in the [Elide Gate workflow](../../../.github/workflows/elide-gate.yml).
The full experiment runs 54 Native Image builds per SDK for the profile matrix alone.

```shell
python3 ci/elide/platform-facts.py "$JAVA_HOME" \
  ../rote/experiments/17-intellij-index/full/ImageDeclarations.java --parallelism 4
```

This command installs and checks the [`javac` declaration producer](../../../ci/elide/rote-javac.py), then runs [the archive generator](../../../ci/elide/precompute-graphs.py) with `--optimized --machine-code --profile all`.
It requires a native toolchain and a fresh SDK home because it installs the launcher and creates the catalog.
Use `--declarations-only` to generate declaration pages without installing the launcher or recording graphs and code.

## Experimental Platform Parser Cache

The earlier parser-only experiment can skip bytecode parsing for a subset of reachable methods in JDK boot modules and GraalVM core modules.
It stores a separate, SDK-specific projection under `lib/svm/rote`.
The current file format is private to the experimental builder.
It does not require a change to Rote, index application dependencies, or cache a reachability result.

### Prepare a Staged SDK

Start with a GraalVM home that contains the experimental builder and a working Native Image toolchain.
Run the following command from the repository root on each target platform.

```shell
python3 ci/elide/precompute-graphs.py "$JAVA_HOME"
```

The command builds a native `javac` to record parser output, checks the archive against a fresh parse, and builds again with reuse enabled.
It runs each generated compiler with `-version`.
Each profile must produce nonzero counts for recording, verification, and reuse before installation.
Use `--output DIR` to stage files outside the SDK or `--parallelism N` to limit builder threads.

| Profile | SDK file | Builder setting |
| --- | --- | --- |
| `--profile default` | `lib/svm/rote/parser.bin` | Discard dead local variables |
| `--profile locals` | `lib/svm/rote/parser-locals.bin` | Retain local variables, including |

By default the command prepares both profiles.
These standalone recordings are for explicit tests. Pass `-J-Dsvm.graphCache.read=<file>` with the matching profile.
An SDK without the files follows the ordinary parser path.
Rebuild the archives with each SDK and keep them with that exact builder and plugin configuration.
Use only trusted archives from the SDK build.
The compression checksum detects accidental damage and does not authenticate input.

### Use and Verify the Cache

The experimental platform producer installs optimized graphs.
Use an explicit parser file for this experiment and pass `-J-Dsvm.roteCode=false` to isolate the parser.
To inspect the effect, add `-J-Dsvm.graphCache.trace=true` to the `native-image` command.
For an uncached control, omit the explicit file and pass `-J-Dsvm.graphCache=false -J-Dsvm.roteCode=false`.
For a separate verification build, pass `-J-Dsvm.graphCache.verify=true`.
Verification parses each candidate normally and checks its object table, node classes, source positions, start offset, and encoded bytes.
A mismatch fails verification.
The diagnostic properties `-J-Dsvm.graphCache.write=<file>` and `-J-Dsvm.graphCache.read=<file>` select an explicit archive for a single profile.

The builder checks the SDK release, operating system, architecture, method bytecode, frame sizes, parser configuration, and plugin class names.
It resolves ordinary instance field accesses and primitive constants against the current constant pool.
Calls, static field accesses, allocation, class initializers, exception handlers, synchronized methods, and layered builds use the ordinary parser.
A missing binding, changed input, or incompatible archive also falls back to ordinary parsing.
A hit decodes the graph before the host's parsing checks and optimizations.
Constant-expression inference, host callbacks, graph optimizations, final encoding, and points-to analysis still run locally.

The trace reports worker CPU time for binding and for either reference parsing or decoding on successful candidates.
It reports archive loading separately in elapsed milliseconds.
The `skipped` count measures actual avoided parses.
It is smaller than the matching table counts from the encoded graph experiment because this cache must establish eligibility before parsing.
Discovery order can change the number of available bindings between builds.

### Initial Results on Linux AMD64

These runs used a locally modified `25.7.0-elide.10` SDK on a busy shared host.
Each profile used a native `javac` producer with `-Ob`.
Counts in the verification and reuse columns come from separate processes.

| Consumer | Archive | Entries | Verified against fresh parsing | Skipped in a reuse build |
| --- | --- | ---: | ---: | ---: |
| Native `javac`, default settings | 1,043,199 bytes | 3,595 | 3,592 | 3,592 |
| Native `javac`, runtime class loading | 1,297,761 bytes | 4,949 | 4,933 | 4,944 |
| Native `javac`, runtime class loading and `-O3` | Same retained-locals archive | 4,949 | — | 4,941 |
| Different application, default settings | Same default archive | 3,595 | — | 864 |

For the runtime class loading profile, reference parsing took 212 ms of worker CPU time on the verified candidates.
The reader spent 427 ms binding objects and 70 ms decoding on its hits.
A second experiment kept only methods with at least 32 bytes of bytecode.
That reduced the archive to 324 entries and kept about 64% of the graph bytes.
Reference parsing took 53 ms for 317 candidates, while binding and decoding took 132 ms for 319 hits.
The candidate sets differ slightly, and these single runs include startup costs.
The measurements do not establish an elapsed build time improvement.
Repeat on an isolated host before using these results to make a release decision.

## Experimental Optimized Graph Cache

The installed default reuses the final encoded graph supplied to points-to analysis.
Prepare it in a staged SDK with the following command.

```shell
python3 ci/elide/precompute-graphs.py "$JAVA_HOME" --optimized --parallelism 5
```

The command records, verifies, and exercises the optimized graph path with a native `javac` for each profile.
It installs `encoded.bin` and `encoded-locals.bin` in `lib/svm/rote`.
Use `--profile jit` to generate `encoded-jit.bin` for Crema with Ristretto or `--profile truffle` to build a Truffle seed application against the matching mx distributions.
Use `--profile all` to generate all four graph profiles.
The JIT profile covers ordinary ahead-of-time (AOT) methods in that build.
Runtime-compiled and deoptimization variants retain their own parsing and validation hooks.
The experimental platform producer adds these files to the platform catalog.
Standalone recordings require an explicit path.
Use `-J-Dsvm.graphCache.optimized=false` to select the parser format.
When supplying a file explicitly with `read` or `write`, also pass `-J-Dsvm.graphCache.optimized=true` for this format.
The same trusted SDK, profile, and plugin restrictions apply.

### Reuse Boundary

The builder checks for a hit after custom graph providers and intrinsic handling, before the ordinary bytecode parser runs.
It binds the archived object table to the current analysis universe and restores the graph's node class dictionary.
On a hit it replays constant-expression inference, trivial-method classification, and the supported post-parsing callbacks.
It passes the final encoding directly to the analysis consumer.
This avoids bytecode parsing, post-parsing optimization, and encoding for the method.
The consumer still decodes the graph, constructs type flows, and computes application-specific reachability.
The [machine code check](#precompiled-platform-methods) runs independently after analysis.

The optimized path also accepts ordinary virtual and interface calls and static calls within the declaring class.
The producer requires every call to survive at its original bytecode index with the same resolved target.
The reader checks the current constant pool and rejects unsupported invocation plugins.
Dynamic linkage, constructors, class initialization, static field access, and unrecognized post-parsing listeners prevent direct reuse.
Missing symbols fall back to a live parse.
Verification runs the ordinary path and compares the fresh optimized encoding, object and node class tables, graph metadata, and trivial-method classification.
The trace identifies this mode with `stage=optimized`.
Use separate verification and reuse processes to compare `parse_optimize_encode_ms` with `bind_ms` and `replay_ms`.
These are sums of thread CPU time on successful candidates.
They exclude archive loading, failed lookups, and downstream analysis.

### Direct Reuse on Linux AMD64

A development build of native `javac` with runtime class loading recorded 12,205 optimized graphs in a 5,647,611-byte archive.
Of those graphs, 7,496 contained method calls.
A fresh build verified 10,681 graphs and spent 2,757 ms of worker CPU time parsing, optimizing, and encoding them.
A separate build reused 10,702 final encodings comprising 5,340,266 bytes.
Binding took 1,455 ms of worker CPU time and replay took 81 ms.
Loading the archive took another 220 ms of elapsed time.
The reader fell back on 1,503 unresolved entries.
All three builds found 55,832 reachable methods, 13,733 fields, and 10,008 types.

These single runs on a shared host used `-Ob` and five builder threads.
Discovery order can change the set of bound objects.
The timings give an estimate of the cost of individual operations.
They do not establish an end-to-end speedup.

Subsequent checks used three threads and a small application with a changed method body.
The reader also learned to register return types and to use object stamps from ordinary parses on misses.

| Consumer | Producer | Eligible | Final graphs reused |
| --- | --- | ---: | ---: |
| Development with `-Ob` and runtime class loading | Native `javac` with runtime class loading | 8,162 | 8,146 |
| Release with `-O3` | Earlier application with `-Ob` and the default profile | 1,443 | 1,438 |

Both executables printed the changed result.
With runtime class loading, a separate run verified 8,147 graphs and measured 1,245 ms of worker CPU time for parsing, optimization, and encoding.
Direct reuse spent 560 ms binding and 33 ms replaying the host effects, with another 165 ms of elapsed time to load the archive.
A separate `-O0` verification build selected the retained-locals archive and found no eligible graphs.
It compiled the changed application successfully through the ordinary path.
These results cover different profiles and do not compare the performance of the optimization levels.

## Dependency Graph Cache

With graph reuse enabled for a single image, [`PlatformGraphCache`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/PlatformGraphCache.java) scans application class path and module path entries.
For _library.jar_, [`RoteDependency`](../../src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow/RoteDependency.java) checks _library-rote-index.jar_ first.
If that sibling is absent, the builder checks classifiers on the application paths, then those bundled in the SDK.
When no index is available, it checks the JAR or class directory for _META-INF/rote/facts.json_ and _META-INF/rote/artifact.sha256_.
The [SDK producer](../../../docs/reference-manual/native-image/RoteJavac.md#produce-jar-declarations) emits `rote-jvm-native-v1`.
The reader also accepts type declarations from `rote-jvm-whole-v1`.
The declared release must match the builder JDK, with a compatibility exception for Java 21 declarations on ordinary, single-release JARs.

The sibling digest covers every byte of the final JAR.
Embedded metadata binds all physical class entries, including versioned entries, in sorted name order.
The local key also covers the complete container and the declaration bytes.
The [language repository staging tool](../../../ci/elide/stage-language-repos.py) generates sibling indexes after merging native resources and copies them with the corresponding artifacts.
The SDK stores copies of the same classifiers and the builder checks each binding against the binary JAR on the application path.

Declarations only nominate classes to consider.
The reader checks for a corresponding class entry, removes ambiguous owners, and compares the loaded class's code source with the actual JAR path.
Malformed, oversized, or stale inputs are cache misses.
The builder never imports graph encodings, method implementations, or machine code from these declarations.

On a cold build the ordinary parser produces local cache entries outside the shipped graph subset.
The builder can save graphs for static and instance methods with primitive parameters and a primitive or `void` return type on classes that directly extend `Object` and implement no interfaces.
For indexed flow methods it also permits `java.lang.Object` values and static calls confined to the same declaring class.
The builder checks that each call survives parsing at the expected bytecode position and has a matching target, signature, and plugin configuration.
An instance field access must resolve to a primitive field declared on that same class.
The reader checks the method bytecode, field identity and modifiers, parser configuration, and host bindings again.
Methods with other calls, constant pool loads, inherited fields, or unsupported bytecodes use ordinary parsing.
This restriction lets unrelated dependencies change without requiring a digest of the entire application class path.

The builder writes the local archive atomically under _graalvm/native-image/rote-v2_ in the cache root.
The root is `svm.rote.cacheDir`, then `XDG_CACHE_HOME`, then _.cache_ under the user's home directory.
The reader checks the dependency key, profile, SDK index, and runtime identity inside the archive.
SDK and dependency inputs share a 128 MiB budget for expanded method data, local archives, and new graph records.
An unavailable or unwritable cache leaves the application build usable.

## Precompiled Platform Methods

The [compilation queue](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/CompileQueue.java) considers reachable methods after graph preparation and trivial inlining.
Explicit code archives can also check graphs after hosted inlining.
[`RoteCompilationCache`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteCompilationCache.java) uses the ordinary low-level intermediate representation (LIR) backend.
Installed archives cover SDK methods.
With `-J-Dsvm.graphCache=true`, an explicit `svm.roteCode.read` or `svm.roteCode.write` archive also supports eligible methods from indexed class path and module path JARs.
The code archive contains individual unpatched compilation results.
The builder selects only the methods required by the current image.

1. Check the target architecture, processor features, compiler options, garbage collector, register assignments, object layout, and relevant thread-local offsets.
   Include the effective recurring callback setting because profiling the builder can change the safepoint poll instructions.
2. [Fingerprint the current compilation graph](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/CompilationGraphFingerprint.java) with a fresh node dictionary.
   Include the encoded bytes, compilation stage, constants, stamps, Java method signatures, calling conventions, field offsets, and supported type-check assumptions.
3. [Restore the compilation result](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteCompilationResult.java) only when its symbols resolve unambiguously in the current hosted universe.
   Check direct branch instructions, target provenance and storage kinds, frame data, exception handlers, and reference maps.
4. Schedule callees and use the ordinary image layout, trampoline selection, call patching, stack map encoding, and linking paths.
   A failed binding discards the partial result and invokes the compiler on the current graph.

The codec handles selected AMD64 and AArch64 instructions and frame values.
Examples of exclusions include unindexed application methods, arbitrary object constants, unsupported relocations, and deoptimization targets.
Layered builds and builds with active BOLT layout feedback bypass this code cache.
Runtime compilation and dynamically loaded bytecode remain outside the AOT archive.
This format adds no files to the deployed application.

### Bind Object Layout and Dispatch

The version 8 code archive records dependencies that can survive hosted inlining.
Recreate older archives to use this format.

* For `instanceof` and checked casts, check exact types, profile hints, and the type-check slots or interface lookup that lowering uses.
  A change in slot assignment can cause a miss even when the JAR stays the same.
* For virtual instances and arrays, bind the hosted field order, layout, and array element representation.
  [RoteVirtualObjects](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteVirtualObjects.java) reconstructs the debug objects before filling their values so aliases and cycles preserve identity.
  Virtual objects with locks and unsupported materializations fall back to the compiler.
* For virtual and interface calls with multiple implementations, [RoteDispatch](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteDispatch.java) checks the target, implementations, dispatch slot, and lookup layout.
  The instruction still loads the address from the current receiver.
  The builder follows the original call target when scheduling callees.
* For `getClass()` and class literals, check the object header layout and bind class references to types in the live graph.
  [RoteHeapPatches](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteHeapPatches.java) checks the instruction and recreates the relocation for the current image.
  The image writer assigns the address and constructs allocation headers for the selected collector.

Null receivers and failed casts can introduce exception calls during lowering.
The builder checks the method signature and calling convention of the registered foreign call on the SDK's `ImplicitExceptions` class.
It also checks whether the calling method can allocate an exception.

Run the [object and dispatch test](../../../ci/elide/check-rote-object-code.py) on a staged Linux SDK.
The test compares native results with the JVM, verifies the archive against a fresh compilation, edits the application, adds a receiver, and repacks the model JAR.
It checks hits and misses per method.

```shell
python3 ci/elide/check-rote-object-code.py "$JAVA_HOME" --parallelism 10 --heap 7g
python3 ci/elide/check-rote-object-code.py "$JAVA_HOME" --parallelism 10 --heap 7g --open-hubs
```

### Bind Raw Reads, Monitors, and Image Heap Constants

[`RoteRawAccess`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteRawAccess.java) checks the non-null object base, access kind, memory order, location identity, and array or field layout.
For a constant instance offset, the builder requires a matching field registered for unsafe access.
For Truffle nodes, it can also recognize the offset fields on `InlineSupport.UnsafeField` and `NodeClassImpl.NodeFieldData`.
Those reads still load the offset from the current descriptor.
The builder preserves the unsafe access flag in the compilation result.
Absolute addresses, unsupported offset sources, and raw stores remain outside this path.

[`RoteMonitors`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteMonitors.java) checks the selected monitor path.
The fast path depends on monitor and queue fields, the current virtual thread ID, and the VM operation in progress.
The builder rebinds the VM operation reference and checks the instruction that reads its executing thread.
The archive preserves materialized lock owners in call frames and bounds their count across inlined callers.
Eliminated locks and constant class locks fall back to the compiler.

[`RoteHeapConstants`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteHeapConstants.java) builds a dictionary for each graph.
It binds supported object layouts, scalar fields, array contents, and aliases, including the storage shared by strings and Truffle `FinalBitSet` objects.
The archive contains a fingerprint and relocation slots.
The image writer resolves each slot against the current heap, so equal strings can retain distinct identities.
The builder rejects nonempty reference arrays, unknown object shapes, and oversized dictionaries.

[`RoteHeapPaths`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteHeapPaths.java) identifies generated Truffle library factories by their private `static final INSTANCE` field.
A path can end at the factory or follow one private final field declared by `LibraryFactory` to `uncachedCache`, `cachedCache`, or `exportCache`.
Several factories can share the uncached dispatcher.
The builder recognizes only the final `InteropLibraryGen.INSTANCE.dispatchLibrary` path to an exact `DynamicDispatchLibraryGen$UncachedDispatch` instance.
It ignores the volatile `uncachedDispatch` slot.
The builder constructs a reverse index on first use from the current image heap.
This includes folded fields that have no storage location.
The index matches exact snapshot identities and rejects duplicate factory descriptors and ambiguous paths.
The fingerprint binds the declaring types, their origins, and the selected fields.
The existing relocation slots refer to objects in the current graph.
An inlined frame can also contain uncompressed image heap instances in local variables or on the operand stack.
The frame stores a slot in the graph's heap dictionary for each such reference.
This preserves the identities of both a factory and a string when the same frame contains both.
The decoder requires a live binding and an object slot.
It rejects these references in lock records and virtual object fields.
Older readers reject the additional frame tag and compile the affected method normally.
The builder neither walks the map entries nor restores state from another build.
Reading a field of a symbolically bound object after the graph checkpoint can expose a value absent from the fingerprint.
The builder excludes affected compilations from the archive.

The [heap path test](../../../ci/elide/check-rote-heap-paths.py) changes the cache owner and the field independently without changing the JARs.
It also keeps a string and a cache reference live across a call and exposes a field read through loop unrolling.
The [inlining probe](../../../ci/elide/check-rote-inlining.py) isolates verified Truffle dispatch methods, edits the application, and exercises cached and uncached dispatch.
It reports the number reused.
Add `--min-interop-hits 1` to require at least one hit.

```shell
python3 ci/elide/check-rote-heap-paths.py "$JAVA_HOME" --gc serial
python3 ci/elide/check-rote-inlining.py "$JAVA_HOME" --truffle --isolate-interop --roots 16 --explain
```

Run the [memory access test](../../../ci/elide/check-rote-memory-code.py) to check synchronization across calls, exceptions, and competing virtual threads.
It changes build-time properties without touching the JARs and checks which callers need recompilation.

```shell
python3 ci/elide/check-rote-memory-code.py "$JAVA_HOME" --parallelism 10 --heap 7g
python3 ci/elide/check-rote-memory-code.py "$JAVA_HOME" --parallelism 10 --heap 7g --gc shenandoah
```

### Bind Dynamic Type Checks

[`RoteDynamicTypeChecks`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteDynamicTypeChecks.java) handles `InstanceOfDynamicNode` and the `DynamicPiNode` that refines the result of a cast.
The graph records the class input, tested value, exactness, and null behavior.
An exact check compares hub identities.
Any hub constant in the result still needs a relocation to the current image.

For subtype checks, the fingerprint includes the metadata that the lowering snippets read.

- Closed-world checks use the start, range, and slot fields in the hub and the base offset of the type ID slots.
- Open-world checks use the class and interface tables, array rank and elemental type fields, and the interface IDs of `Cloneable` and `Serializable`.
  When interface hashing is active, the key also covers the hash table layout and the choice of hash function.

Unrolling can expose a class literal after the checkpoint.
The builder excludes a dynamic subtype check if a subsequent phase resolves a constant mirror or reads type metadata that could embed a numeric predicate (`code_dynamic_fold`).
The open-world snippet can read the two array marker IDs because the key already includes them.

Run the [dynamic type test](../../../ci/elide/check-rote-dynamic-code.py) to check class selection, casts, primitive types, null values, and interface arrays with different ranks.

```shell
python3 ci/elide/check-rote-dynamic-code.py "$JAVA_HOME" --parallelism 10 --heap 7g
python3 ci/elide/check-rote-dynamic-code.py "$JAVA_HOME" --parallelism 10 --heap 7g --open-hubs
```

### Relocate Volatile Static Fields

[`RoteStaticFields`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteStaticFields.java) assigns a graph-local index to each supported field.
The fingerprint binds that index to the declaring artifact, field name, type, modifiers, read and write state, and location identity.
The builder requires a materialized, writable, volatile `boolean`, `int`, or `long` field in the current image.
It rejects stable fields and accesses that use a different offset from the physical layout.

The AMD64 backend can combine a field offset with a reference to the array that stores primitive static fields.
The writer validates the instruction, access width, direction, and offset, then clears the displacement in the archive copy.
The reader checks the placeholder and instruction against the live field, restores the current offset, and registers a heap patch for the current storage array.
The image writer supplies the array address.
An unsupported instruction or storage representation prevents reuse.

The [static field test](../../../ci/elide/check-rote-static-code.py) exercises a conditional boolean store like the one in Truffle's `EncapsulatingNodeReference`, integer and long accesses, and two fields of the same type.
It makes another field reachable without changing any indexed JARs, then separately replaces the JAR that declares the fields.

```shell
python3 ci/elide/check-rote-static-code.py "$JAVA_HOME" --parallelism 10 --heap 7g
```

### Check Identity Hashes

[`RoteIdentityHash`](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteIdentityHash.java) binds the inputs that the identity hash snippets read after the compilation checkpoint.
The graph key covers the storage mode, header offset when present, bit width, shift, and the relevant hub fields.
For a known receiver type, the key also includes its layout encoding and identity hash offset.
This covers fixed header fields, type-specific offsets, and optional slots that can follow the last array element.
The live image supplies the slow path that installs a hash or handles an absent slot.

A Truffle library can choose between a cached receiver class and the result of `getClass()`.
A later optimization can simplify the choice to a class literal.
The graph already includes constants folded before the checkpoint.
After the checkpoint, the builder counts requests for non-null identity hashes on the compiler thread.
If the count changes, the builder records `code_identity_fold` and excludes the method from the archive because the resulting integer could depend on the build process.

Run the [identity hash test](../../../ci/elide/check-rote-identity-code.py) to check null handling, competing virtual threads, aliases across garbage collection, and invalidation after a dependency changes.
The test also checks a merged class reference and a loop that exposes class literals during unrolling.
The Serial GC run checks that an archive for optional hash slots fails the target check with fixed slots.

```shell
python3 ci/elide/check-rote-identity-code.py "$JAVA_HOME" --parallelism 10 --heap 7g --gc serial
python3 ci/elide/check-rote-identity-code.py "$JAVA_HOME" --parallelism 10 --heap 7g --gc shenandoah
```

### Check the Graph After Priority Inlining

For explicit archives with `-J-Dsvm.graphCache=true`, [RoteInliningContext](../../src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/code/RoteInliningContext.java) splits the high-tier phase list for a method with an eligible direct call.
The builder recognizes the hosted priority inliner and the optional Truffle host inliner that precedes it.
With priority inlining disabled, it also recognizes the Truffle host inliner alone.
Both the Truffle and bytecode handler features prepend phases.
When only the host inliner runs, the bytecode handler outlining phase can run immediately before or after it.
The cache checks the graph after the inliners, handler outlining, dead store removal and unwind removal.
The builder declines the split for an unknown sequence or an untracked inliner.
The split uses private phase lists so concurrent compilation tasks can share the original suite.

The builder runs the first part of the suite on the live graph.
It records direct targets before canonicalization and every method graph the Truffle host or priority inliner consults, including nested and cached graphs.
This is conservative because the inliner can inspect a target without using its body.
It also covers calls that disappear after constant folding during this phase.
A target that disappeared earlier during analysis or trivial inlining may leave no independent provenance record.
The builder reconstructs those earlier stages and checks their effects in the live graph.
The fingerprint identifies the compilation stage and includes these method bindings as well as the resulting graph.
It still rejects unresolved or ambiguous method identities, unsupported dispatch, unsupported nodes, and unsupported machine code.
A miss or a verification build runs only the remaining phases on that graph.
A hit retains the usual processing of relocations, reachability, and image layout.

To measure this on a small Linux application, run the [inlining test](../../../ci/elide/check-rote-inlining.py) against a staged SDK.

```shell
python3 ci/elide/check-rote-inlining.py "$JAVA_HOME" --roots 256 --pairs 3 --parallelism 8
```

The test keeps the caller methods as independent compilation tasks and compares each executable with the JVM.
It alternates baseline and reuse builds after an application edit, then repacks a helper JAR and changes its implementation.
The reported caller CPU time includes the cost of inlining.
Measure whole-build elapsed time separately.

Use `--nested` to put an unchanged intermediate JAR between the caller and the modified helper.
Use `--truffle --nested` to exercise host inlining with the optimizing Truffle runtime.
The test stages indexed copies of the Truffle API and runtime JARs, marks the probe methods with `@InliningRoot`, and disables priority inlining for the helpers.
It requires the host inliner to load the callee graphs and checks that no helper needs a standalone compilation at `-O3`.
Each Truffle binary also runs a guest call target through compilation, deoptimization, and recompilation.
The profile reports the task count and compiler CPU for recorded, verified, or reused methods in the two Truffle libraries separately from the probe roots.
A verified method still incurs compilation costs in that build.
The CPU share of verified methods measures coverage and does not predict elapsed time savings.
Add `--no-priority` to test the host inliner with priority inlining disabled.
The test uses the local `mx` build outputs by default.
Pass `--truffle-classpath` to supply compatible Truffle and SDK JARs.

### Bind Compilation Results to Dependency JARs

The compilation queue can reuse a method after an application edit or a move of an unchanged binary.
Each dependency binding identifies the validated SDK index, the exact binary JAR digest, and the module name when present.
This applies to the defining class and references in the graph, frame states, and relocation targets.
An ambiguous owner, a directory projection, or a mismatched code source cannot provide a dependency binding.
A changed callee JAR can invalidate the caller even if the caller JAR is identical.
The ordinary compiler handles any failed per-method binding.

The explicit archive writer limits the output to the reader's byte and entry budgets.
For a dependency recording it selects JAR methods in stable order before filling the remaining space with platform methods.
Recording and verifying an archive require actual builds for that target.
These are independent experiments and add no release training builds or machine code classifiers.
See [Reuse Compiled Dependency Methods](../../../docs/reference-manual/native-image/RoteJavac.md#reuse-compiled-dependency-methods) for the flags.

Run [the compilation archive test](../../../ci/elide/check-rote-dependency-code.py) with a staged SDK to check a class path caller, a module path callee, a relocated application, changed options, repackaged dependencies, and stale classifiers.
The [cost report](../../../ci/elide/profile-rote-cost.py) aggregates the method flow and compilation reports by declaring module or JAR.
A compilation outcome describes work performed in the current build.
Use a baseline with the same reporting options to estimate the cost of a fresh compilation.

## Verification and Diagnostics

The archive generator runs separate recording, verification, and reuse builds.
It executes each generated compiler with `-version` and checks guest compilation and deoptimization in each Truffle executable.
It requires nonzero counts at each stage.
The default profile reuses the same optimized analysis archive when recording code separately at `-O2` and `-O3`.
The graph verifier compares a fresh parse and encoding with each bound candidate and fails on a mismatch.
It writes a separate output archive containing only the graphs it verified.
Unreached and unresolved entries stay out of the SDK, even if a later application could resolve them.
The code verifier compiles candidates again and writes only matching serialized results to the verified archive.
This verifies the sampled workload and does not establish the speedup or coverage for a different application.

Use these checks against a staged SDK from the repository root.

```shell
python3 ci/elide/rote-javac.py "$JAVA_HOME" --test
python3 ci/elide/check-rote-dependencies.py "$JAVA_HOME" --parallelism 4
python3 ci/elide/test-native-linkage.py "$JAVA_HOME" --platform-jit
python3 ci/elide/check-rote-truffle.py "$JAVA_HOME"
```

The [dependency probe](../../../ci/elide/check-rote-dependencies.py) exercises embedded and sibling declarations, class path reordering, duplicate owners, edited classes, and stale metadata.
It runs the executable from an isolated directory and checks the installed graph and machine code counters.
The [Truffle probe](../../../ci/elide/check-rote-truffle.py) uses a different main class from the seed.
It checks that the builder restores both graphs and code, then compiles, deoptimizes, and recompiles a guest call target.
Use `--verify` to compare the installed profile with fresh work.
The [Crema linkage probe](../../../ci/elide/test-native-linkage.py) exercises the installed JIT profile on a JIT-capable SDK.

The [Elide Gate](../../../.github/workflows/elide-gate.yml) workflow accepts a `rote` input on manual runs.
It builds the default SDK profile on Linux AMD64, Linux AArch64, macOS AArch64, and Windows AMD64.
Each runner checks a standalone application, changes the application and its dependencies, and links a C program against a static library with reuse explicitly enabled.
Select a single runner with `upcall_runner` to repeat a platform check.
The release workflow checks Crema linkage with runtime compilation on Linux AMD64 with Oracle GraalVM, without requiring cached graphs.
Run target-specific checks before drawing conclusions about other platforms.

Use `-J-Dsvm.graphCache.trace=true` to see graph and code counts, or `-J-Dsvm.roteCode.trace=true` for code alone.
The diagnostic property `-J-Dsvm.roteCode.explain=true` counts compilation graph rejection reasons.
With `-H:+PrintMethodFlowProfile`, the compilation report groups the affected tasks by origin, stage and first rejection.
The inlining test accepts `--explain` to enable this breakdown.
Use the recording build to see the full set of attempted fingerprints.
To compare bound candidates against fresh results, use `-J-Dsvm.graphCache.verify=true -J-Dsvm.roteCode.verify=true`.
To isolate graph savings, use `-J-Dsvm.roteCode=false -J-Dsvm.roteBitcode=false`.
For a control build, omit explicit archives and use `-J-Dsvm.graphCache=false -J-Dsvm.roteCode=false`.
Compare actual elapsed time, memory use, artifact size, and application behavior separately from counts.

## Separate Native Image Layer Experiment

The [layer experiment](../../../ci/elide/incremental-native-image.py) runs from a source checkout.
The SDK does not install the script or invoke it during Rote reuse.
This experiment uses Native Image layers to reuse an analysis snapshot and compiled methods from a stable dependency set.
It changes the compilation policy and requires a companion shared library at run time.
The measurements below apply only to this experiment.

### Build and Edit an Application

Use a pinned GraalVM home and a private cache on the build host.
The following example assumes that `classes` contains your application's compiled classes and that `lib/engine.jar` contains a stable dependency.

```shell
python3 ci/elide/incremental-native-image.py \
    --sdk "$JAVA_HOME" --cache-dir "$LAYER_CACHE" --parallelism 5 \
    --dependency lib/engine.jar --class-path classes --main example.Main --output out/app
```

Run the command again after recompiling the application.
Use a separate output directory from the input class path and layer cache.
Keep the generated shared library next to the executable when you move it.
On Linux, the executable uses `$ORIGIN` to locate the library.
The runtime does not need the layer archive.

* Repeat `--dependency` for each stable JAR and `--module` for each stable JDK module.
  The stable inputs must form a self-contained class path.
  Use `--class-path` for each editable directory or JAR.
  The application can call the stable libraries.
  The stable layer must build without the application.
* To prepare a layer without compiling an application, use `--precompute` in place of `--class-path`, `--main`, and `--output`.
  Keep the same stable inputs, resource bundles, optimization level, and toolchain when consuming it.
* Use `--report` for a final JSON line that includes the cache hit, per-layer reachable methods and compilation units, file sizes, and elapsed seconds.
  The base counts describe the whole prepared layer.
  They do not measure how much of that layer the application needs.
* The default is `--optimize b`.
  Use `--optimize 3` to build a separate layer and application with `-O3`.
  Change `--toolchain` whenever the native compiler or sysroot changes.
  The tool does not inspect the contents of an external toolchain.
* The cache key covers the selected SDK files, host OS and architecture, stable JAR paths and contents, modules, resource bundles, optimization level, unsupported-element handling, and toolchain identifier.
  The tool checks both the archive and its paired library and retains Native Image's layer compatibility checks.
  Use only trusted inputs and a trusted cache.
* Each invocation builds the entire editable application against the selected layer.
  Editing any stable dependency invalidates the entire shared layer.
  Application edits reuse the layer even when they introduce new reachable methods.
  The tool publishes the executable after the library so a failed compile preserves the previous executable.
  Distinct layer builds use distinct library names.
  Keep old libraries while any deployed executable still needs them.

### Compatibility and Validation

The experiment targets native executables with a shared library.
It does not produce a standalone executable, a static archive, or a replacement for a normal release build.
Native Image disables SBOM generation for layered images.
The shared layer uses an open type world and changes inlining policy.
Native Image rejects `-H:+RuntimeClassLoading` with `-H:LayerCreate` or `-H:LayerUse` before registering interpreter features.
Crema requires an unlayered image and selects the retained-locals or JIT graph profile.
In a normal Crema build, compatible platform methods can also reuse the matching `-Ob` code archive.
There is no claim of equivalent machine code or runtime performance.

The following check builds a Java compiler front end, changes its source and reachable classes in place, rebuilds the same output, and runs both revisions.
It verifies that the shared library remains in place.

```shell
python3 ci/elide/check-incremental-edits.py \
    --sdk "$JAVA_HOME" --cache-dir "$LAYER_CACHE" --parallelism 5
```

### Incremental Results on Linux AMD64

A small Java application delegated compilation to `com.sun.tools.javac.Main`.
The shared layer selected `jdk.compiler` and included the compiler, javac, and version resource bundles.
Both consumers below used the same edited application.
Each comparison used five pinned logical CPUs, five builder threads, a 15 GiB builder heap limit, and a locally modified `25.7.0-elide.10` SDK.
The tests ran sequentially at low priority on a shared machine.
Elapsed time includes the driver and, for a cached build, layer checks and copying the runtime library.
Layer preparation is a separate, one-time cost for each configuration.

| Optimization | Prepare layer | Standalone | Cached rebuild | Standalone / cached CPU seconds | Standalone / cached installed size |
| --- | ---: | ---: | ---: | ---: | ---: |
| `-Ob` | 66.01 s | 40.33 s | 18.08 s | 165.15 / 52.58 | 24.06 / 49.94 MiB |
| `-O3` | 75.11 s | 101.09 s | 14.60 s | 420.99 / 43.00 | 47.56 / 47.25 MiB |

The cached installed size includes both the executable and the library.
The archive stays in the build cache.
For example, the `-Ob` archive occupied about 400 MiB.
At these timings, preparing a new `-Ob` layer and consuming it once would take 84.09 seconds.
The preparation cost would break even around the third build.
These estimates depend on contention and the amount of code left in the application.

| Optimization | Analysis, standalone / cached | Compilation, standalone / cached | Compilation units, standalone / application |
| --- | ---: | ---: | ---: |
| `-Ob` | 16.0 / 4.7 s | 9.2 / 0.1 s | 26,452 / 8 |
| `-O3` | 12.4 / 3.3 s | 67.7 / 0.1 s | 21,478 / 7 |

Both compiler variants produced identical class files for a sample using records, streams, lambdas, and Unicode, and identical diagnostics for an invalid assignment.
The separate in-place editing test increased the number of reachable application methods from 11 to 14 while retaining the same shared library in each mode.
Those runs took 16.89 and 20.27 seconds with `-Ob`, and 56.21 and 19.21 seconds with `-O3`.
An additional `-Ob` experiment selected a stable JAR exposing the compiler entry point instead of the whole module.
The installed size fell to 47.44 MiB.
Two cached JAR-based builds took 19.13 and 61.05 seconds under varying host load, while their CPU times were 57.08 and 52.77 seconds.
The measurements are individual observations on a dependency-heavy example.
They do not predict the performance of the Elide engine, which requires additional runtime features.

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

## Proposed Reuse Contract for Method Summaries

Use [Rote extensions](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L989-L1003) to publish an independently versioned, [linked layer of facts](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L1319-L1363).
Give the layer its own `SpecId`, producer recipe, coverage, dependencies, and conflict rules.
Keep [JVM release and multi-release selection](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/spec/index.bs#L1611) separate from Native Image settings.
The current [`ReleaseIndex` prototype](https://github.com/elide-dev/rote/blob/1456a2ac15871052b8cff90436f64fba70e88b21/jvm/src/rote/jvm/ReleaseIndex.java#L24-L38) targets Java 21 and exposes declaration, prefix, and reference queries.
The SDK's Java 25 declaration producer identifies candidate classes for the graph cache.
The flow summaries described below still require a separate producer and consumer.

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
   The default `HostVM.shouldStoreAnalyzedGraph` returns true, while standalone analysis opts out.
   Measure the `stored` share in Native Image before assuming that a flow-only summary can skip the graph.
   Compare reconstructing the graph on demand with retaining an encoded graph alongside a summary.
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
