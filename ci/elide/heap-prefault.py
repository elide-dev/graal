#!/usr/bin/env python3
"""Translate training accesses into a budgeted Elide v2 startup profile after linking."""
import argparse
import csv
from collections import defaultdict
from fractions import Fraction
from pathlib import Path

PAGE = 4096
WINDOW = 65536
MAGIC = "elide-prefault 2"


def read_layout(report):
    limit = 0
    result = {}
    with report.open() as stream:
        header = next(stream).rstrip().split("\t")
        columns = [header.index(k) for k in ("priority", "offset", "size", "partition", "domain")]
        for line in stream:
            row = line.rstrip("\n").split("\t")
            limit = max(limit, int(row[columns[1]]) + int(row[columns[2]]))
            rank = int(row[columns[0]])
            if rank == -1:
                continue
            _, offset, size, partition, domain = (row[i] for i in columns)
            if rank < 0 or rank in result or int(offset) < 0 or int(size) <= 0:
                raise ValueError("Expected unique priorities and valid ranges in the final report")
            result[rank] = (int(offset), int(size), partition, domain)
    return result, limit


def select_windows(objects, stream, workloads, budget):
    """Intersect workload windows after rebasing. Objects can share a window across workloads."""
    first = defaultdict(dict)
    seen = set()
    matched = set()
    for hint in csv.DictReader(stream, delimiter="\t"):
        rank = int(hint["priority"])
        work = int(hint["workload"])
        seen.add(work)
        if rank not in objects:
            continue
        offset, size, partition, domain = objects[rank]
        if (int(hint["size"]), hint["partition"], hint["domain"]) != (size, partition, domain):
            raise ValueError(f"Training hints do not match priority {rank} in the final report")
        matched.add(rank)
        start, end = int(hint["start"]), int(hint["end"])
        tick, duration = int(hint["first"]), int(hint["duration"])
        if not (0 <= start < end <= size and 0 <= tick <= duration and duration > 0 and work >= 0):
            raise ValueError(f"Invalid access for priority {rank}")
        if workloads and work not in workloads:
            continue
        phase = Fraction(tick, duration)
        for win in range((offset + start) // WINDOW, (offset + end - 1) // WINDOW + 1):
            times = first[win]
            times[work] = min(phase, times.get(work, phase))

    if matched != objects.keys() or not matched:
        raise ValueError("Missing hints or no matched objects in final report")
    if not workloads.issubset(seen) or budget <= 0:
        raise ValueError("Expected known workload IDs and a positive window budget")
    required = workloads or seen
    shared = [win for win, times in first.items() if required.issubset(times)]
    # Elide sorts by address during replay. Use phase to choose which windows make the cut.
    shared.sort(key=lambda win: (max(first[win].values()), sum(first[win].values()), win))
    return sorted(win * WINDOW for win in shared[:budget])


def calibrate(planned, traces, budget, limit):
    """Fill spare slots with read windows shared by traces from this exact linked image."""
    times = defaultdict(list)
    for path in traces:
        first = {}
        duration = 1
        with path.open() as stream:
            for number, line in enumerate(stream, 1):
                if not line.strip() or line.startswith("#"):
                    continue
                start, length, reads, writes, tick, last = map(int, line.split())
                end = start + length
                if min(start, reads, writes, tick) < 0 or length <= 0 or not reads + writes or last < tick or end > limit:
                    raise ValueError(f"Invalid or out-of-heap calibration access in {path} at line {number}")
                duration = max(duration, last)
                if reads:
                    for win in range(start // WINDOW, (end - 1) // WINDOW + 1):
                        first[win] = min(tick, first.get(win, tick))
        if not first:
            raise ValueError(f"No heap reads in {path}")
        for win, tick in first.items():
            times[win * WINDOW].append(Fraction(tick, duration))

    suggested = set(planned)
    extra = [off for off, phases in times.items() if len(phases) == len(traces) and off not in suggested]
    extra.sort(key=lambda off: (max(times[off]), sum(times[off]), off))
    return sorted(planned + extra[:budget - len(planned)])


def render(size, windows, existing=None):
    header = f"{MAGIC} {size}"
    text = set()
    if existing is not None:
        if existing.readline().rstrip() != header:
            raise ValueError("Existing text profile has the wrong version or executable size")
        for line in existing:
            tag, raw = line.split()
            value = int(raw, 16)
            if tag not in {"t", "r", "w"} or not 0 <= value < 2**64 or value % PAGE:
                raise ValueError("Malformed existing profile")
            if tag == "t":
                text.add(value)
    lines = [header, *(f"t {value:x}" for value in sorted(text)), *(f"r {value:x}" for value in windows)]
    profile = "\n".join(lines) + "\n"
    if len(profile) > 4 * 1024 * 1024:
        raise ValueError("Profile exceeds Elide's 4 MiB replay limit")
    return profile


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path, help="Final layout report from the guided build")
    parser.add_argument("hints", type=Path, help="Training ranges emitted by heap-layout.py")
    parser.add_argument("executable", type=Path, help="Final linked Elide executable")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--text-profile", type=Path, help="Retain text offsets recorded on this executable")
    parser.add_argument("--workload", type=int, action="append", help="Intersect these training IDs (default all)")
    parser.add_argument("--budget", type=int, default=128, help="Maximum number of 64 KiB heap windows")
    parser.add_argument("--calibrate", type=Path, action="append", default=[],
                        help="Fill unused budget with reads shared by these traces from the final binary")
    args = parser.parse_args()
    objects, limit = read_layout(args.report)
    with args.hints.open() as hints:
        offsets = select_windows(objects, hints, set(args.workload or []), args.budget)
    if args.calibrate:
        offsets = calibrate(offsets, args.calibrate, args.budget, limit)
    size = args.executable.stat().st_size
    if args.text_profile:
        with args.text_profile.open() as existing:
            result = render(size, offsets, existing)
    else:
        result = render(size, offsets)
    if args.output.resolve() in {path.resolve() for path in (args.executable, args.report, args.hints, *args.calibrate)}:
        parser.error("Use a separate output file for the sidecar")
    args.output.write_text(result)
    print(f"Selected {len(offsets)} heap windows from {len(objects)} matched priorities")
