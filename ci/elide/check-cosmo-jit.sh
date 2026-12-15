#!/usr/bin/env bash
# Exercise Truffle compilation, deoptimization recompilation and host NFI calls in a Cosmo APE.
set -euo pipefail

home=$(cd "${1:?usage: check-cosmo-jit.sh <graalvm-home> [native-image options]}" && pwd)
shift
tools=${ELIDE_TOOLCHAIN_HOME:?Set ELIDE_TOOLCHAIN_HOME to the toolchain with the Cosmo add-on}/libexec/cosmocc/bin
export PATH="$tools:$PATH"

# Use the Truffle and SDK jars from the same mx build as native-image.
root=$(cd "$(dirname "$0")/../.." && pwd)
if [[ -n ${MX_ALT_OUTPUT_ROOT:-} ]]; then
    output=$(cd "$MX_ALT_OUTPUT_ROOT" && pwd)
    truffle=$output/truffle/dists
    sdk=$output/sdk/dists
else
    # mx stages flat links under mxbuild/dists. The JDK-specific tree nests each jar by its compliance level.
    truffle=$root/truffle/mxbuild/dists
    sdk=$root/sdk/mxbuild/dists
fi
jars=(
    "$truffle"/truffle-{runtime,api,compiler,nfi,nfi-libffi}.jar
    "$sdk"/{polyglot,collections,nativeimage,word,jniutils}.jar
)
processor=$truffle/truffle-dsl-processor.jar
for jar in "${jars[@]}" "$processor"; do
    [[ -s "$jar" ]] || { echo "Missing mx distribution: $jar" >&2; exit 1; }
done
classpath=$(IFS=:; echo "${jars[*]}")

work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
cd "$work"
cc -shared -fPIC -o libprobe.so -x c - <<'C'
int add(int a, int b) {
    return a + b;
}
int invoke(int (*callback)(int), int arg) {
    return callback(arg);
}
C
cat >CosmoJitProbe.java <<'JAVA'
package cosmo;

import org.graalvm.polyglot.Context;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;

public final class CosmoJitProbe {
    private static volatile boolean compiled;
    private static CallTarget target;
    private static TruffleLanguage.Env environment;

    @TruffleLanguage.Registration(id = "cosmojit", name = "CosmoJIT", version = "1")
    public static final class ProbeLanguage extends TruffleLanguage<Object> {
        @Override
        protected Object createContext(Env env) {
            environment = env;
            target = new ProbeRoot(this).getCallTarget();
            return new Object();
        }
    }

    static final class ProbeRoot extends RootNode {
        ProbeRoot(ProbeLanguage language) {
            super(language);
        }

        @CompilerDirectives.TruffleBoundary
        private static void collect() {
            System.gc();
        }

        @Override
        public Object execute(VirtualFrame frame) {
            int n = (int) frame.getArguments()[0];
            if (n < 0) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
            }
            if (n == 42) {
                collect();
            }
            compiled = CompilerDirectives.inCompiledCode();
            return n * 3 + 1;
        }
    }

    private static void checkCompiled() {
        for (int i = 0; i < 64; i++) {
            if ((int) target.call(i) != i * 3 + 1) {
                throw new AssertionError("wrong result for " + i);
            }
        }
        if (!compiled) {
            throw new AssertionError("Truffle did not execute compiled code");
        }
    }

    @ExportLibrary(InteropLibrary.class)
    static final class Callback implements TruffleObject {
        @ExportMessage
        boolean isExecutable() {
            return true;
        }

        @ExportMessage
        Object execute(Object[] args) {
            return (int) args[0] + 1;
        }
    }

    private static void checkNfi() throws Exception {
        InteropLibrary interop = InteropLibrary.getUncached();
        String bindings = "load './libprobe.so' { add (sint32, sint32):sint32; invoke ((sint32):sint32, sint32):sint32; }";
        Source source = Source.newBuilder("nfi", bindings, "probe").internal(true).build();
        Object library = environment.parseInternal(source).call();
        Object add = interop.readMember(library, "add");
        if (interop.asInt(interop.execute(add, 20, 22)) != 42) {
            throw new AssertionError("NFI call failed");
        }
        Object invoke = interop.readMember(library, "invoke");
        if (interop.asInt(interop.execute(invoke, new Callback(), 41)) != 42) {
            throw new AssertionError("NFI callback failed");
        }
    }

    public static void main(String[] args) throws Exception {
        try (Context context = Context.newBuilder("cosmojit").allowExperimentalOptions(true).allowNativeAccess(true)
                        .option("engine.CompileImmediately", "true")
                        .option("engine.BackgroundCompilation", "false")
                        .option("engine.MultiTier", "false")
                        .option("engine.CompilationFailureAction", "Throw")
                        .build()) {
            context.initialize("cosmojit");
            context.enter();
            try {
                checkCompiled();
                if ((int) target.call(-1) != -2 || compiled) {
                    throw new AssertionError("Truffle did not deoptimize");
                }
                checkCompiled();
                checkNfi();
            } finally {
                context.leave();
            }
        }
        System.out.println("Cosmo Truffle JIT and NFI probe passed");
    }
}
JAVA
mkdir classes
"$home/bin/javac" -cp "$classpath" -processorpath "$processor" -d classes CosmoJitProbe.java
"$home/bin/native-image" -Ob --static --libc=cosmo -march=compatibility "$@" --macro:truffle-svm \
    --initialize-at-build-time=cosmo -cp "classes:$classpath" -o jit.com cosmo.CosmoJitProbe
test "$(head -c 2 jit.com)" = MZ
# Standalone APEs must work when shipped without their ELF debug companion.
rm -f jit.com.dbg
TMPDIR="$work" timeout 90 "$tools/ape-x86_64.elf" ./jit.com
