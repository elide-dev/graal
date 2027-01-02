#!/usr/bin/env bash
# Linux smoke test for GraalVM 25.7.0-elide.20. Use the mx build JDK as JAVA_HOME
# and set SDK to the matching unpacked GraalVM. The original SDK stays untouched.
set -euo pipefail
mode=${1:-interpreter}
case "$mode" in
    interpreter) deps=(TRUFFLE_SL) ;;
    jit|flat|static) deps=(TRUFFLE_SL TRUFFLE_RUNTIME) ;;
    *) echo "Usage: $0 [interpreter|jit|flat|static]" >&2; exit 2 ;;
esac
src=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$src/../../../.." && pwd)
: "${SDK:?Set SDK to the .20 GraalVM home}"
tmp=$(mktemp -d /tmp/sl-layer.XXXXXXXX)
trap 'rm -r "$tmp"' EXIT
export MX_ALT_OUTPUT_ROOT=${MX_ALT_OUTPUT_ROOT:-"$tmp/build"}
(
    cd "$root/truffle"
    mx build --build-logs=silent --dependencies="$(IFS=,; echo "${deps[*]}")"
    mx classpath "${deps[@]}" > "$tmp/cp"
    cd "$root/substratevm"
    mx build --build-logs=silent --dependencies=TRUFFLE_RUNTIME_SVM
)

# Overlay just the changed builder classes so no SDK rebuild is needed.
cp -a "$SDK" "$tmp/sdk"
cd "$tmp"
export JAVA_HOME="$tmp/sdk"
export PATH="$JAVA_HOME/bin:$PATH"
classes="$MX_ALT_OUTPUT_ROOT/substratevm"
overlay() {
    local module=$1 archive=$2
    shift 2
    local bin="$classes/$module/bin" class
    local files=()
    for class in "$@"; do
        files+=(-C "$bin" "$class.class")
        for nested in "$bin/$class"\$*.class; do
            if [[ -f $nested ]]; then
                files+=(-C "$bin" "${nested#"$bin/"}")
            fi
        done
    done
    jar uf "$JAVA_HOME/lib/$archive" "${files[@]}"
}
overlay com.oracle.graal.pointsto svm/builder/pointsto.jar \
    com/oracle/graal/pointsto/meta/AnalysisField \
    com/oracle/graal/pointsto/meta/AnalysisMethod
overlay com.oracle.svm.core.graal.amd64 svm/builder/svm.jar \
    com/oracle/svm/core/graal/amd64/AMD64MemoryMaskingAndFencingFeature \
    com/oracle/svm/core/graal/amd64/AMD64NativePatchConsumerFactory \
    com/oracle/svm/core/graal/amd64/AMD64ReservedRegisters \
    com/oracle/svm/core/graal/amd64/SubstrateAMD64Backend
overlay com.oracle.svm.core svm/builder/svm.jar \
    com/oracle/svm/core/c/CGlobalDataNonConstantRegistry \
    com/oracle/svm/core/c/GlobalLongSupplier \
    com/oracle/svm/core/code/CodeInfoEncoder \
    com/oracle/svm/core/code/InstalledCodeObserverSupport \
    com/oracle/svm/core/deopt/DeoptimizedBaselineCompiledFrame \
    com/oracle/svm/core/graal/meta/SubstrateReplacements \
    com/oracle/svm/core/graal/snippets/SubstrateAllocationSnippets \
    com/oracle/svm/core/imagelayer/LayeredImageOptions \
    com/oracle/svm/core/imagelayer/LayeredImageOptions_OptionDescriptors \
    com/oracle/svm/core/imagelayer/ImageLayerBuildingSupport \
    com/oracle/svm/core/meta/ObjectConstantEquality \
    com/oracle/svm/core/meta/SubstrateObjectConstantEqualityFeature \
    com/oracle/svm/core/os/CommittedMemoryProvider
