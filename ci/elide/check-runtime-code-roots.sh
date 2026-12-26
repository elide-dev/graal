#!/usr/bin/env bash
# Linux EE Native Image with a matching GraalJS class path and a Clang ASan runtime.
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to the SDK under test}"
: "${GRAALJS_CP:?Set GRAALJS_CP to the absolute JS language and Truffle class path}"
cc=$(command -v "${CC:-clang}")
scratch=$(mktemp -d)
trap 'rm -r "$scratch"' EXIT
cd "$scratch"

cat >RuntimeCodeRoots.java <<'JAVA'
import org.graalvm.polyglot.Context;

public final class RuntimeCodeRoots {
    public static void main(String[] args) {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("engine.TraceCompilation", "true").option("engine.BackgroundCompilation", "false").build()) {
            var add = context.eval("js", "(function add(i) { return i + 1; })");
            for (int i = 0; i < 100_000; i++) {
                if (add.execute(i).asInt() != i + 1) {
                    throw new AssertionError(i);
                }
            }
        }
        System.gc();
    }
}
JAVA

"$JAVA_HOME/bin/javac" -proc:none -cp "$GRAALJS_CP" RuntimeCodeRoots.java
"$JAVA_HOME/bin/native-image" -Ob --gc=shenandoah --native-compiler-path="$cc" \
  -H:+UnlockExperimentalVMOptions -H:-DeleteLocalSymbols -H:NativeLinkerOption=-fsanitize=address \
  -H:NativeLinkerOption=-fuse-ld=lld -H:-UnlockExperimentalVMOptions \
  "$@" -cp ".:$GRAALJS_CP" RuntimeCodeRoots -o roots

# Do not enable explicit teardown. Standalone shutdown leaves the two table owners alive.
ASAN_OPTIONS=detect_leaks=1:handle_segv=0:allow_user_segv_handler=1 LSAN_OPTIONS=exitcode=23 \
  ./roots 2>&1 | tee trace.log
grep -E 'opt done.* add +[|]Tier 2[|]' trace.log
