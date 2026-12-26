#!/usr/bin/env python3
"""Check staging of native declaration classifiers using temporary Maven repositories."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


VERSION = "25.7.0-test"
REPOSITORIES = {
    "graaljs": ("js/js-language", "polyglot/js", "polyglot/js-community"),
    "graalpython": ("python/python-language", "python/python-resources", "polyglot/python", "polyglot/python-community"),
    "replay": ("truffle/truffle-replay", "tools/dap-tool", "tools/chromeinspector-tool"),
}
COMMON = ("polyglot/polyglot", "sdk/collections")


def artifact(root, coordinate):
    name = Path(coordinate).name
    return root / VERSION / "org/graalvm" / coordinate / VERSION / f"{name}-{VERSION}.jar"


def populate(root, payload):
    for coordinate in [*COMMON, *(name for coords in REPOSITORIES.values() for name in coords)]:
        binary = artifact(root, coordinate)
        binary.parent.mkdir(parents=True)
        dependency = "sdk/collections" if coordinate == "polyglot/polyglot" else "polyglot/polyglot"
        group, identifier = dependency.split("/")
        row = "" if coordinate == "sdk/collections" else (
            f"<dependency><groupId>org.graalvm.{group}</groupId><artifactId>{identifier}</artifactId>"
            f"<version>{VERSION}</version></dependency>")
        binary.with_suffix(".pom").write_text(f"<project><dependencies>{row}</dependencies></project>")
        if coordinate.startswith("polyglot/") and coordinate != "polyglot/polyglot":
            continue
        with zipfile.ZipFile(binary, "w") as jar:
            if coordinate != "python/python-resources":
                jar.writestr("Probe.class", payload)
            jar.writestr("META-INF/resources/merged.bin", coordinate.encode())
        binary.with_suffix(".module").write_text("{}")
        binary.with_name(binary.stem + "-sources.jar").write_bytes(b"ignored")
        binary.with_name(binary.stem + "-javadoc.jar").write_bytes(b"ignored")


def test(sdk, work, *, index_enabled):
    source = work / "Probe.java"
    source.write_text("final class Probe { int answer() { return 42; } }")
    javac = sdk / "bin" / ("javac.exe" if os.name == "nt" else "javac")
    subprocess.run([javac, "-proc:none", source], cwd=work, check=True)
    stage = work / "stage"
    populate(stage, (work / "Probe.class").read_bytes())
    originals = {path: path.read_bytes() for path in stage.rglob("*") if path.is_file()}
    script = Path(__file__).with_name("stage-language-repos.py")
    options = ["--rote-sdk", sdk] if index_enabled else []
    subprocess.run([sys.executable, script, stage, VERSION, *options], check=True)
    if not index_enabled and any(stage.rglob("*-rote-index.jar*")):
        raise RuntimeError("Ordinary staging should not publish Rote classifiers")
    for file, data in originals.items():
        if file.read_bytes() != data:
            raise RuntimeError(f"Staging changed {file}")
    for repo, roots in REPOSITORIES.items():
        for coordinate in (*roots, *COMMON):
            main = artifact(stage, coordinate)
            target = artifact(stage / repo, coordinate)
            index = target.with_name(target.stem + "-rote-index.jar")
            if main.is_file() and not target.samefile(main):
                raise RuntimeError(f"Binary diverged in {repo} for {coordinate}")
            if not index_enabled or not main.is_file() or coordinate == "python/python-resources":
                if index.exists():
                    raise RuntimeError(f"Unexpected classifier for {coordinate}")
                continue
            if not index.samefile(main.with_name(index.name)):
                raise RuntimeError(f"Classifier diverged in {repo} for {coordinate}")
            with zipfile.ZipFile(index) as archive:
                data = json.loads(archive.read("META-INF/rote/facts.json"))
                if data["artifact"] != hashlib.sha256(main.read_bytes()).hexdigest() or set(data["declarations"]) != {"Probe|class"}:
                    raise RuntimeError(f"Incorrect binary identity in {index}")
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                digest = index.with_suffix(".jar." + algorithm)
                if not digest.samefile(main.with_name(digest.name)) or digest.read_text() != hashlib.new(algorithm, index.read_bytes()).hexdigest():
                    raise RuntimeError(f"Incorrect checksum for {index}")


if __name__ == "__main__":
    sdk = Path(sys.argv[1]).resolve(strict=True)
    with tempfile.TemporaryDirectory() as scratch:
        test(sdk, Path(scratch), index_enabled=False)
    if (sdk / "lib/svm/rote-javac.jar").is_file():
        with tempfile.TemporaryDirectory() as scratch:
            test(sdk, Path(scratch), index_enabled=True)
