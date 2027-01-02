#!/usr/bin/env bash
# Builds Elide's GraalVM distribution and packages it as an archive.
#
#   ci/elide/build-dist.sh <version> <platform> <out-dir>
#
# Run from the workspace that holds the graal, graaljs and graalpython checkouts side by side.
# Needs JAVA_HOME (labsjdk), MX (the mx launcher), and DIST_IMPORTS, DIST_COMPONENTS and DIST_NATIVE_IMAGES (the
# GraalVM components and images the distribution holds; see the release workflow). On Windows, the workflow builds in its own
# step, with the MSVC environment, and calls this script with --package-only and GVM_HOME set.
set -euo pipefail

VERSION=${1:?version}
PLATFORM=${2:?platform}
OUT=${3:?out-dir}
PACKAGE_ONLY=${4:-}
WORKSPACE=$(pwd)
MX_ARGS=(--java-home "${JAVA_HOME}" --env ni-ce "--dynamicimports=${DIST_IMPORTS:?DIST_IMPORTS}"
  "--components=${DIST_COMPONENTS:?DIST_COMPONENTS}"
  "--native-images=${DIST_NATIVE_IMAGES:?DIST_NATIVE_IMAGES}" --non-rebuildable-images=lib:jvmcicompiler)
NAME="graalvm-ce-${VERSION}-${PLATFORM}"

cd "${WORKSPACE}/graal/vm"
if [ "${PACKAGE_ONLY}" != "--package-only" ]; then
  "${MX}" "${MX_ARGS[@]}" build --build-logs=silent
fi
# GVM_HOME, if set, names the built home instead of asking mx (the Windows step records it).
HOME_DIR=${GVM_HOME:-$("${MX}" "${MX_ARGS[@]}" graalvm-home | tail -1)}
HOME_DIR=$(echo "${HOME_DIR}" | tr '\\' '/')
[ -d "${HOME_DIR}" ] || { echo "no GraalVM home at ${HOME_DIR}" >&2; exit 1; }
if [ -n "${ELIDE_HOTSPOT_DIR:-}" ]; then
  "${WORKSPACE}/graal/ci/elide/labsjdk-hotspot.sh" install "${HOME_DIR}" "${ELIDE_HOTSPOT_DIR}"
fi
if [ "${PLATFORM}" = macos-aarch64 ] && [ -n "${ELIDE_MACOS_LLD:-}" ]; then
  # Replace the prebuilt linker before packaging and before constructing the EE overlay.
  linker="${HOME_DIR}/lib/svm/bin/ld64.lld"
  install -m 755 "${ELIDE_MACOS_LLD}" "${linker}"
  "${linker}" --version
