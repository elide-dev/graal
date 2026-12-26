#!/usr/bin/env python3
"""Check explicit relocatable compilation archives against live class and module path inputs."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


EXE = ".exe" if os.name == "nt" else ""
SUMMARY = re.compile(r"^Rote dependency code captured=(\d+) verified=(\d+) reused=(\d+)$", re.M)


class Fixture:
    def __init__(self, home, root, parallelism, heap):
        self.tools = home / "bin"
        self.producer = home / "lib/svm/rote-javac.jar"
        self.root = root
        self.parallelism = parallelism
        self.heap = heap
        self.libs = root / "libs"
        self.libs.mkdir()

    def jdk(self, tool, *args):
        subprocess.run([self.tools / (tool + EXE), *args], cwd=self.root, check=True)

    def setup(self):
        (self.root / "module-info.java").write_text("module test.base { exports base; }")
        (self.root / "Arithmetic.java").write_text("""package base;
            public final class Arithmetic {
                public static int mix(int x) { return x * 31 + 1; }
            }""")
        (self.root / "Caller.java").write_text("""package dep;
            public final class Caller {
                public static int compute(int x) { return base.Arithmetic.mix(x) + 19; }
                public static int stable(int x) { return x * x - 7; }
            }""")
        self.jdk("javac", "-proc:none", "-d", "base", "module-info.java", "Arithmetic.java")
        self.jdk("jar", "cf", "libs/base.jar", "-C", "base", ".")
        self.jdk("javac", "-proc:none", "-d", "dep", "-cp", "libs/base.jar", "Caller.java")
        self.jdk("jar", "cf", "libs/dep.jar", "-C", "dep", ".")
        self.jdk("java", "-jar", self.producer, "libs/base.jar", "libs/dep.jar")
        self.application(0)

    def application(self, revision):
        (self.root / "Runner.java").write_text(f"""public final class Runner {{
            public static void main(String[] args) {{
                int x = Integer.parseInt(args[0]) + {revision};
                System.out.println(dep.Caller.compute(x) ^ dep.Caller.stable(x));
            }}
        }}""")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.libs / "dep.jar", "Runner.java")

    def build(self, mode, counts, *flags):
        paths = ["--module-path", self.libs / "base.jar", "--add-modules=test.base",
                 "-cp", os.pathsep.join(("app", str(self.libs / "dep.jar")))]
        builder = self.tools / ("native-image.cmd" if os.name == "nt" else "native-image")
        command = [builder, "-Ob", f"--parallelism={self.parallelism}", f"-J-XX:ActiveProcessorCount={self.parallelism}",
                   "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true", f"-J-Dsvm.rote.cacheDir={self.root / 'cache'}",
                   "-H:+UnlockExperimentalVMOptions", "-H:NeverInline=base.Arithmetic.*,dep.Caller.*",
                   *flags, "-H:-UnlockExperimentalVMOptions"]
        if self.heap:
            command.append(f"-J-Xmx{self.heap}")
        image = self.root / mode
        print(f"Building Rote dependency code probe ({mode})", flush=True)
        run = subprocess.run([*command, *paths, "-o", image, "Runner"], cwd=self.root,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        print(run.stdout, flush=True)
        run.check_returncode()
        if mode == "reuse":
            self.check_profile(run.stdout)
        summary = SUMMARY.search(run.stdout)
        if not summary or tuple(map(int, summary.groups())) != counts:
            raise RuntimeError(f"Expected dependency captures, verifications and reuses {counts} in {mode}")
        for seed in ("11", "-2147483648", "2147483647"):
            reference = subprocess.check_output([self.tools / ("java" + EXE), *paths, "Runner", seed], cwd=self.root)
            actual = subprocess.check_output([image.with_suffix(EXE), seed], cwd=self.root)
            if reference != actual:
                raise RuntimeError(f"{mode} mismatch for {seed}, expected {reference!r}, got {actual!r}")

    def check_profile(self, output):
        trace = self.root / "reuse.log"
        trace.write_text(output, encoding="utf-8")
        reports = self.root / "reports"
        flow, = reports.glob("method_flow_profile_*.csv")
        compilation, = reports.glob("method_compilation_profile_*.csv")
        tool = Path(__file__).with_name("profile-rote-cost.py")
        data = json.loads(subprocess.check_output([sys.executable, tool, "--flow", flow, "--compile", compilation,
                                                   "--trace", trace, "--json"]))
        for suffix, jar, expected in (("test.base", "base.jar", 1), ("/dep.jar", "dep.jar", 2)):
            row, = [item for item in data["artifacts"] if item["origin"].endswith(suffix)]
            if not any(path.endswith("/" + jar) for path in row["sources"]) or row["compile_outcomes"].get("code_reused", {}).get("tasks") != expected:
                raise RuntimeError(f"Wrong reuse attribution for {jar} in {row}")

    def check(self):
        self.setup()
        raw = self.root / "raw.bin"
        verified = self.root / "verified.bin"
        read = f"-J-Dsvm.roteCode.read={verified}"
        self.build("capture", (3, 0, 0), f"-J-Dsvm.roteCode.write={raw}")
        self.build("verify", (3, 3, 0), f"-J-Dsvm.roteCode.read={raw}", "-J-Dsvm.roteCode.verify=true",
                   f"-J-Dsvm.roteCode.write={verified}")
        # The cross-JAR relocation must carry the callee binding independently of the graph hash.
        digest = hashlib.sha256((self.libs / "base.jar").read_bytes()).hexdigest().encode()
        archive = verified.read_bytes()
        target = re.compile(rb"Lbase/Arithmetic;\.mix\(I\)I..jar/[0-9a-f]{64}/(" + digest + rb")/test\.base/", re.S)
        binding = target.search(archive, archive.index(b"Ldep/Caller;.compute(I)I"))
        if not binding:
            raise RuntimeError("Missing artifact-bound direct call")
        self.libs = Path(shutil.copytree(self.libs, self.root / "relocated"))
        self.application(17)
        self.build("reuse", (0, 0, 3), read, "-H:+PrintMethodFlowProfile")
        # With unchanged machine code, graph and options, a mismatched direct call must still
        # force the caller through a fresh compilation. Both leaves remain reusable.
        stale = self.root / "stale-call.bin"
        stale.write_bytes(archive[:binding.start(1)] + b"0" * len(digest) + archive[binding.end(1):])
        self.build("rebind", (0, 0, 2), f"-J-Dsvm.roteCode.read={stale}")
        self.build("options", (0, 0, 1), read, "-H:ReduceImplicitExceptionStackTraceInformationIncludes=dep.")
        # Keep every class byte unchanged and generate fresh, valid declarations. Only the
        # independent leaf should survive the changed JAR, including in the unchanged caller JAR.
        with zipfile.ZipFile(self.libs / "base.jar", "a") as jar:
            jar.writestr("revision", b"2")
        (self.libs / "base-rote-index.jar").unlink()
        self.jdk("java", "-jar", self.producer, self.libs / "base.jar")
        self.build("repacked", (0, 0, 1), read)
        with zipfile.ZipFile(self.libs / "dep.jar", "a") as jar:
            jar.writestr("revision", b"2")
        self.build("stale", (0, 0, 0), read)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap")
    args = parser.parse_args()
    if os.name == "nt" and "ELIDE_VCVARS" in os.environ:
        env = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
        for line in env.splitlines():
            key, sep, value = line.partition("=")
            if key and sep:
                os.environ[key] = value
    with tempfile.TemporaryDirectory(prefix="rote-dependency-code-") as temp:
        Fixture(args.home.resolve(strict=True), Path(temp), args.parallelism, args.heap).check()


if __name__ == "__main__":
    main()
