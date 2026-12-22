#!/usr/bin/env python3
"""Exercise the Linux perf map and jitdump writers with actual Crema code installations."""

import argparse
from pathlib import Path
import re
import struct
import subprocess
import tempfile


PROBE = """
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntUnaryOperator;

public final class Probe extends ClassLoader {
    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("guest/Dynamic.class"));
        Class<?> type = new Probe().defineClass(null, bytes, 0, bytes.length);
        IntUnaryOperator op = (IntUnaryOperator) type.getConstructor().newInstance();
        for (int i = 0; i < 30000; i++) {
            if (op.applyAsInt(i) != (i ^ 42)) {
                throw new AssertionError(i);
            }
        }
    }
}
"""

DYNAMIC = """
public final class Dynamic implements java.util.function.IntUnaryOperator {
    public int applyAsInt(int i) {
        return i ^ 42;
    }
}
"""


def check_dump(path, pid, address, size):
    data = path.read_bytes()
    magic, version, offset, _, _, owner = struct.unpack_from("=6I", data)
    assert (magic, version, owner) == (0x4A695444, 1, pid)
    found = False
    previous = None
    saw_source = False
    while offset < len(data):
        kind, length, timestamp = struct.unpack_from("=IIQ", data, offset)
        assert timestamp and 16 <= length <= len(data) - offset
        if kind == 2:  # JIT_CODE_DEBUG_INFO
            start, entries = struct.unpack_from("=QQ", data, offset + 16)
            saw_source = start == address and entries > 0 and b"Dynamic.java\x00" in data[offset + 32:offset + length]
        elif kind == 0:  # JIT_CODE_LOAD
            start, count = struct.unpack_from("=QQ", data, offset + 32)
            if (start, count) == (address, size):
                assert previous == 2 and saw_source
                symbol, code = data[offset + 56:offset + length].split(b"\x00", 1)
                assert b"applyAsInt" in symbol and len(code) == size
                found = True
        previous = kind
        offset += length
    assert found and previous == 3  # JIT_CODE_CLOSE


def check_run(work, perfmap=False, jitdump=False, collision=False):
    options = ["-XX:+JITXBatch", "-XX:+JITTraceCodeInstallations", "-XX:JITCompilerInvocationThreshold=100"]
    if perfmap:
        options.append("-XX:+PerfMap")
    if jitdump:
        options.append("-XX:+RuntimeJitdump")
    # Hold the child before exec so the test owns any file it cleans up, even after PID reuse.
    with subprocess.Popen(["sh", "-c", 'read start && exec "$@"', "sh", "./probe", *options],
                          cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as child:
        perf = Path(f"/tmp/perf-{child.pid}.map")
        dump = work / "jitdump" / f"jit-{child.pid}.dump"
        if perf.exists() or perf.is_symlink():
            child.kill()
            raise FileExistsError(perf)
        try:
            if collision:
                with perf.open("x") as stream:
                    stream.write("keep\n")
            output, _ = child.communicate("go\n", timeout=60)
            match = re.search(r"method=Dynamic\.applyAsInt\(int\).*? start=(0x[0-9a-fA-F]+).*? size=(\d+)", output)
            assert child.returncode == 0 and match, output
            start, size = int(match[1], 16), int(match[2])
            assert start and size and dump.exists() == jitdump, output
            if collision:
                assert perf.read_text() == "keep\n" and "Could not create perf map" in output
            elif perfmap:
                assert perf.stat().st_mode & 0o077 == 0
                entries = [line.split(" ", 2) for line in perf.read_text().splitlines()]
                assert all(int(a, 16) and int(n, 16) and name for a, n, name in entries)
                assert any(int(a, 16) == start and int(n, 16) == size and "applyAsInt" in name
                           for a, n, name in entries), (entries, output)
            else:
                assert not perf.exists()
            if jitdump:
                check_dump(dump, child.pid, start, size)
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()
            perf.unlink(missing_ok=True)


def test_writers(work):
    check_run(work)
    check_run(work, perfmap=True)
    check_run(work, jitdump=True)
    check_run(work, perfmap=True, jitdump=True)
    check_run(work, perfmap=True, collision=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--debug", action="store_true", help="also exercise a -g image")
    args = parser.parse_args()
    java = args.home.resolve() / "bin"
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        for name, source, target in (("Probe", PROBE, "app"), ("Dynamic", DYNAMIC, "guest")):
            (work / f"{name}.java").write_text(source)
            subprocess.run([java / "javac", "-d", target, f"{name}.java"], cwd=work, check=True)
        command = [java / "native-image", "-Ob", "--parallelism=4", "-cp", "app", "-o", "probe",
                   "-H:+UnlockExperimentalVMOptions", "-H:+RuntimeClassLoading", "-H:+GraalJITCompileAtRuntime",
                   "-H:+RuntimeDebugInfo"]
        invalid = subprocess.run([*command, "-H:RuntimeDebugInfoFormat=perfmap,objfile", "Probe"],
                                 cwd=work, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        assert invalid.returncode and "'objfile' runtime debug info format requires" in invalid.stdout, invalid.stdout
        for debug in ([False, True] if args.debug else [False]):
            subprocess.run([*command, *(["-g"] if debug else []), "-H:RuntimeDebugInfoFormat=perfmap,jitdump",
                            "-R:-RuntimeJitdump", "-H:-UnlockExperimentalVMOptions", "Probe"], cwd=work, check=True)
            test_writers(work)


if __name__ == "__main__":
    main()
