#!/usr/bin/env python3
"""Read Rote declaration data from a trusted SDK or JAR using only the Python standard library."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile


def sdk_symbols(directory, name):
    """Read one SDK symbol table by module name or SDK-relative JAR path."""
    root = Path(directory)

    def read(key):
        if not re.fullmatch("[0-9a-f]{64}", key):
            raise ValueError("Invalid Rote object name")
        data = (root / "objects" / key).read_bytes()
        if hashlib.sha256(data).hexdigest() != key:
            raise ValueError("Stale Rote object")
        return json.loads(data)

    catalog = read((root / "platform").read_text(encoding="ascii").strip())
    group = "jars" if name.endswith(".jar") else "modules"
    return read(catalog[group][name])


def _member(archive, name):
    entry = archive.getinfo(name)
    if not 0 < entry.file_size <= 48 * 1024 * 1024:
        raise ValueError(f"Invalid size for {name}")
    return archive.read(entry)


def _class_digest(archive):
    digest = hashlib.sha256()
    remaining = 128 * 1024 * 1024
    # Java String.compareTo compares UTF-16 code units, including surrogate pairs.
    names = (n for n in archive.namelist() if n.endswith(".class"))
    for name in sorted(names, key=lambda n: n.encode("utf-16-be")):
        remaining -= archive.getinfo(name).file_size
        if remaining < 0:
            raise ValueError("Oversized Rote class set")
        digest.update(name.encode("utf-8") + b"\0")
        digest.update(hashlib.sha256(_member(archive, name)).digest())
    return digest.hexdigest()


def jar_facts(binary):
    """Check the binary binding and read a sibling or embedded declaration projection."""
    binary = Path(binary)
    sibling = binary.with_name(binary.stem + "-rote-index.jar")
    embedded = not sibling.is_file()
    index = binary if embedded else sibling
    if max(index.stat().st_size, binary.stat().st_size) > 128 * 1024 * 1024:
        raise ValueError("Oversized Rote input")
    with zipfile.ZipFile(index) as archive:
        names = archive.namelist()
        if len(names) > 32768 or len(names) != len(set(names)):
            raise ValueError("Too many or duplicate Rote entries")
        if embedded:
            actual = _class_digest(archive)
        else:
            digest = hashlib.sha256()
            with binary.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(block)
            actual = digest.hexdigest()
        if _member(archive, "META-INF/rote/artifact.sha256") != (actual + "\n").encode("ascii"):
            raise ValueError("Stale Rote binary binding")
        facts = json.loads(_member(archive, "META-INF/rote/facts.json"))
        if (facts["format"] not in ("rote-jvm-native-v1", "rote-jvm-whole-v1")
                or facts["artifact"] != actual or not isinstance(facts["declarations"], dict)):
            raise ValueError("Incompatible Rote declarations")
        return facts


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, help="Binary JAR or SDK lib/svm/rote directory")
    parser.add_argument("--page", help="SDK module name or SDK-relative JAR path")
    parser.add_argument("--prefix", default="", help="Keep symbols starting with this text")
    args = parser.parse_args()
    try:
        table = sdk_symbols(args.path, args.page) if args.page else jar_facts(args.path)["declarations"]
        print(json.dumps({k: v for k, v in table.items() if k.startswith(args.prefix)}, indent=2))
    except (KeyError, OSError, ValueError, zipfile.BadZipFile) as error:
        parser.error(str(error))
