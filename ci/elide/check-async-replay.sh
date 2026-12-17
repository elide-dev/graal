#!/usr/bin/env bash
# Supply a matching GraalVM JAVA_HOME and a classpath containing the guest, DAP and replay jars.
# CLASSPATH="$cp" ci/elide/check-async-replay.sh [js|python ...]
# REPLAY_JS_BCI=true selects GraalJS bytecode execution. The default uses the AST interpreter.
# Add REPLAY_CYCLES=6 REPLAY_WARMUP=3 REPLAY_SAMPLES=12 REPLAY_TURNS=10000 for 19 seeks
# and the long-loop comparison. Each mode uses a new JVM and each run a new guest context.
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to the GraalVM JDK}"
: "${CLASSPATH:?Supply the Truffle replay, DAP, GraalJS and GraalPy artifacts}"
src="$(cd "$(dirname "$0")" && pwd)"
scratch="$(mktemp -d)"
trap 'rm -r -- "$scratch"' EXIT
"$JAVA_HOME/bin/javac" -proc:none -cp "$CLASSPATH" -d "$scratch" "$src/AsyncReplay.java"
python3 "$src/check-async-replay.py" "$scratch" "$@"
