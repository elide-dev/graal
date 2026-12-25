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

from rote_facts import method_rows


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
    PACKAGE["generate"](sdk, llvm, work, [binary], [])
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
            if hashlib.sha256(bc).hexdigest() != digest:
                raise AssertionError(target)
            ir = subprocess.check_output([llvm / "llvm-dis", "-o", "-"], input=bc)
            if target == "portable":
                if b"target triple" in ir or b"target datalayout" in ir:
                    raise AssertionError("Portable module contains target data")
            elif target.encode() not in ir or b"target datalayout" not in ir:
                raise AssertionError(target)
            for triple in PACKAGE["TARGETS"] if target == "portable" else [target]:
                obj = work / "sample.o"
                subprocess.run([llvm / "llc", "-mtriple=" + triple, "-filetype=obj", "-o", obj], input=bc, check=True)
                if triple == "x86_64-unknown-linux-gnu":
                    test_native(work, obj, symbols)

    check_bundles(work)
    with binary.open("ab") as stream:
        stream.write(b"changed")
    try:
        list(method_rows(binary, "Example"))
    except ValueError as error:
        if "stale" not in str(error):
            raise
    else:
        raise AssertionError("Accepted stale method facts")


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
