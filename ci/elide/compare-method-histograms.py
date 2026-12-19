#!/usr/bin/env python3
"""Compare two Native Image -H:+PrintMethodHistogram reports, including deoptimization code."""

import argparse
from collections import Counter, defaultdict
from pathlib import Path


def read(path, prefix):
    rows = defaultdict(list)
    with path.open(encoding="utf-8") as report:
        header = [x.strip() for x in next(report).split(";")]
        if header[0:4] != ["Code Size", "Nodes Parsing", "Nodes Before", "Nodes After"] or header[6] != "Code Size" or header[-1] != "Method":
            raise ValueError(f"Unsupported histogram header in {path}")
        for line in report:
            fields = line.strip().split(";", len(header) - 1)
            if not fields[0].strip().isdigit():
                continue
            method = fields[-1].strip()
            if method.startswith(prefix):
                rows[method].append((int(fields[0]) + int(fields[6]), int(fields[2]), int(fields[3])))
    if not rows:
        raise ValueError(f"No methods matching {prefix!r} in {path}")
    return rows


def compare(before, after):
    changes = Counter()
    owners = Counter()
    for method in before.keys() | after.keys():
        left, right = before.get(method, []), after.get(method, [])
        delta = sum(r[0] for r in right) - sum(r[0] for r in left)
        if not left or not right:
            changes["added" if right else "removed"] += delta
        elif len(left) != 1 or len(right) != 1:
            # The printed signature uses abbreviated parameter types and can collide.
            changes["ambiguous"] += delta
        else:
            if left[0][1] != right[0][1]:
                changes["shared, different nodes before"] += delta
            elif left[0][2] != right[0][2]:
                changes["shared, different nodes after only"] += delta
            else:
                changes["shared, equal node counts"] += delta
            owner = method.split("(", 1)[0].rsplit(".", 1)[0]
            owners[owner] += delta
    return changes, owners


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--prefix", default="", help="Fully qualified method or class name prefix")
    args = parser.parse_args()
    changes, owners = compare(read(args.before, args.prefix), read(args.after, args.prefix))
    print(f"{sum(changes.values()):+12,d}  total change in method bytes")
    for name, delta in sorted(changes.items()):
        print(f"{delta:+12,d}  {name}")
    print("Largest changes by declaring class for uniquely matched signatures")
    for name in sorted(owners, key=lambda k: (-abs(owners[k]), k))[:20]:
        print(f"{owners[name]:+12,d}  {name}")


if __name__ == "__main__":
    main()
