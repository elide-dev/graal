#!/usr/bin/env python3
"""Exercise Rote extraction, graph decoding and LLVM regeneration without building a Native Image."""
import hashlib
import io
import json
from pathlib import Path
import runpy
import subprocess
import sys
import tarfile
import tempfile
import zipfile

from rote_facts import link_input, method_rows


PACKAGE = runpy.run_path(str(Path(__file__).with_name("package-rote.py")))
SOURCE = """
public class Example {
    static { if (Boolean.getBoolean("never")) throw new AssertionError(); }
    static int field;
    static int hash(int x, int y) { return 31 * x + y; }
    static long shift(long x, int n) { return (x >>> n) ^ (x << n); }
    static int narrow(int x, long y) { long v = x - y; return (int) (-v >> x); }
    static int divide(int x) { return 5 / x; }
    static synchronized long monitor(long x) { return x; }
    static Object effects(String s) {
        try {
            field = s.length();
            return new int[field][2];
        } catch (IllegalArgumentException e) {
            return "failed " + s;
        }
    }
    static Runnable lambda() { return () -> field++; }
}
"""


def check(sdk, llvm, work):
    java = sdk / "bin"
    source = work / "Example.java"
    source.write_text(SOURCE)
    subprocess.run([java / "javac", "-proc:none", source], check=True)
    binary = work / "example.jar"
    with zipfile.ZipFile(binary, "w") as jar:
        jar.write(work / "Example.class", "Example.class")
    empty = work / "empty.jar"
    with zipfile.ZipFile(empty, "w") as jar:
        jar.writestr("resource.txt", b"no classes")
    PACKAGE["generate"](sdk, llvm, work, [binary, empty], [])
    reject_link(empty, "portable", "No supported scalar functions")
    row, = method_rows(binary, "Example")
    methods = {method["name"]: method for method in row["methods"]}
    symbols = {name: method["graph"] for name, method in methods.items() if "graph" in method}
    if set(symbols) != {"hash", "shift", "narrow"}:
        raise AssertionError(symbols)
    effects = methods["effects"]
    sites = {site[1]: site for site in effects["sites"]}
    if (not {"PUTSTATIC", "GETSTATIC", "MULTIANEWARRAY", "INVOKEDYNAMIC"}.issubset(sites)
            or sites["INVOKEVIRTUAL"][4:] != ["java/lang/String", "length", "()I"]
            or effects["handlers"][0][-1] != "java/lang/IllegalArgumentException"
            or "LambdaMetafactory" not in str(methods["lambda"]["sites"])):
        raise AssertionError(methods)
    with zipfile.ZipFile(work / "example-rote-methods.jar") as pack:
        manifest = json.loads(pack.read("META-INF/rote/manifest.json"))
        if set(manifest["bitcode"]) != {"portable", *PACKAGE["TARGETS"]}:
            raise AssertionError(manifest)
        for target, digest in manifest["bitcode"].items():
            bc = pack.read("META-INF/rote/" + target + ".bc")
            selected, rows = link_input(binary, target)
            if selected != bc or hashlib.sha256(bc).hexdigest() != digest:
                raise AssertionError(target)
            expected = [["jar", "Example", m["name"], m["descriptor"], m["graph"]]
                        for m in row["methods"] if "graph" in m]
            if rows != expected:
                raise AssertionError(rows)
            ir = subprocess.check_output([llvm / "llvm-dis", "-o", "-"], input=bc)
            if target == "portable":
                if b"target triple" in ir or b"target datalayout" in ir:
                    raise AssertionError("Portable module contains target data")
            else:
                if (target.encode() not in ir or b"target datalayout" not in ir or b"^0 = module:" not in ir
                        or b"hash: (" not in ir or b"hash: (0, 0, 0, 0, 0)" in ir or b"summaries: (function:" not in ir):
                    raise AssertionError(target)
                check_link(work, llvm, target, bc, symbols)
            for triple in PACKAGE["TARGETS"] if target == "portable" else [target]:
                obj = work / "sample.o"
                subprocess.run([llvm / "llc", "-mtriple=" + triple, "-filetype=obj", "-o", obj], input=bc, check=True)
                if triple == "x86_64-unknown-linux-gnu":
                    test_native(work, obj, symbols)

    check_coverage(work, binary)
    check_bundles(work)
    check_rejections(work, binary)
    with binary.open("ab") as stream:
        stream.write(b"changed")
    reject_link(binary, "portable", "stale")
    try:
        list(method_rows(binary, "Example"))
    except ValueError as error:
        if "stale" not in str(error):
            raise
    else:
        raise AssertionError("Accepted stale method facts")


