#!/usr/bin/env python3
"""Build two revisions with Elide's LLVM backend and exercise its local or SDK object cache."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


PROBE = """import java.util.ArrayList;
public class LLVMCacheProbe {
    static int parse(String s) {
        try { return Integer.parseInt(s); }
        catch (NumberFormatException ex) { return -7; }
    }
    public static void main(String[] args) {
        var roots = new ArrayList<String>();
        for (int i = 0; i < 120000; i++) roots.add("live" + i);
        System.gc();
        int result = parse(args[0]) * REVISION + parse("invalid");
        System.out.println(roots.get(104729) + "-" + result);
    }
}
"""


def check_cache(sdk, directory):
    jar = sdk / "lib/svm/tools/llvm-backend/builder/svm-llvm.jar"
    source = Path(__file__).resolve().with_name("LLVMObjectCacheCheck.java")
    subprocess.run([sdk / "bin/javac", "-cp", jar, "-d", ".", source], cwd=directory, check=True)
    subprocess.run([sdk / "bin/java", "-Dsvm.rote.cacheDir=cache-check", "-cp", os.pathsep.join([str(jar), "."]),
                    "com.oracle.svm.core.graal.llvm.LLVMObjectCacheCheck"], cwd=directory, check=True)


def build(args, work, revision, cache):
    directory = work / str(revision)
    directory.mkdir()
    java = args.sdk / "bin"
    source = directory / "LLVMCacheProbe.java"
    source.write_text(PROBE.replace("REVISION", str(revision)), encoding="utf-8")
    subprocess.run([java / "javac", source], check=True, cwd=directory)
    command = [java / "native-image", "-J-Dllvm.bin.dir=" + str(args.llvm_bin),
               "-J-Dsvm.rote.cacheDir=" + str(cache), "-J-Dsvm.llvmCache=true", "-J-Dsvm.llvmCache.trace=true",
               f"--parallelism={2 if revision == 1 else 1}", "-J-XX:ActiveProcessorCount=2",
               "--tool:bitcode-backend", "-O" + args.optimize, "-cp", ".", "-o", "probe", "LLVMCacheProbe"]
    result = subprocess.run(command, cwd=directory, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace")
    print(result.stdout, flush=True)
    result.check_returncode()
    match = re.search(r"^LLVM object cache batches=(\d+) hits=(\d+) sdk_hits=(\d+) methods=(\d+) reused=(\d+)$",
                      result.stdout, re.MULTILINE)
    if not match or re.search("^error:", result.stdout, re.MULTILINE):
        raise RuntimeError("Missing LLVM object reuse metrics or unexpected LLVM diagnostics")
    batches, hits, sdk_hits, methods, reused = map(int, match.groups())
    if revision > 1:
        if not (0 < hits < batches and 0 < reused < methods):
            raise RuntimeError("Expected both reused code and freshly compiled application code")
        if args.install and not sdk_hits:
            raise RuntimeError("No object was read from the SDK")
    # Run with just the executable in a different directory, including an exception and a GC.
    isolated = work / ("run" + str(revision))
    isolated.mkdir()
    binary = isolated / "probe"
    shutil.copy2(directory / "probe", binary)
    value = subprocess.check_output([binary, "19"], cwd=isolated, text=True, timeout=30).strip()
    if value != f"live104729-{19 * revision - 7}":
        raise RuntimeError(f"Unexpected application result {value!r}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--llvm-bin", type=Path, required=True)
    parser.add_argument("--install", action="store_true", help="Seed the staged SDK, then read it with an empty user cache")
    parser.add_argument("-O", "--optimize", choices=("b", "2", "3"), default="b")
    args = parser.parse_args()
    args.sdk = args.sdk.resolve(strict=True)
    args.llvm_bin = args.llvm_bin.resolve(strict=True)
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        check_cache(args.sdk, work)
        cache = work / "cache"
        build(args, work, 1, cache)
        if args.install:
            seed = args.sdk / "lib/svm/rote/llvm-v1"
            seed.mkdir(parents=True, exist_ok=True)
            for obj in (cache / "graalvm/native-image/llvm-v1").glob("*"):
                if re.fullmatch("[0-9a-f]{64}", obj.name):
                    with tempfile.NamedTemporaryFile(dir=seed, delete=False) as out:
                        staged = Path(out.name)
                    try:
                        shutil.copyfile(obj, staged)
                        staged.chmod(0o644)
                        os.replace(staged, seed / obj.name)
                    finally:
                        staged.unlink(missing_ok=True)
            cache = work / "empty"
        build(args, work, 2, cache)


if __name__ == "__main__":
    main()
