#!/usr/bin/env python3
"""Run native regression tests with a built GraalVM home as the first argument."""

import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from threading import Timer


def arraycopy_check(java, work):
    """Check the descriptors used by Ristretto without relying on a particular guest optimization (#459)."""
    (work / "CheckArrayCopy.java").write_text("""
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.LocationIdentity;

import com.oracle.svm.core.graal.meta.SubstrateForeignCallsProvider;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import jdk.graal.compiler.nodes.NamedLocationIdentity;
import jdk.vm.ci.meta.JavaKind;

public class CheckArrayCopy implements Feature {
    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        var providers = RuntimeCompilationSupport.getRuntimeConfig().getProviders();
        var calls = (SubstrateForeignCallsProvider) providers.getForeignCalls();
        for (JavaKind kind : JavaKind.values()) {
            if (!kind.isPrimitive() || kind == JavaKind.Void) continue;
            for (boolean aligned : new boolean[]{false, true}) {
                for (boolean disjoint : new boolean[]{false, true}) {
                    var init = calls.lookupArraycopyDescriptor(kind, aligned, disjoint, false, LocationIdentity.INIT_LOCATION);
                    var array = calls.lookupArraycopyDescriptor(kind, aligned, disjoint, false, NamedLocationIdentity.getArrayLocation(kind));
                    if (init == null || init != array) {
                        throw new AssertionError("Unexpected INIT_LOCATION copy for " + kind + ", aligned=" + aligned + ", disjoint=" + disjoint);
                    }
                }
            }
        }
    }
}
""")
    exports = ["jdk.internal.vm.ci/jdk.vm.ci.meta"] + [
        "jdk.graal.compiler/jdk.graal.compiler." + name
        for name in ("nodes", "phases.util", "core.common.spi", "replacements.arraycopy")]
    subprocess.run([java / "javac", "-cp", java.parent / "lib/svm/builder/*", "--add-modules=jdk.graal.compiler,jdk.internal.vm.ci",
                    *("--add-exports=" + name + "=ALL-UNNAMED" for name in exports),
                    "-d", "app", "CheckArrayCopy.java"], cwd=work, check=True)
    exports.extend(["org.graalvm.nativeimage.builder/com.oracle.svm." + name for name in ("core.graal.meta", "graal")])
    return ["--features=CheckArrayCopy", *("-J--add-exports=" + name + "=ALL-UNNAMED" for name in exports)]


