#!/usr/bin/env bash
set -euo pipefail

# Run with a Native Image JDK that supports auxiliary images and Serial GC.
: "${JAVA_HOME:?Set JAVA_HOME to a GraalVM JDK}"
src="$(cd "$(dirname "$0")" && pwd)/ContinuationCheckpoint.java"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
cd "$scratch"

exports=(--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED)
"$JAVA_HOME/bin/javac" "${exports[@]}" -cp "$JAVA_HOME/lib/svm/builder/svm.jar" -d . "$src"
"$JAVA_HOME/bin/native-image" "${exports[@]}" --gc=serial \
  --add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.auximage=ALL-UNNAMED \
  -H:+UnlockExperimentalVMOptions -H:ReservedAuxiliaryImageBytes=64m -H:-UnlockExperimentalVMOptions \
  --initialize-at-build-time=ContinuationCheckpoint -cp . -o checkpoint ContinuationCheckpoint

./checkpoint new a
./checkpoint a b
./checkpoint b c
./checkpoint c
