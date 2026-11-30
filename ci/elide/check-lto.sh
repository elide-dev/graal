#!/usr/bin/env bash
# Checks that SVM's static C libraries in a GraalVM home carry ThinLTO bitcode from the expected
# LLVM major, next to their machine code (fat LTO objects, see SVM_LTO_CC in mx_substratevm.py), and
# that an image links both normally and with ThinLTO.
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

# The glibc archives (clibraries/<os>-<arch>/glibc); the musl ones are built with musl-gcc and have
# no bitcode.
clibs=$(find "${home}/lib/svm/clibraries" -mindepth 2 -maxdepth 2 -type d -name glibc)
if [ "$(wc -l <<<"${clibs}")" -ne 1 ] || [ ! -d "${clibs}" ]; then
  echo "Expected one glibc directory in ${home}/lib/svm/clibraries, found: ${clibs}"
  exit 1
fi
echo "Checking ${clibs}"

status=0
for lib in ${libs}; do
  archive="${clibs}/${lib}"
  if [ ! -f "${archive}" ]; then
    echo "MISSING ${archive}"
    status=1
    continue
  fi
  x="${work}/${lib}.x"
  rm -rf "${x}" && mkdir -p "${x}"
  (cd "${x}" && "${llvm_bin}/llvm-ar" x "${archive}")
  total=0
  lto=0
  for o in "${x}"/*.o; do
    total=$((total + 1))
    sections=$("${llvm_bin}/llvm-readelf" -S "${o}")
    if ! grep -q '\.text' <<<"${sections}"; then
      echo "  $(basename "${o}"): no machine code"
      status=1
    fi
    if grep -q '\.llvm\.lto' <<<"${sections}"; then
      lto=$((lto + 1))
      producer=$("${llvm_bin}/llvm-readelf" -p .comment "${o}" | grep -o 'clang version [0-9]*' | head -1)
      if [ "${producer}" != "clang version ${major}" ]; then
        echo "  $(basename "${o}"): produced by '${producer}', expected clang version ${major}"
        status=1
      fi
    fi
  done
  echo "${lib}: ${lto}/${total} objects with ThinLTO bitcode"
  if [ "${total}" -eq 0 ] || [ "${lto}" -ne "${total}" ]; then
    status=1
  fi
done

# The links below run against a copy of the home. lld's --save-temps writes its temporaries next to
# each archive it reads (lib/svm/clibraries/<platform>/<libc>/<lib>.a(<member>).*.bc), and the release
# packages the EE distribution from this home after this check.
src_home=${home}
home="${work}/home"
rm -rf "${home}" && cp -a "${src_home}" "${home}"

# An image links with a ThinLTO link through lld that uses the libraries' bitcode. lld uses the
# machine code of fat LTO objects unless the link passes -ffat-lto-objects (--fat-lto-objects).
# The default link, which uses the machine code, is covered by the other smoke tests.
rm -rf "${work}/link" && mkdir -p "${work}/link" && cd "${work}/link"
printf 'public class Hello { public static void main(String[] a) { System.out.println("hello " + Runtime.getRuntime().availableProcessors()); } }\n' > Hello.java
"${home}/bin/javac" Hello.java
"${home}/bin/native-image" -cp . -o hello-thinlto --native-compiler-path="${llvm_bin}/clang" \
  -H:NativeLinkerOption=-flto=thin -H:NativeLinkerOption=-ffat-lto-objects -H:NativeLinkerOption=-fuse-ld=lld \
  -H:NativeLinkerOption=-Wl,--save-temps -H:TempDirectory="${work}/link/tmp" Hello
./hello-thinlto
resolution=$(find "${work}/link" -name 'hello-thinlto.resolution.txt' | head -1)
for lib in ${libs}; do
  members=$(grep -o "/${lib}([^)]*)" "${resolution}" | sort -u | wc -l)
  echo "${lib}: ${members} members linked from bitcode by ThinLTO"
  if [ "${members}" -eq 0 ]; then
    status=1
  fi
done

# A fully static musl image links with ThinLTO into the toolchain's musl libc.a and SVM's musl
# libraries. Both are fat objects with bitcode, so the LTO reaches libc itself. glibc's own archives
# are native only, which is why the glibc link above can only check SVM's libraries. The toolchain's <arch>-linux-musl-gcc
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
  PATH="${llvm_bin}:${PATH}" "${home}/bin/native-image" -cp . -o hello-thinlto-musl --static --libc=musl \
    -H:NativeLinkerOption=-flto=thin -H:NativeLinkerOption=-Wl,--save-temps \
    -H:TempDirectory="${work}/link-musl/tmp" Hello
  ./hello-thinlto-musl
  resolution=$(find "${work}/link-musl" -name 'hello-thinlto-musl.resolution.txt' | head -1)
  if [ -z "${resolution}" ]; then
    echo "musl: no ThinLTO resolution file, so the link did not use LTO"
    status=1
  else
    # libc and SVM's musl libraries (see SVM_LTO_MUSL_CC in mx_substratevm.py) must all take part.
    for lib in libc.a ${libs}; do
      members=$(grep -o "/${lib//./\\.}([^)]*)" "${resolution}" | sort -u | wc -l)
      echo "musl ${lib}: ${members} members linked from bitcode by ThinLTO"
      if [ "${members}" -eq 0 ]; then
        status=1
      fi
    done
  fi
fi

# The home the release packages must hold no link temporaries.
leftovers=$(find "${src_home}/lib/svm" \( -name '*.bc' -o -name '*.lto.*' \) | head -5)
if [ -n "${leftovers}" ]; then
  echo "Link temporaries in ${src_home}:"
  echo "${leftovers}"
  status=1
fi
rm -rf "${home}"

if [ "${status}" -ne 0 ]; then
  echo "LTO check failed"
fi
exit "${status}"