def check_runtime_linkage(java, work, *, jit=False, platform=False):
    """Resolve overloaded methods and retry a missing field from a runtime-loaded class."""
    (work / "Probe.java").write_text("""
import java.nio.file.*;
import java.util.function.IntUnaryOperator;

public class Probe extends ClassLoader {
    public abstract static class Base {
        protected Base() {}
    }

    public static final class ImageChild extends Base {}

    public static class A {
        public static Object dropped = new Object();
        public static String retained = "ok";

        // Both descriptors have the same parameter kinds and use two double-slot arguments.
        public static long select(String s, long a, double b) {
            return s.length() + a;
        }

        public static double select(Object o, long a, double b) {
            return o == null ? b : -b;
        }
    }

    public static volatile boolean initialized;

    private static void checkProfile(byte[] bytes, String mode) throws Exception {
        boolean capture = mode.equals("capture");
        int offset = capture ? 0 : 13;
        byte[] data = new byte[bytes.length + 2 * offset];
        System.arraycopy(bytes, 0, data, offset, bytes.length);
        initialized = false;
        Class<?> type = new Probe().defineClass(null, data, offset, bytes.length);
        java.util.Arrays.fill(data, (byte) 0);
        var ctor = type.getDeclaredConstructor(); // link without initializing
        if (mode.equals("replay") && System.in.read() != 'g') {
            throw new AssertionError("No installation before first use");
        }
        if (initialized) throw new AssertionError("Linking ran the class initializer");
        IntUnaryOperator op = (IntUnaryOperator) ctor.newInstance();
        if (!initialized) throw new AssertionError("Missing initialization");
        int calls = capture ? 1000 : 3;
        for (int i = 0; i < calls; i++) {
            int expected = (i & 7) == 0 ? i * 31 - 19 : (i * 31) ^ (i >>> 3);
            if (op.applyAsInt(i) != expected) throw new AssertionError(i);
        }
        System.out.println("OK " + calls);
    }

    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of(args[0]));
        if (args.length == 2) {
            checkProfile(bytes, args[1]);
            return;
        }
        // Keep the super constructor callable even when the only image call is inlined.
        System.out.println(new ImageChild().getClass().getName());
        System.out.println(A.retained);
        Runnable task = (Runnable) new Probe().defineClass("Payload", bytes, 0, bytes.length).getConstructor().newInstance();
        // A runtime-loaded class can catch a missing field and retry (elide-dev/graal#362).
        for (int i = 0; i < 2; i++) {
            try {
                task.run();
                throw new AssertionError("Expected a missing field");
            } catch (NoSuchFieldError expected) {
                if (!expected.getMessage().contains("Probe$A.dropped")) {
                    throw expected;
                }
            }
        }
    }
}
""")
    (work / "Payload.java").write_text("""
public class Payload extends Probe.Base implements Runnable {
    private long mixed(Object ref, int n, double d, long l, int x, int y) {
        if (ref != this || n != 7 || d != 2.5 || l != 0x100000004L || x != -3 || y != 8) {
            throw new AssertionError("Incorrect receiver or mixed arguments");
        }
        return l + x + y;
    }

    public void run() {
        if (Probe.A.select("test", 38L, 1.5) != 42L || Probe.A.select((Object) "test", 38L, 1.5) != -1.5) {
            throw new AssertionError("Incorrect overload or argument layout");
        }
        if (mixed(this, 7, 2.5, 0x100000004L, -3, 8) != 0x100000009L) {
            throw new AssertionError("Incorrect wide return value");
        }
        if (Probe.A.dropped == null) {
            throw new AssertionError();
        }
    }
}
""")
    # Retain both overloads for calls originating only in the runtime-loaded payload.
    metadata = work / "app/META-INF/native-image/linkage"
    metadata.mkdir(parents=True)
    (metadata / "reachability-metadata.json").write_text(json.dumps({
        "reflection": [{"type": "Probe$Base"}, {"type": "Probe$A", "methods": [{"name": "select"}]}]
    }))
    subprocess.run([java / "javac", "-d", "app", "Probe.java"], cwd=work, check=True)
    subprocess.run([java / "javac", "-cp", "app", "-d", "payload", "Payload.java"], cwd=work, check=True)
    builder = java / ("native-image.cmd" if sys.platform == "win32" else "native-image")
    options = ["-H:+RuntimeClassLoading"]
    if jit:
        options.append("-H:+GraalJITCompileAtRuntime")
        options.extend(arraycopy_check(java, work))
    if platform:
        options.extend(["-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true"])
    command = [builder, "-Ob", "-cp", "app", "--parallelism=4", "-J-XX:ActiveProcessorCount=4",
               "-H:+UnlockExperimentalVMOptions", *options, "-H:-UnlockExperimentalVMOptions", "Probe"]
    if platform:
        result = subprocess.run(command, cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, errors="replace")
        print(result.stdout, flush=True)
        result.check_returncode()
        if "encoded-jit.bin loaded" not in result.stdout or not re.search(r"^Platform graph cache .* skipped=[1-9]\d* ", result.stdout, re.MULTILINE):
            raise RuntimeError("Expected installed JIT profile reuse during Crema analysis")
        if not re.search(r"^Rote machine code .* reused=[1-9]\d* ", result.stdout, re.MULTILINE):
            raise RuntimeError("Expected SDK machine code reuse with runtime compilation enabled")
    else:
        subprocess.run(command, cwd=work, check=True)
    probe = work / ("probe.exe" if sys.platform == "win32" else "probe")
    subprocess.run([probe, "payload/Payload.class"], cwd=work, check=True, timeout=30)
    if jit:
        check_warm_profiles(java, work, probe)


