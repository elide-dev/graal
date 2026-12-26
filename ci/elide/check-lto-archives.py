#!/usr/bin/env python3
"""Check the public ELF archives member by member, including duplicate object names."""
import argparse
from pathlib import Path
import re
import runpy
import subprocess
import sys

elf = runpy.run_path(str(Path(__file__).with_name('cet-static-libs.py')))
SHF_COMPRESSED = 0x800
SVM = ('libjvm.a', 'libsvm_container.a', 'liblibchelper.a', 'libzstd.a')
GC_ASM = {'linux-amd64': {'linux_x86_64.o'},
          'linux-aarch64': {'atomic_linux_aarch64.o', 'copy_linux_aarch64.o', 'spin_wait_linux_aarch64.o'}}
FFI_ASM = {'linux-amd64': {'unix64.o', 'win64.o'}, 'linux-aarch64': {'sysv.o'}}


def check(archive, llvm, major, *, assembly=(), gc=False, jdk=False):
    seen, total, lines, sections = set(), 0, 0, 0
    compressed_lines = 0
    stripped = gc and archive.parent.name == 'linux-amd64' and archive.name.startswith('libshenandoahgc-')
    for name, obj in elf['archive_members'](archive):
        member = f'{archive}({name})'
        table = {s['name']: s for s in elf['elf_sections'](obj, member)}

        def read(section):
            s = table[section]
            return obj[s['offset']:s['offset'] + s['size']]

        if '.text' not in table or '.symtab' not in table:
            raise ValueError(f'{member} lacks the native fallback')
        if stripped and any(section.startswith(('.debug_', '.zdebug_')) for section in table):
            raise ValueError(f'{member} still has native debug information')
        if name in assembly:
            seen.add(name)
            continue
        total += 1
        if table.get('.llvm.lto', {}).get('type') != elf['SHT_LLVM_LTO']:
            raise ValueError(f'{member} lacks an ELF LLVM LTO section')
        if not jdk:
            producer = re.search(rb'clang version (\d+)', read('.comment'))
            if not producer or int(producer[1]) != major:
                raise ValueError(f'{member} was not built by Clang {major}')
        # An ELF section alone does not prove that the payload is usable ThinLTO.
        # The JDK preserves GCC machine code and its .comment. Inspect the IR producer there.
        command = [llvm / 'llvm-bcanalyzer', *(['-dump'] if jdk else []), '-']
        result = subprocess.run(command, input=read('.llvm.lto'), stdout=subprocess.PIPE)
        if jdk and f"record string = 'LLVM{major}.".encode() not in result.stdout[:1024]:
            raise ValueError(f'{member} has unexpected LLVM bitcode producer')
        if result.returncode or b'(GLOBALVAL_SUMMARY_BLOCK)' not in result.stdout:
            raise ValueError(f'{member} lacks a readable ThinLTO summary')
        if '.debug_line' in table:
            lines += 1
            if table['.debug_line']['flags'] & SHF_COMPRESSED:
                compressed_lines += 1
        sections += any(s.startswith('.text.') for s in table)
    if total == 0 or seen != set(assembly):
        raise ValueError(f'{archive} has {total} bitcode members and assembly {sorted(seen)}')
    if gc and (not sections or (not stripped and not lines)):
        raise ValueError(f'{archive} lacks collector source lines or function sections')
    # Small line tables can be cheaper uncompressed. Check the archive as a whole.
    if gc and not stripped and archive.name.startswith('libshenandoahgc-') and not compressed_lines:
        raise ValueError(f'{archive} lacks compressed native line tables')
    print(f'{archive.name}: {total} ThinLTO, {len(seen)} assembly, {lines} with line tables')


def check_ffi_index(archive, llvm):
    # Host ranlib with an older LLVM plugin can index only the assembly, even
    # when every object has both native code and a valid ThinLTO summary.
    index = subprocess.check_output([llvm / 'llvm-nm', '--print-armap', archive], text=True)
    for symbol in ('ffi_call', 'ffi_prep_cif', 'ffi_type_sint64'):
        if not re.search(rf'^{symbol} in ', index, re.MULTILINE):
            raise ValueError(f'{archive} is missing {symbol} in its archive index')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('llvm', type=Path)
    parser.add_argument('major', type=int)
    parser.add_argument('home', type=Path)
    parser.add_argument('--ee', action='store_true', help='EE retains Oracle G1 and JDK archives')
    parser.add_argument('--jdk', action='store_true')
    args = parser.parse_args()
    svm = args.home / 'lib/svm'
    platform, = (svm / 'clibraries').glob('linux-*')
    arch = platform.name
    ffi = svm / 'macros/truffle-svm/builder' / arch
    for libc in ('glibc', 'musl'):
        if libc == 'musl' and arch != 'linux-amd64' and not (platform / libc).is_dir():
            continue
        print(f'Checking {platform / libc}')
        for name in SVM:
            check(platform / libc / name, args.llvm, args.major)
        check(ffi / libc / 'libffi.a', args.llvm, args.major, assembly=FFI_ASM[arch])
        check_ffi_index(ffi / libc / 'libffi.a', args.llvm)
        if libc == 'musl' and arch != 'linux-amd64':
            continue
        suffix = '-musl' if libc == 'musl' else ''
        for collector in (['shenandoah'] if args.ee else ['shenandoah', 'g1']):
            for mode in ('cr', 'ur'):
                archive = platform / f'lib{collector}gc{suffix}-{mode}.a'
                check(archive, args.llvm, args.major, assembly=GC_ASM[arch], gc=True)
    if args.jdk:
        if args.ee or arch != 'linux-amd64':
            parser.error('--jdk requires the CE Linux AMD64 rebuild')
        jdk = args.home / 'lib/static' / arch / 'glibc'
        # The separate CET check verifies membership and ABI, including the assembly-only SVML.
        if not (jdk / 'libjava.a').is_file():
            raise ValueError(f'Missing JDK archives in {jdk}')
        for archive in sorted(jdk.glob('*.a')):
            if archive.name != 'libjsvml.a':
                check(archive, args.llvm, args.major, jdk=True)


if __name__ == '__main__':
    try:
        main()
    except ValueError as exc:
        sys.exit(str(exc))
