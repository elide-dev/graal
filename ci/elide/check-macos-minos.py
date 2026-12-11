#!/usr/bin/env python3
"""Checks that no Mach-O file, in the given files, archives or directories, needs a newer macOS than
FLOOR.

The minimum macOS of a Mach-O file is the minos of its LC_BUILD_VERSION load command (or the
version of an older LC_VERSION_MIN_MACOSX). The toolchain sets it from -mmacosx-version-min or
MACOSX_DEPLOYMENT_TARGET and, without either, from the build host's macOS: a binary built on a
macOS 26 runner says 26.0 and may bind symbols that older macOS lacks (elide-dev/graal#322).
Universal (fat) files are checked per slice; static archives (.a) per member object.

Reads .tar.gz, .tar.xz and .zip archives without extracting them, so it runs on any host.

Usage: check-macos-minos.py FLOOR [--allow PREFIX=VERSION]... PATH...
  FLOOR   the oldest macOS the files must run on, e.g. 11.0
  --allow PREFIX=VERSION
          files whose path (in a distribution archive's home, in a jar or zip, or below a
          directory PATH) starts with PREFIX may need up to macOS VERSION: prebuilt files this
          build does not link, such as Oracle's in the EE distribution. They are warnings.
"""

import os
import struct
import sys
import tarfile
import zipfile

MH_MAGIC_64 = 0xFEEDFACF
MH_MAGIC = 0xFEEDFACE
FAT_MAGIC = 0xCAFEBABE
FAT_MAGIC_64 = 0xCAFEBABF
LC_VERSION_MIN_MACOSX = 0x24
LC_BUILD_VERSION = 0x32
PLATFORM_MACOS = 1


def version_string(packed):
    """xxxx.yy.zz nibbles, as in LC_BUILD_VERSION."""
    major, minor, patch = packed >> 16, (packed >> 8) & 0xFF, packed & 0xFF
    return f"{major}.{minor}" + (f".{patch}" if patch else "")


def parse_version(text):
    parts = [int(p) for p in text.split(".")]
    parts += [0] * (3 - len(parts))
    return (parts[0] << 16) | (parts[1] << 8) | parts[2]


def thin_minos(data, offset=0):
    """The macOS minos of the thin Mach-O at offset, or None if it carries none."""
    magic = struct.unpack_from("<I", data, offset)[0]
    if magic == MH_MAGIC_64:
        header = 32
    elif magic == MH_MAGIC:
        header = 28
    else:
        return None
    ncmds, sizeofcmds = struct.unpack_from("<II", data, offset + 16)
    pos = offset + header
    end = pos + sizeofcmds
    for _ in range(ncmds):
        if pos + 8 > min(end, len(data)):
            break
        cmd, cmdsize = struct.unpack_from("<II", data, pos)
        if cmd == LC_BUILD_VERSION:
            platform, minos = struct.unpack_from("<II", data, pos + 8)
            if platform == PLATFORM_MACOS:
                return minos
        elif cmd == LC_VERSION_MIN_MACOSX:
            return struct.unpack_from("<I", data, pos + 8)[0]
        if cmdsize < 8:
            break
        pos += cmdsize
    return None


def minos_list(data):
    """The minos of every Mach-O slice or archive member in data, as (label, minos) pairs."""
    if len(data) < 8:
        return []
    if data.startswith(b"!<arch>\n"):
        return archive_minos(data)
    magic_be = struct.unpack_from(">I", data, 0)[0]
    if magic_be in (FAT_MAGIC, FAT_MAGIC_64):
        nfat = struct.unpack_from(">I", data, 4)[0]
        # Java class files also start with 0xCAFEBABE; their "count" is a class file version (>= 45).
        if nfat == 0 or nfat > 16:
            return []
        result = []
        for i in range(nfat):
            if magic_be == FAT_MAGIC:
                _, _, off, _, _ = struct.unpack_from(">IIIII", data, 8 + i * 20)
            else:
                _, _, off, _, _, _ = struct.unpack_from(">IIQQII", data, 8 + i * 32)
            result += [(f"slice {i}", m) for m in [thin_minos(data, off)] if m is not None]
        return result
    m = thin_minos(data)
    return [] if m is None else [("", m)]


