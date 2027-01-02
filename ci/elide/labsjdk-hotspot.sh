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

# OpenJDK's automatic VS probe strips the runner PATH before invoking vcvars64.
# Run vcvarsall with the normal Windows environment and supply the resulting
# x64 compiler and SDK paths via OpenJDK's devkit interface.
windows_devkit() (
  cd "$1"
  vs=$("/c/Program Files (x86)/Microsoft Visual Studio/Installer/vswhere.exe" \
    -latest -products '*' -version '[17.0,18.0)' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 \
    -property installationPath | tr -d '\r')
  [[ -n "$vs" ]] || { echo "Visual Studio 2022 C++ tools not found" >&2; exit 1; }
  export HOTSPOT_VS="$vs"
  cat >setup.cmd <<'CMD'
@echo off
call "%HOTSPOT_VS%\VC\Auxiliary\Build\vcvarsall.bat" x64 || exit /b 1
where cl.exe || exit /b 1
where rc.exe || exit /b 1
>tools.txt echo %VCToolsInstallDir%bin\Hostx64\x64;%WindowsSdkVerBinPath%x64
>include.txt echo %INCLUDE%
>lib.txt echo %LIB%
>sdk.txt echo %WindowsSdkDir%
CMD
  MSYS2_ARG_CONV_EXCL='*' cmd.exe /d /c setup.cmd
  import_paths() {
    bash "$src/make/scripts/fixpath.sh" -i import "$(tr -d '\r\n' <"$1.txt")"
  }
  tools=$(import_paths tools)
  includes=$(import_paths include)
  libs=$(import_paths lib)
  sdk=$(import_paths sdk)
  [[ -n "$tools" && -n "$includes" && -n "$libs" && -n "$sdk" ]] || exit 1
  {
    echo 'DEVKIT_NAME=VS2022'
    echo 'DEVKIT_VS_VERSION=2022'
    printf 'DEVKIT_TOOLCHAIN_PATH=%q\n' "$tools"
    printf 'DEVKIT_VS_INCLUDE=%q\n' "$includes"
    printf 'DEVKIT_VS_LIB=%q\n' "$libs"
    printf 'WINDOWSSDKDIR=%q\n' "$sdk"
  } >devkit.info
)

case "$1" in
  build)
    mkdir -p "$3"
    out=$(cd "$3" && pwd)
    src=$(cd "$2" && pwd)
    build=$(mktemp -d)
    trap 'rm -rf "$build"' EXIT
    cd "$build"
    boot=${JAVA_HOME:?}
    if [[ "$vm" == jvm.dll ]]; then
      boot=$(cygpath -u "$boot")
      mkdir devkit build
      cd build
      windows_devkit "$build/devkit"
      set -- "$@" --with-devkit="$build/devkit"
    fi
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