def check_coverage(work, binary):
    report = work / "methodhistogram.txt"
    report.write_text(
        "Code Size; Nodes Parsing; Nodes Before; Nodes After; Is Trivial; Deopt Target; Code Size; Method\n"
        "32; 8; 8; 8; T; D; 7; Example.hash(int, int) int\n"
        "21; 8; 8; 8; T;  ; 0; Example.hash(int, long) int\n"
        "17; 8; 8; 8; T;  ; 0; Example.narrow(int, long) int\n")
    coverage = runpy.run_path(str(Path(__file__).with_name("benchmark-rote-link.py")))["coverage"]
    stats = coverage(report, [binary])
    if (stats["compiled_methods"], stats["candidate_methods"], stats["candidate_bytes_including_deopts"]) != (3, 2, 56):
        raise AssertionError(stats)


def reject_link(binary, target, reason):
    try:
        link_input(binary, target)
    except ValueError as error:
        if reason not in str(error):
            raise
    else:
        raise AssertionError(f"Expected rejection for {reason}")


def check_rejections(work, binary):
    reject_link(binary, "not-a-target", "requested target")
    classifier = work / "example-rote-methods.jar"
    good = classifier.read_bytes()
    with zipfile.ZipFile(io.BytesIO(good)) as pack:
        members = {name: pack.read(name) for name in pack.namelist()}
    for member in ("portable.bc", "functions.jsonl"):
        with zipfile.ZipFile(classifier, "w") as pack:
            for name, data in members.items():
                pack.writestr(name, data + b"x" if name == "META-INF/rote/" + member else data)
        reject_link(binary, "portable", "Damaged")
    # Even with matching digests, the index must describe unambiguous scalar functions.
    index = "META-INF/rote/functions.jsonl"
    manifest = "META-INF/rote/manifest.json"
    for reason in ("Invalid Rote scalar signature", "Ambiguous Rote scalar index"):
        rows = [json.loads(line) for line in members[index].splitlines()]
        if reason.startswith("Invalid"):
            rows[0][3] = "(I)V"
        else:
            rows.append(rows[0])
        functions = b"".join((json.dumps(row) + "\n").encode() for row in rows)
        info = json.loads(members[manifest])
        info["functions"] = hashlib.sha256(functions).hexdigest()
        with zipfile.ZipFile(classifier, "w") as pack:
            for name, data in {**members, index: functions, manifest: json.dumps(info)}.items():
                pack.writestr(name, data)
        reject_link(binary, "portable", reason)
    classifier.write_bytes(good)


