#!/usr/bin/env bash
# Smoke-tests the EE distribution: the enterprise features work with the fork's code.
#
#   ci/elide/smoke-ee.sh <ee-home> <platform> <work-dir> [<maven-repo> <version>]
#
# Builds and runs images with PGO (instrumented, then optimized), on Linux with G1 and with code
# compression, on Linux and macOS with Shenandoah, and checks that the distribution blocks the
# certificates of CVE-2026-91403 (see check-blocked-certs.sh). With a Maven repository (the
# release's), instead builds an image that embeds GraalJS with Truffle runtime compilation, which
# runs a function until Truffle compiles it: the Maven artifacts only exist once the release's Maven
# build has run.
set -euo pipefail

HOME_DIR=${1:?ee-home}
PLATFORM=${2:?platform}
WORK=${3:?work-dir}
MAVEN_REPO=${4:-}
VERSION=${5:-}
NI="${HOME_DIR}/bin/native-image"
SCRIPTS=$(cd "$(dirname "$0")" && pwd)

mkdir -p "${WORK}"
cd "${WORK}"

build_failed() { # <name>: prints the build output and the builder's error report
  cat "$1.log"
  for report in svm_err_*.md; do
    [ -f "${report}" ] && sed -n '1,/## Build Output/p' "${report}" | head -150
  done
  echo "$1: build failed" >&2
  exit 1
}
"${HOME_DIR}/bin/java" --version
"${NI}" --version
grep -q '^ELIDE_GRAALVM=' "${HOME_DIR}/release" || { echo "not an Elide EE build: no ELIDE_GRAALVM in release" >&2; exit 1; }

if [ -z "${MAVEN_REPO}" ]; then
cat > Smoke.java <<'EOF'
import java.util.ArrayList;
import java.util.List;

public class Smoke {
    static long fib(int n) {
        return n < 2 ? n : fib(n - 1) + fib(n - 2);
    }

    public static void main(String[] args) {
        List<long[]> keep = new ArrayList<>();
        long sum = 0;
        for (int i = 0; i < 100; i++) {
            keep.add(new long[10000]);
            if (keep.size() > 20) {
                keep.remove(0);
            }
            sum += fib(20);
        }
        if (sum != 676500) {
            throw new AssertionError(sum);
        }
        if (!new Throwable().getStackTrace()[0].getMethodName().equals("main")) {
            throw new AssertionError("Missing frame information");
        }
        System.out.println("ok " + System.getProperty("java.vendor.version"));
    }
}
EOF
"${HOME_DIR}/bin/javac" Smoke.java

build_and_run() { # <name> <native-image args...>
  local name=$1
  shift
  "${NI}" -cp . "$@" -o "${name}" Smoke > "${name}.log" 2>&1 || build_failed "${name}"
  "./${name}"
}

# A hosted option that only the fork has: the launcher must accept it (see rebuild_launcher in
# build-ee.py, elide-dev/graal#122).
build_and_run smoke-plain -J-Xlog:class+load=info:file=classload.log -H:-RistrettoInlineAOTMethods
# Check both the linked fork compiler and Oracle's enterprise compiler.
[[ ! -e "${HOME_DIR}/lib/jvmci/graal.jar" ]] || { echo "redundant compiler upgrade jar" >&2; exit 1; }
grep -q 'jdk.graal.compiler.core.GraalCompiler source: jrt:/jdk.graal.compiler' classload.log ||
  { grep 'jdk.graal.compiler.core.GraalCompiler ' classload.log; echo "the image builder did not load the linked compiler" >&2; exit 1; }
grep -q 'com.oracle.graal.compiler.enterprise' classload.log || { echo "the image builder does not use the enterprise compiler" >&2; exit 1; }
build_and_run smoke-instrumented --pgo-instrument
[ -s default.iprof ] || { echo "the instrumented image wrote no profile" >&2; exit 1; }
build_and_run smoke-pgo --pgo=default.iprof
grep -q 'PGO: user-provided' smoke-pgo.log || { echo "the optimized build did not use the profile" >&2; exit 1; }

