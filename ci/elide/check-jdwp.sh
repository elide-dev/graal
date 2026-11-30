#!/usr/bin/env bash
# Checks Native Image's JDWP debugger (the svmjdwp component): builds an image with -H:+JDWP and,
# from the svmjdwp-library macro, libsvmjdwp, as users do on first use; then attaches jdb, stops at
# a breakpoint and lets the image finish. Builds into <work-dir>, leaving the home alone.
#
# The breakpoint is in a deeply recursive method, which no inliner can inline entirely. Setting a
# breakpoint sends only the method itself to the interpreter, not compiled callers that inlined it
# (upstream's GR-54095), and EE's priority inliner inlines Hello.main into its caller.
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

./hello-jdwp -XX:JDWPOptions=transport=dt_socket,server=y,address=127.0.0.1:${port},suspend=y x y > run.log 2>&1 &
pid=$!
for _ in $(seq 1 120); do
  grep -q 'Listening for transport' run.log && break
  kill -0 "${pid}" 2>/dev/null || break
  sleep 0.5
done
(printf 'stop in Hello.depth\ncont\n'; sleep 5; printf 'where\nclear Hello.depth\ncont\n'; sleep 5) \
  | perl -e 'alarm 120; exec @ARGV' "${home}/bin/jdb" -attach "127.0.0.1:${port}" > jdb.log 2>&1 || true
status=0
wait "${pid}" || status=$?
cat run.log jdb.log

[ "${status}" -eq 0 ] || { echo "hello-jdwp exited with ${status}"; exit 1; }
grep -q 'hello 100' run.log || { echo "hello-jdwp printed the wrong output"; exit 1; }
grep -q 'Breakpoint hit: .*Hello.depth' jdb.log || { echo "jdb did not stop in Hello.depth"; exit 1; }
grep -q 'Hello.depth (Hello.java:7)' jdb.log || { echo "jdb printed no stack for Hello.depth"; exit 1; }
echo "JDWP check passed"
