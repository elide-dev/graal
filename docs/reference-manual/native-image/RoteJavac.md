---
layout: docs
toc_group: optimizations-and-performance
link_title: Rote Build-Time Reuse
permalink: /reference-manual/native-image/rote-javac/
---

# Rote Build-Time Reuse in Native Image

Rote is an experimental build-time feature of Native Image.
Starting with `25.7.0-elide.16`, each standard Elide GraalVM Community Edition (CE) and Enterprise Edition (EE) distribution includes declaration indexes, method facts, symbolic graphs, and LLVM bitcode.
The release extracts these artifacts from the JDK image and final JARs without building training applications.
The standard `javac` launcher stays unchanged.

## Use the Standard SDK

Look under _$JAVA_HOME/lib/svm/rote/_ for the SDK declaration catalog, _sdk-methods.zip_, the Python reader, and _RoteGraphs.java_.
The _maven/org/graalvm/_ subtree contains the same two classifiers published alongside the indexed Maven binaries, including GraalJS, GraalPy, and Truffle.
The SDK contains their Rote data.
Obtain the language binaries from Maven as usual.

| Maven classifier | Contents | Consumer |
| --- | --- | --- |
| `rote-index` | Declarations and the digest of the final JAR | Native Image dependency graph cache and standalone readers |
| `rote-methods` | Bytecode facts and, for eligible methods, graphs and bitcode | Native Image analysis and experimental compiler tools |

### Enable Graph Reuse

Pass `-J-Dsvm.graphCache=true` to enable SDK and application graph reuse together.
This option also authorizes Native Image to compile and link native code from matching SDK and dependency method packs when a compatible toolchain is available.
**Use only trusted packs, including classifiers on the class path or module path.**
The builder checks digests for consistency, but those checks cannot authenticate the publisher or prove that external bitcode implements a Java method.
Add `-J-Dsvm.roteBitcode=false` to keep graph reuse and prevent automatic bitcode linkage.
Add `-J-Dsvm.graphCache.trace=true` to see which inputs the builder used.

```shell
"$JAVA_HOME/bin/native-image" -J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true \
    -cp app.jar:library.jar example.Main
```

On Windows, use a semicolon to separate class path entries.
Omit the options for an ordinary build.
You do not need Clang for analysis or graph reuse.

On the first build, Native Image can reconstruct eligible high-level Graal graphs using the current parameters, field bindings, frame states, and source positions.
It checks each graph description against the live method.
It can reuse summaries for scalar expressions, parameter returns, and simple field accesses while computing reachability and type information for your application.
It can also restore a small family of counted integer loops.
For straight-line methods, a library can publish the values that each call, allocation, field access, return, or throw consumes and produces.
Native Image checks those relationships against the current method.
It uses the application's dispatch targets, class initialization rules, and exception handling.
The local cache also stores summaries of up to eight operations, including field accesses, array accesses, calls, and returns.
A summary can include one branch if both paths terminate independently.
A call with an exception edge must unwind immediately on that edge.
Native Image can skip conditional elimination and escape analysis for simple sequences of accesses and returns that match before optimization.
Calls, guards, and branches still go through the full optimizer.
Before constructing flows, the builder checks the optimized graph again.
A match lets it visit the current nodes directly while preserving each path's type information.
The builder still propagates the current application's types through the live fields, parameters, and return value.
If inlining or optimization changes the graph, the builder computes the affected flows locally.
Unsupported methods follow the usual build path.

The first build also saves other eligible optimized SDK and dependency graphs in a local cache.
Later builds can skip bytecode parsing for matching entries.
Validation and cache population take time, so measure both first and repeat builds.

### Link Bitcode Automatically

For eligible methods, the Graal compiler first has the opportunity to inline the Java body.
If the compiler still needs a separate method, Native Image can use a native call to the packaged scalar function.
You do not need to add a native method, an annotation, or a linker input to your application.

Select a compatible Clang with `llvm-nm` in the same directory.
For example, on Linux x86-64 you can use the following command.

```shell
"$JAVA_HOME/bin/native-image" -J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true \
    -H:+UnlockExperimentalVMOptions -H:CCompilerPath="$LLVM_BIN/clang" -H:-UnlockExperimentalVMOptions \
    -cp app.jar:library.jar example.Main
```