overlay com.oracle.svm.graal svm/builder/svm.jar \
    com/oracle/svm/graal/RuntimeCompilationSupport \
    com/oracle/svm/graal/SubstrateGraalRuntime \
    com/oracle/svm/graal/hosted/DeoptimizationFeature \
    com/oracle/svm/graal/hosted/GraalCompilerFeature \
    com/oracle/svm/graal/hosted/runtimecompilation/CallTreeInfo \
    com/oracle/svm/graal/hosted/runtimecompilation/GraalGraphObjectReplacer \
    com/oracle/svm/graal/hosted/runtimecompilation/HostedIdentityDomain \
    com/oracle/svm/graal/hosted/runtimecompilation/RuntimeCompilationFeature \
    com/oracle/svm/graal/hosted/runtimecompilation/SubstrateGraalCompilerSetup \
    com/oracle/svm/graal/meta/SubstrateField \
    com/oracle/svm/graal/meta/SubstrateMetaAccess \
    com/oracle/svm/graal/meta/SubstrateMethod
overlay com.oracle.svm.guest.staging svm/builder/svm-guest-staging.jar \
    com/oracle/svm/guest/staging/c/CGlobalDataFactory \
    com/oracle/svm/guest/staging/c/CGlobalDataImpl \
    com/oracle/svm/guest/staging/util/ImageHeapMap \
    com/oracle/svm/guest/staging/core/graal/meta/DynamicHubOffsets
cp "$JAVA_HOME/lib/svm/builder/svm-guest-staging.jar" "$JAVA_HOME/lib/svm/svm-guest-staging.jar"
overlay com.oracle.svm.hosted svm/builder/svm.jar \
    com/oracle/svm/hosted/BytecodeHandlerFeature \
    com/oracle/svm/hosted/image/NativeImageDebugInfoStripFeature \
    com/oracle/svm/hosted/imagelayer/WriteLayerArchiveSupport \
    com/oracle/svm/hosted/NativeImageGeneratorRunner \
    com/oracle/svm/hosted/image/NativeImageViaCC \
    com/oracle/svm/hosted/ClassLoaderFeature \
    com/oracle/svm/hosted/jdk/HostedClassLoaderPackageManagement \
    com/oracle/svm/hosted/SVMHost \
    com/oracle/svm/hosted/c/CGlobalDataFeature \
    com/oracle/svm/hosted/imagelayer/HostedImageLayerBuildingSupport \
    com/oracle/svm/hosted/imagelayer/InitialLayerFeature \
    com/oracle/svm/hosted/imagelayer/LayeredDispatchTableFeature \
    com/oracle/svm/hosted/imagelayer/LoadLayerArchiveSupport \
    com/oracle/svm/hosted/jdk/JNIRegistrationSupport \
    com/oracle/svm/hosted/jni/JNILibraryLinkagePlan \
    com/oracle/svm/hosted/option/RuntimeOptionFeature \
    com/oracle/svm/hosted/thread/VMThreadFeature
overlay com.oracle.svm.truffle truffle/builder/truffle-runtime-svm.jar \
    com/oracle/svm/truffle/NodeClassSupport \
    com/oracle/svm/truffle/TruffleBaseFeature \
    com/oracle/svm/truffle/TruffleFeature \
    com/oracle/svm/truffle/TruffleRuntimeCompiledMethodSupport \
    com/oracle/svm/truffle/api/SubstrateKnownTruffleTypes \
    com/oracle/svm/truffle/api/SubstrateTruffleRuntime \
    com/oracle/svm/truffle/api/TypedEntrySupport

