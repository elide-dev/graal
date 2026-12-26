#!/usr/bin/env python3
"""Verify opt-in graph reuse across application edits, class path conflicts and stale Rote indexes."""

import argparse
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile
import zipfile


EXE = ".exe" if os.name == "nt" else ""


class Fixture:
    def __init__(self, home, root):
        self.bin = home / "bin"
        self.root = root
        self.producer = home / "lib/svm/rote-javac.jar"

    def jdk(self, tool, *args):
        subprocess.run([self.bin / (tool + EXE), *args], cwd=self.root, check=True)

    def dependency(self, name, owner, factor, *, sibling=False, stale=False):
        source = self.root / (owner + ".java")
        source.write_text(f"""package dep;
            public final class {owner} {{
                private int value;
                public {owner}(int value) {{ this.value = value; }}
                public int get() {{ return value; }}
                public static class Parent {{ int value; }}
                public static final class Child extends Parent {{
                    public Child(int value) {{ this.value = value; }}
                    public int inherited() {{ return value; }}
                }}
                public static int apply(int value) {{ return value * {factor} + 1; }}
            }}
        """)
        classes = self.root / name
        # Replacing only the class bytes deliberately leaves generation 1's metadata in place.
        options = ["-proc:none"] if stale else []
        self.jdk("javac", *options, "-d", classes, source)
        if not (classes / "META-INF/rote/facts.json").is_file():
            raise RuntimeError(f"No javac facts for {name}")
        archive = self.root / (name + ".jar")
        self.jdk("jar", "cf", archive, "-C", classes, "dep" if sibling else ".")
        if sibling and not stale:
            self.jdk("java", "-jar", self.producer, archive)
        with zipfile.ZipFile(archive) as jar:
            if ("META-INF/rote/facts.json" in jar.namelist()) == sibling:
                raise RuntimeError(f"Wrong Rote location for {archive}")
        return archive.name

    def setup(self):
        self.dependency("embedded", "Embedded", 2)
        self.dependency("sibling", "Sibling", 3, sibling=True)
        self.dependency("first", "Choice", 4)
        self.dependency("second", "Choice", 5)

    def application(self, revision):
        if revision == "stale":
            self.dependency("embedded", "Embedded", 20, stale=True)
            self.dependency("sibling", "Sibling", 30, sibling=True, stale=True)
        # Both versions of Choice are indexed. In the warm build, the version that was absent
        # in the cold build shadows the old one. Neither version may replay its cached graph.
        choices = {"cold": ["first.jar"], "warm": ["second.jar", "first.jar"], "stale": ["second.jar"]}
        paths = ["app", "embedded.jar", "sibling.jar", *choices[revision]]
        owners = ["Embedded", "Sibling", "Choice"]
        if revision != "cold":
            owners.reverse()
            paths[1:3] = reversed(paths[1:3])
        cp = os.pathsep.join(paths)
        source = self.root / "Runner.java"
        calls = ' + "/" + '.join(f"dep.{owner}.apply(args.length)" for owner in owners)
        calls += ' + "/" + new dep.Embedded(args.length).get() + "/" + new dep.Sibling(args.length + 1).get()'
        calls += ' + "/" + new dep.Embedded.Child(args.length + 2).inherited()'
        source.write_text(f"""public class Runner {{
            public static void main(String[] args) {{ System.out.println("{revision} " + {calls}); }}
        }}""")
        self.jdk("javac", "-cp", cp, "-d", "app", source)
        expected = {"cold": "cold 5/7/9", "warm": "warm 11/7/5", "stale": "stale 11/61/41"}[revision] + "/2/3/4"
        reference = subprocess.check_output([self.bin / ("java" + EXE), "-cp", cp, "Runner", "a", "b"],
                                            cwd=self.root, text=True).strip()
        if reference != expected:
            raise RuntimeError(f"Unexpected JVM output {reference!r}, expected {expected!r}")
        return cp, expected

    def build(self, revision, parallelism, heap, dependencies_only=False):
        cp, expected = self.application(revision)
        builder = self.bin / ("native-image.cmd" if os.name == "nt" else "native-image")
        output = self.root / revision
        output.mkdir()
        command = [builder, "-Ob", f"--parallelism={parallelism}", f"-J-XX:ActiveProcessorCount={parallelism}",
                   "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true", f"-J-Dsvm.rote.cacheDir={self.root / 'cache'}"]
        if revision == "warm":
            # A public reachability feature and a new temporary path must not invalidate
            # the entire set of SDK bodies. The hosted method inputs still have to match.
            feature = self.root / "MetadataFeature.java"
            feature.write_text("""import org.graalvm.nativeimage.hosted.Feature;
                import org.graalvm.nativeimage.hosted.RuntimeReflection;
                public class MetadataFeature implements Feature {
                    public void beforeAnalysis(BeforeAnalysisAccess access) {
                        RuntimeReflection.register(Runner.class);
                    }
                }""")
            self.jdk("javac", "-proc:none", "--add-modules", "org.graalvm.nativeimage", "-cp", cp, "-d", "app", feature)
            scratch = self.root / "warm-scratch"
            scratch.mkdir()
            command += ["--gc=serial", "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading",
                        "--features=MetadataFeature", f"-H:TempDirectory={scratch}",
                        "-H:-GraalJITCompileAtRuntime", "-H:ReduceImplicitExceptionStackTraceInformationIncludes=dep.",
                        "-H:-UnlockExperimentalVMOptions"]
            if (self.bin.parent / "lib/svm/rote/code-Ob-fp.bin").is_file():
                arch = {"x86_64": "haswell", "amd64": "haswell", "arm64": "armv8.1-a", "aarch64": "armv8.1-a"}[platform.machine().lower()]
                command += ["-march=" + arch, "-H:+UnlockExperimentalVMOptions", "-H:+PreserveFramePointer", "-H:-UnlockExperimentalVMOptions"]
        if heap:
            command.append(f"-J-Xmx{heap}")
        command += ["-cp", cp, "-o", str(output / "runner"), "Runner"]
        print(f"Building Rote dependency probe ({revision})", flush=True)
        run = subprocess.run(command, cwd=self.root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, errors="replace")
        print(run.stdout, flush=True)
        run.check_returncode()
        code = re.search(r"^Rote machine code .* reused=[1-9]\d* ", run.stdout, re.M)
        graphs = re.search(r"^Platform graph cache entries=.* skipped=[1-9]\d* .*stage=optimized", run.stdout, re.M)
        if dependencies_only:
            if code or graphs:
                raise RuntimeError("Unexpected platform reuse without a matching SDK profile")
        elif not code:
            raise RuntimeError(f"No automatic SDK code reuse in {revision}")
        elif not graphs:
            raise RuntimeError(f"No automatic SDK graph reuse in {revision}")
        for name in ("embedded", "sibling"):
            if revision == "stale":
                pattern = rf"^Rote dependency ignored .*{name}\.jar \(Stale Rote binary binding\)"
            elif revision == "cold":
                pattern = rf"^Rote dependency .*{name}\.jar captured=2 skipped=0 "
            else:
                pattern = rf"^Rote dependency .*{name}\.jar captured=0 skipped=2 "
            if not re.search(pattern, run.stdout, re.M):
                raise RuntimeError(f"Missing {revision} Rote evidence for {name}.jar")
        if revision == "warm" and re.search(r"^Rote dependency .*(first|second)\.jar .*skipped=[1-9]", run.stdout, re.M):
            raise RuntimeError("Ambiguous declaration replayed")
        if any(path.suffix.lower() in (".so", ".dll", ".dylib", ".nil") for path in output.iterdir()):
            raise RuntimeError("Unexpected runtime library in the standalone probe")
        isolated = self.root / ("standalone-" + revision)
        isolated.mkdir()
        binary = isolated / ("runner" + EXE)
        shutil.copy2(output / binary.name, binary)
        actual = subprocess.check_output([binary, "a", "b"], cwd=isolated, text=True, timeout=30).strip()
        if actual != expected:
            raise RuntimeError(f"Unexpected {revision} executable output {actual!r}, expected {expected!r}")
        print(f"Verified {actual}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--dependencies-only", action="store_true", help="Check an SDK with declarations and no default profile")
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap")
    args = parser.parse_args()
    if os.name == "nt" and "ELIDE_VCVARS" in os.environ:
        env = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
        for line in env.splitlines():
            key, sep, value = line.partition("=")
            if key and sep:
                os.environ[key] = value
    with tempfile.TemporaryDirectory(prefix="rote-dependencies-") as temp:
        fixture = Fixture(args.home.resolve(strict=True), Path(temp))
        fixture.setup()
        for revision in ("cold", "warm", "stale"):
            fixture.build(revision, args.parallelism, args.heap, args.dependencies_only)


if __name__ == "__main__":
    main()
