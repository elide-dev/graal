#!/usr/bin/env bash
#
# Builds the JDK static libraries of a LabsJDK (lib/static/linux-amd64/glibc) marked for CET shadow
# stacks, so that Native Image's -H:CFI=HW (elide-dev/graal#337) works with the distribution: the
# linker marks an image for shadow stacks only if every object it links is marked, and LabsJDK's
# static libraries are built without -fcf-protection.
#
#   ci/elide/build-cet-static-libs.sh <labsjdk-home> <work-dir> <out-dir>
#
# Writes <out-dir>/*.a: the same libraries as <labsjdk-home>/lib/static/linux-amd64/glibc, rebuilt,
# ready to replace them. linux-amd64 (glibc) only. Needs git, curl, make, autoconf, zip, binutils,
# python3, and for the devkit gcc-multilib and g++-multilib (it builds a multilib GCC), wget,
# rpm2cpio, cpio, bison, flex, texinfo, m4 and cmake.
# Set SVM_LTO_CC to the Elide clang executable to include ThinLTO bitcode and source line
# tables. Its directory must also contain llvm-nm and llvm-objcopy.
#
# 1. Source: the LabsJDK's own source, the graalvm/labs-openjdk tag that its release file names
#    (JAVA_RUNTIME_VERSION ...-jvmci-25.7-b28 -> tag jvmci-25.7-b28); its commit must match the
#    release file's SOURCE revision.
# 2. Toolchain: the devkit that tag's make/conf/jib-profiles.js names for linux-x64 (the one Oracle
#    builds LabsJDK with, e.g. gcc14.2.0-OL6.4+1.0: GCC 14.2.0, binutils 2.43, an Oracle Linux 6.4
#    sysroot), built with the tag's make/devkit. The old sysroot keeps the libraries' glibc symbol
#    references (e.g. __xstat64) those of the shipped ones; a newer glibc's headers would change them.
# 3. Build: `make static-libs-graal-image` with -fcf-protection=return added to the C, C++ and assembler
#    flags. "return" enables shadow stacks only (the SHSTK property). It changes no code: GCC emits
#    the same instructions and adds the property note. "full" would add IBT (endbr64 at every
#    function entry), which an -H:CFI=HW image does not use: its own code has no endbr64.
# 4. Hand-written assembly gets no property from the flag: libjsvml.a (Intel SVML, the Vector API's
#    math; libjvm.a's assembly does not matter, libjvm.a is not shipped). Each such object is audited
#    here (audit_shadow_stack_safe: only direct calls and jumps, returns with plain ret, the stack
#    pointer changed only by push/pop and frame setup and teardown, no shadow stack or far control
#    transfers) and then marked with cet-static-libs.py mark. A new or changed object that does not
#    pass fails the build.
# 5. When SVM_LTO_CC is set, also compile the static JDK translation units as ThinLTO bitcode
#    using that clang and the same sysroot. Keep the CET-marked GCC code for ordinary links.
# 6. Checks: cet-static-libs.py compare: the same libraries (but libjvm.a), members and global
#    symbols as the LabsJDK's (its JNI symbol manifests and every image link depend on these), and
#    cet-static-libs.py check: every member is marked.
#
# The devkit (about 30 minutes) is kept in <work-dir>/devkit/<revision> and reused; the JDK build
# (a few minutes) is not. Tools.gmk builds each tool with -j<cores> itself and must not run in parallel.
set -euo pipefail

JDK=${1:?usage: build-cet-static-libs.sh <labsjdk-home> <work-dir> <out-dir>}
WORK=${2:?usage: build-cet-static-libs.sh <labsjdk-home> <work-dir> <out-dir>}
OUT=${3:?usage: build-cet-static-libs.sh <labsjdk-home> <work-dir> <out-dir>}
CF_PROTECTION=-fcf-protection=return
SCRIPTS=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
PYTHON=${MX_PYTHON:-python3}
TOOL=("${PYTHON}" -I "${SCRIPTS}/cet-static-libs.py")
JOBS=${CET_BUILD_JOBS:-$(nproc)}
# Hand-written assembly, audited by audit_shadow_stack_safe before it is marked: <archive>:<member>,
# '*' for every member.
AUDITED_ASSEMBLY=(libjsvml.a:'*')
# GraalVM homes do not ship LabsJDK's libjvm.a (Native Image links its own, lib/svm/clibraries), so
# it is neither kept nor compared.
NOT_SHIPPED=(libjvm.a)

fail() { echo "::error::$*" >&2; exit 1; }
retry() {
  local attempt
  for attempt in 1 2 3 4 5; do
    if "$@"; then return 0; fi
    [ "${attempt}" -lt 5 ] || return 1
    echo "failed (attempt ${attempt}): $*; retrying in $((attempt * 30))s" >&2
    sleep $((attempt * 30))
  done
}
release_value() { sed -n "s/^$1=\"\(.*\)\"\$/\1/p" "${JDK}/release"; }

