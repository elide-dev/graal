#!/usr/bin/env python3
"""Stage self-contained GraalJS, GraalPy and replay repositories from the final Maven tree."""

import os
import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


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
    stage, version = Path(sys.argv[1]), sys.argv[2]
    base = Path("org/graalvm")
    for repo, language in (("graaljs", "js"), ("graalpython", "python")):
        group = base / language
        roots = {group / artifact.name for artifact in (stage / version / group).iterdir() if artifact.is_dir()}
        roots.update(base / "polyglot" / artifact for artifact in (language, language + "-community"))
        roots.add(group / (language + "-language"))
        stage_repository(stage, version, repo, roots)
    stage_repository(stage, version, "replay", [base / "truffle/truffle-replay", base / "tools/dap-tool"])
