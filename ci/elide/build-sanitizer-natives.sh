#!/usr/bin/env bash
# Usage: build-sanitizer-natives.sh <version> <asan|tsan|msan> <out-dir>
set -euo pipefail

version=${1:?version}
sanitizer=${2:?sanitizer}
out=${3:?out-dir}
case "${sanitizer}" in asan|tsan|msan) ;; *) echo "Unsupported sanitizer: ${sanitizer}" >&2; exit 2 ;; esac
[ "$(uname -sm)" = "Linux x86_64" ] || { echo 'Only Linux amd64 is supported' >&2; exit 2; }
mkdir -p "$out"
out=$(cd "$out" && pwd)
cd "$(dirname "$0")/../.."
unset MX_ALT_OUTPUT_ROOT
export GRAALPYTHON_SOURCE=${GRAALPYTHON_SOURCE:-"$PWD/../graalpython"}
workspace=$(bazelisk info workspace)
if [[ -n "${ELIDE_TOOLCHAIN_VERSION:-}" ]]; then
  grep -Fx "ELIDE_TOOLCHAIN = \"$ELIDE_TOOLCHAIN_VERSION\"" "$workspace/tools/cc/extensions.bzl"
fi

platform="//tools/cc:linux_amd64_${sanitizer}"
target="@graal//graalpython:sanitizer_${sanitizer}"
# The test runs the native probes and, for ASan, the packaged JVM resource check.
bazelisk test --config=download "--platforms=$platform" \
  "--extra_execution_platforms=//tools:linux_x86_64,$platform" \
  "--//graal/vm:release_version=$version" "$target" "${target}_test"
file="graalvm-natives-${version}-linux-amd64-sanitizer-${sanitizer}.tar.xz"
cp "$workspace"/bazel-bin/external/*/graalpython/"$file"{,.sha256} "$out/"
(cd "$out" && sha256sum --check "$file.sha256")
