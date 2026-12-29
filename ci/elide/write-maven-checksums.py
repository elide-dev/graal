#!/usr/bin/env python3
"""Writes .sha256 and .sha512 files next to every artifact of a staged Maven repository.

mx maven-deploy publishes only .md5 and .sha1. Clients that verify downloads accept SHA-1 only
with a warning, because it does not resist deliberate tampering. Each existing .sha1 is checked
against the file first, so a stale checksum fails the release.

Usage: write-maven-checksums.py <repository root>...
"""
import hashlib
import pathlib
import sys

SIDECARS = (".md5", ".sha1", ".sha256", ".sha512", ".asc")
ADDED = ("sha256", "sha512")


def digests(path):
    hashes = {name: hashlib.new(name) for name in ("sha1",) + ADDED}
    with open(path, "rb") as stream:
        while chunk := stream.read(1 << 20):
            for digest in hashes.values():
                digest.update(chunk)
    return {name: digest.hexdigest() for name, digest in hashes.items()}


def write(root):
    count = 0
    for path in sorted(root.rglob("*")):
        relative = path.relative_to(root)
        # dist/ holds the SDK archives, which carry sha256sum-style files of their own.
        if not path.is_file() or path.name.endswith(SIDECARS) or relative.parts[0] == "dist":
            continue
        sha1 = path.with_name(path.name + ".sha1")
        if not sha1.is_file():
            raise SystemExit(f"error: {path} has no .sha1 file, so it is not a deployed Maven file")
        actual = digests(path)
        if sha1.read_text().split()[0].lower() != actual["sha1"]:
            raise SystemExit(f"error: {sha1} does not match {path}")
        for name in ADDED:
            sidecar = path.with_name(f"{path.name}.{name}")
            # Component repositories hard link files of the main repository. Replace, never
            # write through, an existing link.
            sidecar.unlink(missing_ok=True)
            sidecar.write_text(actual[name])
        count += 1
    if count == 0:
        raise SystemExit(f"error: no Maven files under {root}")
    print(f"{root}: wrote SHA-256 and SHA-512 checksums for {count} files")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    for argument in sys.argv[1:]:
        write(pathlib.Path(argument))
