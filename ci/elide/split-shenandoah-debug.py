#!/usr/bin/env python3
"""Keep linkable fallback DWARF in a matching CE/EE overlay on Linux AMD64."""
import argparse
from pathlib import Path
import runpy
import subprocess
import tarfile
import tempfile

elf = runpy.run_path(str(Path(__file__).with_name('cet-static-libs.py')))
LIBDIR = Path('lib/svm/clibraries/linux-amd64')


def payloads(path):
    # Preserve order and repeated names. The linker may select a different
    # definition if the archive is flattened into a directory of .o files.
    for name, obj in elf['archive_members'](path):
        code = []
        for section in elf['elf_sections'](obj, name):
            if section['name'] == '.llvm.lto' or section['flags'] & 4:  # SHF_EXECINSTR
                start = section['offset']
                code.append((section['name'], obj[start:start + section['size']]))
        yield name, code


def split(home, objcopy, output):
    # Separate debug-only relocatable objects cannot restore line information
    # after the final link. Supply the original archives for a profiling link.
    with tempfile.TemporaryDirectory(dir=home) as temp, tarfile.open(output, 'w:gz') as overlay:
        for libc in ('', '-musl'):
            for mode in ('cr', 'ur'):
                relative = LIBDIR / f'libshenandoahgc{libc}-{mode}.a'
                source = home / relative
                stripped = Path(temp) / source.name
                subprocess.run([objcopy, '--strip-debug', source, stripped], check=True)
                if stripped.stat().st_size >= source.stat().st_size or list(payloads(source)) != list(payloads(stripped)):
                    raise ValueError(f'Failed to strip DWARF while preserving native code and bitcode in {source}')
                overlay.add(source.resolve(), arcname=str(relative))
                stripped.replace(source)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('home', type=Path)
    parser.add_argument('objcopy', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    split(args.home, args.objcopy, args.output)
