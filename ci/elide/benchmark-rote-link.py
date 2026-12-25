#!/usr/bin/env python3
"""Compare explicit Rote linkage with ordinary Java on Linux x86-64. Never run during SDK assembly."""

import argparse
import json
from pathlib import Path
import runpy
from statistics import median
import subprocess
import tempfile
from time import perf_counter

from rote_facts import link_input, scalar_functions


HERE = Path(__file__).resolve().parent
PACKAGE = runpy.run_path(str(HERE / "package-rote.py"))
TARGET = "x86_64-unknown-linux-gnu"
METHOD = ["java.base", "java/lang/Integer", "bitCount", "(I)I"]
SOURCE = """
public class Probe {
    static int run(int x, int n) {
        int result = 0;
        for (int i = 0; i < n; i++) {
            x = 31 * x + i;
            result += CALL(x);
        }
        return result;
    }

    public static void main(String[] args) {
        int seed = Integer.parseInt(args[0]);
        int warm = run(seed, 1000000);
        long start = System.nanoTime();
        int result = run(seed, 20000000);
        long elapsed = System.nanoTime() - start;
        System.out.println(warm + " " + result + " " + elapsed);
    }
}
"""
BINDING = """
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

@CContext(Probe.Headers.class)
public class Probe {
    public static class Headers implements CContext.Directives {}
    @CFunction(value = "SYMBOL", transition = CFunction.Transition.NO_TRANSITION)
    static native int bits(int x);
"""


def coverage(report, packs):
    # Native Image reports signatures without the defining loader or class digest.
    # This gives a candidate count only. A consumer must independently verify identity.
    signatures = set()
    types = {"I": "int", "J": "long", "Z": "boolean"}
    for path in packs:
        for _, owner, name, desc, _ in scalar_functions(path):
            params = ", ".join(types[kind] for kind in desc[1:-2])
            signatures.add(f"{owner.replace('/', '.')}.{name}({params}) {types[desc[-1]]}")
    read = runpy.run_path(str(HERE / "compare-method-histograms.py"))["read"]
    compiled = read(report, "")
    candidates = compiled.keys() & signatures
    return {"available_signatures": len(signatures),
            "compiled_methods": sum(len(rows) for rows in compiled.values()),
            "candidate_methods": sum(len(compiled[name]) for name in candidates),
            "code_bytes_including_deopts": sum(row[0] for rows in compiled.values() for row in rows),
            "candidate_bytes_including_deopts": sum(row[0] for name in candidates for row in compiled[name]),
            "matches": sorted(candidates)}


def module_times(sdk, llvm, work, root, rounds):
    # Start from the same serialized graphs on every regeneration. Compile the decoder once.
    exports = PACKAGE["EXPORTS"]
    subprocess.run([sdk / "bin/javac", "-proc:none", *exports, "-d", work, HERE / "RoteGraphs.java"], check=True)
    times = []
    for _ in range(rounds):
        start = perf_counter()
        subprocess.run([sdk / "bin/java", "-ea", "-XX:+UnlockExperimentalVMOptions", "-XX:+EnableJVMCI",
                        *exports, "-cp", work, "RoteGraphs", work, root / "sdk-methods.zip"], check=True)
        portable = subprocess.check_output([llvm / "llvm-as", "-o", "-"], input=(work / "1.ll").read_bytes())
        generated = PACKAGE["specialize"](portable, TARGET, llvm)
        lowered = perf_counter()
        module, rows = link_input(root, TARGET)
        loaded = perf_counter()
        if generated != module:
            raise AssertionError("Target bitcode differs from regeneration. Check the SDK and LLVM versions.")
        times.append({"regenerate_ms": (lowered - start) * 1000, "read_ms": (loaded - lowered) * 1000})
    print(json.dumps({"module_bytes": len(module), "functions": len({row[4] for row in rows}),
                      "samples": times, "medians": medians(times)}), flush=True)


def link_times(llvm, root, rounds):
    # Hold caller.o and sdk.bc constant to isolate the driver's treatment of the module.
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        bc, rows = link_input(root, TARGET)
        symbol, = [row[4] for row in rows if row[:4] == METHOD]
        (work / "sdk.bc").write_bytes(bc)
        (work / "caller.c").write_text(f"""
            extern int {symbol}(int);
            int main(int argc, char **argv) {{ return {symbol}(argc) != 1; }}
        """)
        clang = [llvm / "clang", "-O2", "-flto=thin"]
        subprocess.run([*clang, "-c", "caller.c", "-o", "caller.o"], cwd=work, check=True)
        flags = {"driver_ms": ["sdk.bc"], "direct_ms": ["-Xlinker", "sdk.bc"],
                 "cached_ms": ["-Xlinker", "sdk.bc", "-Wl,--thinlto-cache-dir=cache"]}
        samples = []
        for i in range(rounds + 1):
            sample = {}
            order = list(flags)
            start_index = i % len(order)
            for name in order[start_index:] + order[:start_index]:
                start = perf_counter()
                subprocess.run([*clang, "-fuse-ld=lld", "-Wl,--gc-sections", "caller.o", *flags[name],
                                "-o", "caller"], cwd=work, check=True)
                sample[name] = (perf_counter() - start) * 1000
                subprocess.run([work / "caller"], cwd=work, check=True)
            if i:  # Prime the local ThinLTO cache before timing repeated links.
                samples.append(sample)
        if not any((work / "cache").glob("llvmcache-*")):
            raise AssertionError("Missing ThinLTO cache")
        print(json.dumps({"links": samples, "medians": medians(samples)}))


