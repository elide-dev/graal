# Native Samples for Linux AMD64

Build the samples with GraalVM Enterprise Edition (EE) from the staged 25.7.x release.
Use Python 3.12, a Linux AMD64 builder with GCC and zlib development headers, and capacity for a 16 GiB heap.
The stage directory must contain the EE archive and SHA-256 sidecar under _dist/_ and the merged Maven repository under _org/_.

```sh
python3 ci/elide/native_samples.py "stage/$VERSION" "$VERSION" "$GRAAL_REVISION"
```

The command checks the archive and the GraalVM source revision before building.
It creates _dist/graalvm-samples-zen5-v1-VERSION-linux-amd64.tar.gz_ and a separate checksum.
The reusable workflow also accepts the dashboard's pinned input artifact from a release-gated or manual run.
The dashboard checks for a new published version before calling this workflow and sends the resulting artifact ID to the hardware runner.

## Build the Zen 5 profile

Use a Zen 5 capable Linux amd64 host with GNU binutils, a C compiler and the Elide 2026.12.3 toolchain in ELIDE_TOOLCHAIN_HOME.
Check this on the regular CI builder before enabling release publication.
Both CE builders lack instrumented profile-guided optimization (PGO).
The stock lock identifies Oracle GraalVM for the corresponding stable release.

