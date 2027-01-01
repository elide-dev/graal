#!/usr/bin/env bash
# Verify that the builder can still compile Crema and that Ristretto can install code
# for a module first seen at run time. Run against an Elide CE JDK on Linux AMD64.
set -euo pipefail
vm_options=()
image_options=(-H:+JNIRegistrationFallback)
if [[ ${1:-} == --isolated ]]; then
    shift
    vm_options=(-J-Dtruffle.UseFallbackRuntime=true -Dorg.graalvm.nativeimage.vmaccess.name=espresso)
    image_options=(-H:+RelativeCodePointers -H:-RistrettoInlineAOTMethods -H:-PreserveIncludesJNI
                   -H:+SharedArenaSupport -H:+ForeignAPISupport)
fi
if [[ $# != 1 || ! -x "$1/bin/native-image" ]]; then
    echo "usage: check-terminus-ristretto.sh [--isolated] <jdk-home>" >&2
    exit 2
fi
home=$(cd "$1" && pwd)
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
cd "$work"
mkdir classes payload
cat > Launch.java <<'JAVA'
public class Launch {
    public static void main(String[] args) throws ReflectiveOperationException {
        Module payload = ModuleLayer.boot().findModule("payload")
                        .orElseThrow(() -> new AssertionError("Runtime module missing from boot layer"));
        Class<?> target = Class.forName(args[0]);
        if (target.getModule() != payload) {
            throw new AssertionError("Payload loaded by unexpected module " + target.getModule());
        }
        target.getMethod("run").invoke(null);
    }
}
JAVA
"$home/bin/javac" -d classes Launch.java
"$home/bin/native-image" "${vm_options[@]}" -Ob -march=compatibility -H:+UnlockExperimentalVMOptions \
    -H:+RuntimeClassLoading -H:+GraalJITCompileAtRuntime -H:+StrictRuntimeJavaOptions \
    -H:+AllowJRTFileSystem "${image_options[@]}" -H:-UnlockExperimentalVMOptions \
    -cp classes -o launch Launch

# Compile the payload after the native executable so analysis cannot discover its classes.
echo 'module payload { exports probe; }' > module-info.java
cat > Payload.java <<'JAVA'
package probe;

public class Payload {
    private final int[] terms;

    private Payload(int x) {
        terms = new int[]{x, x, x};
    }

    private int sum() {
        int result = 0;
        for (int term : terms) {
            result += term;
        }
        return result;
    }

    public static int compute(int x) {
        return new Payload(x).sum() + 1;
    }

    public static void run() {
        long total = 0;
        for (int i = 0; i < 100000; i++) {
            total += compute(i);
        }
        if (total != 100000L * 99999 * 3 / 2 + 100000) {
            throw new AssertionError(total);
        }
    }
}
JAVA
"$home/bin/javac" -d payload module-info.java Payload.java
timeout 120 ./launch -Djava.home="$home" --module-path="$work/payload" --add-modules=payload \
    -XX:+JITXBatch -XX:+JITTraceCodeInstallations -XX:+JITPrintExceptions \
    probe.Payload 2>&1 | tee run.log
# The interpreter can still produce the correct sum after a compilation failure. Require
# ordinary entries for all hot methods and a separate OSR entry for the single long loop.
for method in 'compute(int)' '<init>(int)' 'sum()'; do
    grep -Fq "[Ristretto CodeMap] method=probe.Payload.$method entryBCI=-1 " run.log
done
grep -Eq '\[Ristretto CodeMap\] method=probe\.Payload\.run\(\) entryBCI=[0-9]+ ' run.log
