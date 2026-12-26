#!/usr/bin/env python3
"""Exercise hosted inlining and compare caller compilation CPU on a Linux SDK."""

import argparse
from collections import Counter
import csv
import io
import json
import os
from pathlib import Path
import runpy
import statistics
import subprocess
import sys
import tempfile
import time
import zipfile


INTEROP_PROBE = """\
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.RootNode;

final class InteropProbe extends RootNode {
    @Child private InteropLibrary cached = InteropLibrary.getFactory().createDispatched(1);

    InteropProbe() {
        super(null);
    }

    @Override
    public Object execute(VirtualFrame frame) {
        // A second receiver class exceeds the limit and installs CachedToUncachedDispatch.
        for (InteropLibrary library : new InteropLibrary[] {cached, InteropLibrary.getUncached()}) {
            for (Object value : new Object[] {"a", 42, true, "b", -1, false}) {
                if (library.isNull(value) || library.isString(value) != (value instanceof String) ||
                                library.isNumber(value) != (value instanceof Integer) || library.isBoolean(value) != (value instanceof Boolean)) {
                    throw new AssertionError("Incorrect interop dispatch for " + value);
                }
            }
        }
        return true;
    }
}
"""


def interop_archive(source, destination=None):
    # Read only the envelope written by RoteCompilationCache. Preserve the original
    # modified UTF strings, target identity and unpatched compilation bytes verbatim.
    data = source.read_bytes()
    stream = io.BytesIO(data)

    def read(size):
        chunk = stream.read(size)
        if len(chunk) != size:
            raise ValueError(f"Truncated Rote archive in {source}")
        return chunk

    def word():
        return read(int.from_bytes(read(2), "big"))

    if word() != b"svm.rote.code.8":
        raise ValueError(f"Unknown Rote code format in {source}")
    word()  # target configuration
    header = data[:stream.tell()]
    owner = b"Lcom/oracle/truffle/api/interop/InteropLibraryGen"
    groups = {name: owner + b"$" + name.encode() + b";." for name in ("UncachedDispatch", "CachedToUncachedDispatch", "Delegate", "Proxy")}
    groups["access$"] = owner + b";.access$"
    # Factory references also occur while specializing a cache and creating a proxy.
    library = b"Lcom/oracle/truffle/api/library/"
    groups["Interop specialization"] = owner + b"$CachedDispatch;.specialize("
    groups["Reflection specialization"] = library + b"ReflectionLibraryGen$CachedDispatch;.specialize("
    groups["Proxy export"] = library + b"LibraryFactory$ProxyExports;.createCached("
    counts = dict.fromkeys(groups, 0)
    selected = []
    for _ in range(int.from_bytes(read(4), "big")):
        start = stream.tell()
        key = word()
        word()  # graph fingerprint and options
        read(int.from_bytes(read(4), "big"))
        # Keep the original dispatch benchmark independent of deoptimization variants.
        if key.endswith(b"#deopt"):
            continue
        # The three accepts stubs already reuse without any factory binding.
        if key.endswith(b";.accepts(Ljava/lang/Object;)Z"):
            continue
        # Only getDelegateLibrary accessors expose the factory. The other synthetic
        # accessors test a message bit or read the delegate and predate symbolic binding.
        if key.startswith(groups["access$"]) and not key.endswith(b")Lcom/oracle/truffle/api/library/Library;"):
            continue
        for group, prefix in groups.items():
            if key.startswith(prefix):
                counts[group] += 1
                selected.append(data[start:stream.tell()])
                break
    if stream.tell() != len(data):
        raise ValueError(f"Unexpected trailing bytes in {source}")
    print(f"{source.name} Truffle dispatch entries {counts}", flush=True)
    if destination and selected:
        destination.write_bytes(header + len(selected).to_bytes(4, "big") + b"".join(selected))
    return len(selected)


