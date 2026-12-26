#!/usr/bin/env bash
# Test the distribution exactly as a Native Image user receives it.
set -euo pipefail

archive=${1:?usage: check-cosmo-archive.sh <linux-amd64.tar.gz>}
scripts=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
tar -xzf "$archive" -C "$work" --strip-components=1
jdk="$work/lib/static/linux-amd64/cosmo"
svm="$work/lib/svm/clibraries/linux-amd64"
for file in "$jdk"/{libjava,libnio,libnet,libzip}.a{,.symbols} "$jdk"/libz.a \
            "$svm"/cosmo/{libjvm,liblibchelper,libsvm_container,libzstd}.a \
            "$svm"/libshenandoahgc-cosmo-{cr,ur}.a \
            "$work/lib/svm/macros/truffle-svm/builder/linux-amd64/cosmo/libffi.a"; do
    [[ -s "$file" ]] || { echo "Missing Cosmo archive entry: ${file#"$work"/}" >&2; exit 1; }
done

# Only the JDK in the archive and the toolchain should supply native libraries.
unset COSMO_STATIC_JDK_LIBS CET_STATIC_LIBS_DIR SVM_LTO_CC SVM_LTO_MUSL_CC
export JAVA_HOME="$work"
"$scripts/check-cosmo.sh" "$work"
"$scripts/check-cosmo.sh" "$work" --gc=shenandoah
"$scripts/check-cosmo-jit.sh" "$work" --gc=shenandoah
