#!/usr/bin/env bash
# Validate Linux fat archives, a ThinLTO Shenandoah profiling image and a static musl link.
# The release workflow tests ordinary native links separately.
#
# Usage: check-lto.sh <llvm-bin-dir> <llvm-major> <graalvm-home> <work-dir>
set -euo pipefail

llvm_bin=$1
major=$2
home=$3
work=$4

libs="libjvm.a libsvm_container.a liblibchelper.a libzstd.a"
mkdir -p "${work}"
work=$(cd "${work}" && pwd)

status=0
extra=()
jdk_libs=""
if [ -n "${CET_STATIC_LIBS_DIR:-}" ]; then
  extra+=(--jdk)
  jdk_libs="libjava.a"
fi
python3 "$(dirname "$0")/check-lto-archives.py" "${llvm_bin}" "${major}" "${home}" "${extra[@]}"

# Keep only the link resolution receipt. Full --save-temps writes intermediate
# bitcode beside each SDK archive and pollutes the subsequent EE package.
home=$(cd "${home}" && pwd)

# An image links with a ThinLTO link through lld that uses the libraries' bitcode. lld uses the
# machine code of fat LTO objects unless the link passes -ffat-lto-objects (--fat-lto-objects).
# The default link, which uses the machine code, is covered by the other smoke tests.
rm -rf "${work}/link" && mkdir -p "${work}/link" && cd "${work}/link"
cat > Hello.java <<'EOF'
public class Hello {
    static volatile byte[] keep;

    public static void main(String[] args) throws InterruptedException {
        if (args.length > 0) {
            // Let the concurrent controller observe a small live set without
            // depending on RSS, host memory or exact collection timings.
            for (int i = 0; i < 4096; i++) {
                keep = new byte[65536];
                if (i % 16 == 0) {
                    Thread.sleep(1);
                }
            }
        }
        System.gc();
        System.out.println("hello " + Runtime.getRuntime().availableProcessors());
    }
}
EOF
"${home}/bin/javac" Hello.java
"${home}/bin/native-image" -cp . -o hello-thinlto --gc=shenandoah --native-compiler-path="${llvm_bin}/clang" \
  -H:+UnlockExperimentalVMOptions -H:-DeleteLocalSymbols -H:-StripDebugInfo \
  -H:NativeLinkerOption=-Wl,--emit-relocs -H:NativeLinkerOption=-Wl,--build-id=sha1 \
  -H:NativeLinkerOption=-flto=thin -H:NativeLinkerOption=-ffat-lto-objects -H:NativeLinkerOption=-fuse-ld=lld \
  -H:NativeLinkerOption=-Wl,--save-temps=resolution -H:TempDirectory="${work}/link/tmp" -H:-UnlockExperimentalVMOptions Hello
./hello-thinlto
# At 4 GiB the old compact trigger waited for over 400 MiB of allocation.
if [ "$(uname -m)" = x86_64 ]; then
  ./hello-thinlto -Xmx4g -XX:ShenandoahGCHeuristics=compact -XX:+PrintGC -XX:+VerboseGC turnover > compact.log 2>&1
  grep -Eq 'larger than allocation threshold \((65536K|64M)\)' compact.log
fi
resolution=$(find "${work}/link" -name 'hello-thinlto.resolution.txt' | head -1)
for lib in ${libs} libshenandoahgc-cr.a ${jdk_libs}; do
  members=$(grep -o "/${lib//./\.}([^)]*)" "${resolution}" | sort -u | wc -l)
  echo "${lib}: ${members} members linked from bitcode by ThinLTO"
  if [ "${members}" -eq 0 ]; then
    status=1
  fi
done

# Probe the profiling ELF before stripping. Keep symbols local and ensure the
# collector entry resolves back to its source after ThinLTO.
"${llvm_bin}/llvm-readelf" -SW hello-thinlto > sections
for section in .rela.text .symtab .debug_line .eh_frame .note.gnu.build-id; do
  grep -Fq " ${section} " sections
done
"${llvm_bin}/llvm-nm" --print-size hello-thinlto > symbols
entry=$(awk '$4 == "svm_gc_create" && $2 !~ /^0+$/ {print "0x" $1}' symbols)
test -n "${entry}"
"${llvm_bin}/llvm-addr2line" -e hello-thinlto "${entry}" | tee source-line
grep -Eq 'svmToShenandoahGC.cpp:[1-9]' source-line

# Ask BOLT to build the actual control-flow graph. BOLT adds a suffix to
# local symbols. Its output binary must never replace the Native Image build.
"${llvm_bin}/llvm-bolt" hello-thinlto --lite=0 --funcs='svm_gc_create.*' \
  --print-only='svm_gc_create.*' --print-cfg -o /dev/null > bolt.log 2>&1 || { tail -50 bolt.log; exit 1; }
grep -q 'enabling relocation mode' bolt.log
grep -q 'Binary Function "svm_gc_create.*after building cfg' bolt.log

# A fully static musl image links with ThinLTO into the toolchain's musl libc.a and SVM's musl
# libraries. Both are fat objects with bitcode, so the LTO reaches libc itself. The toolchain's <arch>-linux-musl-gcc
# shim is clang with the musl sysroot, and its driver uses the archives' bitcode on -flto links.
musl_cc="${llvm_bin}/$(uname -m)-linux-musl-gcc"
if [ "$(uname -m)" != x86_64 ]; then
  # Native Image supports --libc=musl only on amd64.
  echo "musl: skipped on $(uname -m)"
elif [ ! -x "${musl_cc}" ]; then
  echo "MISSING ${musl_cc}"
  status=1
else
  rm -rf "${work}/link-musl" && mkdir -p "${work}/link-musl" && cd "${work}/link-musl"
  cp "${work}/link/Hello.class" .
  PATH="${llvm_bin}:${PATH}" "${home}/bin/native-image" -cp . -o hello-thinlto-musl --static --libc=musl --gc=shenandoah \
    -H:NativeLinkerOption=-flto=thin -H:NativeLinkerOption=-ffat-lto-objects -H:NativeLinkerOption=-Wl,--save-temps=resolution \
    -H:TempDirectory="${work}/link-musl/tmp" Hello
  ./hello-thinlto-musl
  resolution=$(find "${work}/link-musl" -name 'hello-thinlto-musl.resolution.txt' | head -1)
  if [ -z "${resolution}" ]; then
    echo "musl: no ThinLTO resolution file, so the link did not use LTO"
    status=1
  else
    # libc and SVM's musl libraries (see SVM_LTO_MUSL_CC in mx_substratevm.py) must all take part.
    for lib in libc.a libshenandoahgc-musl-cr.a ${libs}; do
      members=$(grep -o "/${lib//./\\.}([^)]*)" "${resolution}" | sort -u | wc -l)
      echo "musl ${lib}: ${members} members linked from bitcode by ThinLTO"
      if [ "${members}" -eq 0 ]; then
        status=1
      fi
    done
  fi
fi

# The home the release packages must hold no link temporaries.
leftovers=$(find "${home}/lib" \( -name '*.bc' -o -name '*.lto.*' \) | head -5)
if [ -n "${leftovers}" ]; then
  echo "Link temporaries in ${home}:"
  echo "${leftovers}"
  status=1
fi

if [ "${status}" -ne 0 ]; then
  echo "LTO check failed"
fi
exit "${status}"
