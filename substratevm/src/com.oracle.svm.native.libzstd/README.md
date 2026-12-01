# libzstd (decoder only)

Static decoder-only build of [Zstandard](https://github.com/facebook/zstd), BSD licensed. The image
builder compresses image-heap blobs with zstd-jni, and images link this library to inflate them at
run time (see `com.oracle.svm.core.compress.Zstd` and `CompressedBlob`).

The sources are not checked in. The `com.oracle.svm.native.libzstd` project in `suite.py` depends on
the upstream release archive (`ZSTD_SOURCES`, pinned by digest; the archive carries the `LICENSE`)
and compiles `lib/common` and `lib/decompress` from it, listed in `sourceFiles`. The library is
built with `ZSTD_DISABLE_ASM` so that no assembly source has to be compiled, `ZSTD_LEGACY_SUPPORT=0`,
and `XXH_NAMESPACE=ZSTD_` so that its xxhash symbols cannot clash with other static libraries.

To update: change `version` and `digest` of `ZSTD_SOURCES` (the sha256 of the release's
`zstd-<version>.tar.gz`, which must match the release's `.sha256` file), and check that
`sourceFiles` still names the decoder's C files.
