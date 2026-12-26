#!/usr/bin/env python3
"""Finish each SDK's graphs and attach the merged Maven facts to every standard distribution."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from functools import lru_cache
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
STAGE = runpy.run_path(str(HERE / "stage-language-repos.py"))
PREFIX = "META-INF/rote/"
TARGETS = ("x86_64-unknown-linux-gnu", "aarch64-unknown-linux-gnu", "arm64-apple-macos11", "x86_64-pc-windows-msvc")
PLATFORMS = ("linux-amd64", "linux-aarch64", "macos-aarch64", "windows-amd64")
EXPORTS = ["--add-modules=jdk.graal.compiler,jdk.internal.vm.ci",
           "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta=ALL-UNNAMED",
           *(f"--add-exports=jdk.graal.compiler/jdk.graal.compiler.{pkg}=ALL-UNNAMED"
             for pkg in ("bytecode", "core.common.type", "debug", "nodes", "nodes.calc", "graph", "graph.iterators"))]


def producer_sources():
    # Compile the same bounded graph builders used to check live bytecode.
    flow = HERE.parents[1] / "substratevm/src/com.oracle.graal.pointsto/src/com/oracle/graal/pointsto/flow"
    return [HERE / "RoteMethods.java", *(flow / (name + ".java") for name in
                                        ("RoteValueGraph", "RoteAccessRecipe", "RoteLoopRecipe", "RoteFlowRecipe"))]


def add(archive, name, data):
    entry = zipfile.ZipInfo(name, date_time=(2000, 1, 1, 0, 0, 0))
    archive.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)


def specialize(portable, triple, llvm):
    return subprocess.check_output([llvm / "opt", f"-mtriple={triple}", "-passes=default<O2>",
                                    "-module-summary", "-module-hash", "-verify-each", "-o", "-"], input=portable)


def finish(pack, binding, ir, llvm):
    """Assemble the original expression once, then specialize the same bytes for each target."""
    with zipfile.ZipFile(pack, "a") as archive:
        if "artifact" in binding:
            # JPMS would otherwise give both versioned classifiers the binary's module name.
            module = "Manifest-Version: 1.0\r\nAutomatic-Module-Name: dev.elide.rote.methods.a\r\n "
            add(archive, "META-INF/MANIFEST.MF", (module + binding["artifact"] + "\r\n\r\n").encode("ascii"))
        graphs = archive.read(PREFIX + "graphs.tsv")
        count = graphs.count(b"\n")
        templates = archive.read(PREFIX + "templates.bin")
        flows = archive.read(PREFIX + "flows.bin")
        functions = archive.read(PREFIX + "functions.jsonl")
        # More than one SDK source may name the same class. Each unique symbol
        # must resolve to one graph with the same calling convention.
        signatures = {(symbol, desc) for _, _, _, desc, symbol in map(json.loads, functions.splitlines())}
        definitions = {tuple(line.split("\t", 2)[:2]) for line in graphs.decode("ascii").splitlines()}
        if signatures != definitions or len(definitions) != count:
            raise ValueError(f"Inconsistent scalar index in {pack}")
        if count != ir.count(b"define ") or (pack.suffix == ".zip" and not count):
            raise ValueError(f"Incomplete graph lowering in {pack}")
        files = {}
        if count:
            portable = subprocess.check_output([llvm / "llvm-as", "-o", "-"], input=ir)
            files["portable"] = portable
            for triple in TARGETS:
                files[triple] = specialize(portable, triple, llvm)
            for name, data in files.items():
                # Darwin writes a bitcode wrapper with a different magic.
                if not data.startswith((b"BC\xc0\xde", b"\xde\xc0\x17\x0b")):
                    raise ValueError(f"Missing LLVM bitcode for {name}")
                add(archive, PREFIX + name + ".bc", data)
        manifest = {"format": "rote-jvm-methods-v1", "release": 25, **binding, "graphs": count,
                    "graphFormat": "graal-scalar-v2", "llvm": llvm_version(llvm),
                    "analysisFormat": "scalar-return-v2", "graphDigest": hashlib.sha256(graphs).hexdigest(),
                    "templates": hashlib.sha256(templates).hexdigest(), "templateFormat": "graal-method-v1",
                    "flows": hashlib.sha256(flows).hexdigest(), "flowFormat": "graal-flow-v1",
                    "functions": hashlib.sha256(functions).hexdigest(), "thinLTO": list(TARGETS) if count else [],
                    "bitcode": {name: hashlib.sha256(data).hexdigest() for name, data in files.items()}}
        add(archive, PREFIX + "manifest.json", (json.dumps(manifest, sort_keys=True) + "\n").encode())
        return count


@lru_cache(maxsize=1)
def llvm_version(llvm):
    version = subprocess.check_output([llvm / "opt", "--version"], text=True)
    return next(line.strip() for line in version.splitlines() if "LLVM version" in line)


def generate(sdk, llvm, work, binaries, platforms):
    """Use one JVM per pass regardless of the number of JARs and SDK targets."""
    java = sdk / "bin/java"
    subprocess.run([sdk / "bin/javac", "-proc:none", *EXPORTS, "-d", work, *producer_sources(),
                    HERE / "RoteGraphs.java"], check=True)
    if binaries:
        subprocess.run([java, "-Xmx768m", *EXPORTS, "-cp", work, "RoteMethods", "--jars", *binaries], check=True)
    packs = {p.with_name(p.stem + "-rote-methods.jar"): {"artifact": STAGE["sha256"](p)} for p in binaries}
    for path in platforms:
        pin = path.with_suffix(".platform").read_text().strip()
        if not re.fullmatch("[0-9a-f]{64}", pin):
            raise ValueError(f"Invalid SDK catalog for {path}")
        packs[path] = {"platform": pin}
    subprocess.run([java, "-ea", "-XX:+UnlockExperimentalVMOptions", "-XX:+EnableJVMCI", *EXPORTS,
                    "-cp", work, "RoteGraphs", work, *packs], check=True)
    total = 0
    for i, (pack, binding) in enumerate(packs.items(), 1):
        count = finish(pack, binding, (work / f"{i}.ll").read_bytes(), llvm)
        total += count
        if count:
            print(f"{pack.name}: {count} graphs, portable and {len(TARGETS)} targeted modules")
        if "artifact" in binding:
            STAGE["checksums"](pack)
    print(f"Rote: {len(binaries)} JARs and {len(platforms)} SDKs, {total} scalar graphs", flush=True)


def bundle(archive, pack, maven):
    """Keep the platform's original tar members, including permissions, links and extended headers."""
    root = pack.stem + ("/Contents/Home" if pack.stem.endswith("-macos-aarch64") else "") + "/lib/svm/rote/"
    files = {root + "sdk-methods.zip": pack, **{root + "maven/" + k: v for k, v in maven.items()}}
    pin = pack.with_suffix(".platform").read_bytes()
    with tempfile.TemporaryDirectory(dir=archive.parent) as directory:
        work = Path(directory)
        result = work / archive.name
        if archive.suffix == ".zip":
            shutil.copyfile(archive, result)
            with zipfile.ZipFile(result, "a") as output:
                if output.read(root + "platform") != pin or set(files).intersection(output.namelist()):
                    raise ValueError(f"Unexpected Rote contents in {archive}")
                for name, path in files.items():
                    output.write(path, name, compress_type=zipfile.ZIP_STORED)
        else:
            raw = work / "sdk.tar"
            gzip = [shutil.which("pigz"), "-p", "4"] if shutil.which("pigz") else ["gzip"]
            with raw.open("wb") as stream:
                subprocess.run([*gzip, "-dc", archive], stdout=stream, check=True)
            with tarfile.open(raw, "r:") as output:
                if output.extractfile(root + "platform").read() != pin or set(files).intersection(output.getnames()):
                    raise ValueError(f"Unexpected Rote contents in {archive}")
            with tarfile.open(raw, "a") as output:
                for name, path in files.items():
                    output.add(path, arcname=name, recursive=False)
            with result.open("wb") as stream:
                subprocess.run([*gzip, "-nc", raw], stdout=stream, check=True)
        result.replace(archive)
        Path(str(archive) + ".sha256").write_text(STAGE["sha256"](archive) + "  " + archive.name + "\n")


