#!/usr/bin/env bash
# Exercise the exact Maven distributions before publication on the Linux Maven builder.
set -euo pipefail
src="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="$(cd "${1:?Native Image JDK}" && pwd)"
export JAVA_HOME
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
"$JAVA_HOME/bin/javac" -proc:none -cp "$cp" -d "$scratch" "$src/GuestReplay.java" "$src/ReplaySeek.java"
java=("$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED -Dpolyglot.engine.WarnInterpreterOnly=false -cp "$scratch:$cp")
for bci in true false; do
    "${java[@]}" -Dpolyglot.js.bci="$bci" GuestReplay
done
for language in js python; do
    "${java[@]}" GuestReplay save "$language" "$scratch/$language"
    "${java[@]}" GuestReplay resume "$language" "$scratch/$language" 7
    "${java[@]}" GuestReplay resume "$language" "$scratch/$language" -9
done
"${java[@]}" ReplaySeek
CLASSPATH="$cp" "$src/check-async-replay.sh"
printf '%s\n' 'print(readline(), Date.now(), Math.random())' > "$scratch/test.js"
printf '%s\n' 'import time, random' 'print(input(), time.time_ns(), random.random())' > "$scratch/test.py"
for language in js py; do
    program="$scratch/test.$language"
    printf 'message\n' | CLASSPATH="$cp" "$src/replay-program.sh" record "$program" "$program.rpl" > "$program.live"
    CLASSPATH="$cp" "$src/replay-program.sh" replay "$program" "$program.rpl" </dev/null > "$program.replay"
    grep -q message "$program.live"
    test ! -s "$program.replay" || { echo "Unexpected $language replay output" >&2; exit 1; }
done
CLASSPATH="$cp" "$src/check-guest-checkpoint.sh"