[ "$(uname -s)-$(uname -m)" = Linux-x86_64 ] || fail "build-cet-static-libs.sh builds linux-amd64 only"
STATIC=${JDK}/lib/static/linux-amd64/glibc
[ -d "${STATIC}" ] || fail "${JDK} has no ${STATIC#"${JDK}"/}"
mkdir -p "${WORK}"
WORK=$(cd "${WORK}" && pwd)

# 1. Source
runtime_version=$(release_value JAVA_RUNTIME_VERSION)
case "${runtime_version}" in
  *-jvmci-*) tag=jvmci-${runtime_version##*-jvmci-} ;;
  *) fail "${JDK}/release: JAVA_RUNTIME_VERSION '${runtime_version}' names no JVMCI tag" ;;
esac
source_rev=$(release_value SOURCE | sed -n 's/^\.:git:\([0-9a-f]*\).*/\1/p')
[ -n "${source_rev}" ] || fail "${JDK}/release: SOURCE names no git revision"
src=${WORK}/src/labs-openjdk-${tag}
if [ ! -f "${src}/.commit" ]; then
  rm -rf "${src}" "${src}.tar.gz"
  mkdir -p "${WORK}/src"
  retry curl -fsSL -o "${src}.tar.gz" "https://github.com/graalvm/labs-openjdk/archive/refs/tags/${tag}.tar.gz"
  # GitHub's archives carry the commit in the tar header, as git archive writes it. git reads
  # only the header; cat drains the rest, so gzip gets no SIGPIPE.
  commit=$(gzip -dc "${src}.tar.gz" | { git get-tar-commit-id; cat > /dev/null; })
  tar -C "${WORK}/src" -xzf "${src}.tar.gz"
  rm "${src}.tar.gz"
  echo "${commit}" > "${src}/.commit"
fi
commit=$(cat "${src}/.commit")
case "${commit}" in
  "${source_rev}"*) ;;
  *) fail "graalvm/labs-openjdk ${tag} is ${commit}, the LabsJDK was built from ${source_rev}" ;;
esac
echo "source: graalvm/labs-openjdk ${tag} (${commit}), LabsJDK ${runtime_version}"

# 2. Devkit
devkit_rev=$(sed -n '/devkit_platform_revisions = {/,/}/s/^ *linux_x64: *"\([^"]*\)".*/\1/p' "${src}/make/conf/jib-profiles.js")
[[ "${devkit_rev}" =~ ^gcc([0-9.]+)-(OL|Fedora)_?([0-9.]+)\+ ]] || fail "unexpected linux_x64 devkit '${devkit_rev}'"
gcc_version=${BASH_REMATCH[1]} base_os=${BASH_REMATCH[2]} base_os_version=${BASH_REMATCH[3]}
grep -q "^gcc_ver_only := ${gcc_version}\$" "${src}/make/devkit/Tools.gmk" ||
  fail "make/devkit/Tools.gmk does not build GCC ${gcc_version} (${devkit_rev})"
devkit=${WORK}/devkit/${devkit_rev}
# A cache restored for another LabsJDK may hold other devkits.
find "${WORK}/devkit" -mindepth 1 -maxdepth 1 ! -name "${devkit_rev}" -exec rm -rf {} + 2>/dev/null || true
# devkit.info is written early in the devkit build; .complete marks a finished one.
if [ ! -f "${devkit}/.complete" ]; then
  echo "building devkit ${devkit_rev}"
  rm -rf "${devkit}" "${WORK}/devkit-build"
  triple=x86_64-linux-gnu
  vars=(HOST="${triple}" BUILD="${triple}" TARGET="${triple}" PREFIX="${devkit}" RESULT="${WORK}/devkit"
    OUTPUT_ROOT="${WORK}/devkit-build" BASE_OS="${base_os}" BASE_OS_VERSION="${base_os_version}")
  (cd "${src}/make/devkit" &&
    retry make -f Tools.gmk download-rpms "${vars[@]}" > "${WORK}/devkit-download.log" 2>&1 &&
    make -f Tools.gmk all "${vars[@]}" > "${WORK}/devkit-build.log" 2>&1) ||
    { tail -n 50 "${WORK}"/devkit-*.log; fail "devkit build failed"; }
  rm -rf "${WORK}/devkit-build"
  touch "${devkit}/.complete"
fi
grep -q "${gcc_version}" "${devkit}/devkit.info" || fail "${devkit}/devkit.info is not GCC ${gcc_version}"
echo "devkit: ${devkit_rev} ($("${devkit}/bin/gcc" --version | head -1))"

