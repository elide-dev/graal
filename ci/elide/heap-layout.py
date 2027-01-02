#!/usr/bin/env python3
"""Compile heap-relative access ranges and a Native Image heap report into placement priorities."""
import argparse
from array import array
from bisect import bisect_right
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True, slots=True)
class Slot:
    offset: int
    size: int
    partition: str
    layout: str
    identity: int
    domain: str = ""


@dataclass(slots=True)
class Access:
    reads: int = 0
    writes: int = 0
    first: int = 0
    last: int = 0
    used: int = 0

    def record(self, start, end, reads, writes, first, last):
        self.first = min(self.first, first) if self.reads or self.writes else first
        self.last = max(self.last, last)
        self.reads += reads
        self.writes += writes
        # Separate byte ranges can overlap, even within a single machine instruction.
        self.used |= ((1 << (end - start)) - 1) << start


def read_report(path):
    slots = []
    layouts = {}
    partitions = {}
    seen = defaultdict(set)
    with path.open() as stream:
        header = next(stream).rstrip().split("\t")
        fields = [header.index(k) for k in ("offset", "size", "partition", "layout", "id")]
        domain = header.index("domain") if "domain" in header else None
        for line in stream:
            row = line.rstrip("\n").split("\t")
            off, size, part, layout, identity = (row[i] for i in fields)
            # Share repeated strings and avoid a (partition, ID) tuple per heap object.
            part = partitions.setdefault(part, part)
            index = int(identity)
            if index >= 0:
                expected = layouts.setdefault(part, layout)
                if not layout or expected != layout or index in seen[part]:
                    raise ValueError(f"Inconsistent layout or duplicate ID at {off}")
                seen[part].add(index)
                layout = expected
            slot = Slot(int(off), int(size), part, layout, index, row[domain] if domain is not None else "")
            if slot.size <= 0 or slot.offset < 0:
                raise ValueError(f"Invalid range at {off}")
            slots.append(slot)
    del seen
    slots.sort(key=lambda s: s.offset)
    if any(a.offset + a.size > b.offset for a, b in zip(slots, slots[1:])):
        raise ValueError("Overlapping objects in report")
    return slots


def attribute(slots, offsets, trace):
    activity = defaultdict(Access)
    total = covered = 0
    with trace.open() as stream:
        for number, line in enumerate(stream, 1):
            if not line.strip() or line.startswith("#"):
                continue
            start, length, reads, writes, first, last = map(int, line.split())
            if min(start, reads, writes, first) < 0 or length <= 0 or not reads + writes or last < first:
                raise ValueError(f"Invalid access in {trace} at line {number}")
            end = start + length
            total += length * (reads + writes)
            i = max(0, bisect_right(offsets, start) - 1)
            while i < len(slots) and offsets[i] < end:
                slot = slots[i]
                lo = max(0, start - slot.offset)
                hi = min(slot.size, end - slot.offset)
                if hi > lo and slot.identity >= 0:
                    activity[i].record(lo, hi, reads, writes, first, last)
                    covered += (hi - lo) * (reads + writes)
                i += 1
    if not activity:
        raise ValueError(f"No heap objects matched {trace}")
    print(f"{trace}: {len(activity)} objects, {covered}/{total} accessed bytes including repetitions")
    return activity


def neighborhood(signatures, identity):
    """Mirror ImageHeapObjectPlan.neighborhood, including Java long overflow."""
    left = min(identity, 16)
    right = min(len(signatures) - identity - 1, 16)
    h = 0xcbf29ce484222325
    for value in (left, right, *signatures[identity - left:identity + right + 1]):
        h = ((h ^ value) * 0x100000001b3) & 0xffffffffffffffff
    return h


def object_groups(slots, selected):
    """Number both levels in pre-layout ID order, independently of current offsets."""
    wanted = {(slots[i].partition, slots[i].identity) for i in selected}
    groups = {(slots[i].partition, slots[i].domain): [] for i in selected}
    lengths = defaultdict(int)
    for s in slots:
        if s.identity >= 0:
            lengths[s.partition] += 1
    signatures = {part: array("Q", [0]) * n for part, n in lengths.items()}
    for s in slots:
        if s.identity < 0:
            continue
        if s.identity >= lengths[s.partition] or not s.domain:
            raise ValueError("Object groups require contiguous IDs and domain fingerprints")
        key = int(s.domain, 16)
        if not 0 <= key < 2**64 or format(key, "x") != s.domain:
            raise ValueError("Invalid object group fingerprint")
        signatures[s.partition][s.identity] = key
        group = groups.get((s.partition, s.domain))
        if group is not None:
            group.append(s.identity)
    result = {}
    for (part, key), ids in groups.items():
        local = defaultdict(list)
        for index, identity in enumerate(sorted(ids)):
            local[neighborhood(signatures[part], identity)].append((index, identity))
        for signature, subset in local.items():
            for ordinal, (index, identity) in enumerate(subset):
                if (part, identity) in wanted:
                    result[part, identity] = (key, len(ids), index, format(signature, "x"), len(subset), ordinal)
    return result