def check_warm_profiles(java, work, probe):
    """Capture a live compilation and replay on linking, before the first call (elide-dev/graal#431)."""
    # Change only an unrelated constant to exercise the whole class digest.
    for directory, marker in (("original", 1), ("changed", 2)):
        (work / "HotCode.java").write_text("""
public class HotCode implements java.util.function.IntUnaryOperator {
    private static final int MARKER = %d;
    static { Probe.initialized = true; }
    public int applyAsInt(int x) {
        return (x & 7) == 0 ? x * 31 - 19 : (x * 31) ^ (x >>> 3);
    }
}
""" % marker)
        subprocess.run([java / "javac", "-cp", "app", "-d", directory, "HotCode.java"], cwd=work, check=True)

    def run(mode, counters=None):
        options = ["-XX:+JITTraceCodeInstallations"]
        if counters is not None:
            options.append("-XX:+JITTraceWarmProfiles")
        if mode == "capture":
            # Wait for the write after successful installation before exiting.
            options.extend(["-XX:JITProfileCaptureDir=profiles", "-XX:+JITXBatch", "-XX:JITCompilerInvocationThreshold=100"])
        elif mode != "disabled":
            options.extend(["-XX:JITProfileReplayDir=profiles", "-XX:JITCompilerInvocationThreshold=1000000"])
        payload = "changed" if mode == "changed" else "original"
        command = [probe, *options, f"{payload}/HotCode.class", mode]
        installed = "[Ristretto CodeMap] method=HotCode.applyAsInt(int) entryBCI=-1 "
        with subprocess.Popen(command, cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as process:
            # The replay process blocks before construction. Only a successful install releases it.
            timeout = Timer(60, process.kill)
            timeout.start()
            try:
                logs = []
                for line in process.stderr:
                    logs.append(line.rstrip())
                    if mode == "replay" and line.startswith(installed):
                        process.stdin.write("g")
                        process.stdin.flush()
                output = process.stdout.read()
                status = process.wait()
            finally:
                timeout.cancel()
                timeout.join()
        expected = [] if counters is None else [
            "[Ristretto Warm Profiles] loaded=%d applied=%d stale=%d compiledEarly=%d captured=%d errors=%d" % counters]
        if (status or output.strip() != ("OK 1000" if mode == "capture" else "OK 3")
                or sum(line.startswith(installed) for line in logs) != int(mode in ("capture", "replay"))
                or [line for line in logs if line.startswith("[Ristretto Warm Profiles]")] != expected):
            raise RuntimeError(f"Warm profile {mode} failed ({status}): {output} {logs}")

    run("disabled")
    run("capture", (0, 0, 0, 0, 1, 0))
    profile, = (work / "profiles").glob("*.rprofile")
    run("replay", (1, 1, 0, 1, 0, 0))
    run("changed", (1, 0, 1, 0, 0, 0))
    # A different SDK identifier invalidates the record at startup.
    stale = bytearray(profile.read_bytes())
    stale[6] ^= 1  # format (4 bytes) followed by the length (2 bytes) and modified UTF-8 identifier
    profile.write_bytes(stale)
    run("version", (0, 0, 1, 0, 0, 0))
    profile.write_bytes(b"bad")
    run("malformed", (0, 0, 0, 0, 0, 1))


def check_initialization(java, work, runs):
    """Race first use of classes tracked by typeReached conditions (elide-dev/graal#341)."""
    metadata = work / "classes/META-INF/native-image/race"
    metadata.mkdir(parents=True)
    source = ["""
package race;
import java.util.concurrent.*;

public class Race {
    static final CyclicBarrier barrier = new CyclicBarrier(2);
    static volatile Object sink;

    public static void main(String[] args) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> { use0(); return null; });
        new Thread(task).start();
        use0();
        task.get();
    }
"""]
    # Keep the generated methods below the JVM bytecode limit.
    for start in range(0, 4000, 500):
        source.append(f"    static void use{start}() throws Exception {{")
        for i in range(start, start + 500):
            source.append(f"        barrier.await(); sink = new T{i}();")
        if start + 500 < 4000:
            source.append(f"        use{start + 500}();")
        source.append("    }")
    source.append("}")
    conditions = []
    for i in range(4000):
        source.append(f"class T{i} {{}} class R{i} {{}}")
        conditions.append({"condition": {"typeReached": f"race.T{i}"}, "type": f"race.R{i}", "allDeclaredConstructors": True})
    (work / "Race.java").write_text("\n".join(source))
    (metadata / "reachability-metadata.json").write_text(json.dumps({"reflection": conditions}))
    subprocess.run([java / "javac", "-d", "classes", "Race.java"], cwd=work, check=True)
    subprocess.run([java / "native-image", "-Ob", "-esa", "-cp", "classes", "--initialize-at-build-time=race",
                    "race.Race", "race-test"], cwd=work, check=True)
    for _ in range(runs):
        subprocess.run([work / "race-test"], cwd=work, timeout=30, check=True)


if __name__ == "__main__":
    java_bin = Path(sys.argv[1]).resolve() / "bin"
    with tempfile.TemporaryDirectory() as directory:
        if sys.argv[2:] in (["--jit"], ["--platform-jit"]):
            check_runtime_linkage(java_bin, Path(directory), jit=True, platform=sys.argv[2] == "--platform-jit")
        elif len(sys.argv) == 2:
            check_runtime_linkage(java_bin, Path(directory))
            check_initialization(java_bin, Path(directory), 200)
        else:
            sys.exit("Expected a GraalVM home and optional --jit or --platform-jit")
