#!/usr/bin/env bash
# Exercise the Linux AMD64 serving configuration against a staged GraalVM distribution.
# Usage: check-shenandoah-adaptive.sh <graalvm-home> <work-dir>
set -euo pipefail

home=${1:?graalvm-home}
work=${2:?work-dir}
toolchain=${ELIDE_TOOLCHAIN_HOME:?Elide toolchain required}
archive="${toolchain}/sysroot/x86_64-unknown-linux-gnu/usr/lib/libmimalloc.a"
sources=$(cd "$(dirname "$0")/../../substratevm/src/native-image-tests/shenandoah" && pwd)
mkdir -p "${work}/classes" "${work}/payload"
work=$(cd "${work}" && pwd)
"${home}/bin/javac" -d "${work}/classes" "${sources}/RuntimeMetaspaceProbe.java"
"${home}/bin/javac" -d "${work}/payload" "${sources}/RuntimeLoadedPayload.java"

# Keep the payload off the image classpath. The runtime must JIT compile it.
"${home}/bin/native-image" -O1 --gc=shenandoah -H:+UnlockExperimentalVMOptions \
  -H:ShenandoahGCMode=adaptive-svm -H:+ShenandoahImageHeapSlotMap \
  -H:+RuntimeClassLoading -H:+GraalJITCompileAtRuntime -H:MaxMetaspaceSize=64m \
  -H:+VMContinuations -H:+VMContinuationsWithRuntimeCompilation -H:+LazyDeoptimization \
  "--native-compiler-path=${toolchain}/bin/clang" "-H:AdvancedMimalloc=${archive}" \
  -H:+StaticLibStdCpp -H:NativeLinkerOption=-static-libgcc \
  "-H:NativeLinkerOption=--ld-path=${toolchain}/bin/ld.lld" \
  -H:NativeLinkerOption=-flto=thin -H:NativeLinkerOption=-Wl,--fat-lto-objects \
  -H:-UnlockExperimentalVMOptions -cp "${work}/classes" RuntimeMetaspaceProbe -o "${work}/adaptive"

"${toolchain}/bin/llvm-nm" -D --defined-only "${work}/adaptive" > "${work}/exports"
grep -q ' T malloc$' "${work}/exports"
timeout 180 "${work}/adaptive" -XX:MinHeapSize=8m -XX:InitialHeapSize=96m -Xmx256m \
  -XX:ShenandoahActiveHeapTarget=96m -XX:+ShenandoahPreferLowRegions \
  -XX:+ShenandoahImageHeapPageFilter -XX:+ShenandoahInitialHeapTHP \
  -XX:-UsePerfData -XX:+ShenandoahVerify -XX:+PrintGC -XX:ParallelGCThreads=4 \
  -Djdk.virtualThreadScheduler.parallelism=1 -Djdk.virtualThreadScheduler.maxPoolSize=1 \
  -Djdk.graal.VectorizeAllocation=true -XX:+JITXBatch -XX:JITCompileOnly=RuntimeLoadedPayload.applyAsInt \
  -XX:+JITTraceCodeInstallations "${work}/payload/RuntimeLoadedPayload.class" pressure virtual-threads \
  2>&1 | tee "${work}/run.log"
grep -Fq 'Verified embedded image slots' "${work}/run.log"
grep -Fq '[Ristretto CodeMap] method=RuntimeLoadedPayload.applyAsInt(int)' "${work}/run.log"
grep -Fq 'Runtime-loaded virtual thread markers verified' "${work}/run.log"