def build(sdk, llvm, work, root, reuse):
    start = perf_counter()
    # Match Native Image's CPU baseline for the LLVM backend too. Otherwise LLVM
    # lowers ctpop to software while Graal can use the POPCNT instruction.
    linker = ["-fuse-ld=lld", "-flto=thin", "-Wl,-plugin-opt=mcpu=haswell"]
    source = SOURCE.replace("CALL", "Integer.bitCount")
    if reuse:
        bc, rows = link_input(root, TARGET)
        symbol, = [row[4] for row in rows if row[:4] == METHOD]
        module = work / "sdk.bc"
        module.write_bytes(bc)
        linker.extend(["-Xlinker", str(module)])
        source = SOURCE.replace("public class Probe {", BINDING.replace("SYMBOL", symbol)).replace("CALL", "bits")
    (work / "Probe.java").write_text(source)
    subprocess.run([sdk / "bin/javac", "-proc:none", "Probe.java"], cwd=work, check=True)
    args = [sdk / "bin/native-image", "-O2", "-march=haswell", "--parallelism=8", "-J-XX:ActiveProcessorCount=8", "-J-Xmx6g",
            "-H:+UnlockExperimentalVMOptions", "-H:-DeleteLocalSymbols", f"-H:CCompilerPath={llvm}/clang",
            *("-H:NativeLinkerOption=" + flag for flag in linker), "-H:-UnlockExperimentalVMOptions",
            "-cp", ".", "Probe", "probe"]
    proc = subprocess.run(args, cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    elapsed = perf_counter() - start
    if proc.returncode:
        raise RuntimeError(proc.stdout)
    exe = work / "probe"
    names = subprocess.check_output([llvm / "llvm-nm", "--defined-only", "--just-symbol-name", exe], text=True)
    retained = [name for name in names.splitlines() if name.startswith("rote_")]
    if retained != ([symbol] if reuse else []):
        raise AssertionError(f"Unexpected retained functions {retained}")
    results = []
    run_times = []
    for seed in ("7", "-1", "123456789"):
        warm, result, ns = subprocess.check_output([exe, seed], text=True).split()
        results.append((warm, result))
        run_times.append(int(ns) / 1e6)
    return results, {"build_s": elapsed, "exe_bytes": exe.stat().st_size, "loop_ms": median(run_times)}


def medians(samples):
    return {k: median(row[k] for row in samples) for k in samples[0]}


def benchmark(sdk, llvm, rounds):
    root = sdk / "lib/svm/rote"
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        module_times(sdk, llvm, work, root, rounds)
        samples = {"java": [], "linked": []}
        for i in range(rounds):
            pair = []
            for name in (["java", "linked"] if i % 2 == 0 else ["linked", "java"]):
                directory = work / f"{i}-{name}"
                directory.mkdir()
                results, stats = build(sdk, llvm, directory, root, name == "linked")
                pair.append(results)
                samples[name].append(stats)
                print(json.dumps({"round": i + 1, name: stats}), flush=True)
            if pair[0] != pair[1]:
                raise AssertionError(f"Different Java and linked results {pair}")
        print(json.dumps({"medians": {name: medians(rows) for name, rows in samples.items()}}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path)
    parser.add_argument("llvm_bin", type=Path, nargs="?")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--links-only", action="store_true", help="Compare Clang driver, direct LLD and cached links")
    modes.add_argument("--histogram", type=Path, help="Estimate coverage of a -H:+PrintMethodHistogram report")
    parser.add_argument("--jar", action="append", type=Path, default=[], help="Additional JAR or classifier for coverage")
    parser.add_argument("--rounds", type=int, default=5)
    args = parser.parse_args()
    if args.histogram:
        print(json.dumps(coverage(args.histogram, [args.sdk / "lib/svm/rote", *args.jar])))
    elif args.llvm_bin and args.rounds > 0 and not args.jar:
        if args.links_only:
            link_times(args.llvm_bin.resolve(), args.sdk / "lib/svm/rote", args.rounds)
        else:
            benchmark(args.sdk.resolve(), args.llvm_bin.resolve(), args.rounds)
    else:
        parser.error("supply LLVM bin and a positive round count, or --histogram with optional --jar inputs")
