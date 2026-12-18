#!/usr/bin/env bash
# Exercise both restoration modes against the release jars in fresh JVM and native processes.
set -euo pipefail
home=$(cd "${1:?Native Image JDK}" && pwd)
repo=$(cd "${2:?Maven repository}" && pwd)
version=${3:?version}
source_file=${4:?PreinitializedSysFlags.java}
main=com.oracle.graal.python.test.advanced.PreinitializedSysFlags
scratch=$(mktemp -d)
trap 'rm -r "$scratch"' EXIT
cp="$scratch"
for ga in polyglot/polyglot sdk/collections sdk/word sdk/nativeimage \
          truffle/truffle-api truffle/truffle-runtime truffle/truffle-compiler \
          python/python-language python/python-resources regex/regex \
          tools/profiler-tool shadowed/icu4j shadowed/xz shadowed/json; do
    jar="$repo/org/graalvm/$ga/$version/${ga##*/}-$version.jar"
    test -s "$jar" || { echo "Missing $jar" >&2; exit 1; }
    cp="$cp:$jar"
done
"$home/bin/javac" -proc:none -cp "$cp" -d "$scratch" "$source_file"
cd "$scratch"
flags=(-Dpython.PreInitializeBuiltins=true -Dpolyglot.image-build-time.PreinitializeContexts=python -Dpolyglot.python.NoSiteFlag=true)
for mode in isolated site; do
    "$home/bin/java" --enable-native-access=ALL-UNNAMED "${flags[@]}" -cp "$cp" "$main" "$mode"
done
"$home/bin/native-image" -Ob --gc=serial "${flags[@]}" -cp "$cp" -o pyflags "$main"
./pyflags isolated
./pyflags site
