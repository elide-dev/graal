# Native Samples for Linux AMD64

Build the samples with GraalVM Community Edition (CE) from the staged 25.7.x release.
Use Python 3.12, a Linux AMD64 builder with GCC and zlib development headers, and capacity for a 16 GiB heap.
The stage directory must contain the CE archive and SHA-256 sidecar under _dist/_ and the merged Maven repository under _org/_.

```sh
python3 ci/elide/native_samples.py "stage/$VERSION" "$VERSION" "$GRAAL_REVISION"
```

The command checks the archive and the GraalVM source revision before building.
It creates _dist/graalvm-samples-v2-VERSION-linux-amd64.tar.gz_ and a separate checksum.
The reusable workflow also accepts the dashboard's pinned input artifact from a scheduled run.
The dashboard checks for a new published version before calling this workflow and sends the resulting artifact ID to the hardware runner.

## Verify a Bundle

Use a trusted release bundle with its checksum in an empty directory.
Replace VERSION with the published version.

```sh
bundle=graalvm-samples-v2-VERSION-linux-amd64.tar.gz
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
The manifest records the extra options in `symbol_flags` and hashes both files.
The build timer stops when Native Image exits, before this split.

Keep these bundles in the private CI artifact store.
The release command that takes a staged repository, version, and revision continues to produce the public bundle without symbol files.
The dashboard attaches the matching symbol table only to its disposable profiling copy.
Local symbols identify ahead-of-time methods.
They do not provide full source-level debug information or guarantee names for dynamically compiled methods.
