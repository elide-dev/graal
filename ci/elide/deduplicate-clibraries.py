#!/usr/bin/env python3
"""Share identical Native Image libraries in a staged Linux CE distribution."""
import filecmp
import os
from pathlib import Path
import sys
import tempfile


def pairs(source, builder):
    """Walk corresponding directories without following links on either side."""
    if source.is_symlink() or builder.is_symlink() or not source.is_dir() or not builder.is_dir():
        return
    for src in source.iterdir():
        dst = builder / src.name
        if src.is_symlink() or dst.is_symlink():
            continue
        if src.is_dir():
            yield from pairs(src, dst)
        elif src.is_file() and dst.is_file():
            yield src, dst


def deduplicate(home):
    lib = home / 'lib'
    svm = lib / 'svm'
    builder = svm / 'builder'
    if any(path.is_symlink() for path in (lib, svm, builder)):
        return 0, 0

    count = saved = 0
    with tempfile.TemporaryDirectory(dir=home) as work:
        link = Path(work) / 'library'
        for src, dst in pairs(svm / 'clibraries', builder / 'clibraries'):
            a, b = src.stat(), dst.stat()
            if os.path.samestat(a, b) or (a.st_mode, a.st_uid, a.st_gid) != (b.st_mode, b.st_uid, b.st_gid):
                continue
            # In particular, the debug split can leave different Shenandoah archives.
            if filecmp.cmp(src, dst, shallow=False):
                os.link(src, link)
                link.replace(dst)
                count += 1
                saved += a.st_size
    return count, saved


if __name__ == '__main__':
    files, size = deduplicate(Path(sys.argv[1]))
    print(f'clibraries: shared {files} duplicate files ({size} bytes)')
