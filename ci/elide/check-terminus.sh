#!/usr/bin/env bash
# Run with the JDK extracted from the Linux AMD64 release archive.
set -euo pipefail
archive=${1:?usage: check-terminus.sh <linux-amd64.tar.gz>}
scripts=$(cd "$(dirname "$0")" && pwd)
tools=${ELIDE_TOOLCHAIN_HOME:?Set ELIDE_TOOLCHAIN_HOME to the toolchain with the Cosmo add-on}/libexec/cosmocc/bin
export PATH="$tools:$PATH"
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
home="$work/jdk"
mkdir "$home"
tar -xzf "$archive" -C "$home" --strip-components=1
unset COSMO_STATIC_JDK_LIBS CET_STATIC_LIBS_DIR SVM_LTO_CC SVM_LTO_MUSL_CC
export JAVA_HOME="$home"
cd "$work"

# These native libraries travel inside JAR resources, outside the ordinary glibc scan.
modules="$home/lib/svm/builder/espresso"
"$home/bin/jar" xf "$modules/espresso-libs-resources.jar" META-INF/resources
"$home/bin/jar" xf "$modules/truffle-nfi-libffi.jar" META-INF/resources
test -s META-INF/resources/java/espresso-libs/linux/amd64/lib/libnespresso.so
test -s META-INF/resources/nfi-native/libnfi/linux/amd64/bin/libtrufflenfi.so
if [[ -n ${GLIBC_FLOOR:-} ]]; then
    "$scripts/check-glibc.sh" "$GLIBC_FLOOR" META-INF/resources
fi

# Capture the VM at build time. A successful host build would otherwise hide a missing provider.
cat > Guest.java <<'JAVA'
import org.graalvm.nativeimage.RuntimeOptions;

public class Guest {
    private static final String BUILD_VM = System.getProperty("java.vm.name");

    public static void main(String[] args) {
        if (!BUILD_VM.contains("Espresso")) {
            throw new AssertionError("Unexpected build VM " + BUILD_VM);
        }
        if (args.length != 0) {
            long reservation = RuntimeOptions.get("ReservedAddressSpaceSize");
            if (reservation != Long.parseLong(args[0])) {
                throw new AssertionError("Unexpected address space reservation " + reservation);
            }
        }
        System.out.println("Initialized in " + BUILD_VM);
    }
}
JAVA

"$home/bin/javac" --add-modules org.graalvm.nativeimage Guest.java
build() {
    "$home/bin/native-image" -Ob -march=compatibility -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
        --initialize-at-build-time=Guest "$@" -cp . -o guest Guest
}

build
./guest
build --libc=cosmo
rm -f guest.com.dbg
TMPDIR="$work" timeout 60 "$tools/ape-x86_64.elf" ./guest.com -Xmx128m 1073741824
build --libc=cosmo -R:ReservedAddressSpaceSize=536870912
rm -f guest.com.dbg
TMPDIR="$work" timeout 60 "$tools/ape-x86_64.elf" ./guest.com -Xmx128m 536870912
