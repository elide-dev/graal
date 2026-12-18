# Native Samples for Linux AMD64

Build the samples with GraalVM Community Edition (CE) from the staged 25.7.x release.
Use Python 3.12, a Linux AMD64 builder with GCC and zlib development headers, and capacity for a 16 GiB heap.
The stage directory must contain the CE archive and SHA-256 sidecar under _dist/_ and the merged Maven repository under _org/_.

```sh
python3 ci/elide/native_samples.py "stage/$VERSION" "$VERSION" "$GRAAL_REVISION"
```

The command checks the archive and the GraalVM source revision before building.
It creates _dist/graalvm-samples-VERSION-linux-amd64.tar.gz_ and a separate checksum.
The reusable workflow also accepts the dashboard's pinned input artifact from a scheduled run.
The dashboard checks for a new published version before calling this workflow and sends the resulting artifact ID to the hardware runner.

## Verify a Bundle

Use a trusted release bundle with its checksum in an empty directory.
Replace VERSION with the published version.

```sh
bundle=graalvm-samples-VERSION-linux-amd64.tar.gz
sha256sum -c "$bundle.sha256"
tar xf "$bundle"
./js/js
./python/python
(cd javac && ./javac -Djava.home=. -proc:none -source 8 -target 8 -Xlint:-options -bootclasspath boot Hello.java)
sha256sum javac/Hello.class
```

Both guest executables print `Hello, World!`.
Compare the final digest with `class_sha256` in _samples.json_.
The native Java compiler fixture uses a minimal boot class path that supports the included source file.
A complete platform library and annotation processing are outside the scope of this sample.

The manifest records executable sizes, file and input digests, toolchain, flags, and elapsed build times in nanoseconds.
Build timings come from regular CI and depend on the builder.
The hardware runner separately measures fresh processes through exit, including compilation for the Java compiler sample.