The zen5-ee-pgo-v1 recipe passes -O2 for training. Both builders automatically
use -O3 with the resulting user profile. Context-aware inlining keeps regular
compilation coverage at 1.0 and optimizes cold loops to avoid [#393](https://github.com/elide-dev/graal/issues/393).
For native javac and the Crema launchers, disable heap-blob compression
on the fork in every phase. This avoids decompression at startup at a cost
in file size. See [#397](https://github.com/elide-dev/graal/issues/397).
GraalJS and GraalPy retain their defaults. Stock lacks the option.
Train each image on its own fixture. The Crema fixtures run eight packet batches
under a 64 MiB heap. Keep the training class outside the image classpath.

Native Image lacks a common znver5 preset. Both sides use x86-64-v4 and explicit
features from the shared Zen 5 instruction set. Clang uses -march=znver5 with
LLD and ThinLTO. Only archives containing LLVM bitcode take part in link-time
optimization. Require libjvm.a in the fork resolution record. Stock lacks
Native Image BOLT layout replay. On the fork, collect PC samples from the
optimized image, derive layout hints with LLVM BOLT and rebuild with those hints
before Native Image writes runtime metadata. Never run or distribute the
intermediate ELF that BOLT rewrites.

## Verify a Bundle

Use a trusted release bundle with its checksum in an empty directory.
Replace VERSION with the published version.

```sh
bundle=graalvm-samples-zen5-v1-VERSION-linux-amd64.tar.gz
sha256sum -c "$bundle.sha256"
tar xf "$bundle"
./js/js
./python/python
(cd crema-interpreter && ./crema-interpreter)
(cd crema-jit && ./crema-jit)
(cd javac && ./javac -Djava.home=. -proc:none -source 8 -target 8 -Xlint:-options -bootclasspath boot Hello.java)
sha256sum javac/Hello.class
```

All four guest executables print `Hello, World!`.
Compare the final digest with `class_sha256` in _samples.json_.
The native Java compiler fixture uses a minimal boot class path that supports the included source file.
A complete platform library and annotation processing are outside the scope of this sample.

The manifest records executable sizes, file and input digests, toolchain, flags, and elapsed build times in nanoseconds.
Build timings come from regular CI and depend on the builder.
The hardware runner separately measures fresh processes through exit, including compilation for the Java compiler sample.

## Compare Crema Startup

The two Crema launchers read the same _Greeting.class_ from their working directories.
The build compiles this class after linking the launchers and verifies that each launcher fails without the external class.
Both use runtime class loading.
The interpreter build disables Graal runtime compilation and the other enables the Ristretto just-in-time (JIT) compiler.
A single call measures startup with each configuration and does not establish whether the guest reaches a compilation threshold.

The hardware job measures peak resident set size (RSS) and minor and major page faults separately from the timed launches.
RSS includes resident shared pages and runtime overhead.
It does not measure Java heap allocation.

## Build a Community Baseline

The dashboard resolves the latest stable GraalVM Community Edition release for Linux AMD64.
The hosted gate records the release asset URL and SHA-256 digest, the Graal source revision, and the digests of the corresponding Maven Central language artifacts in _stock.json_.
You can replay the build in an empty directory with the same input file.

```sh
python3 /path/to/graal/ci/elide/native_samples.py --stock stock.json
```

The command verifies the downloads and the Substrate VM revision and writes the bundle and checksum under _community/dist/_.
Both distributions use the same launcher sources and image options.
The Community Truffle class path also includes the JNI utilities module.
This comparison includes differences in language libraries and distribution versions.

For a new fork release, the scheduled workflow builds the fork and Community bundles sequentially in one job.
For a manual test, it builds only the Community bundle on a cache miss.
The cache key includes the stock input file and build script.
Only compare build times from the same scheduled job.
The caller downloads each bundle by artifact ID and runs both on one hardware runner.

## Keep Symbols for Private Profiles

The `--lock` and `--stock` commands retain local method symbols during linking.
The builder uses GNU objcopy to split each symbol table into an adjacent _.debug_ file and strip the executable.
The manifest records the commands in each image’s `peak` field and hashes both files.
The build timer stops when Native Image exits, before this split.

Keep these bundles in the private CI artifact store.
The release command that takes a staged repository, version, and revision continues to produce the public bundle without symbol files.
The dashboard attaches the matching symbol table only to its disposable profiling copy.
Local symbols identify ahead-of-time methods.
They do not provide full source-level debug information or guarantee names for dynamically compiled methods.

## Virtual sessions with Shenandoah

This standalone Linux Zen 5 experiment compares **Oracle GraalVM EE with G1**
against **Elide GraalVM EE with Shenandoah**. Both images use native virtual
thread continuations. The result measures the combined distribution and GC
choice. It cannot attribute a difference to the collector alone. Keep these
results distinct from the earlier fork-only Serial experiment.

Use the Zen 5 prerequisites above and a fresh destination. For each arm,
verify the EE archive against the archive SHA-256 in its trusted dashboard
input lock before extracting the JDK. The producer checks the edition and
source revision against that lock. Both sides use identical bytecode, CPU
target, clang, O2 training, user PGO and runtime settings. Only Elide supports
the layout replay phase. Keep each image's own training profile and avoid
launching the instrumented executables during the build.

The Elide build also passes BOLT's ranking of sampled native collector functions to LLD during the final link.
It selects unambiguous `svm_gc` symbols from the planning image and leaves the link command unchanged when no symbols match.
The `peak.shenandoah_samples` count includes all samples attributed to those symbols, even when BOLT omitted a function from its ranking.
When replay runs, `peak.shenandoah_order` records the order file digest, requested and surviving symbol counts, adjacent pairs in the requested order, and the span in bytes of the same surviving functions before and after replay.
LLD moves input sections as units, so functions in one section can keep their original relative order.
Keep _shenandoah.order_, _shenandoah.map_, and the split debug file private on the builder.
Source locations require line information in the collector archive.

```sh
python3 -B ci/elide/build_sessions.py "$ORACLE_JDK" "$DEST" --collector g1 --lock stock.json
python3 -B ci/elide/build_sessions.py "$ELIDE_JDK" "$DEST" --collector shenandoah --lock inputs-nightly.json
python3 -B ci/elide/test-sessions.py
python3 ci/elide/run_sessions.py "$DEST" --pairs 4 > sessions.json
```

The runner needs Python 3.11+, GNU time, lscpu and a compatible CPU. Copy
only run_sessions.py and the two subdirectories containing manifest.json and
g1/sessions-g1 or shenandoah/sessions-shenandoah. Verify the bundle against a trusted
checksum before execution. Local manifest checks establish consistency only.

Each of 4,096 virtual threads parks between updates on a staggered 50 ms
schedule. Four scheduler workers serve the sessions with a 384 MiB heap cap.
Each session fills a fresh 8 KiB buffer, retains the latest two and checks
one word per cache line after parking. That gives 64 MiB of retained payload
and 1.75 GiB of allocation across eight warmup and 48 measured ticks.
Training uses eight measured ticks. All sessions must finish and verify state.

Compare **p99 and missed updates** first. Latency starts at the scheduled
deadline and ends after the buffer update, including any scheduling backlog.
An update a full period late counts as missed. This includes effects beyond
GC pauses. Throughput uses the 196,608 measured updates from the scheduled
warmup cutoff to the final completion latch. Offered load caps it near
81,920 updates/s. Each fresh process also reports peak RSS in KiB via GNU
time. External wall time includes launch, the time wrapper, setup, warmup,
sorting and exit. Allow about three seconds per launch on an idle machine.

The JSON keeps execution order, individual process summaries, build metadata,
host details and medians across launches. Use even pair counts to balance
order. Inspect the individual results before interpreting medians. Verify GC
activity outside timing with the same runtime flags, for example

```sh
"$DEST/shenandoah/sessions-shenandoah" -Xmx384m -Djdk.virtualThreadScheduler.parallelism=4 -XX:+PrintGC
```

For a fresh fork build the reusable workflow also uploads a separate
virtual-sessions-zen5-linux-amd64 artifact. It contains a tarball of the
matched executables, manifests and runner, its checksum, and the producer
revision. The dashboard can replay that artifact ID without invoking the
builder. Existing five-image artifact IDs keep their original meaning.

## Layout training events

Probe user-mode cycles first. When unavailable, link a Linux amd64 monotonic
timer into the disposable planning executable. It records program counters
inside that image at 50 microsecond intervals. Convert them to BOLT basic
samples, discarding unmapped and ambiguous symbols. The timer can observe
scheduler effects and signal delivery delays. Keep this profile separate
from cycle sampling. The training hook is absent from the final link. No
privilege or kernel setting changes are required. The manifest
records the event and period used for each BOLT layout. Compare runs with
the same profiling method. Neither event supplies runtime instruction counts.

## Measure resident memory after work

Use a separate Linux launch with `-Dbench.rss=true`. The launcher finishes
the workload and closes any language context, requests collection with
`System.gc()`, then reads the first RSS field in _/proc/self/smaps_rollup_
after the call returns. It writes one `bench.rss Rss:` line to standard error
in KiB. Standard output and the compiled class remain available for validation.
The manifest records the probe source digest. Compare only matching probes.

This reading includes shared mappings. The request does not guarantee a
completed collection or memory return to the OS. Keep lifetime peak RSS
separate and omit the property from latency, training and instruction runs.
