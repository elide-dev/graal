#!/usr/bin/env python3
"""Check installed graph reuse with the optimizing Truffle runtime and no Ristretto."""

import argparse
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile


SOURCE = """\
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import org.graalvm.polyglot.Context;

public final class TruffleProbe extends RootNode {
    private static final boolean CHECK_BOUNDARY = Boolean.getBoolean("probe.checkBoundary");

    private static int excluded(int value) {
        com.oracle.truffle.api.CompilerAsserts.neverPartOfCompilation();
        return value;
    }

    private TruffleProbe() {
        super(null);
    }

    @Override
    public Object execute(VirtualFrame frame) {
        int value = (int) frame.getArguments()[0];
        if (value < 0) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
        }
        if (CHECK_BOUNDARY) {
            value = excluded(value);
        }
        return CompilerDirectives.inCompiledCode() ? value + 2 : value;
    }

    public static void main(String[] args) {
        String runtime = Truffle.getRuntime().getClass().getName();
        if (!runtime.equals("com.oracle.svm.truffle.api.SubstrateTruffleRuntime")) {
            throw new AssertionError(runtime);
        }
        try (Context context = Context.newBuilder().allowExperimentalOptions(true)
                        .option("engine.CompileImmediately", "true")
                        .option("engine.BackgroundCompilation", "false").build()) {
            context.enter();
            try {
                var target = new TruffleProbe().getCallTarget();
                for (int pass = 0; pass < 2; pass++) {
                    int result = 0;
                    for (int i = 0; i < 100 && result != 42; i++) {
                        result = (int) target.call(40);
                    }
                    // Exercise a boxed result outside the default Integer cache before invalidation.
                    if (result != 42 || (int) target.call(1000) != 1002 || (int) target.call(-1) != -1) {
                        throw new AssertionError("Truffle compilation or deoptimization failed");
                    }
                }
            } finally {
                context.leave();
            }
        }
        System.out.println("Truffle compiled, deoptimized and recompiled");
    }
}
"""


def classpath(mx_output=None, explicit=None, *, icu=False):
    if explicit:
        jars = [Path(name) for name in explicit.split(os.pathsep)]
    else:
        if not mx_output and os.environ.get("MX_ALT_OUTPUT_ROOT"):
            mx_output = Path(os.environ["MX_ALT_OUTPUT_ROOT"])
        root = Path(__file__).resolve().parents[2]
        jars = []
        resources = ("truffle-xz", "truffle-icu4j") if icu else ()
        for suite, names in (
            ("sdk", ("polyglot", "nativeimage", "collections", "word", "jniutils")),
            ("truffle", ("truffle-api", *resources, "truffle-runtime", "truffle-compiler")),
        ):
            dists = (mx_output / suite if mx_output else root / suite / "mxbuild") / "dists"
            for name in names:
                jar = dists / (name + ".jar")
                if not jar.is_file():
                    # Windows can lack the flat symlinks. Accept one unambiguous compliance tree.
                    matches = list(dists.glob("*/" + jar.name))
                    if len(matches) == 1:
                        jar = matches[0]
                jars.append(jar)
    return os.pathsep.join(str(jar.resolve(strict=True)) for jar in jars)


def indexed_classpath(home, root, explicit=None):
    # Index copies only. The installed or mx-built libraries must stay untouched.
    directory = root / "truffle"
    directory.mkdir()
    jars = []
    for name in classpath(explicit=explicit).split(os.pathsep):
        jar = Path(name)
        if jar.name.startswith(("truffle-api", "truffle-runtime")):
            jar = Path(shutil.copyfile(jar, directory / jar.name))
            subprocess.run([home / "bin/java", "-jar", home / "lib/svm/rote-javac.jar", jar], cwd=root, check=True)
        jars.append(str(jar))
    return os.pathsep.join(jars)


def prepare(home, root, name, cp):
    javac = home / "bin" / ("javac.exe" if os.name == "nt" else "javac")
    source = root / (name + ".java")
    source.write_text(SOURCE.replace("TruffleProbe", name), encoding="utf-8")
    subprocess.run([javac, "-proc:none", "-cp", cp, source], cwd=root, check=True)
    return str(root) + os.pathsep + cp


def check(args, root):
    binary = args.home.resolve(strict=True) / "bin"
    suffix = ".exe" if os.name == "nt" else ""
    cp = prepare(binary.parent, root, "TruffleProbe", classpath(args.mx_output, args.classpath, icu=args.monitored))
    command = [binary / ("native-image.cmd" if os.name == "nt" else "native-image"),
               "-Ob", "--gc=serial", "--initialize-at-build-time=TruffleProbe", f"--parallelism={args.parallelism}", f"-J-XX:ActiveProcessorCount={args.parallelism}",
               "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime"]
    if args.monitored:
        profiles = runpy.run_path(str(Path(__file__).with_name("precompute-graphs.py")))
        command.extend(profiles["frame_options"](monitored=True))
        command.append("-H:+SharedArenaSupport")
    command.extend(["-H:-UnlockExperimentalVMOptions", "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true"])
    if args.heap:
        command.append(f"-J-Xmx{args.heap}")
    if args.verify:
        command.extend(["-J-Dsvm.graphCache.verify=true", "-J-Dsvm.roteCode.verify=true"])
    command.extend(["-cp", cp, "-o", "probe", "TruffleProbe"])
    run = subprocess.run(command, cwd=root, text=True, errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(run.stdout, flush=True)
    run.check_returncode()
    if not re.search(r"^Platform graph archive .*[/\\]encoded-truffle\.bin loaded ", run.stdout, re.M):
        raise RuntimeError("Expected the installed Truffle graph archive")
    counter = "verified" if args.verify else "skipped"
    if not re.search(rf"^Platform graph cache entries=.* {counter}=[1-9]\d* .*stage=optimized", run.stdout, re.M):
        raise RuntimeError(f"No optimized AOT graphs {counter} with Truffle runtime compilation")
    code = "verified" if args.verify else "reused"
    if not re.search(rf"^Rote machine code .* {code}=[1-9]\d* ", run.stdout, re.M):
        raise RuntimeError(f"No SDK compilations {code} with Truffle runtime compilation")
    subprocess.run([root / ("probe" + suffix)], cwd=root, check=True, timeout=120)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path, help="GraalVM SDK with installed Rote archives")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--mx-output", type=Path, help="mx output directory containing sdk/dists and truffle/dists")
    source.add_argument("--classpath", help="Truffle API, runtime, compiler and SDK dependencies")
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap")
    parser.add_argument("--monitored", action="store_true", help="Check automatic selection with Elide monitoring, shared arenas and frame pointers")
    parser.add_argument("--verify", action="store_true", help="reparse and compare matching graphs instead of skipping")
    args = parser.parse_args()
    if os.name == "nt" and "ELIDE_VCVARS" in os.environ:
        env = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
        for line in env.splitlines():
            key, sep, value = line.partition("=")
            if key and sep:
                os.environ[key] = value
    with tempfile.TemporaryDirectory(prefix="rote-truffle-") as temp:
        check(args, Path(temp))


if __name__ == "__main__":
    main()
