#!/usr/bin/env python3
"""Generate and verify experimental Native Image graph archives for a staged SDK."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def generate(home, work, profile, parallelism, optimized, owners):
    windows = sys.platform == "win32"
    builder = home / "bin" / ("native-image.cmd" if windows else "native-image")
    stage = "encoded" if optimized else "parser"
    archive = work / (stage + ("" if profile == "default" else "-" + profile) + ".bin")
    options = [str(builder), "-Ob", "-H:+UnlockExperimentalVMOptions",
               "-H:+ReportUnsupportedElementsAtRuntime",
               "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,"
               "com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version"]
    if profile != "default":
        options.extend(["-H:+RuntimeClassLoading", "-H:+GraalJITCompileAtRuntime" if profile == "jit" else "-H:-GraalJITCompileAtRuntime"])
    if parallelism:
        options.extend([f"--parallelism={parallelism}", f"-J-XX:ActiveProcessorCount={parallelism}"])
    options.append("-H:-UnlockExperimentalVMOptions")
    for mode in ("write", "verify", "read"):
        image = work / mode
        image.mkdir()
        flags = [f"-J-Dsvm.graphCache.{'write' if mode == 'write' else 'read'}={archive}",
                 "-J-Dsvm.graphCache.trace=true"]
        if mode == "write" and owners:
            flags.append(f"-J-Dsvm.graphCache.owners={owners}")
        if optimized:
            flags.append("-J-Dsvm.graphCache.optimized=true")
        if mode == "verify":
            flags.append("-J-Dsvm.graphCache.verify=true")
        command = [*options, *flags, "com.sun.tools.javac.Main", "javac"]
        print(f"{archive.name} {mode}", flush=True)
        run = subprocess.run(command, cwd=image, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, errors="replace")
        print(run.stdout, flush=True)
        run.check_returncode()
        summary = re.search(r"^Platform graph cache entries=.*", run.stdout, re.MULTILINE)
        counter = {"write": "entries", "verify": "verified", "read": "skipped"}[mode]
        if not summary or not re.search(rf"\b{counter}=[1-9]\d*\b", summary[0]):
            raise RuntimeError(f"No {counter} reported for {archive.name}")
        if optimized and "stage=optimized" not in summary[0]:
            raise RuntimeError(f"Expected optimized graphs for {archive.name}")
        compiler = image / ("javac.exe" if windows else "javac")
        subprocess.run([str(compiler), f"-Djava.home={home}", "-version"], cwd=image, check=True)
    return archive


def install(archive, dest):
    dest.mkdir(parents=True, exist_ok=True)
    target = dest / archive.name
    with tempfile.NamedTemporaryFile(dir=dest, delete=False) as temp:
        staged = Path(temp.name)
    try:
        staged.write_bytes(archive.read_bytes())
        staged.chmod(0o644)
        os.replace(staged, target)
    finally:
        staged.unlink(missing_ok=True)
    print(f"Installed {target} ({target.stat().st_size:,} bytes)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path, help="GraalVM home containing the experimental builder")
    parser.add_argument("--output", type=Path, help="Destination directory, defaults to SDK/lib/svm/rote")
    parser.add_argument("--owners", type=Path, help="Rote declaration projection for recording")
    parser.add_argument("--profile", choices=["default", "locals", "jit", "both", "all"], default="both")
    parser.add_argument("--optimized", action="store_true", help="Store the final encoding after host optimizations")
    parser.add_argument("--parallelism", type=int)
    args = parser.parse_args()
    if sys.platform == "win32" and "ELIDE_VCVARS" in os.environ:
        # The packaging step runs after the mx process that initialized MSVC has exited.
        env = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
        for row in env.splitlines():
            key, sep, value = row.partition("=")
            if key and sep:
                os.environ[key] = value
    home = args.sdk.resolve(strict=True)
    dest = args.output or home / "lib" / "svm" / "rote"
    with tempfile.TemporaryDirectory() as temp:
        archives = []
        for profile in ("default", "locals", "jit"):
            if args.profile in (profile, "all") or (args.profile == "both" and profile != "jit"):
                work = Path(temp) / profile
                work.mkdir()
                archives.append(generate(home, work, profile, args.parallelism, args.optimized, args.owners))
        for archive in archives:
            install(archive, dest)


if __name__ == "__main__":
    main()
