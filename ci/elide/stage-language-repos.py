#!/usr/bin/env python3
"""Stage self-contained GraalJS, GraalPy and replay repositories from the final Maven tree."""

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def checksums(index):
    payload = index.read_bytes()
    for algorithm in ("md5", "sha1", "sha256", "sha512"):
        with index.with_suffix(".jar." + algorithm).open("x", encoding="ascii") as checksum:
            checksum.write(hashlib.new(algorithm, payload).hexdigest())


def stage_indexes(repo, version, sdk):
    """Attach a classifier to each final binary after native resources have been merged."""
    graalvm = repo / "org/graalvm"
    binaries = []
    for pom in sorted(graalvm.rglob("*.pom")):
        artifact = pom.parent.parent.name
        if pom.parent.name != version or pom.name != f"{artifact}-{version}.pom":
            continue
        binary = pom.with_suffix(".jar")
        if binary.is_symlink():
            raise ValueError(f"Unexpected link in the publication tree: {binary}")
        if not binary.is_file():
            continue  # POM-only coordinates
        with zipfile.ZipFile(binary) as jar:
            if not any(n.endswith(".class") and not n.startswith("META-INF/") and n != "module-info.class"
                       for n in jar.namelist()):
                continue  # Native resources and other data archives
            if len(jar.infolist()) > 32768:
                print(f"::warning::Skipping {binary}, too many members for the Rote reader")
                continue
        binaries.append(binary)

    required = {"js/js-language", "python/python-language", "polyglot/polyglot"}
    missing = required - {p.parent.parent.relative_to(graalvm).as_posix() for p in binaries}
    if missing:
        raise ValueError(f"Missing binaries for Rote indexing: {sorted(missing)}")
    # Parse bytecode as data. The SDK producer is the only executable JAR in this step.
    producer = sdk / "lib/svm/rote-javac.jar"
    java = sdk / "bin" / ("java.exe" if os.name == "nt" else "java")
    for start in range(0, len(binaries), 16):
        subprocess.run([java, "-Xmx768m", "-jar", producer, *binaries[start:start + 16]], check=True)

    for binary in binaries:
        index = binary.with_name(binary.stem + "-rote-index.jar")
        digest = sha256(binary)
        with zipfile.ZipFile(index) as jar:
            data = json.loads(jar.read("META-INF/rote/facts.json"))
            if (jar.read("META-INF/rote/artifact.sha256") != (digest + "\n").encode()
                    or data.get("artifact") != digest or data.get("format") != "rote-jvm-native-v1"
                    or not data.get("declarations")):
                raise ValueError(f"Invalid Rote classifier {index}")
        checksums(index)
    print(f"{repo}: attached {len(binaries)} Rote declaration indexes")
    return binaries


def stage_repository(stage, version, name, roots):
    source = stage / version
    target = stage / name / version
    pending = set(roots)
    copied = set()
    while pending:
        coordinate = pending.pop()
        if coordinate in copied:
            continue
        artifact = source / coordinate
        pom = artifact / version / f"{coordinate.name}-{version}.pom"
        for dep in ET.parse(pom).iterfind(".//{*}dependency"):
            group_id = dep.findtext("{*}groupId")
            if group_id.startswith("org.graalvm."):
                dependency = Path(*group_id.split(".")) / dep.findtext("{*}artifactId")
                if dep.findtext("{*}version") != version:
                    raise ValueError(f"Unexpected dependency version for {dependency} in {pom}")
                pending.add(dependency)
        # Keep metadata, classifiers, signatures and checksums byte-for-byte identical.
        shutil.copytree(artifact, target / coordinate, copy_function=os.link)
        copied.add(coordinate)
    print(f"{target}: staged {len(copied)} Maven artifacts")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", type=Path)
    parser.add_argument("version")
    parser.add_argument("--rote-sdk", type=Path, help="Index merged binaries with the staged SDK producer")
    args = parser.parse_args()
    stage, version = args.stage, args.version
    if args.rote_sdk:
        stage_indexes(stage / version, version, args.rote_sdk.resolve(strict=True))
    base = Path("org/graalvm")
    for repo, language in (("graaljs", "js"), ("graalpython", "python")):
        group = base / language
        roots = {group / artifact.name for artifact in (stage / version / group).iterdir() if artifact.is_dir()}
        roots.update(base / "polyglot" / artifact for artifact in (language, language + "-community"))
        roots.add(group / (language + "-language"))
        stage_repository(stage, version, repo, roots)
    stage_repository(stage, version, "replay", [base / "truffle/truffle-replay", base / "tools/dap-tool", base / "tools/chromeinspector-tool"])
