#!/usr/bin/env python3
"""Generate and verify experimental Native Image parser archives for a staged SDK."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def generate(home, work, retain, parallelism):
    windows = sys.platform == "win32"
    builder = home / "bin" / ("native-image.cmd" if windows else "native-image")
    archive = work / ("parser-locals.bin" if retain else "parser.bin")
    options = [str(builder), "-Ob", "-H:+UnlockExperimentalVMOptions",
               "-H:+ReportUnsupportedElementsAtRuntime",
               "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,"
               "com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version"]
    if retain:
        options.extend(["-H:+RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime"])
    if parallelism:
        options.append(f"--parallelism={parallelism}")
    options.append("-H:-UnlockExperimentalVMOptions")
    for mode in ("write", "verify", "read"):
        image = work / mode
        image.mkdir()
        flags = [f"-J-Dsvm.graphCache.{'write' if mode == 'write' else 'read'}={archive}",
                 "-J-Dsvm.graphCache.trace=true"]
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
    parser.add_argument("--profile", choices=["default", "locals", "both"], default="both")
    parser.add_argument("--parallelism", type=int)
    args = parser.parse_args()
    home = args.sdk.resolve(strict=True)
    dest = args.output or home / "lib" / "svm" / "rote"
    with tempfile.TemporaryDirectory() as temp:
        archives = []
        for profile in ("default", "locals"):
            if args.profile in (profile, "both"):
                work = Path(temp) / profile
                work.mkdir()
                archives.append(generate(home, work, profile == "locals", args.parallelism))
        for archive in archives:
            install(archive, dest)


if __name__ == "__main__":
    main()
