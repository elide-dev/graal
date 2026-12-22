"""User-space BOLT basic samples for Linux amd64 builders without perf access."""
from bisect import bisect_right
from collections import Counter
from pathlib import Path
import re
import shutil
import struct
import subprocess

TIMER = 'monotonic-sigprof'
PERIOD_NS = 50000
OPTION = '-H:NativeLinkerOption=layout_timer.o'


def event():
    # Verify actual user cycles. Some VMs advertise perf without a PMU.
    if not shutil.which('perf'):
        return TIMER, PERIOD_NS
    result = subprocess.run(['perf', 'stat', '--no-big-num', '-x', ';', '-e', 'cycles:u', '--', '/usr/bin/true'],
                            capture_output=True, text=True, timeout=10)
    if not result.returncode and any(row.split(';')[0].isdigit() and int(row.split(';')[0]) > 0
                                     for row in result.stderr.splitlines() if ';cycles:u;' in row):
        return 'cycles:u', 10007
    print('User cycles unavailable. Using a monotonic timer in the layout training image only.')
    return TIMER, PERIOD_NS


def compile_timer(work, llvm):
    source = Path(__file__).parent / 'training/layout_timer.c'
    subprocess.run([llvm / 'clang', '-O2', '-fPIC', '-march=znver5', f'-DLAYOUT_PERIOD_NS={PERIOD_NS}',
                    '-c', source, '-o', work / 'layout_timer.o'], check=True)


def text_symbols(symbols):
    for line in symbols.splitlines():
        fields = line.split()
        if len(fields) == 4 and fields[2] in ('t', 'T') and int(fields[1], 16):
            address, size, kind, name = fields
            yield int(address, 16), int(size, 16), name, kind


def aggregate(data, symbols):
    # BOLT identifies local ELF symbols by a one-based suffix. Omit ambiguous names.
    functions = sorted(text_symbols(symbols))
    addresses = [item[0] for item in functions]
    names = Counter(item[2] for item in functions)
    positions = Counter(pc for pc, in struct.iter_unpack('<Q', data))
    rows = ['no_lbr monotonic-sigprof:']
    mapped = 0
    for pc, count in sorted(positions.items()):
        index = bisect_right(addresses, pc) - 1
        if index < 0:
            continue
        address, size, name, kind = functions[index]
        if pc - address >= size or names[name] != 1:
            continue
        symbol = name + '/1' if kind == 't' else name
        rows.append(f'1 {symbol} {pc - address:x} {count}')
        mapped += count
    if not mapped:
        raise ValueError('No samples mapped to original image functions')
    return '\n'.join(rows) + '\n', mapped


def convert(work, llvm, samples):
    symbols = subprocess.check_output([llvm / 'llvm-nm', '-Sn', '--defined-only', work / 'original'], text=True)
    profile, mapped = aggregate(samples.read_bytes(), symbols)
    (work / 'profile.fdata').write_text(profile)
    return mapped


def collector_symbols(llvm, image):
    """Map unambiguous SVM GC C entry points and Itanium C++ names to their ELF ranges."""
    symbols = subprocess.check_output([llvm / 'llvm-nm', '-Sn', '--defined-only', image], text=True)
    ranges = {}
    for start, size, name, _ in text_symbols(symbols):
        if re.fullmatch(r'(?:svm_gc_|_ZZ?N[KVR]*6svm_gc)[a-zA-Z0-9_.$]+', name):
            ranges[name] = None if name in ranges else (start, start + size)
    return {name: bounds for name, bounds in ranges.items() if bounds}


def collector_order(functions, profile, symbols):
    """Keep BOLT's ranking of sampled collector code. LLD wants raw names, without BOLT's /1."""
    sampled = Counter()
    for row in profile.splitlines():
        fields = row.split()
        if len(fields) == 4 and fields[0] == '1':
            name = fields[1].removesuffix('/1')
            if name in symbols and int(fields[3]) > 0:
                sampled[name] += int(fields[3])
    ordered = dict.fromkeys(line.strip().removesuffix('/1') for line in functions.splitlines())
    return [name for name in ordered if name in sampled], sum(sampled.values())


def collector_layout(order, original, replay):
    """Check surviving symbols in the linked ELF, even when several share one input section."""
    matched = [name for name in order if name in replay]

    def span(symbols):
        if not matched:
            return 0
        return max(symbols[name][1] for name in matched) - min(symbols[name][0] for name in matched)

    starts = [replay[name][0] for name in matched]
    return dict(requested=len(order), matched=len(matched),
                ordered_pairs=sum(a < b for a, b in zip(starts, starts[1:])),
                original_span=span(original), final_span=span(replay))
