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

# Truffle NFI travels inside a JAR resource, outside the ordinary glibc scan.
modules="$home/lib/svm/builder/espresso"
test -s "$modules/lib/libnespresso.so"
"$home/bin/jar" xf "$modules/truffle-nfi-libffi.jar" META-INF/resources
test -s META-INF/resources/nfi-native/libnfi/linux/amd64/bin/libtrufflenfi.so
if [[ -n ${GLIBC_FLOOR:-} ]]; then
    "$scripts/check-glibc.sh" "$GLIBC_FLOOR" META-INF/resources
fi

# Capture the VM at build time. A successful host build would otherwise hide a missing provider.
cat > Guest.java <<'JAVA'
import org.graalvm.nativeimage.RuntimeOptions;

public class Guest {
    private static final String BUILD_VM = System.getProperty("java.vm.name");

    private static final byte[][] LIVE = new byte[256][];

    private static void checkHeap() {
        // Store new references in initially null image-heap slots. Keep them alive across collections.
        for (int i = 0; i < 32768; i++) {
            int slot = i % LIVE.length;
            if (i >= LIVE.length && LIVE[slot][0] != (byte) ((i - LIVE.length) / LIVE.length)) {
                throw new AssertionError("Lost reference in slot " + slot);
            }
            byte[] bytes = new byte[16384];
            bytes[0] = (byte) (i / LIVE.length);
            LIVE[slot] = bytes;
        }
    }

    public static void main(String[] args) {
        if (!BUILD_VM.contains("Espresso")) {
            throw new AssertionError("Unexpected build VM " + BUILD_VM);
        }
        if (args.length == 1 && args[0].equals("shenandoah")) {
            checkHeap();
        } else if (args.length != 0) {
            long reservation = RuntimeOptions.get("ReservedAddressSpaceSize");
            if (reservation != Long.parseLong(args[0])) {
                throw new AssertionError("Unexpected address space reservation " + reservation);
            }
        }
        System.out.println("Initialized in " + BUILD_VM);
    }
}
JAVA

mkdir classes
"$home/bin/javac" --add-modules org.graalvm.nativeimage -d classes Guest.java
build() {
    "$home/bin/native-image" -Ob -march=compatibility -Dorg.graalvm.nativeimage.vmaccess.name=espresso \
        --initialize-at-build-time=Guest "$@" -cp classes -o guest Guest
}

# Only the isolated builder should see the private modules.
"$home/bin/native-image" --verbose --dry-run -cp classes Guest >host.log 2>&1
if grep -Fq "$modules/" host.log; then
    echo "Espresso modules on the default builder path" >&2
    exit 1
fi
build --verbose --dry-run >espresso.log 2>&1
grep -Fq "$modules/espresso-vmaccess.jar" espresso.log
awk '/^-image(cp|mp) / { getline; print }' espresso.log >application-paths
test -s application-paths
if grep -Fq "$modules/" application-paths; then
    echo "Espresso builder modules on the application path" >&2
    exit 1
fi

build
./guest
# The generational write barrier must skip off-heap thread-local slots.
build --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:ShenandoahGCMode=generational -H:-UnlockExperimentalVMOptions
timeout 180 ./guest -Xmx128m -XX:ParallelGCThreads=4 shenandoah
build --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:ShenandoahGCMode=adaptive-svm \
    -H:+ShenandoahImageHeapSlotMap -H:-UnlockExperimentalVMOptions
timeout 180 ./guest -Xmx128m -XX:-UsePerfData -XX:+ShenandoahVerify -XX:+PrintGC \
    -XX:ParallelGCThreads=4 -XX:+ShenandoahImageHeapPageFilter shenandoah 2>&1 | tee gc.log
grep -Fq 'Verified embedded image slots' gc.log
build --libc=cosmo
rm -f guest.com.dbg
TMPDIR="$work" timeout 60 "$tools/ape-x86_64.elf" ./guest.com -Xmx128m 1073741824
build --libc=cosmo -R:ReservedAddressSpaceSize=536870912
rm -f guest.com.dbg
TMPDIR="$work" timeout 60 "$tools/ape-x86_64.elf" ./guest.com -Xmx128m 536870912
