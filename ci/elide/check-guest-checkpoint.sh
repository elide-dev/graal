#!/usr/bin/env bash
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to the Native Image JDK}"
: "${CLASSPATH:?Supply the checkpoint, replay, JS, Python and Truffle artifacts}"
src="$(cd "$(dirname "$0")" && pwd)/GuestCheckpointTest.java"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
cd "$scratch"
"$JAVA_HOME/bin/javac" -proc:none -cp "$CLASSPATH" -d . "$src"
"$JAVA_HOME/bin/native-image" -Ob --gc=serial \
    --add-exports=java.base/jdk.internal.vm=ALL-UNNAMED \
    --add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.auximage=ALL-UNNAMED \
    --add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.os=ALL-UNNAMED \
    -H:+UnlockExperimentalVMOptions -H:+LazyDeoptimization -H:+VMContinuationsWithRuntimeCompilation \
    -H:ReservedAuxiliaryImageBytes=128m -H:-UnlockExperimentalVMOptions \
    -cp ".:$CLASSPATH" -o checkpoint GuestCheckpointTest
for language in js python; do
    ./checkpoint "$language" new 0 "$language.a"
    ./checkpoint "$language" "$language.a" 1 "$language.b"
    ./checkpoint "$language" "$language.b" 2
    ./checkpoint "$language" "$language.a" 7 "$language.c"
    ./checkpoint "$language" "$language.c" -9
done
