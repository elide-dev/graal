# Quarkus Native Image Check

Run the Linux x64 check from the Graal repository root with Python 3, Maven, and a GraalVM JDK 25 distribution.
Set `GRAALVM_HOME` to the extracted distribution and `REVISION` to its release or build identifier.
Give each run a new directory.
The check builds the project there, verifies the Native Image driver and output manifest, and requests _/hi_ from the packaged executable on a loopback port.

```shell
work=$(mktemp -d)
python3 ci/elide/check-quarkus.py "$GRAALVM_HOME" "$work/bemo" --revision "$REVISION"
```

The default profile exercises Quarkus 4.0.2.1 with [Bemo 0.7.0](https://github.com/elide-dev/bemo/releases/tag/v0.7.0).
Maven unpacks the Linux x64 GNU classifier from Elide's Maven repository at build time.
Native Image links the Rust archive through Bemo's C interface.
The Vert.x service provider supports TCP only.
The _/hi_ endpoint checks that Bemo accepted the socket and handled the request on its Netty event loop.
The _/hi/virtual_ endpoint verifies the same transport with a Quarkus virtual thread handling the request.
Use the Netty version managed by Quarkus for compatibility with its Native Image substitutions.

## Check Adaptive Shenandoah

To exercise the Linux glibc build with Shenandoah verification and a 256 MiB maximum heap, set `ELIDE_TOOLCHAIN_HOME` to the matching Elide toolchain.
Set `LIBMIMALLOC` to the [ThinLTO mimalloc archive](https://github.com/elide-dev/labs-openjdk/blob/a375ac59b5170968a83400df67b4888ff35c7fdb/README.md#building-linux-static-libraries-with-thinlto) built with that toolchain.

```shell
python3 ci/elide/check-quarkus.py "$GRAALVM_HOME" "$work/adaptive" --revision "$REVISION" --adaptive-svm "$LIBMIMALLOC"
```

## Check the Java NIO Transport

Run the following checks to cover the Quarkus 3.33.5.1 regression on Linux and Cosmopolitan.
The portable build requires the [Cosmo add-on and loader](../../../docs/reference-manual/native-image/guides/build-static-and-mostly-static-executable.md#build-a-cosmopolitan-native-executable-experimental) under `ELIDE_TOOLCHAIN_HOME`.
The Linux GNU classifier targets glibc, so the portable check uses the JDK selector.

```shell
python3 ci/elide/check-quarkus.py "$GRAALVM_HOME" "$work/linux" --revision "$REVISION" --transport nio
python3 ci/elide/check-quarkus.py "$GRAALVM_HOME" "$work/cosmo" --revision "$REVISION" --transport cosmo
```

Use `--transport nio --quarkus 4.0.2.1` for a comparison with the same Quarkus version as the Bemo check.
Add `--offline` to use a populated Maven cache.

## Inspect the Results

Each directory contains _result.json_ with separate results for compilation, packaging, and HTTP.
Use _build.log_ to review the Maven and Native Image commands and _server.log_ to review startup and shutdown.
The executable must return HTTP 200 with `hello` for _/hi_ and, on Bemo, `virtual` for _/hi/virtual_.