def archive_minos(data):
    """Members of a static (ar) archive."""
    result = []
    pos = 8
    while pos + 60 <= len(data):
        name = data[pos:pos + 16].decode("ascii", "replace").strip()
        size = int(data[pos + 48:pos + 58].decode("ascii").strip() or 0)
        body = pos + 60
        if name.startswith("#1/"):  # BSD long name, stored at the start of the body
            name_len = int(name[3:])
            name = data[body:body + name_len].rstrip(b"\0").decode("utf-8", "replace")
            member = data[body + name_len:body + size]
        else:
            member = data[body:body + size]
        if len(member) >= 4:
            m = thin_minos(member) if struct.unpack_from("<I", member, 0)[0] in (MH_MAGIC, MH_MAGIC_64) else None
            if m is not None:
                result.append((name.rstrip("/"), m))
        pos = body + size + (size & 1)
    return result


def interesting(head):
    if len(head) < 4:
        return False
    return (head.startswith(b"!<arch>\n") or struct.unpack_from("<I", head, 0)[0] in (MH_MAGIC, MH_MAGIC_64)
            or struct.unpack_from(">I", head, 0)[0] in (FAT_MAGIC, FAT_MAGIC_64))


def entries(path):
    """(name, reader) for a file, or every regular file of an archive or directory tree; tar
    archive names are relative to the distribution's home."""
    if os.path.isdir(path):
        for root, _, files in os.walk(path):
            for f in files:
                full = os.path.join(root, f)
                if os.path.isfile(full) and not os.path.islink(full):
                    yield os.path.relpath(full, path), lambda full=full: open(full, "rb")
    elif not zipfile.is_zipfile(path) and not tarfile.is_tarfile(path):
        yield os.path.basename(path), lambda: open(path, "rb")
    elif zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            for info in z.infolist():
                if not info.is_dir():
                    yield info.filename, lambda info=info: z.open(info)
    else:
        with tarfile.open(path) as t:
            for member in t:
                if member.isfile():
                    yield strip_top(member.name), lambda member=member: t.extractfile(member)


def strip_top(name):
    """The path below the archive's top directory (and a macOS bundle's Contents/Home)."""
    parts = name.split("/", 1)
    rest = parts[1] if len(parts) == 2 else parts[0]
    return rest[len("Contents/Home/"):] if rest.startswith("Contents/Home/") else rest


def main(argv):
    args = list(argv)
    if not args or args[0].startswith("-"):
        print(__doc__, file=sys.stderr)
        return 2
    floor_text = args.pop(0)
    floor = parse_version(floor_text)
    allowed = []
    paths = []
    while args:
        a = args.pop(0)
        if a == "--allow":
            prefix, _, version = args.pop(0).partition("=")
            if not prefix or not version:
                print(__doc__, file=sys.stderr)
                return 2
            allowed.append((prefix, parse_version(version), version))
        else:
            paths.append(a)
    if not paths:
        print(__doc__, file=sys.stderr)
        return 2

    failures = 0
    checked = 0
    for path in paths:
        for name, opener in entries(path):
            with opener() as f:
                head = f.read(8)
                if not interesting(head):
                    continue
                data = head + f.read()
            found = minos_list(data)
            if not found:
                continue
            checked += 1
            newest = max(m for _, m in found)
            if newest <= floor:
                continue
            too_new = ", ".join(sorted({version_string(m) for _, m in found if m > floor}))
            where = f"{os.path.basename(path)}: {name}"
            allowance = next((a for a in allowed if name.startswith(a[0])), None)
            if allowance and newest <= allowance[1]:
                print(f"::warning::{where} needs macOS {too_new} (prebuilt, allowed up to {allowance[2]})")
            else:
                print(f"::error::{where} needs macOS {too_new}, newer than {floor_text}")
                failures += 1
    print(f"macOS floor {floor_text}: checked {checked} Mach-O files, {failures} too new")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