The builder can select a Linux x86-64, Linux ARM64, or macOS ARM64 module.
Clang must be able to read the packaged LLVM version.
Native Image compiles each selected module to a native object and checks its symbols before changing the Java compilation graph.
It uses the Graal compiler if the toolchain or module is unavailable or incompatible.
This includes builds with GCC or Microsoft Visual C++.
The automatic path accepts only static scalar functions with `int` or `long` parameters and an `int` or `long` result.
The Graal compiler handles boolean returns, object references, field accesses, and loops.
The cost of compiling a module and calling an out-of-line function can outweigh the savings for small methods.
Measure build time and runtime performance separately.

### Discover Application Data

Native Image checks the application class path and module path, including class directories with embedded declarations and JARs selected from module directories.
For _library.jar_, the builder looks for _library-rote-index.jar_ and _library-rote-methods.jar_ in this order.

1. A sibling beside the binary JAR.
2. A classifier with the matching name on the application class path or module path.
3. A matching classifier bundled under _$JAVA_HOME/lib/svm/rote/maven/_.

The builder checks the SHA-256 digest of the original binary JAR before accepting a classifier.
It skips ambiguous or stale candidates.
If no declaration classifier is available, the builder checks the JAR itself for embedded declarations.
A standalone method classifier can supply graphs and bitcode without a declaration classifier.
The broader local dependency cache requires declarations.
The SDK search keeps bundled classifiers off the application's class path and module path.
Both classifiers have distinct automatic module names so you can put versioned JARs together in a module path directory.

The standard SDK omits training profiles and precompiled machine code.
Rote adds no runtime dependencies to the generated application.

### Inspect a Method

Pass a binary class name to the reader.
For an SDK module you can also specify a page to distinguish identical class names.

```shell
root="$JAVA_HOME/lib/svm/rote"
python3 "$root/rote_facts.py" "$root" --page java.base --methods java.lang.Integer
python3 "$root/rote_facts.py" library.jar --methods example.Library
```

You can also pass a bundled _*-rote-methods.jar_ instead of the binary.
In this case the reader checks agreement with the adjacent declaration classifier.
To check the actual binary, pass the original JAR with the method classifier next to it.

### Inspect the Bitcode

Open _sdk-methods.zip_ or a `rote-methods` classifier as a ZIP archive.
Under _META-INF/rote/_, _manifest.json_ identifies the input catalog or binary, schema, graph count, LLVM version, and bitcode digests.
Each line of _methods.jsonl_ describes one class.
For an eligible method, its `graph` value identifies both a row in _graphs.tsv_ and a function in each LLVM module.
The _flows.bin_ entry contains symbolic value flows for eligible methods, including constructors.
The _templates.bin_ entry describes additional graphs for methods such as getters, setters, parameter returns, and counted loops.
A class or method with no scalar graph still has facts.
An archive with no scalar graphs omits the bitcode modules.

Each SDK carries _portable.bc_ and four optimized modules named for their target triples.
The targets are `x86_64-unknown-linux-gnu`, `aarch64-unknown-linux-gnu`, `arm64-apple-macos11`, and `x86_64-pc-windows-msvc`.
Use the LLVM version in the manifest to inspect the code.
For example, you can regenerate an ARM64 object from the portable module.

```shell
unzip -p "$root/sdk-methods.zip" META-INF/rote/portable.bc > portable.bc
llvm-dis portable.bc -o portable.ll
llc -mtriple=aarch64-unknown-linux-gnu -filetype=obj portable.bc -o arm64.o
```

