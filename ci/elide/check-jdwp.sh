#!/usr/bin/env bash
# Checks Native Image's JDWP debugger (the svmjdwp component): builds an image with -H:+JDWP and,
# from the svmjdwp-library macro, libsvmjdwp, as users do on first use; then attaches jdb, stops at
# a breakpoint and lets the image finish. Builds into <work-dir>, leaving the home alone.
#
# Check main first. Inlining it into the native entry point used to bypass the breakpoint.
# Also check that execution can continue from there to a breakpoint in a recursive method.
#
# Usage: check-jdwp.sh <graalvm-home> <work-dir>
set -euo pipefail

home=$1
work=$2
port=${JDWP_CHECK_PORT:-18765}

rm -rf "${work}" && mkdir -p "${work}"
work=$(cd "${work}" && pwd)
cd "${work}"
cat > Hello.java <<'EOF2'
public class Hello {
  public static void main(String[] a) {
    System.out.println("hello " + depth(a.length * 50));
  }

  static int depth(int n) {
    return n == 0 ? 0 : 1 + depth(n - 1);
  }
}
EOF2
"${home}/bin/javac" -g Hello.java
"${home}/bin/native-image" -H:+UnlockExperimentalVMOptions -H:+JDWP -cp . Hello hello-jdwp
# The image looks for libsvmjdwp next to its executable (or in a Java home's lib).
"${home}/bin/native-image" --macro:svmjdwp-library -o "${work}/libsvmjdwp"

# jdb prints each event before it selects the suspended thread. Wait for the
# following main[1] prompt (which has no newline) before sending commands.
python3 - "${home}/bin/jdb" "127.0.0.1:${port}" <<'PY'
from pathlib import Path
import re
import subprocess
import sys
import time

jdb_path, address = sys.argv[1:]
deadline = time.monotonic() + 120
children = []

def start(log, *args):
    with log.open("wb") as output:
        child = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT)
    children.append(child)
    return child

def expect(child, log, pattern):
    while child.poll() is None and time.monotonic() < deadline:
        if re.search(pattern, log.read_bytes(), re.DOTALL):
            return
        time.sleep(0.1)
    sys.exit(f"{log}: did not see {pattern!r} before exit or timeout")

run_log, jdb_log = Path("run.log"), Path("jdb.log")
try:
    app = start(run_log, "./hello-jdwp", f"-XX:JDWPOptions=transport=dt_socket,server=y,address={address},suspend=y", "x", "y")
    expect(app, run_log, b"Listening for transport")
    jdb = start(jdb_log, jdb_path, "-attach", address)
    expect(jdb, jdb_log, rb"VM Started:.*main\[1\]")
    jdb.stdin.write(b"stop in Hello.main\ncont\n")
    jdb.stdin.flush()
    expect(jdb, jdb_log, rb"Breakpoint hit: .*Hello\.main.*main\[1\]")
    jdb.stdin.write(b"where\nclear Hello.main\nstop in Hello.depth\ncont\n")
    jdb.stdin.flush()
    expect(jdb, jdb_log, rb"Breakpoint hit: .*Hello\.depth.*main\[1\]")
    jdb.stdin.write(b"where\nclear Hello.depth\ncont\n")
    jdb.stdin.flush()
    for child in (app, jdb):
        status = child.wait(timeout=deadline - time.monotonic())
        if status:
            sys.exit(f"{child.args[0]} exited with {status}")
finally:
    for child in reversed(children):
        if child.poll() is None:
            child.kill()
            child.wait(timeout=5)
    for log in (run_log, jdb_log):
        if log.exists():
            sys.stdout.buffer.write(log.read_bytes())
PY

grep -q 'hello 100' run.log || { echo "hello-jdwp printed the wrong output"; exit 1; }
grep -Fq 'Hello.main (Hello.java:3)' jdb.log || { echo "jdb did not stop in Hello.main" >&2; exit 1; }
grep -q 'Breakpoint hit: .*Hello.depth' jdb.log || { echo "jdb did not stop in Hello.depth"; exit 1; }
grep -q 'Hello.depth (Hello.java:7)' jdb.log || { echo "jdb printed no stack for Hello.depth"; exit 1; }
echo "JDWP check passed"
