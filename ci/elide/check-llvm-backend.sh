#!/usr/bin/env bash
# Checks the LLVM backend add-on against a distribution archive, as users get them: the
# distribution alone has no LLVM backend and no lib/llvm, and still builds images; unpacked over
# it, the add-on builds and runs an image with the LLVM backend, using the LLVM tools in
# <llvm-bin-dir> (elide-toolchain's) rather than a bundled LLVM.org toolchain, and with the
# bitcode backend, which also loads <llvm-bin-dir>/../lib/libLLVM-C.so.
#
# Usage: check-llvm-backend.sh <distribution.tar.gz> <llvm-backend-addon.tar.gz> <llvm-bin-dir> <work-dir>
set -euo pipefail

scripts=$(cd "$(dirname "$0")" && pwd)
dist=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
addon=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
llvm_bin=$(cd "$3" && pwd)
work=$4

rm -rf "${work}" && mkdir -p "${work}"
work=$(cd "${work}" && pwd)
tar -C "${work}" -xzf "${dist}"
home=$(find "${work}" -mindepth 1 -maxdepth 1 -type d | head -1)

status=0
for path in lib/llvm lib/svm/tools/llvm-backend lib/svm/tools/bitcode-backend 3rd_party_license_llvm-toolchain.txt; do
  if [ -e "${home}/${path}" ]; then
    echo "$(basename "${dist}") ships ${path}"
    status=1
  fi
done

cd "${work}"
printf 'public class Hello { public static void main(String[] a) { System.out.println("hello " + a.length); } }\n' > Hello.java
"${home}/bin/javac" Hello.java
"${home}/bin/native-image" -cp . Hello hello-plain
[ "$(./hello-plain)" = "hello 0" ] || { echo "hello-plain printed the wrong output"; status=1; }

tar -C "${home}" -xzf "${addon}"
"${home}/bin/native-image" -J-Dllvm.bin.dir="${llvm_bin}" --tool:llvm-backend -cp . Hello hello-llvm | tee hello-llvm.log
grep -q "tool option 'llvm-backend@" hello-llvm.log || { echo "the image did not use the LLVM backend"; status=1; }
[ "$(./hello-llvm a b)" = "hello 2" ] || { echo "hello-llvm printed the wrong output"; status=1; }

"${home}/bin/native-image" -J-Dllvm.bin.dir="${llvm_bin}" --tool:bitcode-backend -cp . Hello hello-bitcode | tee hello-bitcode.log
grep -q "tool option 'bitcode-backend@" hello-bitcode.log || { echo "the image did not use the bitcode backend"; status=1; }
[ "$(./hello-bitcode a b)" = "hello 2" ] || { echo "hello-bitcode printed the wrong output"; status=1; }

if [ -f "${home}/lib/svm/rote/platform.properties" ]; then
  [ -n "$(find "${home}/lib/svm/rote/llvm-v1" -type f -print -quit)" ] || { echo "missing LLVM SDK objects"; exit 1; }
  python3 "${scripts}/check-bitcode-shenandoah.py" --sdk "${home}" --llvm-bin "${llvm_bin}"
  python3 "${scripts}/check-bitcode-runtime.py" "${home}" --llvm-bin "${llvm_bin}" --reverse-options
fi

if [ "${status}" -ne 0 ]; then
  echo "LLVM backend check failed"
fi
exit "${status}"