def check_link(work, llvm, target, bc, symbols):
    # A native caller forces one out-of-line definition. Two packs may contain the
    # same class. Use separate paths to catch duplicate definition errors.
    source = work / "link.c"
    source.write_text(f"""
        extern int {symbols['hash']}(int, int);
        int probe(int x) {{ return {symbols['hash']}(x, 11); }}
    """)
    obj = work / "link.o"
    subprocess.run([llvm / "clang", "--no-default-config", "--target=" + target, "-ffreestanding",
                    "-c", source, "-o", obj], check=True)
    modules = (work / "sdk.bc", work / "language.bc")
    for module in modules:
        module.write_bytes(bc)
    exe = work / "linked"
    if target.startswith("arm64-apple"):
        args = [llvm / "ld64.lld", "-arch", "arm64", "-e", "_probe", "-platform_version", "macos",
                "11.0", "11.0", "-dead_strip", "-o", exe]
    elif target.endswith("windows-msvc"):
        args = [llvm / "lld-link", "/nodefaultlib", "/entry:probe", "/subsystem:console", "/opt:ref",
                "/out:" + str(exe), "/map:" + str(work / "link.map")]
    else:
        args = [llvm / "ld.lld", "-e", "probe", "--export-dynamic", "--gc-sections", "-o", exe]
    subprocess.run([*args, obj, *modules], check=True)
    if target.endswith("windows-msvc"):
        names = (work / "link.map").read_text()
    else:
        names = subprocess.check_output([llvm / "llvm-nm", "--defined-only", exe], text=True)
    if {name for name, symbol in symbols.items() if symbol in names} != {"hash"}:
        raise AssertionError(f"Unexpected retained symbols on {target}\n{names}")
    if target == "x86_64-unknown-linux-gnu":
        # With a bitcode caller, exercise the Clang driver and ThinLTO cache too.
        source.write_text(source.read_text() + "int main(int argc, char **argv) { return probe(argc) != 42; }\n")
        cache = work / "thinlto"
        subprocess.run([llvm / "clang", "-O2", "-flto=thin", "-fuse-ld=lld", source, "-Xlinker", modules[0],
                        "-Xlinker", modules[1], "-Wl,--export-dynamic", "-Wl,--gc-sections",
                        "-Wl,--thinlto-cache-dir=" + str(cache), "-o", exe], check=True)
        subprocess.run([exe], check=True)
        names = subprocess.check_output([llvm / "llvm-nm", "--defined-only", exe], text=True)
        if "rote_" in names or not any(cache.glob("llvmcache-*")):
            raise AssertionError("Expected an inlined expression and a populated ThinLTO cache")


def check_bundles(work):
    # Exercise both archive formats, including the nested macOS home, without a native runner.
    for platform in PACKAGE["PLATFORMS"]:
        name = f"graalvm-ce-test-{platform}"
        root = name + ("/Contents/Home" if platform == "macos-aarch64" else "") + "/lib/svm/rote/"
        pin = b"a" * 64 + b"\\n"
        pack = work / (name + ".zip")
        pack.write_bytes(b"SDK methods")
        pack.with_suffix(".platform").write_bytes(pin)
        maven = {"example.jar": work / "example-rote-methods.jar"}
        archive = work / "dist" / (name + (".zip" if platform.startswith("windows") else ".tar.gz"))
        archive.parent.mkdir(exist_ok=True)
        if archive.suffix == ".zip":
            with zipfile.ZipFile(archive, "w") as output:
                output.writestr(root + "platform", pin)
        else:
            with tarfile.open(archive, "w:gz") as output:
                entry = tarfile.TarInfo(root + "platform")
                entry.size = len(pin)
                output.addfile(entry, io.BytesIO(pin))
        PACKAGE["bundle"](archive, pack, maven)
        if archive.suffix == ".zip":
            with zipfile.ZipFile(archive) as result:
                files = {name: result.read(name) for name in result.namelist()}
        else:
            with tarfile.open(archive) as result:
                files = {entry.name: result.extractfile(entry).read() for entry in result}
        if files != {root + "platform": pin, root + "sdk-methods.zip": pack.read_bytes(),
                     root + "maven/example.jar": maven["example.jar"].read_bytes()}:
            raise AssertionError(platform)
        expected = hashlib.sha256(archive.read_bytes()).hexdigest()
        if Path(str(archive) + ".sha256").read_text().split()[0] != expected:
            raise AssertionError("Stale distribution checksum")


def test_native(work, obj, symbols):
    source = work / "check.c"
    source.write_text(f"""
        #include <stdint.h>
        extern int32_t {symbols['hash']}(int32_t, int32_t);
        extern int64_t {symbols['shift']}(int64_t, int32_t);
        extern int32_t {symbols['narrow']}(int32_t, int64_t);
        int main(void) {{
            if ({symbols['hash']}(INT32_MAX, 31) != INT32_MIN) return 1;
            if ({symbols['shift']}(-1, -1) != INT64_MIN + 1) return 2;
            if ({symbols['shift']}(123, 64) != 0) return 3;
            if ({symbols['narrow']}(-63, -66) != -2) return 4;
            return 0;
        }}
    """)
    subprocess.run(["cc", source, obj, "-o", work / "check"], check=True)
    subprocess.run([work / "check"], check=True)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        check(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), Path(tmp))
