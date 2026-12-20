#!/usr/bin/env python3
"""Build a Crema image with LLVM scalar code, then prove it installs and runs JIT code."""

import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile


EXE = ".exe" if os.name == "nt" else ""


PROBE = """
import com.oracle.svm.shared.NeverInline;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongBinaryOperator;

public final class Probe extends ClassLoader {
    @NeverInline("Exercise LLVM inside the hosted method.")
    public static long add(long a, long b) {
        return a + b;
    }

    @NeverInline("Exercise Java integer overflow.")
    public static int multiply(int a, int b) {
        return a * b;
    }

    @NeverInline("Keep the seventh argument on the stack on AMD64.")
    public static long mix(long a, long b, long c, long d, long e, long f, long g, long h, long i) {
        if (i < 0) {
            throw new IllegalArgumentException("negative");
        }
        return a + b + c + d + e + f + g + h + i;
    }

    public static void main(String[] args) throws Exception {
        Probe loader = new Probe();
        byte[] bytes = Files.readAllBytes(Path.of(args[0]));
        Class<?> loaded = loader.defineClass(null, bytes, 0, bytes.length);
        var target = (LongBinaryOperator) loaded.getConstructor().newInstance();
        long checksum = 0;
        for (int n = 0; n < 30000; n++) {
            long a = (long) n * Integer.MAX_VALUE;
            long b = Long.MIN_VALUE + n;
            long expected = mix(a, b, 1, 2, 3, 4, 5, 6, 7);
            long actual = target.applyAsLong(a, b);
            if (expected != actual || add(a, b) != a + b || multiply((int) a, (int) b) != (int) a * (int) b) {
                throw new AssertionError(n);
            }
            checksum += actual;
        }
        if (target.applyAsLong(0, -1) != -42) {
            throw new AssertionError("cross-frame exception");
        }
        System.out.println("OK " + checksum);
    }
}
"""

DYNAMIC = """
public final class Dynamic implements java.util.function.LongBinaryOperator {
    public long applyAsLong(long a, long b) {
        try {
            return Probe.mix(a, b, 1, 2, 3, 4, 5, 6, b == -1 ? -1 : 7);
        } catch (IllegalArgumentException expected) {
            return -42;
        }
    }
}
"""


def run(work, command):
    result = subprocess.run(command, cwd=work, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout, end="", flush=True)
    result.check_returncode()
    return result.stdout


def installed_windows_llvm(minimum):
    """Use a runner installation, never an llc from the checkout or a relative PATH entry."""
    workspace = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
    bins = [Path(os.environ[key]) / "bin" for key in ("ELIDE_TOOLCHAIN_HOME", "LLVM_HOME", "LLVM_INSTALL_DIR") if os.environ.get(key)]
    if os.environ.get("ProgramFiles"):
        bins.append(Path(os.environ["ProgramFiles"]) / "LLVM/bin")
    bins.extend(Path(entry.strip('"')) for entry in os.get_exec_path())
    for directory in dict.fromkeys(bins):
        if not directory.is_absolute() or directory.drive.startswith("\\\\"):
            continue
        compiler = directory / "llc.exe"
        if not compiler.is_file():
            continue
        resolved = directory.resolve()
        if resolved == workspace or workspace in resolved.parents or workspace in compiler.resolve().parents:
            continue
        try:
            output = subprocess.check_output([compiler, "--version"], cwd=directory, stderr=subprocess.STDOUT, timeout=15, text=True, errors="replace")
        except (OSError, subprocess.SubprocessError) as exc:
            print(f"Cannot query {compiler}: {exc}")
            continue
        version = re.search(r"LLVM version (\d+)\.", output)
        if version and int(version[1]) >= minimum and re.search(r"(?m)^\s*x86-64\s+-", output):
            print(f"Checking Windows Crema with {compiler} (LLVM {version[1]})", flush=True)
            return directory
    return None