case "${PLATFORM}" in
  linux-*)
    # No native decoder should be reachable from uncompressed frame metadata (#401).
    build_and_run smoke-raw -Ob -H:+UnlockExperimentalVMOptions -H:-DeleteLocalSymbols -H:-CompressHeapBlobs -H:-OutlineHeapBlobs -H:-UnlockExperimentalVMOptions
    nm smoke-raw > smoke-raw.symbols
    if grep -E ' [tT] (ZSTD_|HUF_|FSE_|ZDICT_)' smoke-raw.symbols; then
      echo "Uncompressed image retained the Zstandard decoder" >&2
      exit 1
    fi
    build_and_run smoke-g1 --gc=G1
    grep -q 'Garbage collector: G1 GC' smoke-g1.log || { echo "the image does not use G1" >&2; exit 1; }
    # EE partitions compressed methods before ordering the regular text section. Verify that
    # this path both exports and replays method ranks without disturbing compressed clusters.
    build_and_run smoke-compressed -H:+UnlockExperimentalVMOptions -H:+EnableCodeCompression \
      -H:BOLTLayoutOutput=compressed.layout -H:-UnlockExperimentalVMOptions
    cut -f1 compressed.layout | tac > reversed.order
    build_and_run smoke-reordered -H:+UnlockExperimentalVMOptions -H:+EnableCodeCompression \
      -H:BOLTLayoutInput=reversed.order -H:BOLTLayoutOutput=reordered.layout -H:-UnlockExperimentalVMOptions
    for image in smoke-compressed smoke-reordered; do
      readelf -SW "${image}" | awk '
        /[.]svm_zcode / {
          for (i = 1; i <= NF; i++) if ($i == ".svm_zcode" && $(i+4) ~ /[1-9a-fA-F]/) found = 1
        }
        END { if (!found) exit 1 }
      ' || { echo "${image} has no compressed code" >&2; exit 1; }
    done
    awk -F '\t' '
      NR == FNR { rank[$1] = NR; next }
      $1 in rank {
        if (rank[$1] <= last) exit 1
        last = rank[$1]
        matched++
      }
      END { if (matched < 2) exit 1 }
    ' reversed.order reordered.layout || { echo "EE compressed image ignored BOLT method order" >&2; exit 1; }
    ;;
esac
case "${PLATFORM}" in
  linux-* | macos-aarch64)
    # The fork's Shenandoah libraries (svmgc), added by build-ee.py.
    shenandoah_options=(--gc=shenandoah)
    if [ -n "${ROTE_PLATFORM_PRODUCER:-}" ]; then
      shenandoah_options+=(-J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true)
    fi
    build_and_run smoke-shenandoah "${shenandoah_options[@]}" -H:+UnlockExperimentalVMOptions -H:ShenandoahGCMode=generational -H:-UnlockExperimentalVMOptions
    grep -q 'Garbage collector: Shenandoah GC' smoke-shenandoah.log || { echo "the image does not use Shenandoah" >&2; exit 1; }
    if [ -n "${ROTE_PLATFORM_PRODUCER:-}" ]; then
      # Changing the collector can rule out precompiled methods while leaving analysis graphs valid.
      grep -E '^Platform graph cache .* skipped=[1-9][0-9]* .*stage=optimized' smoke-shenandoah.log
    fi
    # Regression #178: compressed-reference layout must exist before metaspace validation.
    build_and_run smoke-shenandoah-rcl --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:+RuntimeClassLoading
    "${SCRIPTS}/check-shenandoah-metaspace.sh" "${HOME_DIR}" metaspace
    # Regression #313: profiling image-heap accesses reads every image-heap object's reason, which
    # the EE builder casts to its own type, so Shenandoah's heap metadata reason must be wrapped.
    build_and_run smoke-shenandoah-object-profile --gc=shenandoah --pgo-instrument -H:+ProfileObjectAccesses
    ;;
esac
"${SCRIPTS}/check-blocked-certs.sh" "${HOME_DIR}" blocked-certs
else
  cp=""
  for ga in org/graalvm/polyglot/polyglot org/graalvm/sdk/collections org/graalvm/sdk/word org/graalvm/sdk/nativeimage \
            org/graalvm/sdk/jniutils org/graalvm/truffle/truffle-api org/graalvm/shadowed/xz org/graalvm/shadowed/icu4j \
            org/graalvm/regex/regex org/graalvm/js/js-language org/graalvm/truffle/truffle-runtime \
            org/graalvm/truffle/truffle-compiler; do
    jar="${MAVEN_REPO}/${ga}/${VERSION}/$(basename "${ga}")-${VERSION}.jar"
    [ -f "${jar}" ] || { echo "missing ${jar}" >&2; exit 1; }
    cp="${cp}:${jar}"
  done
  if [ "${PLATFORM}" = linux-amd64 ] && [ -n "${ELIDE_TOOLCHAIN_HOME:-}" ]; then
    JAVA_HOME="${HOME_DIR}" GRAALJS_CP="${cp#:}" CC="${ELIDE_TOOLCHAIN_HOME}/bin/clang" \
      "${SCRIPTS}/check-runtime-code-roots.sh"
  fi
  await_test="${SCRIPTS}/../../../graaljs/ci/elide/ConsecutiveAwait.java"
  "${HOME_DIR}/bin/javac" -proc:none -cp "${cp#:}" -d . "${await_test}"
  "${HOME_DIR}/bin/java" -cp ".${cp}" ConsecutiveAwait
  cat > JsSmoke.java <<'EOF'
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;