The scalar graphs cover static methods with up to eight `int` or `long` parameters and an `int`, `long`, or `boolean` result.
They support selected arithmetic, bitwise operations, comparisons, and forward branches.
The bitcode represents a boolean result as a 32-bit integer with value zero or one.
The functions use a C calling convention and implement only the expression.
Callers remain responsible for Java method resolution, class initialization, and any runtime requirements.
Do not substitute these functions for Java entry points.
See [Reusable Native Image Analysis](../../../substratevm/docs/architecture/REUSABLE-ANALYSIS.md#portable-method-data) for the graph format and limitations.

### Link a Scalar Function

Use a trusted SDK and versions of Clang and LLD that match the LLVM version in the manifest.
The target modules include summaries and module hashes for [ThinLTO](https://clang.llvm.org/docs/ThinLTO.html).
You can pass a target module directly to [LLD](https://lld.llvm.org/) with `-Xlinker`.
This avoids a separate Clang compilation of the module.
LLD still generates machine code at link time.
You can also generate an object with `llc` and use a conventional native linker.

On Linux x86-64, extract the target module to a new file and find the symbol for `Integer.bitCount(int)`.
The reader checks the pack binding, index digest, and module digest.
The `--prefix` option filters the printed index only.
Each row contains the source, internal class name, method name, descriptor, and symbol.

```shell
root="$JAVA_HOME/lib/svm/rote"
python3 "$root/rote_facts.py" "$root" --bitcode x86_64-unknown-linux-gnu \
    --output sdk.bc --prefix java.lang.Integer > symbols.jsonl
symbol=$(python3 - <<'PY'
import json
with open("symbols.jsonl") as rows:
    key = ["java.base", "java/lang/Integer", "bitCount", "(I)I"]
    symbol, = [row[4] for row in map(json.loads, rows) if row[:4] == key]
    print(symbol)
PY
)
cat > caller.c <<EOF
#include <stdint.h>
extern int32_t $symbol(int32_t);
int main(int argc, char **argv) { return $symbol(argc) != 1; }
EOF
clang -O2 -flto=thin -fuse-ld=lld -Wl,--gc-sections caller.c -Xlinker sdk.bc -o caller
./caller
```

Run the program without arguments.
It exits successfully when the population count of `argc` is one.
The linker can coalesce identical definitions from SDK and Maven modules and discard unreferenced functions.

### Measure Reuse

From a source checkout, use the [link benchmark](../../../ci/elide/benchmark-rote-link.py) on a Linux x86-64 host with Haswell-compatible CPU features.
Set `LLVM_BIN` to the directory containing the matching LLVM tools, Clang, and LLD.

```shell
python3 ci/elide/benchmark-rote-link.py "$JAVA_HOME" "$LLVM_BIN" --rounds 6
```

The benchmark compares reading and validating the packaged module with regenerating it from serialized graphs in a fresh JVM.
It checks that both paths produce identical bytes.
Ordinary Native Image builds skip this regeneration step.
The benchmark separately times `javac` and `native-image` together for two versions of a program that computes population counts.
One calls `Integer.bitCount` in Java.
The other explicitly binds the scalar symbol with `@CFunction` and links the target module.
Graal compiles the caller to machine code before LLD sees it, so ThinLTO cannot inline the scalar body into that caller.
Compare build times, executable sizes, and loop times across alternating runs.

To measure just the final link, use the same caller object and target module for each run.

```shell
python3 ci/elide/benchmark-rote-link.py "$JAVA_HOME" "$LLVM_BIN" --links-only --rounds 12
```

The benchmark rotates between passing the module as a Clang input, passing it directly to LLD, and repeating the direct link with a warm ThinLTO cache.
The last case measures LLVM's local cache with unchanged inputs.
An application edit can invalidate cached work.

To estimate coverage on your own workload, add `-H:+UnlockExperimentalVMOptions -H:+PrintMethodHistogram -H:-UnlockExperimentalVMOptions` to a separate Native Image build.
Pass the resulting report and any additional binary JARs with sibling method classifiers to the benchmark.

```shell
python3 ci/elide/benchmark-rote-link.py "$JAVA_HOME" \
    --histogram reports/methodhistogram_*.txt --jar library.jar
```

The report counts compiled methods with matching signatures and sums their code sizes, including deoptimization code.
It omits methods that the compiler only inlined.
A match cannot establish class identity or prove that the builder could skip a compilation.

## What the Builder Reuses

The following precomputed profiles apply to separately prepared experimental SDKs.
Native Image still determines which methods your application can reach.
For eligible methods, the builder can skip parsing and optimizing bytecode for analysis.
It checks each compilation separately before reusing machine code.
The builder still lays out the image and patches calls for the current build.
With `--static-lib`, Native Image compiles your C entry points, reuses eligible JDK and SDK methods, and packages the objects in the usual static archive.
Link that archive into your application as usual.
If an archive is missing or incompatible, the builder performs the corresponding work locally.

The default profile includes machine code for `-Ob`, `-O2`, and `-O3`.
With runtime class loading, the SDK includes machine code for `-Ob` and an additional `-O2` profile when Ristretto is enabled.
A Truffle application with runtime compilation enabled and runtime class loading disabled uses separate analysis graphs and machine code for `-Ob` and `-O2`.
Applications can register additional resources or reflection metadata and still reuse eligible methods.
The builder checks the active compiler extensions and their registration order.
If the module path supplies `org.graalvm.truffle.runtime.svm`, its JAR must match the SDK copy byte for byte for machine code reuse.
Repackaging this JAR can prevent machine code reuse even when eligible analysis graphs still match.
The guest compiler still runs at application runtime.
Each profile includes a variant that preserves frame pointers, targeting Haswell on AMD64 and Armv8.1-A on AArch64.
The variants share analysis graphs and use separately compiled machine code because stack frames and unwind information differ.
The SDK also includes a Truffle variant for Elide's monitoring, vector API, and runtime CPU checks with frame pointers.
Native Image selects a candidate automatically and checks it against the current build.
The builder requires the recorded target features, collector, and layout to match.
Changing the [optimization level](OptimizationsAndPerformance.md#optimization-levels), processor features, garbage collector, or compiler settings can prevent machine code reuse even when analysis graphs match.
You can reuse eligible SDK methods with `--shared`, `--static-lib`, or both options together.
Native Image compiles the C entry points for your application and links each output using the current build's objects.
Builds that use Native Image layers bypass this reuse.

With a valid SDK catalog, the builder can use Rote declarations in or beside dependency JARs to identify candidates for a local graph cache.
This also works when the SDK has no precomputed graph profile for your configuration.
If the catalog lists a required archive and the file is missing or damaged, Native Image skips this cache.
On the first build it saves eligible graphs that the ordinary bytecode parser produces.
Later builds can reuse those graphs across application edits.
Eligible examples include a static method that performs integer arithmetic and a getter for a primitive field declared in the same class.
An indexed method can also reuse a locally optimized graph containing a direct static call within the same class when both signatures and field references meet the cache restrictions.
Other calls and inherited field accesses require the live parser.
The builder never imports compiled methods or serialized graphs from dependency declarations.
Provider JARs can supply the same declarations as other dependencies.
Native Image always discovers and registers providers for the current application.
A provider without declarations can still be analyzed from bytecode while unrelated SDK methods reuse compiled code.

## Read Declarations in Other Tools

You can use the declaration data for symbol lookups and dependency inventories without running a Java compiler or Native Image.
The SDK includes _lib/svm/rote/rote_facts.py_, a standalone reader that uses only the Python 3 standard library.
You can copy the reader and the data to another machine.
Use trusted artifacts. The reader checks content hashes for consistency.

To query a JDK module, pass the directory containing _platform_ and _objects_ and the module name.
For an SDK JAR, use its path relative to the JDK home as the page name.

```shell
root="$JAVA_HOME/lib/svm/rote"
python3 "$root/rote_facts.py" "$root" --page java.base --prefix 'java.lang.String#length('
python3 "$root/rote_facts.py" "$root" --page lib/svm/builder/svm.jar --prefix 'com.oracle.svm.hosted.SVMHost#'
```

The first query returns `{"java.lang.String#length()": []}`.
The key identifies the declaration. An empty array means the page contains no additional information for this symbol.
To read the data in another language, use the lowercase SHA-256 digest in _platform_ to load _objects/&lt;digest&gt;_ as JSON.
The catalog maps names in `modules` and `jars` to the digests of their JSON symbol tables in the same directory.
You can ignore `extensions`, including the target-specific graphs and machine code.

For a dependency, pass its binary JAR. The reader looks for the [sibling archive](#use-a-sibling-archive) first and then for embedded declarations.

```shell
python3 "$root/rote_facts.py" library.jar --prefix 'example.Library|'
```

To use the reader in Python, import `sdk_symbols(directory, name)` and `jar_facts(binary)` from `rote_facts`.
The latter returns the complete _facts.json_ document.
Check its `format` before interpreting the rows.
For `rote-jvm-native-v1`, `release` identifies the JDK that selected the class files.
Each row in `declarations` has a key such as `example.Library|class`.
The row records the binary name in `path`, the declaration kind, the class file digest in `sha256`, the class file version in `major`, and the class access flags in `flags`.
The `fields` and `methods` arrays contain names and JVM descriptors such as `x:I` and `x()I`.
These arrays can include private and synthetic members. They do not describe public visibility.
The full `rote-jvm-whole-v1` index has a separate schema with additional data for source tools.
Tools that require its ABI stub cannot substitute the smaller Native Image projection.

Both `artifact` in the JSON document and _META-INF/rote/artifact.sha256_ identify the binary.
For a sibling archive, the value is the SHA-256 digest of the entire binary JAR.
For embedded data, sort all physical _.class_ entries by name in UTF-16 code unit order.
For each entry, feed its UTF-8 name, one zero byte, and the 32 raw bytes of its SHA-256 digest to a single SHA-256 computation.
Both forms use lowercase hexadecimal and the digest file ends with a newline.

## Enable and Inspect Reuse

To inspect an executable JAR with a main class, enable reuse and tracing for one build.

```shell
"$JAVA_HOME/bin/native-image" -Ob -J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true -jar application.jar
```

In the build output, `Rote methods` reports the number of scalar graphs restored from each pack.
`Rote graph templates` reports restored access and loop graphs.
`Rote scalar analysis` and `Rote access analysis` count summaries used during flow construction.
`Rote flows` reports how many method descriptions matched the bytecode as `bound` and how many still matched the optimized graph as `replayed`.
The `changed` count includes methods that used ordinary flow construction after a graph transformation.
`Rote local analysis` reports the number of summaries in the local cache and how many the current build replayed.
A bound method can disappear during inlining.
These counts do not measure saved CPU time.
`Rote bitcode` reports candidate methods, methods that use native calls as `lowered`, and the number of linked modules.
These counts can differ because the builder may inline a method before constructing a separate flow graph for it.
`Platform graph cache` and `Rote dependency` report the number of parses avoided as `skipped`.
The `Rote machine code` line reports the number of restored compilations as `reused`.
These counts describe work avoided, and the elapsed build time depends on your application.

| Goal | Options for `native-image` |
| --- | --- |
| Trace only machine code reuse | `-J-Dsvm.roteCode.trace=true` |
| Count reasons for rejecting compilation graphs | `-J-Dsvm.roteCode.explain=true` |
| Compare graph candidates with fresh parses and code candidates with fresh compilations | `-J-Dsvm.graphCache.verify=true -J-Dsvm.roteCode.verify=true` |
| Use graphs without automatic bitcode linkage | `-J-Dsvm.graphCache=true -J-Dsvm.roteBitcode=false` |
| Use graphs without bitcode or experimental machine code profiles | `-J-Dsvm.graphCache=true -J-Dsvm.roteBitcode=false -J-Dsvm.roteCode=false` |
| Disable graph and machine code reuse | `-J-Dsvm.graphCache=false -J-Dsvm.roteCode=false` |

Use a trusted JDK installation and a private, writable cache directory.
The builder checks installed archives and JDK inputs against the shipped index.
These checks detect changes but cannot establish who supplied your installation.
The local SDK and dependency graph cache lives under _graalvm/native-image/rote-v2_ in `XDG_CACHE_HOME`, or in _.cache_ in your home directory if that variable is unset.
Use `-J-Dsvm.rote.cacheDir=/absolute/path` to select a different cache root, for example on a continuous integration worker.
Removing the local cache forces the builder to recreate local entries.
Shipped graphs and bitcode remain available on the next build.

## Reuse Compiled Dependency Methods

For an experiment with a stable target, you can explicitly record and verify a local compilation archive.
With `-J-Dsvm.graphCache=true`, the archive can also include eligible methods from indexed JARs on the class path or module path.
Use a private directory and read only archives you trust.
The archive contains executable machine code.
The standard SDK and Maven classifiers do not include these compilation archives.

The following example builds the same application three times from a directory containing _app.jar_ and _library.jar_.
Use the same SDK, target, and compiler settings for each invocation.

```shell
mkdir -p build
ni="$JAVA_HOME/bin/native-image"
"$ni" -Ob -J-Dsvm.graphCache=true -J-Dsvm.roteCode.write="$PWD/build/raw.bin" \
    -cp app.jar:library.jar -o build/record example.Main
"$ni" -Ob -J-Dsvm.graphCache=true -J-Dsvm.roteCode.read="$PWD/build/raw.bin" \
    -J-Dsvm.roteCode.verify=true -J-Dsvm.roteCode.write="$PWD/build/verified.bin" \
    -cp app.jar:library.jar -o build/verify example.Main
"$ni" -Ob -J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true \
    -J-Dsvm.roteCode.read="$PWD/build/verified.bin" \
    -cp app.jar:library.jar -o build/reuse example.Main
```

The second build compares candidate methods with fresh compilations.
The third build reports `Rote dependency code` counts.
Moving an unchanged JAR preserves its binding.
Changing the JAR invalidates its methods and any recorded references that depend on it.
The builder compiles unmatched methods locally.
The builder still has to prepare the compilation graph and apply the current image layout.
Profile-guided optimization and other unsupported configurations can prevent code reuse.
Recording and verification have an upfront cost, so measure them separately from subsequent builds.

### Reuse Code That Depends on the Object Layout

The builder can reuse selected `instanceof` checks, casts, class literals, `getClass()` calls, virtual objects, and virtual or interface calls.
When you record or read an explicit dependency archive, Native Image orders equally likely call targets from static analysis before inlining.
This lets two builds reuse a method even if parallel analysis discovers its targets in different orders.
Native Image preserves the order of measured profiles and checks each method against the types and layout of the current application.
For example, adding an implementation of an interface can invalidate a cached caller even if the JAR containing the caller is unchanged.
An independent method in the same JAR can still match.
The builder resolves class references in the new image and compiles methods with unsupported references normally.

The builder can reuse `Class.isInstance` and `Class.cast` when the application selects the class at run time.
This includes checks against a receiver class cached by a Truffle library.
If a later optimization turns a dynamic subtype check into a check that depends on a build-specific type ID, the builder excludes the method from the archive.

Native Image can also reuse methods that allocate ordinary objects or arrays, unbox values, or call `Reference.reachabilityFence`.
For allocations, the builder checks the layout of the allocated type and whether the method uses a thread-local allocation buffer.
For example, a method that returns a new `Object[]` can match when its elements come from the caller.
The builder compiles the method normally if a store requires an additional type check that the archive cannot represent.

For `System.arraycopy`, Native Image checks the element kind and whether the compiler can use a specialized copy.
For `Arrays.copyOf` and `Arrays.copyOfRange`, the builder also checks the layout of the new array.
If the result type is unknown at build time, the builder compiles the method normally.

A guarded call can load a method from a dispatch table and compare it with an expected method.
Native Image checks the table slot and current implementations.
It resolves the expected method from the current graph and lets the image linker supply its address.

On AMD64, the builder can also reuse selected loads and stores of `static volatile` fields of type `boolean`, `int`, or `long`.
The builder resolves each reference to the field in the new image, even if adding another field moved it.
The archive does not store the field's value.

The same archive can reuse methods that read arrays through `Unsafe`, use `synchronized` blocks on live objects, or refer to selected objects in the image heap.
The builder checks memory ordering, object layouts, and the monitor implementation for the current image.
It also checks the contents of supported constants, including strings and primitive arrays.
For example, a system property can change the contents of an array during build-time initialization even when the JAR stays the same.
The builder recompiles a method that depends on the changed array.
It can still reuse unrelated methods.

Native Image can rebind selected SDK constants through unique static final fields.
These include compiler node types, registers, and the empty `Optional` instance.
The current image supplies the object.
If compilation folds a field of that object after the cache check, the builder excludes the compilation from the archive.

Generated Truffle dispatch code can refer to a library factory, one of its caches, or a message used by a proxy.
Different messages can have the same implementation class.
The builder identifies each message by its static field in `InteropLibraryGen`.
For example, `InteropLibraryGen.INSTANCE.uncachedCache` identifies a particular cache, even when multiple factories use the same map implementation.
Native Image matches each reference to a unique field path in the current image and uses that image's object.
On AMD64, a dispatch method can also read the backing table of a `ConcurrentHashMap` directly.
The builder checks the load instruction and field offset before it redirects the load to the current map.
The archive contains no cache entries.
If the path changes or becomes ambiguous, Native Image compiles the method normally.

A reference to a simple enum constant can also match across builds.
Native Image checks the enum type, layout, name, and ordinal and uses the constant from the current image.
If the compiler has already replaced an enum hash with a literal, that value must still match.
If the compiler reads a field of the enum after the cache lookup, Native Image excludes that compilation from the archive.

The builder can also reuse code for `System.identityHashCode` and the default implementation of `Object.hashCode`.
For example, Truffle dispatch code can hash a receiver's class at run time.
The builder checks how the current garbage collector stores the hash.
If the compiler folds a non-null object's hash into the code after the cache lookup, the builder leaves that compilation out of the archive.

Regenerate experimental code archives after updating the SDK.
An archive from an incompatible format cannot supply code to the new builder.

### Reuse Code After Inlining

An explicit compilation archive can also reuse a caller that the compiler optimizes by inlining other methods.
The builder runs the current application's hosted inliners before looking up the optimized graph.
For a Truffle application, this can include Truffle host inlining before priority inlining.
The builder checks the original direct candidates and the callees that either inliner explored, including methods that no longer appear in the graph.
Earlier optimizations can remove calls before this check.
In that case the builder checks the effects that remain in the current graph.
For example, replacing a helper JAR can invalidate its callers even when the helper returns a constant and leaves no call instruction.
A match skips the remaining optimization passes and machine code generation.
A miss continues compilation from the current graph.

Use the same archive options at `-O2` and `-O3`.
This check also works when the Truffle host inliner runs alone.
The archive covers eligible ahead-of-time compilations only.
Truffle still compiles guest code at run time.
An explicit dependency code archive can also include selected deoptimization targets.
Native Image keeps each target separate from the ordinary compilation of the same method.
It checks the bytecode positions, stack states, and value kinds required by the current image.
For example, if a new caller requires another deoptimization entry, Native Image recompiles the target.
Targets with locked or inlined frames still use ordinary compilation.
Use the same optimization level for recording, verification, and reuse.
With `-J-Dsvm.graphCache.trace=true`, the `Rote post-inlining` line reports candidates, eligible graphs, captured results, verified results, and reuse hits.
These counters describe the stage of the cache check.
The compiler can also decide to keep a call in the graph.
The counters include both SDK and dependency methods and overlap the overall machine code counts.

## Produce JAR Declarations

If you install the experimental `javac` launcher separately, it loads a compiler plugin that reads the final class files after successful compilation.
This includes classes generated by annotation processors.
The plugin preserves the compiler's normal processor selection and class path.

### Embed Declarations

With the experimental launcher installed, use `-d` to specify a dedicated class output directory.
Package the directory with the standard `jar` tool.

```shell
"$JAVA_HOME/bin/javac" -d classes src/example/Library.java
"$JAVA_HOME/bin/jar" --create --file library.jar -C classes .
```

The archive includes _META-INF/rote/facts.json_ and _META-INF/rote/artifact.sha256_.
The `rote-jvm-native-v1` projection records binary names, class file hashes, versions, access flags, and field and method descriptors.
It contains no executable code.
Native Image checks the class entries before using these declarations as hints for graph caching.
When classes change during packaging, Native Image can discard stale hints and process the dependency normally.

The compiler refreshes the projection from all classes in the output directory after an incremental compilation.
It skips source directories, the working directory, symbolic links within the output tree, and unsupported layouts such as several modules compiled into a single directory.
It also skips multi-release output trees with a _META-INF/versions_ directory and individual version directories within them.
For multi-release JARs, generate a sibling archive after packaging.
The plugin also skips `-proc:none` and `-proc:only`.
To disable only the plugin, pass `-J-Dsvm.rote.javac=false` to `javac`.
Use `-J-Dsvm.rote.javac.trace=true` to report errors while writing declarations.

### Use a Sibling Archive

For a signed, shaded, or third-party JAR, run the producer on the finished artifact.

```shell
"$JAVA_HOME/bin/java" -jar "$JAVA_HOME/lib/svm/rote-javac.jar" library.jar
```

This creates _library-rote-index.jar_ next to _library.jar_ and leaves the original archive unchanged.
The producer refuses to replace an existing index.
For multi-release JARs it indexes the class versions selected by the JDK running the producer.
Run the producer with the same JDK version as Native Image.
If you distribute the two files together, you only need _library.jar_ on the class path or module path.
Native Image checks the SHA-256 digest of the entire original JAR before using the sibling archive.
If both forms are present, the sibling takes precedence.
After replacing a JAR, remove the old sibling before generating a new one.
See [Discover Application Data](#discover-application-data) for other supported locations.

### Configure Annotation Processing

Build tools that invoke the Java Compiler API directly bypass the SDK launcher.
With JDK 25, you can register `dev.elide.javac.RoteProcessor` explicitly for a class path compilation.
Include the producer alongside your other processors and configure a dedicated output directory.

```shell
javac -processorpath "$JAVA_HOME/lib/svm/rote-javac.jar" \
    -processor dev.elide.javac.RoteProcessor \
    -d classes src/example/Library.java
```

The processor observes generated classes and claims no annotations.
For modular builds, use the SDK launcher or generate a sibling archive after packaging.