def assemble(repo, version, inputs, llvm, editions):
    dist = repo / "dist"
    pairs = []
    for edition in editions:
        for platform in PLATFORMS:
            stem = f"graalvm-{edition}-{version}-{platform}"
            archive = dist / (stem + (".zip" if platform.startswith("windows") else ".tar.gz"))
            pairs.append((archive, inputs / (stem + ".zip")))
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        sdk = work / f"graalvm-ce-{version}-linux-amd64"
        subprocess.run(["tar", "-xzf", dist / (sdk.name + ".tar.gz"), "-C", work], check=True)
        binaries = STAGE["stage_indexes"](repo, version, sdk)
        generate(sdk, llvm, work, binaries, [pack for _, pack in pairs])
        maven = {path.relative_to(repo).as_posix(): path for binary in binaries
                 for path in (binary.with_name(binary.stem + "-rote-index.jar"), binary.with_name(binary.stem + "-rote-methods.jar"))}
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda pair: bundle(*pair, maven), pairs))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", type=Path)
    parser.add_argument("version")
    parser.add_argument("inputs", type=Path)
    parser.add_argument("--ce-only", action="store_true")
    args = parser.parse_args()
    assemble(args.stage / args.version, args.version, args.inputs, args.inputs / "bin", ["ce"] if args.ce_only else ["ce", "ee"])
