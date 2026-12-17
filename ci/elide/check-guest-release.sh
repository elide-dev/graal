#!/usr/bin/env bash
# Exercise the exact Maven distributions before publication on the Linux Maven builder.
set -euo pipefail
src="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="$(cd "${1:?Native Image JDK}" && pwd)"
repo="$(cd "${2:?Maven repository}" && pwd)"
version=${3:?version}
cp=""
for ga in polyglot/polyglot sdk/collections sdk/word sdk/nativeimage \
          truffle/truffle-api truffle/truffle-runtime truffle/truffle-compiler \
          truffle/truffle-replay nativeimage/truffle-checkpoint tools/dap-tool \
          js/js-language python/python-language python/python-resources regex/regex \
          tools/profiler-tool shadowed/icu4j shadowed/xz shadowed/json; do
    artifact="$repo/org/graalvm/$ga/$version/${ga##*/}-$version"
    test -s "$artifact.jar" && test -s "$artifact.pom" || { echo "Missing $artifact" >&2; exit 1; }
    cp="${cp:+$cp:}$artifact.jar"
done
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
"$JAVA_HOME/bin/javac" -proc:none -cp "$cp" -d "$scratch" "$src/GuestReplay.java"
java=("$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED -Dpolyglot.engine.WarnInterpreterOnly=false -cp "$scratch:$cp")
for bci in true false; do
    "${java[@]}" -Dpolyglot.js.bci="$bci" GuestReplay
done
for language in js python; do
    "${java[@]}" GuestReplay save "$language" "$scratch/$language"
    "${java[@]}" GuestReplay resume "$language" "$scratch/$language" 7
    "${java[@]}" GuestReplay resume "$language" "$scratch/$language" -9
done
CLASSPATH="$cp" "$src/check-guest-checkpoint.sh"