class Fixture:
    def __init__(self, options, root):
        home = options.home.resolve(strict=True)
        self.tools = home / "bin"
        self.producer = home / "lib/svm/rote-javac.jar"
        self.root = root
        self.roots = options.roots
        self.stable = self.roots // 4
        self.pairs = options.pairs
        self.nested = options.nested
        self.optimization = options.optimization
        self.flags = [f"-O{self.optimization}", f"--parallelism={options.parallelism}", f"-J-XX:ActiveProcessorCount={options.parallelism}",
                      "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true", "-J-Dsvm.roteBitcode=false",
                      f"-J-Dsvm.rote.cacheDir={root / 'cache'}", "-H:+UnlockExperimentalVMOptions",
                      "-H:NeverInline=dep.Caller.*", "-H:+PrintMethodFlowProfile", "-H:-UnlockExperimentalVMOptions"]
        if options.no_priority:
            self.flags.extend(["-H:+UnlockExperimentalVMOptions", "-H:-AOTPriorityInline", "-H:-UnlockExperimentalVMOptions"])
        if options.explain:
            self.flags.append("-J-Dsvm.roteCode.explain=true")
        if options.heap:
            self.flags.append(f"-J-Xmx{options.heap}")
        paths = ["app", "caller.jar", "changing.jar", "stable.jar"]
        if self.nested:
            # Keep the bridge intact until hosted inlining so that the caller has no
            # direct reference to changing.jar at the start of the high tier.
            # For Truffle, keep the priority inliner from masking a missed host inline.
            policy = "PriorityNeverInline" if options.truffle else "PriorityForceInline"
            self.flags.extend(["-H:+UnlockExperimentalVMOptions", "-H:-AOTTrivialInline",
                               f"-H:{policy}=bridge.Helper.*,changing.Helper.*,stable.Helper.*", "-H:-UnlockExperimentalVMOptions"])
            paths.append("bridge.jar")
        self.paths = os.pathsep.join(str(root / name) for name in paths)
        self.truffle = options.truffle
        self.phases = getattr(options, "phase_benchmark", False)
        if self.truffle:
            probe = runpy.run_path(str(Path(__file__).with_name("check-rote-truffle.py")))
            truffle_cp = probe["indexed_classpath"](home, root, options.truffle_classpath)
            probe_dir = root / "probe"
            probe_dir.mkdir()
            self.paths += os.pathsep + probe["prepare"](home, probe_dir, "TruffleProbe", truffle_cp)
            self.flags.extend(["--gc=serial", "--initialize-at-build-time=TruffleProbe", "-H:+UnlockExperimentalVMOptions",
                               "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime", "-H:-UnlockExperimentalVMOptions"])

    def jdk(self, tool, *args):
        subprocess.run([self.tools / tool, *args], cwd=self.root, check=True)

    def index(self, name):
        (self.root / f"{name}-rote-index.jar").unlink(missing_ok=True)
        self.jdk("java", "-jar", self.producer, f"{name}.jar")

    def library(self, name, source, text, *flags):
        (self.root / source).write_text(text, encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", name, *flags, source)
        self.jdk("jar", "cf", f"{name}.jar", "-C", name, ".")
        self.index(name)

    def helper(self, name, factor):
        self.library(name, "Helper.java", f"""package {name};
            public final class Helper {{
                public static int mix(int x, int y) {{
                    int a = (x ^ (y >>> 7)) * {factor};
                    int b = (a ^ (a >>> 13)) + y;
                    int c = (b * 73) ^ (x << 11);
                    int d = (c ^ (b >>> 5)) + (a << 3);
                    int e = (d + (y >>> 16)) * 117;
                    int f = (e ^ (d << 5)) + (c ^ (x >>> 13));
                    int g = (f + (e << 2)) ^ (d * 23 + (b >>> 19));
                    int h = ((g >>> 1) ^ c) * 211 + (d ^ (y << 7));
                    int j = (h + (b << 11) ^ (c + e)) * 19;
                    int k = ((j ^ (g << 7)) * 61) + (b >>> 12);
                    return k ^ (k >>> 15) ^ j;
                }}
                public static int fold(int x, int y) {{
                    int b = (y + (x << 5)) ^ (x >>> 11);
                    int c = (b ^ (b << 7)) * 29;
                    int d = (x * 17 + (b >>> 9)) ^ (c << 3);
                    int e = (d ^ (d >>> 16)) * 37;
                    int f = (c + (d << 5)) ^ (x >>> 13);
                    return (f + (e << 2)) ^ (x * b);
                }}
            }}""")

    def callers(self):
        target = "bridge" if self.nested else "changing"
        if self.nested:
            self.library("bridge", "Helper.java", """package bridge;
                public final class Helper {
                    public static int mix(int x, int y) { return changing.Helper.mix(x, y); }
                    public static int fold(int x, int y) { return changing.Helper.fold(x, y); }
                }""", "-cp", "changing.jar")
        annotation = "@com.oracle.truffle.api.HostCompilerDirectives.InliningRoot" if self.truffle else ""
        methods = []
        for i in range(self.roots):
            helper = "stable" if i < self.stable else target
            methods.append(f"""
                {annotation}
                public static int run{i}(int x, int y) {{
                    int a = {helper}.Helper.mix(x + {i + 1}, y);
                    int b = {helper}.Helper.fold(a, y ^ {i * 37 + 5});
                    int c = (a ^ (b >>> {i % 17 + 1})) * {101 + i * 2};
                    int d = (c + (x << 3)) ^ (b << 11);
                    return d + (d >>> 16) + (a ^ y);
                }}""")
        self.library("caller", "Caller.java", "package dep; public final class Caller {" + "".join(methods) + "}",
                     "-cp", self.paths)

    def application(self, revision, interop=False):
        dispatch = "new InteropProbe().getCallTarget().call(); " if interop else ""
        probe = f"if (args.length == 0) {{ {dispatch}TruffleProbe.main(args); return; }}" if self.truffle else ""
        calls = "\n".join(f"x = dep.Caller.run{i}(x, seed);" for i in range(self.roots))
        (self.root / "Runner.java").write_text(f"""{INTEROP_PROBE if interop else ""}public final class Runner {{
            public static void main(String[] args) {{
                {probe}
                int seed = Integer.parseInt(args[0]);
                int x = seed + {revision};
                {calls}
                System.out.println(x);
            }}
        }}""", encoding="utf-8")
        self.jdk("javac", "-proc:none", "-d", "app", "-cp", self.paths, "Runner.java")

    def profile(self, work):
        report, = (work / "reports").glob("method_compilation_profile_*.csv")
        outcomes = Counter()
        truffle = Counter()
        truffle_cpu = Counter()
        cpu = 0
        helper_tasks = 0
        with report.open(encoding="utf-8", newline="") as stream:
            for row in csv.DictReader(stream):
                if row["phase"] != "compile":
                    continue
                if row["source"].endswith("/caller.jar"):
                    outcomes[row["outcome"]] += int(row["tasks"])
                    cpu += int(row["cpu_ns"])
                elif row["source"].endswith(("/changing.jar", "/stable.jar", "/bridge.jar")):
                    helper_tasks += int(row["tasks"])
                elif self.truffle and row["origin"] in ("org.graalvm.truffle", "org.graalvm.truffle.runtime"):
                    truffle[row["outcome"].partition("/")[0]] += int(row["tasks"])
                    truffle_cpu[row["outcome"]] += int(row["cpu_ns"])
        if self.truffle:
            total = sum(truffle_cpu.values())
            print(f"{work.name} Truffle API and runtime compilation CPU {total / 1e6:.2f} ms, tasks {dict(truffle)}", flush=True)
            # A graph's first rejection can hide other unsupported nodes. Count only
            # complete results at each stage, independently of the synthetic roots.
            for stage in ("record", "verify", "reused"):
                keys = [prefix + stage for prefix in ("code_", "code_post_inline_", "code_post_host_inline_", "code_deopt_")]
                count = sum(truffle[key] for key in keys)
                if count:
                    cost = sum(truffle_cpu[key] for key in keys)
                    print(f"  {stage} {count}/{sum(truffle.values())} tasks, {cost / 1e6:.2f} ms ({cost / max(total, 1):.2%} of Truffle compilation CPU)", flush=True)
            for reason, ns in truffle_cpu.most_common(5):
                print(f"  {reason} {ns / 1e6:.2f} ms ({ns / max(total, 1):.1%})", flush=True)
        print(f"{work.name} caller.jar compilation CPU {cpu / 1e6:.2f} ms, tasks {dict(outcomes)}, helper tasks {helper_tasks}", flush=True)
        # At -O3 the helper bodies must actually disappear. A hit after an inliner that
        # kept every call would exercise the checkpoint without testing folded callees.
        if self.optimization == 3 and helper_tasks:
            raise RuntimeError(f"Helpers still required standalone compilations in {report}")
        if sum(outcomes.values()) != self.roots:
            raise RuntimeError(f"Expected {self.roots} independent caller compilations in {report}")
        return outcomes, cpu, truffle

    def build(self, mode, outcome, expected, *flags, interop_entries=0):
        work = self.root / mode
        work.mkdir()
        image = work / "runner"
        print(f"Building Rote hosted inlining probe ({mode})", flush=True)
        start = time.monotonic()
        run = subprocess.run([self.tools / "native-image", *self.flags, *flags, "-cp", self.paths, "-o", image, "Runner"],
                             cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        (work / "build.log").write_text(run.stdout, encoding="utf-8")
        elapsed = time.monotonic() - start
        if run.returncode:
            print(run.stdout, flush=True)
            run.check_returncode()
        for line in run.stdout.splitlines():
            if line.startswith(("Rote post-inlining ", "Rote dependency code ")):
                print(line, flush=True)
        print(f"{mode} build elapsed {elapsed:.2f} s", flush=True)
        outcomes, cpu, truffle = self.profile(work)
        if self.truffle:
            subprocess.run([image], cwd=work, check=True, timeout=120)
        for seed in ("0", "-19", "2147483647", "-2147483648"):
            reference = subprocess.check_output([self.tools / "java", "-cp", self.paths, "Runner", seed], cwd=work)
            actual = subprocess.check_output([image, seed], cwd=work)
            if actual != reference:
                raise RuntimeError(f"{mode} mismatch for {seed}, expected {reference!r}, got {actual!r}")
        if self.truffle:
            # Require the host inliner to actually fetch the callees for these roots.
            outcome = outcome.replace("code_post_inline_", "code_post_host_inline_")
            if not truffle[outcome]:
                raise RuntimeError(f"{mode} no {outcome} tasks in the Truffle libraries")
        if outcomes[outcome] != expected:
            raise RuntimeError(f"{mode} expected {expected} {outcome} tasks, got {outcomes[outcome]}")
        if mode in ("changed", "repacked") and outcomes["code_graph"] != self.roots - self.stable:
            raise RuntimeError(f"Expected exact graph misses for the changed JAR in {mode}")
        if interop_entries:
            hits = sum(truffle[key] for key in ("code_reused", "code_post_inline_reused", "code_post_host_inline_reused"))
            print(f"Isolated Truffle dispatch methods reused after editing the application {hits}/{interop_entries}", flush=True)
            return hits
        return cpu / 1e6, elapsed

    def measure_phases(self, read):
        profile = runpy.run_path(str(Path(__file__).with_name("profile-rote-cost.py")))["profile"]
        modes = ("disabled", "analysis", "replay")
        samples = {mode: [] for mode in modes}
        # Each mode sees the exact same edited runner. Capture and verification warm
        # the local analysis cache before the first timed comparison.
        for repetition in range(self.pairs):
            for mode in (modes if repetition % 2 == 0 else modes[::-1]):
                label = f"{mode}-{repetition}"
                flags = self.flags
                try:
                    if mode == "disabled":
                        self.flags = [arg for arg in flags if not arg.startswith("-J-Dsvm.graphCache")]
                    _, elapsed = self.build(label, "code_post_inline_reused" if mode == "replay" else "disabled",
                                            self.roots, read if mode == "replay" else "-J-Dsvm.roteCode=false")
                finally:
                    self.flags = flags
                work = self.root / label
                data = profile(next(work.glob("reports/method_flow_profile_*.csv")),
                               next(work.glob("reports/method_compilation_profile_*.csv")), work / "build.log")
                if not data.get("stage_ms") or not data.get("compile_ns"):
                    raise RuntimeError("This benchmark requires a builder with phase timing support")
                data["elapsed_s"] = elapsed
                (work / "phases.json").write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
                deopts = sum(row["compile_outcomes"].get("code_deopt_reused", {}).get("tasks", 0)
                             for row in data["artifacts"] if row["origin"] in ("org.graalvm.truffle", "org.graalvm.truffle.runtime"))
                summaries = data["pack_totals"].get("local analysis", {}).get("replayed", 0)
                if mode != "disabled" and not summaries:
                    raise RuntimeError("No local analysis summaries replayed")
                if mode == "replay" and not deopts:
                    raise RuntimeError("No Truffle deoptimization targets replayed")
                if mode != "replay" and deopts or mode == "disabled" and summaries:
                    raise RuntimeError(f"Unexpected reuse in {mode}")
                samples[mode].append(data)
                print(f"{label} elapsed {elapsed:.2f}s, stage_ms {data['stage_ms']}, compile_ns {data['compile_ns']}, deopt hits {deopts}, local summaries {summaries}", flush=True)
        for mode, rows in samples.items():
            print(f"{mode} median elapsed {statistics.median(row['elapsed_s'] for row in rows):.2f}s", flush=True)

    def check(self, min_interop_hits=None):
        self.helper("stable", 43)
        self.helper("changing", 31)
        self.callers()
        interop = min_interop_hits is not None or self.phases
        if interop:
            # This fixture never creates a constant root. A dummy target retained through
            # instrumentation during preinitialization would make type IDs depend on GC timing.
            self.flags.extend(["--initialize-at-build-time=InteropProbe", "-H:+UnlockExperimentalVMOptions",
                               "-H:AbortOnTypeReachable=com.oracle.truffle.api.nodes.RootNode$Constant", "-H:-UnlockExperimentalVMOptions"])
        self.application(0, interop)
        raw = self.root / "raw.bin"
        verified = self.root / "verified.bin"
        read = f"-J-Dsvm.roteCode.read={verified}"
        self.build("capture", "code_post_inline_record", self.roots, f"-J-Dsvm.roteCode.write={raw}")
        self.build("verify", "code_post_inline_verify", self.roots, f"-J-Dsvm.roteCode.read={raw}",
                   "-J-Dsvm.roteCode.verify=true", f"-J-Dsvm.roteCode.write={verified}")
        self.application(17, interop)
        if self.phases:
            self.measure_phases(read)
            return
        if interop:
            # Exclude all other SDK and library hits from the aggregate Truffle counts.
            isolated = self.root / "interop.bin"
            interop_archive(raw)
            count = interop_archive(verified, isolated)
            hits = 0
            if count:
                hits = self.build("interop", "code_no_entry", self.roots, f"-J-Dsvm.roteCode.read={isolated}", interop_entries=count)
            else:
                print("No verified interop entries to replay", flush=True)
            if hits < min_interop_hits:
                raise RuntimeError(f"Expected at least {min_interop_hits} isolated interop hits, got {hits}")
            return
        # Both timed builds use the same edited application and warmed analysis cache.
        times = {"baseline": [], "reuse": []}
        for pair in range(self.pairs):
            for mode in (("baseline", "reuse") if pair % 2 == 0 else ("reuse", "baseline")):
                label = f"{mode}-{pair}"
                if mode == "baseline":
                    result = self.build(label, "disabled", self.roots, "-J-Dsvm.roteCode=false")
                else:
                    result = self.build(label, "code_post_inline_reused", self.roots, read)
                times[mode].append(result)
        for mode, samples in times.items():
            cpu, wall = map(statistics.median, zip(*samples))
            print(f"{mode} median caller.jar compilation CPU {cpu:.2f} ms, median elapsed {wall:.2f} s", flush=True)
        # Every class and graph can still match. Require the exact inlined JAR binding.
        with zipfile.ZipFile(self.root / "changing.jar", "a") as jar:
            jar.writestr("revision", b"2")
        self.index("changing")
        self.build("repacked", "code_post_inline_reused", self.stable, read)
        self.helper("changing", 53)
        self.build("changed", "code_post_inline_reused", self.stable, read)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--parallelism", type=int, default=4)
    parser.add_argument("--heap")
    parser.add_argument("--explain", action="store_true", help="Split graph misses by the first rejection in the compilation profile")
    parser.add_argument("--truffle", action="store_true", help="Exercise Truffle host inlining and guest deoptimization")
    parser.add_argument("--phase-benchmark", action="store_true", help="Compare disabled, analysis-only and full replay on the edited Truffle application")
    parser.add_argument("--isolate-interop", action="store_true", help="Replace timed and JAR edit builds with replay of verified Truffle dispatch methods")
    parser.add_argument("--min-interop-hits", type=int, help="Require at least this many hits with --isolate-interop (default: report only)")
    parser.add_argument("--no-priority", action="store_true", help="Exercise the Truffle host inliner without priority inlining")
    parser.add_argument("--truffle-classpath", help="Truffle and SDK JARs for --truffle (defaults to mx build outputs)")
    parser.add_argument("--nested", action="store_true", help="Force nested inlining through an unchanged intermediate JAR")
    parser.add_argument("--pairs", type=int, default=1, help="Number of baseline and warm pairs, with alternating order")
    parser.add_argument("--optimization", type=int, choices=(2, 3), default=3)
    parser.add_argument("--roots", type=int, default=64)
    parser.add_argument("--work-dir", type=Path, help="Keep intermediate files in a new subdirectory here")
    options = parser.parse_args()
    if options.phase_benchmark and (not options.truffle or options.isolate_interop or not options.work_dir):
        parser.error("--phase-benchmark requires --truffle and --work-dir and excludes --isolate-interop")
    if (options.truffle_classpath or options.no_priority or options.isolate_interop) and not options.truffle:
        parser.error("--truffle-classpath, --no-priority and --isolate-interop require --truffle")
    if options.min_interop_hits is not None and (not options.isolate_interop or options.min_interop_hits < 0):
        parser.error("--min-interop-hits requires --isolate-interop and a non-negative count")
    minimum = (options.min_interop_hits or 0) if options.isolate_interop else None
    if not sys.platform.startswith("linux"):
        parser.error("This benchmark requires Linux thread CPU time")
    if not 4 <= options.roots <= 512 or options.parallelism < 1 or options.pairs < 1:
        parser.error("Use 4 to 512 roots and positive parallelism and pair counts")
    if options.work_dir:
        options.work_dir.mkdir(parents=True, exist_ok=True)
        root = Path(tempfile.mkdtemp(prefix="rote-inlining-", dir=options.work_dir.resolve()))
        print(f"Keeping inlining probe in {root}", flush=True)
        Fixture(options, root).check(minimum)
    else:
        with tempfile.TemporaryDirectory(prefix="rote-inlining-") as temp:
            Fixture(options, Path(temp).resolve()).check(minimum)


if __name__ == "__main__":
    main()
