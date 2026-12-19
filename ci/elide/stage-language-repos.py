#!/usr/bin/env python3
"""Stage self-contained GraalJS and GraalPy repositories from the final Maven tree."""

import os
import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def stage_language(stage, version, name, group):
    source = stage / version
    target = stage / name / version
    base = Path("org/graalvm")
    pending = {p.relative_to(source) for p in (source / base / group).iterdir() if p.is_dir()}
    pending.update(base / "polyglot" / artifact for artifact in (group, group + "-community"))
    pending.add(base / group / (group + "-language"))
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
    for repo, language in (("graaljs", "js"), ("graalpython", "python")):
        stage_language(Path(sys.argv[1]), sys.argv[2], repo, language)