# 3. Build
build=${WORK}/jdk-build
rm -rf "${build}"
mkdir -p "${build}"
version_date=$(release_value JAVA_VERSION_DATE)
(cd "${build}" && bash "${src}/configure" \
  --with-devkit="${devkit}" \
  --with-boot-jdk="${JDK}" \
  --with-debug-level=release \
  --with-native-debug-symbols=none \
  --with-zlib=system \
  --disable-dtrace \
  --disable-jvm-feature-shenandoahgc \
  --with-version-string="${runtime_version}" \
  --with-version-date="${version_date}" \
  --with-vendor-name="$(release_value IMPLEMENTOR)" \
  --with-extra-cflags="${CF_PROTECTION}" \
  --with-extra-cxxflags="${CF_PROTECTION}" \
  --with-extra-asflags="${CF_PROTECTION}" > configure.log 2>&1) ||
  { tail -n 50 "${build}/configure.log"; fail "configure failed"; }
# This LabsJDK target skips HotSpot's libjvm.a, which Native Image never ships.
make -C "${build}" static-libs-graal-image JOBS="${JOBS}" LOG=warn > "${build}/make.log" 2>&1 ||
  { tail -n 80 "${build}/make.log"; fail "make static-libs-graal-image failed"; }
built=${build}/images/static-libs-graal/lib
rm -rf "${OUT}"
mkdir -p "${OUT}"
# Absolute: the audit below reads the libraries from another directory.
OUT=$(cd "${OUT}" && pwd)
cp "${built}"/*.a "${OUT}/"
for lib in "${NOT_SHIPPED[@]}"; do rm -f "${OUT}/${lib}"; done

# 4. Hand-written assembly
audit_shadow_stack_safe() {
  # Fails unless the object's code keeps calls and returns balanced, so that every ret returns to
  # the address its call pushed (the shadow stack's copy).
  local object=$1 label=$2 bad
  bad=$(objdump -d --no-show-raw-insn "${object}" | awk -F'\t' '
    NF >= 2 && $1 ~ /^ *[0-9a-f]+:$/ {
      insn = $NF; sub(/ +#.*/, "", insn)
      split(insn, w, / +/); op = w[1]; args = w[2]
      if (op ~ /^(bnd|notrack|rep|repz|repnz|data16|cs|ds)$/) { op = w[2]; args = w[3] }
      bad_insn = 0
      if (op ~ /^(jmp|call)/ && args ~ /^\*/) bad_insn = 1                       # indirect branch
      else if (op ~ /^(lret|lcall|ljmp|iret|sysret|sysexit|syscall|sysenter|int|int3|ud2)/) bad_insn = 1
      else if (op ~ /^ret/ && args != "") bad_insn = 1                           # ret $n
      else if (op ~ /^(incssp|rdssp|rstorssp|saveprevssp|wrss|wruss|setssbsy|clrssbsy)/) bad_insn = 1
      else if (op ~ /^(push|pop)/ && args !~ /^%r[a-z0-9]+$/) bad_insn = 1       # only registers
      else if (op ~ /^(leave|enter|xchg)$/ && args ~ /%[re]?sp/) bad_insn = 1
      else if (args ~ /,%[re]?sp$/ && op !~ /^(add|sub|and)$/ && !(op == "mov" && args == "%rbp,%rsp") && !(op == "mov" && args == "%rsp,%rbp")) bad_insn = 1
      else if (args ~ /,%[re]?sp$/ && op ~ /^(add|sub|and)$/ && args !~ /^\$0x[0-9a-f]+,%rsp$/) bad_insn = 1
      if (bad_insn) print $0
    }')
  if [ -n "${bad}" ]; then
    echo "${bad}" | head -20 >&2
    fail "${label}: control flow not audited as shadow stack safe; not marking it"
  fi
}
audit=$(mktemp -d)
for entry in "${AUDITED_ASSEMBLY[@]}"; do
  lib=${entry%%:*} member=${entry#*:}
  [ -f "${OUT}/${lib}" ] || fail "${lib} not built"
  rm -rf "${audit:?}"/*
  (cd "${audit}" && ar x "${OUT}/${lib}")
  if [ "${member}" = '*' ]; then
    mapfile -t members < <(ar t "${OUT}/${lib}")
  else
    [ -f "${audit}/${member}" ] || fail "${lib} has no member ${member}"
    members=("${member}")
  fi
  for m in "${members[@]}"; do
    audit_shadow_stack_safe "${audit}/${m}" "${lib}(${m})"
  done
  "${TOOL[@]}" mark "${OUT}/${lib}" "${members[@]}"
done
rm -rf "${audit}"

# 5. Optional ThinLTO for the JDK's C and C++ libraries. Assembly stays native.
if [ -n "${SVM_LTO_CC:-}" ]; then
  "${TOOL[@]}" add-thinlto "${SVM_LTO_CC}" "${src}" "${devkit}" "${build}" "${OUT}" "${JOBS}"
fi

# 6. Checks
ignore=()
for lib in "${NOT_SHIPPED[@]}"; do ignore+=(--ignore "${lib}"); done
"${TOOL[@]}" compare "${ignore[@]}" "${STATIC}" "${OUT}"
"${TOOL[@]}" check "${OUT}"
echo "static_libs=${OUT}"