def check_abi(work, home, llvm):
    test = Path(__file__).resolve().with_name("BitcodeScalarABICheck.java")
    source = test.parents[2] / "substratevm/src/com.oracle.svm.core.graal.bitcode/src/com/oracle/svm/core/graal/bitcode/BitcodeScalarABI.java"
    run(work, [home / "bin" / ("javac" + EXE), "-proc:none", "-d", "classes", source, test])
    run(work, [home / "bin" / ("java" + EXE), "-cp", "classes", "com.oracle.svm.core.graal.bitcode.BitcodeScalarABICheck", llvm / ("llc" + EXE)])


def check(work, home, llvm, args):
    if args.cross_abi_only:
        check_abi(work, home, llvm)
        return
    (work / "Probe.java").write_text(PROBE)
    (work / "Dynamic.java").write_text(DYNAMIC)
    shared = home / "lib/svm/builder/svm-shared.jar"
    run(work, [home / "bin" / ("javac" + EXE), "-cp", shared, "-d", "app", "Probe.java"])
    # Keep this class off the image class path. Its bytes are first seen at run time.
    run(work, [home / "bin" / ("javac" + EXE), "-cp", os.pathsep.join(["app", str(shared)]), "-d", "guest", "Dynamic.java"])
    guest = "guest/Dynamic.class"
    expected = run(work, [home / "bin" / ("java" + EXE), "-cp", "app", "Probe", guest]).splitlines()[-1]

    mode = ["--tool:bitcode-backend", "-H:+RuntimeClassLoading"]
    if args.reverse_options:
        mode.reverse()
    builder = home / "bin" / ("native-image.cmd" if os.name == "nt" else "native-image")
    if os.name == "nt" and not builder.is_file():
        builder = builder.with_suffix(".exe")
    command = [builder, "-Ob", f"--parallelism={args.parallelism}", f"-J-XX:ActiveProcessorCount={args.parallelism}", f"-J-Xmx{args.heap}",
               f"-J-Dllvm.bin.dir={llvm}", "-J-Dsvm.bitcode.traceScalar=true",
               "-H:+UnlockExperimentalVMOptions", *mode, "-H:+GraalJITCompileAtRuntime",
               "-H:-UnlockExperimentalVMOptions", "-cp", "app", "-o", "probe", "Probe"]
    if args.gc:
        command.insert(1, f"--gc={args.gc}")
    log = run(work, command)
    if "LLVM scalar method Probe.add(" not in log or "LLVM scalar method Probe.mix(" in log:
        raise RuntimeError("Expected LLVM for Probe.add and normal Graal LIR for Probe.mix")
    output = run(work, [work / ("probe" + EXE), f"-XX:ActiveProcessorCount={args.parallelism}", "-XX:+JITXBatch", "-XX:+JITTraceCodeInstallations",
                        "-XX:JITCompilerInvocationThreshold=100", guest])
    if expected not in output.splitlines() or "[Ristretto CodeMap] method=Dynamic.applyAsLong(" not in output:
        raise RuntimeError("Expected a matching result and a dynamically compiled method")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    toolchain = parser.add_mutually_exclusive_group(required=True)
    toolchain.add_argument("--llvm-bin", type=Path)
    toolchain.add_argument("--installed-windows-llvm", type=int, metavar="MIN_MAJOR",
                           help="Use installed x86-64 llc.exe on Windows CI, reporting a skip if unavailable")
    parser.add_argument("--parallelism", type=int, default=2)
    parser.add_argument("--heap", default="9g")
    parser.add_argument("--reverse-options", action="store_true")
    parser.add_argument("--gc")
    parser.add_argument("--cross-abi-only", action="store_true", help="Check all target register mappings with llc without building an image")
    args = parser.parse_args()
    if args.installed_windows_llvm is not None:
        if os.name != "nt" or args.cross_abi_only:
            parser.error("--installed-windows-llvm is only for the native Windows test")
        args.llvm_bin = installed_windows_llvm(args.installed_windows_llvm)
        if args.llvm_bin is None:
            print(f"::notice::Windows bitcode Crema test skipped. No installed LLVM {args.installed_windows_llvm}+ llc.exe with x86-64 support.")
            return
    with tempfile.TemporaryDirectory(prefix="bitcode-runtime-") as directory:
        check(Path(directory), args.home.resolve(strict=True), args.llvm_bin.resolve(strict=True), args)


if __name__ == "__main__":
    main()
