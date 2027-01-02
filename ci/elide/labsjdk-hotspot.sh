#!/usr/bin/env bash
# Build only the VM from Elide's full LabsJDK fork. The reduced GC checkout is independent.
# Usage: labsjdk-hotspot.sh build <checkout> <output-dir> | install <jdk-home> <output-dir>
set -euo pipefail

case "$(uname -s)" in
  Linux) server=lib/server; vm=libjvm.so ;;
  Darwin) server=lib/server; vm=libjvm.dylib ;;
  MINGW*|MSYS*|CYGWIN*) server=bin/server; vm=jvm.dll ;;
  *) echo "Unsupported platform" >&2; exit 1 ;;
esac

case "$1" in
  build)
    mkdir -p "$3"
    out=$(cd "$3" && pwd)
    src=$(cd "$2" && pwd)
    build=$(mktemp -d)
    trap 'rm -rf "$build"' EXIT
    cd "$build"
    boot=${JAVA_HOME:?}
    if [[ "$vm" == jvm.dll ]]; then boot=$(cygpath -u "$boot"); fi
    if [[ "$vm" == libjvm.so ]]; then set -- "$@" --enable-headless-only; fi
    bash "$src/configure" --with-boot-jdk="$boot" --with-conf-name=elide --with-jvm-variants=server \
      --with-version-pre= --with-version-build=2 --with-version-opt=jvmci-25.7-b28 \
      --with-native-debug-symbols=none --disable-warnings-as-errors "${@:4}"
    make hotspot
    cp "support/modules_libs/java.base/server/$vm" "$out/$vm"
    ;;
  install)
    home=$2
    # jlink may copy the upstream VM out of java.base.jmod. Replace it in the
    # finished CE home and rebuild the archive with the same identity policies.
    grep -Fxq 'JAVA_RUNTIME_VERSION="25.0.5.1+2-jvmci-25.7-b28"' "$home/release" || {
      echo "LabsJDK version mismatch. Update the HotSpot pin alongside common.json." >&2
      exit 1
    }
    dest="$home/$server"
    cp "$3/$vm" "$dest/$vm.new"
    chmod 755 "$dest/$vm.new"
    mv -f "$dest/$vm.new" "$dest/$vm"
    rm -f "$dest/classes.jsa" "$dest/classes_nocoops.jsa"
    "$home/bin/java" -Xshare:dump
    flags=$("$home/bin/java" -Xshare:on -XX:+UnlockExperimentalVMOptions -XX:+PrintFlagsFinal -version)
    for policy in JVMCIUseStableClassIdentityHashCodes JVMCIUseStableInternedStringHashes; do
      grep -E "[[:space:]]${policy}[[:space:]]+=[[:space:]]+true[[:space:]]" <<< "$flags" || {
        echo "Missing default $policy in $home" >&2
        exit 1
      }
    done
    ;;
  *) exit 2 ;;
esac