fi
# The LLVM backend (svml) pulls in the LLVM.org toolchain (lib/llvm), which no archive ships (see the
# add-on below). Removed from the home itself, so that the checks, which run on the home, and the EE
# build do not see it either: its compiler-rt archives need glibc 2.38 on linux-aarch64.
rm -rf "${HOME_DIR}/lib/llvm" "${HOME_DIR}/3rd_party_license_llvm-toolchain.txt"
# CVE-2026-91403: LabsJDK 25.0.4 does not block the compromised eMudhra intermediate CAs. Patches the
# home itself, not just the archive: the smoke tests use it (ci/elide/check-blocked-certs.sh).
"${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/install-blocked-certs.py" "${HOME_DIR}"
# -H:CFI=HW (elide-dev/graal#337): CET_STATIC_LIBS_DIR, if set, holds LabsJDK's static libraries
# rebuilt marked for CET shadow stacks (ci/elide/build-cet-static-libs.sh), which replace LabsJDK's
# in the home. They must have the same members and global symbols: the symbol manifests next to them
# (lib/static/linux-amd64/glibc/*.symbols) were generated from LabsJDK's.
if [ -n "${CET_STATIC_LIBS_DIR:-}" ]; then
  static_dir="${HOME_DIR}/lib/static/linux-amd64/glibc"
  "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/cet-static-libs.py" compare "${static_dir}" "${CET_STATIC_LIBS_DIR}"
  # --remove-destination: replaces a symbolic link rather than writing through it.
  cp --remove-destination "${CET_STATIC_LIBS_DIR}"/*.a "${static_dir}/"
  "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/cet-static-libs.py" check "${static_dir}"
fi

# On macOS, the home is <bundle>/Contents/Home; the archive holds the bundle, as Oracle's do.
ROOT=${HOME_DIR%/Contents/Home}
mkdir -p "${OUT}"
if [ "${PLATFORM}" = linux-amd64 ] && [ -n "${ELIDE_TOOLCHAIN_HOME:-}" ]; then
  # EE inherits these same archives from the CE home.
  DEBUG_ARCHIVE="graalvm-shenandoah-debug-${VERSION}-${PLATFORM}.tar.gz"
  "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/split-shenandoah-debug.py" \
    "${HOME_DIR}" "${ELIDE_TOOLCHAIN_HOME}/bin/llvm-objcopy" "${OUT}/${DEBUG_ARCHIVE}"
  (cd "${OUT}" && sha256sum "${DEBUG_ARCHIVE}" > "${DEBUG_ARCHIVE}.sha256")
fi
STAGE=$(mktemp -d)
cp -R "${ROOT}" "${STAGE}/${NAME}"

# The LLVM tools ship as an add-on archive that unpacks over a distribution's
# home: graalvm-llvm-backend-<version>-<platform>.tar.gz, holding lib/svm/tools/llvm-backend (CE only),
# and lib/svm/tools/bitcode-backend (svmbc) when built, which uses llvm-backend's svm-llvm.jar. Its
# bytedeco LLVM jar alone is ~100 MB. svml depends on the LLVM.org toolchain component (lib/llvm,
# ~400 MB), which no archive ships: the backend runs any LLVM 20+ opt/llc/llvm-link/lld, e.g.
# elide-toolchain's, named with -J-Dllvm.bin.dir=<dir> (ci/elide/check-llvm-backend.sh).
ADDON_NAME="graalvm-llvm-backend-${VERSION}-${PLATFORM}"
staged_home="${STAGE}/${NAME}${HOME_DIR#"${ROOT}"}"
if [ -d "${staged_home}/lib/svm/tools/llvm-backend" ]; then
  mkdir -p "${STAGE}/addon/lib/svm/tools"
  if [ -d "${staged_home}/lib/svm/tools/bitcode-backend" ] && [ -n "${ROTE_PLATFORM_PRODUCER:-}" ] &&
      { [[ "${PLATFORM}" == linux-* ]] || { [[ "${PLATFORM}" == macos-* ]] && [ -f "${ELIDE_TOOLCHAIN_HOME:-}/lib/libLLVM-C.dylib" ]; }; }; then
    # Keep LLVM objects with the optional backend. Seed and consume before splitting the archives.
    for level in b 2; do
      "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/check-bitcode-cache.py" --sdk "${staged_home}" \
        --llvm-bin "${ELIDE_TOOLCHAIN_HOME}/bin" --install -O "${level}"
    done
    mkdir -p "${STAGE}/addon/lib/svm/rote"
    mv "${staged_home}/lib/svm/rote/llvm-v1" "${STAGE}/addon/lib/svm/rote/"
  fi
  mv "${staged_home}/lib/svm/tools/llvm-backend" "${STAGE}/addon/lib/svm/tools/"
  if [ -d "${staged_home}/lib/svm/tools/bitcode-backend" ]; then
    mv "${staged_home}/lib/svm/tools/bitcode-backend" "${STAGE}/addon/lib/svm/tools/"
  fi
  (cd "${OUT}" && tar -C "${STAGE}/addon" -czf "${ADDON_NAME}.tar.gz" lib)
  (cd "${OUT}" && { sha256sum "${ADDON_NAME}.tar.gz" 2>/dev/null || shasum -a 256 "${ADDON_NAME}.tar.gz"; } > "${ADDON_NAME}.tar.gz.sha256")
  echo "llvm_backend_addon=${OUT}/${ADDON_NAME}.tar.gz"
fi

if [ -n "${ROTE_RELEASE_PRODUCER:-}" ]; then
  "${MX_PYTHON:-python3}" "$WORKSPACE/graal/ci/elide/platform-facts.py" "$staged_home" "$WORKSPACE/$ROTE_RELEASE_PRODUCER" \
    --declarations-only --release-methods "$OUT/../rote/$NAME.zip"
elif [ -n "${ROTE_PLATFORM_PRODUCER:-}" ]; then
  "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/platform-facts.py" "${staged_home}" "${WORKSPACE}/${ROTE_PLATFORM_PRODUCER}"
fi

if [ "${PLATFORM}" = linux-amd64 ]; then
  # Keep both regular-file lookup paths. Tar stores each hard-linked payload once.
  "${MX_PYTHON:-python3}" "${WORKSPACE}/graal/ci/elide/deduplicate-clibraries.py" "${staged_home}"
fi

case "${PLATFORM}" in
  windows-*)
    ARCHIVE="${NAME}.zip"
    # Windows' own bsdtar writes zip archives; Git Bash's GNU tar cannot.
    BSDTAR="$(cygpath -u "${SYSTEMROOT:-C:\\Windows}")/System32/tar.exe"
    (cd "${STAGE}" && "${BSDTAR}" -a -c -f "${ARCHIVE}" "${NAME}")
    ;;
  *)
    ARCHIVE="${NAME}.tar.gz"
    tar -C "${STAGE}" -czf "${STAGE}/${ARCHIVE}" "${NAME}"
    ;;
esac
mv "${STAGE}/${ARCHIVE}" "${OUT}/"
(cd "${OUT}" && { sha256sum "${ARCHIVE}" 2>/dev/null || shasum -a 256 "${ARCHIVE}"; } > "${ARCHIVE}.sha256")
rm -rf "${STAGE}"
echo "home=${HOME_DIR}"
echo "archive=${OUT}/${ARCHIVE}"
