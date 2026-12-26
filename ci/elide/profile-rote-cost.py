#!/usr/bin/env python3
"""Rank Native Image method work by declaring module or code source.

Use -H:+PrintMethodFlowProfile for both reports, and optionally
-J-Dsvm.graphCache.trace=true for pack counters. Pass files from one build.
The report adds worker measurements. Use a separate timer for elapsed time.
"""

import argparse
from collections import Counter, defaultdict
import csv
import json
from pathlib import Path
import re
from urllib.parse import unquote, urlsplit


def read_rows(path, required):
    with path.open(encoding="utf-8", newline="") as stream:
        rows = csv.DictReader(stream)
        missing = set(required).difference(rows.fieldnames or ())
        if missing:
            raise ValueError(f"{path} missing columns {sorted(missing)}")
        for row in rows:
            if None in row or None in row.values():
                raise ValueError(f"{path} malformed row at line {rows.line_num}")
            yield row


def number(value):
    n = int(value)
    if n < 0:
        raise ValueError(f"Negative measurement {n}")
    return n


def trace_counters(path):
    # A pack can cover multiple modules. Keep counts separate from CPU attribution.
    packs = defaultdict(dict)
    archive_counts = {}
    diagnostics = []
    stages = {}
    with path.open(encoding="utf-8", errors="replace") as stream:
        for line in stream:
            if line.startswith("Native Image stage_ms "):
                stages.update({k.lower(): int(v) for k, v in re.findall(r"([A-Z_]+)=(\d+)", line) if k != "TOTAL"})
            elif line.startswith("Native Image link_ms="):
                stages["link"] = number(line.partition("=")[2])
            summary = re.match(r"(Rote machine code|Rote restored bindings|Rote dependency code|Rote post-inlining|Rote bitcode|Platform graph cache) (\w+=\d+.*)", line)
            if summary:
                archive_counts[summary[1]] = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", summary[2])}
                continue
            match = re.match(r"Rote (methods|graph templates|local analysis|flows|dependency) (.+?) ((?:indexed|captured|owners|summaries)=\d+.*)", line)
            if match:
                category, artifact, values = match.groups()
                if values.startswith("owners="):
                    category = "discovery"
                packs[artifact][category] = {k: int(v) for k, v in re.findall(r"(\w+)=(\d+)", values)}
            elif line.startswith(("Rote methods ignored ", "Rote dependency ignored ", "Rote bitcode ignored ",
                                  "Rote code archive ignored ", "Rote graph cache write skipped ",
                                  "Platform graph cache ignored ", "Platform graph configuration misses ")):
                diagnostics.append(line.strip())
    totals = defaultdict(Counter)
    for groups in packs.values():
        for group, counts in groups.items():
            totals[group].update(counts)
    return {"stage_ms": stages, "packs": packs, "pack_totals": totals, "archives": archive_counts, "diagnostics": diagnostics}


def profile(flow, compilation=None, trace=None):
    times = defaultdict(Counter)
    sources = defaultdict(set)
    outcomes = defaultdict(lambda: defaultdict(Counter))
    totals = Counter()
    breakdown = defaultdict(Counter)
    clock = None
    for row in read_rows(flow, ("origin",)):
        if clock is None:
            clocks = [kind for kind in ("cpu_ns", "worker_ns") if "parse_" + kind in row]
            if len(clocks) != 1:
                raise ValueError(f"{flow} requires a single CPU or worker clock")
            clock = clocks[0]
            phases = [k.removesuffix("_" + clock) for k in row if k.endswith("_" + clock)]
        for phase in phases:
            times[row["origin"]][phase] += number(row[f"{phase}_{clock}"])
    if clock is None:
        raise ValueError(f"{flow} is empty")
    if compilation:
        for row in read_rows(compilation, ("origin", "source", "phase", "outcome", "tasks", clock)):
            origin = row["origin"]
            if row["source"]:
                sources[origin].add(row["source"])
            phase = row["phase"]
            if phase not in ("hosted_parse", "inline", "compile"):
                raise ValueError(f"Unknown compilation phase {phase}")
            ns = number(row[clock])
            times[origin][phase] += ns
            if phase == "compile":
                if "compiler_" + clock in row:
                    costs = {key: number(row[key + "_" + clock]) for key in ("lookup", "compiler", "capture")}
                    if "prefix_" + clock in row:
                        costs["prefix"] = number(row["prefix_" + clock])
                    costs["other"] = number(ns - sum(costs.values()))
                    breakdown[origin].update(costs)
                outcome = row["outcome"] or "unknown"
                outcomes[origin][outcome].update(tasks=number(row["tasks"]), ns=ns)

    artifacts = []
    results = defaultdict(Counter)
    for origin, measurements in times.items():
        totals.update(measurements)
        for name, counts in outcomes[origin].items():
            results[name].update(counts)
        artifacts.append({
            "origin": origin,
            "compile_ns": breakdown.get(origin),
            "sources": sorted(sources[origin]),
            "phase_ns": measurements,
            "analysis_ns": sum(measurements[k] for k in phases),
            "total_ns": sum(measurements.values()),
            "compile_outcomes": dict(outcomes[origin]) if compilation else None,
        })
    report = {
        "clock": clock,
        "compile_ns": sum(breakdown.values(), Counter()) if breakdown else None,
        "phase_ns": totals,
        "analysis_ns": sum(totals[k] for k in phases),
        "total_ns": sum(totals.values()),
        "compile_outcomes": dict(results) if compilation else None,
        "artifacts": sorted(artifacts, key=lambda a: (-a["total_ns"], a["origin"])),
    }
    if trace:
        report.update(trace_counters(trace))
    return report


