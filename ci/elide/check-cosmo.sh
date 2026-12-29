#!/usr/bin/env bash
# Exercise the static JDK archives and the Native Image runtime in a single-architecture APE.
set -euo pipefail

home=$(cd "${1:?usage: check-cosmo.sh <graalvm-home> [native-image options]}" && pwd)
shift
tools=${ELIDE_TOOLCHAIN_HOME:?Set ELIDE_TOOLCHAIN_HOME to the toolchain with the Cosmo add-on}/libexec/cosmocc/bin
export PATH="$tools:$PATH"
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
cd "$work"
cat >CosmoProbe.java <<'JAVA'
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class CosmoProbe {
    static native int add(int a, int b);

    private static volatile byte[][] ring = new byte[256][];

    private static void checkCollection() {
        // Allocate 1 GiB in a 128 MiB heap. Each read follows a reference that survived 255 allocations.
        long sum = 0;
        for (int i = 0; i < 65536; i++) {
            byte[] bytes = new byte[16384];
            bytes[123] = (byte) i;
            ring[i % ring.length] = bytes;
            if (i >= 256) {
                sum += ring[(i - 255) % ring.length][123];
            }
        }
        if (sum != -32640) {
            throw new AssertionError("incorrect checksum " + sum);
        }
    }

    private static void checkSelector() throws Exception {
        try (var server = ServerSocketChannel.open()) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            var selector = Selector.open();
            try (selector; var client = SocketChannel.open(server.getLocalAddress()); var peer = server.accept()) {
                peer.configureBlocking(false);
                var key = peer.register(selector, SelectionKey.OP_READ);
                long start = System.nanoTime();
                if (selector.select(50) != 0 || System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(10)) {
                    throw new AssertionError("selector did not wait on an idle socket");
                }

                // Wakeup must work whether the other thread has entered select yet or not.
                var waiting = new FutureTask<Integer>(() -> selector.select(10000));
                Thread.ofPlatform().start(waiting);
                selector.wakeup();
                if (waiting.get(5, TimeUnit.SECONDS) != 0 || selector.selectNow() != 0) {
                    throw new AssertionError("unexpected readiness after wakeup");
                }

                client.write(ByteBuffer.wrap(new byte[]{42}));
                if (selector.select(5000) != 1 || !selector.selectedKeys().contains(key) || !key.isReadable()) {
                    throw new AssertionError("missing socket read readiness");
                }
                var data = ByteBuffer.allocate(1);
                if (peer.read(data) != 1 || data.get(0) != 42) {
                    throw new AssertionError("incorrect socket data");
                }
            }
            if (selector.isOpen()) {
                throw new AssertionError("selector did not close");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        var task = new FutureTask<Long>(() -> {
            var path = Path.of("test.gz");
            try (var out = new GZIPOutputStream(Files.newOutputStream(path))) {
                out.write(42);
            }
            try (var in = new GZIPInputStream(Files.newInputStream(path))) {
                if (in.read() != 42 || in.read() != -1) {
                    throw new AssertionError("gzip round trip failed");
                }
            }
            Files.delete(path);
            return System.currentTimeMillis();
        });
        Thread.ofPlatform().start(task);
        long wall = task.get(15, TimeUnit.SECONDS);
        if (Math.abs(wall - Long.parseLong(args[0])) > 30000 || Math.abs(wall - Instant.now().toEpochMilli()) > 30000) {
            throw new AssertionError("incorrect wall clock " + wall);
        }
        if (System.nanoTime() <= start) {
            throw new AssertionError("monotonic clock did not advance");
        }
        try {
            System.load(args[1] + ".bad");
            throw new AssertionError("loaded invalid library");
        } catch (UnsatisfiedLinkError expected) {
            // A failed load must not poison subsequent symbol lookups.
        }
        System.load(args[1]);
        if (add(20, 22) != 42) {
            throw new AssertionError("JNI_OnLoad or native call failed");
        }
        checkSelector();
        checkCollection();
        System.out.println("Cosmo probe passed");
    }
}
JAVA
cat >probe.c <<'C'
#include <jni.h>

static int initialized;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    initialized = 1;
    return JNI_VERSION_1_8;
}

JNIEXPORT jint JNICALL Java_CosmoProbe_add(JNIEnv *env, jclass cls, jint a, jint b) {
    return initialized ? a + b : -1;
}
C
cc -fPIC -shared -I"$home/include" -I"$home/include/linux" probe.c -o libprobe.so
touch libprobe.so.bad
"$home/bin/javac" CosmoProbe.java
"$home/bin/native-image" -Ob --libc=cosmo -march=compatibility --enable-native-access=ALL-UNNAMED \
    "$@" -o probe CosmoProbe
test "$(head -c 2 probe.com)" = MZ
# Standalone APEs must work when shipped without their ELF debug companion.
rm -f probe.com.dbg
TMPDIR="$work" timeout 60 "$tools/ape-x86_64.elf" ./probe.com -Xmx128m "$(date +%s%3N)" "$PWD/libprobe.so"