public class JsSmoke {
    public static void main(String[] args) {
        if (args.length == 2) {
            ConsecutiveAwait.main(new String[0]);
            System.out.println("ok consecutive await");
        }
        var builder = Context.newBuilder("js").option("engine.CompileImmediately", "true")
                        .option("engine.BackgroundCompilation", "false").allowExperimentalOptions(true);
        if (args.length != 0) {
            builder.option("js.bci", args[0]);
        }
        try (Context context = builder.build()) {
            context.eval("js", "let fromScript = 41;");
            context.eval(org.graalvm.polyglot.Source.newBuilder("js", "export const n = ++fromScript; globalThis.n = n;", "smoke.mjs")
                            .mimeType("application/javascript+module").buildLiteral());
            check(42, context.eval("js", "n").asInt());
            // Decode shared and locale-specific ICU tables in the image, independent of host defaults.
            check("enero", context.eval("js", "new Intl.DateTimeFormat('es', {month:'long', timeZone:'UTC'}).format(9e8)").asString());
            check("09", context.eval("js", "new Intl.DateTimeFormat('ja', {hour:'2-digit', hourCycle:'h23', timeZone:'Asia/Tokyo'}).formatToParts(0).find(p=>p.type==='hour').value").asString());
            check("1.234,50", context.eval("js", "new Intl.NumberFormat('de-DE', {minimumFractionDigits:2}).format(1234.5)").asString());
            check("EUR", context.eval("js", "new Intl.NumberFormat('fr', {style:'currency', currency:'EUR', currencyDisplay:'code'}).formatToParts(1).find(p=>p.type==='currency').value").asString());
            Value fib = context.eval("js", "(function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); })");
            for (int i = 0; i < 3; i++) {
                check(75025, fib.execute(25).asInt());
            }
            // Doubles invalidate the int-specialized code: deoptimization, then recompilation.
            check(12238.0, fib.execute(20.5).asDouble());
            check(75025, fib.execute(25).asInt());
            System.gc();
            check(75025, fib.execute(25).asInt());
            System.out.println("ok js");
        }
    }

    private static void check(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError(expected + " != " + actual);
        }
    }
}
EOF
  "${HOME_DIR}/bin/javac" -cp ".${cp}" JsSmoke.java
  js_build_and_run() { # <name> <native-image args...>
    local name=$1
    shift
    "${NI}" -cp ".${cp}" "$@" -o "${name}" JsSmoke > "${name}.log" 2>&1 || build_failed "${name}"
    "./${name}"
  }
  if [ -n "${ROTE_PLATFORM_PRODUCER:-}" ]; then
    # Test automatic selection against the language JARs after the SDK has moved.
    js_build_and_run js-rote -Ob --gc=serial -J-Dsvm.graphCache=true -J-Dsvm.graphCache.trace=true
    grep -E '^Platform graph cache .* skipped=[1-9][0-9]* .*stage=optimized' js-rote.log
    grep -E '^Rote machine code .* reused=[1-9][0-9]* ' js-rote.log
    ./js-rote false
    ./js-rote true await
  fi
  case "${PLATFORM}" in
    linux-*)
      js_build_and_run js-g1 --gc=G1
      ./js-g1 true await
      js_build_and_run js-shenandoah -J-Dtruffle.js.ImageInterpreter=ast --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:-SupportCompileInIsolates -H:ShenandoahGCMode=generational
      # Truffle-compiled code must call compressed image methods through the GOT (#38).
      js_build_and_run js-compressed -J-Dtruffle.js.ImageInterpreter=bytecode --gc=G1 -H:+UnlockExperimentalVMOptions -H:+EnableCodeCompression
      if ./js-shenandoah true > ast-negative.log 2>&1 || ./js-compressed false > bytecode-negative.log 2>&1; then
        echo "Fixed JavaScript image accepted an incompatible interpreter" >&2
        exit 1
      fi
      grep -F 'incompatible with this ast-only JavaScript image' ast-negative.log
      grep -F 'incompatible with this bytecode-only JavaScript image' bytecode-negative.log
      ;;
    *) js_build_and_run js-plain ;;
  esac
fi
echo "EE smoke tests passed"