def label(value):
    if value.startswith("file:"):
        return unquote(urlsplit(value).path).rstrip("/").split("/")[-1]
    return value


def print_report(data, top):
    clock = "CPU" if data["clock"] == "cpu_ns" else "worker"
    total = data["total_ns"]
    print(f"Measured {clock} seconds  {total / 1e9:.3f}    Method flows  {data['analysis_ns'] / 1e9:.3f}")
    print("  ".join(f"{phase} {ns / 1e9:.3f}" for phase, ns in data["phase_ns"].items()))
    compiled = data["compile_outcomes"] is not None
    if not compiled:
        print("Compilation profile unavailable")
    print("\n Share    Analysis    Parse   Decode   H.parse   Inline   Compile   Module or code source")
    for row in data["artifacts"][:top]:
        times = row["phase_ns"]
        share = row["total_ns"] / total if total else 0
        compiled_times = [f"{times[name] / 1e9:.3f}" if compiled else "-" for name in ("hosted_parse", "inline", "compile")]
        name = label(row["origin"])
        if len(row["sources"]) == 1 and label(row["sources"][0]) != name:
            name += " (" + label(row["sources"][0]) + ")"
        print(f"{share:6.1%}  {row['analysis_ns'] / 1e9:10.3f}  {times['parse'] / 1e9:7.3f}  {times['decode'] / 1e9:7.3f}"
              f"  {compiled_times[0]:>8}  {compiled_times[1]:>7}  {compiled_times[2]:>8}   {name}")
    if compiled:
        print(f"\n{clock} seconds     Tasks   Compilation outcome")
        for outcome, counts in sorted(data["compile_outcomes"].items(), key=lambda entry: -entry[1]["ns"]):
            print(f"{counts['ns'] / 1e9:11.3f}  {counts['tasks']:8}   {outcome}")
    if data.get("compile_ns"):
        print("Compilation breakdown (included in compile)", " ".join(f"{name} {ns / 1e9:.3f}s" for name, ns in data["compile_ns"].items()))
    if data.get("stage_ms"):
        print("Elapsed stages in ms (link included in write)", " ".join(f"{key}={value}" for key, value in data["stage_ms"].items()))
    if data.get("packs"):
        print(f"\nRote totals across {len(data['packs'])} origins")
        for group, counts in data["pack_totals"].items():
            print(" ", group, " ".join(f"{k}={v}" for k, v in counts.items()))
    for group, counts in data.get("archives", {}).items():
        print(group, " ".join(f"{k}={v}" for k, v in counts.items()))
    for message in data.get("diagnostics", ()):
        print(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flow", required=True, type=Path, help="method_flow_profile_*.csv")
    parser.add_argument("--compile", type=Path, help="method_compilation_profile_*.csv")
    parser.add_argument("--trace", type=Path, help="Native Image build log with Rote counters")
    parser.add_argument("--top", type=int, default=20, help="maximum artifact rows in text output")
    parser.add_argument("--json", action="store_true", help="all artifacts with per-origin compilation outcomes")
    args = parser.parse_args()
    if args.top < 1:
        parser.error("--top must be positive")
    try:
        report = profile(args.flow, args.compile, args.trace)
    except (ValueError, OSError, csv.Error) as exc:
        parser.error(str(exc))
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print_report(report, args.top)


if __name__ == "__main__":
    main()
