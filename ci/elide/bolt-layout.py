#!/usr/bin/env python3
"""Convert LLVM 23 BOLT address translations into Native Image method and LIR block ordering hints."""
import argparse
from bisect import bisect_right
from collections import defaultdict
from pathlib import Path
import re
import struct
import subprocess
import tempfile


class Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, count):
        start = self.pos
        self.pos += count
        if self.pos > len(self.data):
            raise ValueError("Truncated BOLT address translation table")
        return self.data[start:self.pos]

    def leb(self, signed=False):
        value = 0
        for shift in range(0, 64, 7):
            b = self.take(1)[0]
            value |= (b & 127) << shift
            if b < 128:
                return value - (1 << (shift + 7)) if signed and b & 64 else value
        raise ValueError("Invalid LEB128 integer")


def translations(note):
    """Read the hot and cold maps in LLVM's bolt/lib/Profile/BoltAddressTranslation.cpp."""
    header = Reader(note)
    namesz, descsz, kind = struct.unpack("<III", header.take(12))
    if (namesz, kind) != (5, 1) or header.take(8).rstrip(b"\0") != b"BOLT":
        raise ValueError("Expected a little-endian .note.bolt_bat from llvm-bolt --enable-bat")
    reader = Reader(header.take(descsz))
    pc = 0
    functions = {}
    hot = []
    for cold in (False, True):
        index = 0
        for _ in range(reader.leb()):
            # LLVM stores differences as uint64_t, including backwards jumps to cold code.
            pc = (pc + reader.leb()) & 0xffffffffffffffff
            base = pc
            skew = secondary = 0
            if cold:
                index = (index + reader.leb()) & 0xffffffffffffffff
                if index >= len(hot):
                    raise ValueError("Invalid BOLT cold fragment")
                offsets = functions[hot[index]]
                skew = reader.leb()
            else:
                hot.append(base)
                offsets = functions[base] = []
                reader.take(8)  # Function hash
                reader.leb()  # Original block count
                secondary = reader.leb()
            entries, same = reader.leb(), reader.leb()
            if same > entries:
                raise ValueError("Invalid BOLT identity mapping")
            branches = reader.take((same + 7) // 8)
            encoded = 0
            for i in range(entries):
                pc += reader.leb()
                if i < same:
                    encoded = 2 * (pc - base + skew) + ((branches[i // 8] >> (i % 8)) & 1)
                else:
                    encoded += reader.leb(signed=True)
                if not encoded & 1:
                    offsets.append(encoded >> 1)
                    reader.take(8)  # Basic block hash
                    reader.leb()  # Block index delta
            for _ in range(secondary):
                reader.leb()
    if reader.pos != len(reader.data):
        raise ValueError("Unsupported BOLT address translation format")
    return functions


def block_order(items, offsets):
    # BOLT can split an LIR block or fold away its jump. Each live LIR block remains indivisible.
    # Never let an optimized-away label or a slow path move the method's entry.
    blocks = [(int(block), int(start)) for block, start in (item.split(":") for item in items.split(","))]
    starts = [start for _, start in blocks]
    if starts != sorted(starts):
        raise ValueError("Unordered LIR label positions")
    result = {blocks[0][0]: None}
    for offset in offsets:
        i = bisect_right(starts, offset) - 1
        if i >= 0:
            result[blocks[i][0]] = None
    for block, _ in blocks:
        result[block] = None
    return ",".join(map(str, result))


def generate(manifest, optimized, llvm, function_order):
    with tempfile.TemporaryDirectory() as tmp:
        section = Path(tmp) / "bat"
        subprocess.run([llvm + "objcopy", "--dump-section", f".note.bolt_bat={section}", optimized,
                        Path(tmp) / "copy"], check=True)
        maps = translations(section.read_bytes())
    symbols = defaultdict(list)
    for line in subprocess.check_output([llvm + "nm", "--defined-only", "-n", optimized], text=True).splitlines():
        parts = line.split(None, 2)
        if len(parts) == 3 and parts[1] in ("t", "T"):
            symbols[int(parts[0], 16)].append(parts[2])
    methods = {}
    for line in manifest.read_text().splitlines():
        name, *info = line.split("\t")
        methods[name] = info
    decisions = {}
    for address, offsets in maps.items():
        for name in symbols.get(address, ()):
            if name in methods:
                info = methods[name]
                if info:
                    shape, blocks = info
                    decisions[name] = f"{name}\t{shape}\t{block_order(blocks, offsets)}"
                else:
                    decisions[name] = name
    if function_order:
        # BOLT can rank methods even when it cannot decode their inline data.
        seen = set()
        for line in function_order.read_text().splitlines():
            name = re.sub(r"/[0-9]+$", "", line.strip())
            if name in methods and name not in seen:
                yield decisions.pop(name, name)
                seen.add(name)
    yield from decisions.values()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, help="first build's -H:BOLTLayoutOutput")
    parser.add_argument("optimized", type=Path, help="BOLT planning ELF built with --enable-bat")
    parser.add_argument("output", type=Path, help="second build's -H:BOLTLayoutInput")
    parser.add_argument("--function-order", type=Path, help="also rank methods without block maps using --generate-function-order")
    parser.add_argument("--llvm-bin", type=Path, help="directory containing llvm-nm and llvm-objcopy")
    args = parser.parse_args()
    prefix = str(args.llvm_bin / "llvm-") if args.llvm_bin else "llvm-"
    lines = list(generate(args.manifest, args.optimized, prefix, args.function_order))
    if not lines:
        parser.error("No matching Java methods. Keep local symbols and enable BOLT address translation.")
    args.output.write_text("\n".join(lines) + "\n")
    print(f"Wrote layout decisions for {len(lines)} methods")


if __name__ == "__main__":
    main()