def ranges(bits):
    """Enumerate touched byte runs, including sparse accesses deep in large arrays."""
    pos = 0
    while bits:
        skip = (bits & -bits).bit_length() - 1
        pos += skip
        bits >>= skip
        length = (bits ^ (bits + 1)).bit_length() - 1
        yield pos, pos + length
        bits >>= length
        pos += length


def compile_plan(report, traces, output, evidence, *, grouped=False, cache_aware=False, hints=None):
    slots = read_report(report)
    offsets = [s.offset for s in slots]
    by_object = defaultdict(dict)
    durations = {}
    for workload, trace in enumerate(traces):
        activity = attribute(slots, offsets, trace)
        durations[workload] = max(1, max(a.last for a in activity.values()))
        for i, access in activity.items():
            by_object[i][workload] = access

    def priority(i):
        # Co-locate shared startup objects, then each distinct combination of workloads.
        # Isolate writes and keep first-use phases together. Break ties by access density.
        uses = by_object[i]
        dirty = any(a.writes for a in uses.values())
        phase = min(8 * a.first // durations[w] for w, a in uses.items())
        used = sum(a.used.bit_count() for a in uses.values())
        count = sum(a.reads + a.writes for a in uses.values())
        s = slots[i]
        if cache_aware:
            # Prefer dense, frequently reused lines inside each startup phase. Keep objects
            # first touched together near each other across all of their shared workloads.
            lines = (s.size + 63) // 64
            reuse = (count // (lines * len(uses))).bit_length()
            first = tuple(256 * a.first // durations[w] for w, a in uses.items())
            return (-len(uses), tuple(uses), dirty, phase, -reuse, first, -used / s.size,
                    -count, s.partition, s.identity)
        return (-len(uses), tuple(uses), dirty, phase, -used / s.size, -count, s.partition, s.identity)

    groups = object_groups(slots, by_object) if grouped else {}
    ordered = sorted(by_object, key=priority)
    with output.open("w") as plan:
        header = "# partition\tlayout\tid\tpriority"
        plan.write(header + ("\tdomain\tcount\tindex\tneighborhood\tlocalCount\tlocalIndex" if grouped else "") + "\n")
        for rank, i in enumerate(ordered):
            s = slots[i]
            print(s.partition, s.layout, s.identity, rank, *groups.get((s.partition, s.identity), ()), sep="\t", file=plan)
    if hints:
        with hints.open("w") as out:
            print("priority", "partition", "domain", "size", "workload", "first", "duration", "start", "end", sep="\t", file=out)
            for rank, i in enumerate(ordered):
                s = slots[i]
                if not s.domain:
                    raise ValueError("Prefault hints require domain fingerprints")
                for w, access in by_object[i].items():
                    for start, end in ranges(access.used):
                        print(rank, s.partition, s.domain, s.size, w, access.first, durations[w], start, end, sep="\t", file=out)
    if evidence:
        with evidence.open("w") as out:
            print("partition", "id", "workload", "reads", "writes", "first", "last", "bytes", "size", sep="\t", file=out)
            for i in sorted(by_object):
                for w, a in by_object[i].items():
                    s = slots[i]
                    print(s.partition, s.identity, w, a.reads, a.writes, a.first, a.last, a.used.bit_count(), s.size, sep="\t", file=out)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("traces", type=Path, nargs="+", help="offset length reads writes first last, in decimal")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--object-groups", action="store_true", help="Match independently fingerprinted object groups across builds")
    parser.add_argument("--cache-aware", action="store_true", help="Group access phases by reuse per 64-byte line")
    parser.add_argument("--prefault-hints", type=Path, help="Write object-relative accesses for post-link replay")
    args = parser.parse_args()
    compile_plan(args.report, args.traces, args.output, args.evidence, grouped=args.object_groups,
                 cache_aware=args.cache_aware, hints=args.prefault_hints)