cp_sl=$(cat cp)
javac -d dep "$src/Arithmetic.java"
jar cf dep.jar -C dep .
javac -cp dep.jar -d plain "$src/Plain.java"
javac -cp "dep.jar:$cp_sl" -d guest "$src/LayerSL.java"
ni=(native-image -Ob --gc=serial -J-Xmx14g --parallelism=14 -H:+UnlockExperimentalVMOptions)
base_features=()
check_jit() {
    local input
    for input in 19 -4; do
        ./sl -Dpolyglot.engine.TraceCompilation=true -Dpolyglot.engine.BackgroundCompilation=false \
            -Dpolyglot.engine.CompilationFailureAction=ExitVM "$input" 2>&1 | tee trace.log
        grep -Eq 'opt done .*root twice .*Tier 2' trace.log
        grep -Eq " $(( (input + 2) * 2 ))$" trace.log
    done
}
if [[ $mode != interpreter ]]; then
    # Use the checkout's Truffle compiler. The SDK's Enterprise feature rejects layers.
    sed -i 's/:.*truffle-enterprise-svm.jar$//;s/ --add-modules=com.oracle.truffle.enterprise.svm.*$//' \
        "$JAVA_HOME/lib/svm/macros/truffle-svm/native-image.properties"
    ni+=(-H:-SupportCompileInIsolates -H:-BytecodeInterpreterTailCallThreading)
    if [[ $mode == flat ]]; then
        "${ni[@]}" -o sl -cp "dep.jar:guest:$cp_sl" LayerSL
        check_jit
        exit 0
    fi
    base_features=("--features=com.oracle.svm.core.graal.RuntimeCompilationCanaryFeature,com.oracle.svm.graal.hosted.DeoptimizationFeature,com.oracle.svm.graal.hosted.GraalCompilerFeature")
fi
outputs=(libdep.nil libdep.so)
create=()
if [[ $mode == static ]]; then
    outputs+=(libdep.a)
    create+=(--static-lib)
fi
"${ni[@]}" "${base_features[@]}" "${create[@]}" -o libdep -H:LayerCreate=libdep.nil,module=java.base,package=example -cp dep.jar
sha256sum "${outputs[@]}" > base.sha256
if [[ $mode == static ]]; then
    unzip -p libdep.nil libdep.a | cmp - libdep.a
    unzip -p libdep.nil libdep.so | cmp - libdep.so
else
    test ! -e libdep.a
fi

# This SDK's shared library references SHA256 from the system libcrypto.
use=(-H:LayerUse="$tmp/libdep.nil" '-H:NativeLinkerOption=-Wl,--no-as-needed' -H:NativeLinkerOption=-lcrypto)
"${ni[@]}" "${base_features[@]}" -o control "${use[@]}" -cp dep.jar:plain Plain
export LD_LIBRARY_PATH="$tmp${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
test "$(./control 41)" = 42
echo "Plain Java control passed"
"${ni[@]}" -o sl "${use[@]}" -cp "dep.jar:guest:$cp_sl" LayerSL
sha256sum -c base.sha256
for app in control sl; do
    readelf -d "$app" | grep -F 'libdep.so'
done
if [[ $mode == static ]]; then
    # The prebuilt SDK's native driver has a frozen option list. Use its Java driver
    # to read LayerStaticLink from the updated builder's option descriptors.
    driver=(java -XX:+UnlockExperimentalVMOptions -XX:-UseJVMCICompiler
        --add-exports=java.base/jdk.internal.module=org.graalvm.nativeimage.shared
        --add-exports=jdk.jfr/jdk.jfr.internal=org.graalvm.nativeimage.driver
        --add-exports=java.base/jdk.internal.jimage=org.graalvm.nativeimage.driver
        --module-path "$JAVA_HOME/lib/graalvm/svm-driver.jar:$JAVA_HOME/lib/svm/builder:$JAVA_HOME/lib/svm"
        -m org.graalvm.nativeimage.driver/com.oracle.svm.driver.NativeImage)
    check_jit
    mkdir standalone
    "${driver[@]}" "${ni[@]:1}" -o standalone/sl "${use[@]}" -H:+LayerStaticLink -cp "dep.jar:guest:$cp_sl" LayerSL
    sha256sum -c base.sha256
    (
        cd standalone
        unset LD_LIBRARY_PATH
        readelf -d sl > dynamic.txt
        if grep -F libdep.so dynamic.txt; then
            echo "Unexpected dynamic dependency on libdep.so" >&2
            exit 1
        fi
        check_jit
    )
elif [[ $mode == jit ]]; then
    check_jit
else
    ./sl 19
    ./sl -4
fi
