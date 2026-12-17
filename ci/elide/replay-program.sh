#!/usr/bin/env bash
# Launch a trusted single-file guest using the matching GraalVM, JS, Python, DAP and replay jars.
set -euo pipefail
if [[ ${1:-} == --help || ${1:-} == -h || $# -eq 0 ]]; then
    cat <<'USAGE'
Usage:
  replay-program.sh record FILE.js|FILE.py CAPTURE
  replay-program.sh replay FILE.js|FILE.py CAPTURE
  replay-program.sh debug  FILE.js|FILE.py CAPTURE [PORT]

Set JAVA_HOME and CLASSPATH to a matching JDK and the replay, DAP and guest jars.
Record forwards standard streams and saves guest failures too. Replay checks the result
without forwarding guest output. Debug starts a loopback DAP server on PORT (default 0)
and waits for attach and configurationDone. Guest failures exit 1 in all modes.

Use only trusted programs and local captures. Captures include standard input and output.
Use the same script path, launcher and jars for playback. JavaScript readline() reads UTF-8
lines and returns null at EOF. Python time.sleep() advances virtual time. Only single-threaded
programs using the supplied clocks, ordinary random generators and streams are supported.
No guest file or socket access, native extensions, system entropy replay or asyncio event loops.
USAGE
    exit 0
fi
: "${JAVA_HOME:?Set JAVA_HOME to the matching JDK}"
: "${CLASSPATH:?Supply the Truffle replay, DAP, GraalJS and GraalPy jars}"
src="$(cd "$(dirname "$0")" && pwd)"
exec "$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
    -Duser.timezone=UTC -Duser.language=en -Duser.country=US -cp "$CLASSPATH" "$src/ReplayProgram.java" "$@"
