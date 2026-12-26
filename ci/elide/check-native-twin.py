#!/usr/bin/env python3
"""Probe reentrant native calls with staged .11 JS and Python JARs. Requires JDK 25 and a C compiler."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jdk", type=Path)
    parser.add_argument("repo", type=Path, help="local Maven repository containing the staged release")
    parser.add_argument("version")
    parser.add_argument("--native", action="store_true", help="also compile and run the test as a native image")
    parser.add_argument("--ctypes", action="store_true", help="also run the platform control with Python's ctypes extension")
    parser.add_argument("--bci", action="store_true", help="use the JS bytecode interpreter with lazy translation requested")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    tools = args.jdk.resolve() / "bin"
    windows = sys.platform == "win32"
    version = args.version
    jars = []
    for artifact in (
        "polyglot/polyglot", "sdk/collections", "sdk/word", "sdk/nativeimage", "truffle/truffle-api",
        "truffle/truffle-runtime", "truffle/truffle-compiler", "python/python-language", "python/python-resources",
        "js/js-language", "regex/regex", "tools/profiler-tool", "shadowed/icu4j", "shadowed/xz", "shadowed/json",
        "truffle/truffle-nfi", "truffle/truffle-nfi-libffi",
    ):
        jar = args.repo.resolve() / "org/graalvm" / artifact / version / f"{Path(artifact).name}-{version}.jar"
        if not jar.is_file():
            parser.error(f"Missing {jar}")
        jars.append(str(jar))

    with tempfile.TemporaryDirectory() as folder:
        out = Path(folder)
        library = out / ("twin.dll" if windows else "libtwin.dylib" if sys.platform == "darwin" else "libtwin.so")
        src = here / "native-twin.c"
        if windows:
            command = ["cl", "/nologo", "/LD", "/O2", src, f"/Fe:{library}"]
        else:
            command = [os.environ.get("CC", "cc"), "-std=c11", "-O2", "-fPIC",
                       "-dynamiclib" if sys.platform == "darwin" else "-shared", src, "-o", library]
        subprocess.run(command, cwd=out, check=True)
        cp = os.pathsep.join([str(out), *jars])
        subprocess.run([tools / "javac", "-proc:none", "-cp", cp, "-d", out, here / "NativeTwinProbe.java"], check=True)

        def check(launcher):
            subprocess.run([*launcher, library], cwd=out, check=True, timeout=240)
            if args.ctypes:
                for child in ("false", "true"):
                    subprocess.run([*launcher, library, child], cwd=out, check=True, timeout=240)

        options = ["-Djdk.virtualThreadScheduler.parallelism=1", "-Djdk.virtualThreadScheduler.maxPoolSize=1"]
        if args.bci:
            options.extend(["-Dpolyglot.js.bci=true", "-Dpolyglot.js.lazy-translation=true"])
        access = "--enable-native-access=ALL-UNNAMED"
        check([tools / "java", access, *options, "-cp", cp, "NativeTwinProbe"])
        if args.native:
            native_image = tools / ("native-image.cmd" if windows else "native-image")
            subprocess.run([native_image, "-Ob", access, "--features=NativeTwinProbe$Registration",
                            "-cp", cp, "-o", "probe", "NativeTwinProbe"], cwd=out, check=True)
            check([out / ("probe.exe" if windows else "probe"), *options])


if __name__ == "__main__":
    main()
