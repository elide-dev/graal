#!/usr/bin/env python3
"""Exercise packaged graph reuse and automatic and explicit bitcode linkage on Linux x86-64."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import zipfile

from rote_facts import link_input


PACKAGE = runpy.run_path(str(Path(__file__).with_name("package-rote.py")))
LIBRARY = """
package dep;
public final class Library {
    public static int hash(int a, int b) { return 31 * a + b; }
    public static long mix(long a, int n) { long v = (a >>> n) ^ (a << n); return (v - a) * 13000000000L; }
    public static int narrow(int a, long b) { return (int) ((b - a) >> (a & 63)); }
    public static int four(int a, int b, int c, int d) {
        int result = a < b ? a * 31 + c : b * 17 + d;
        return result ^ (a >> 1);
    }
    public static int sum(int n) {
        int s = 0;
        for (int i = 0; i < n; i++) s += i;
        return s;
    }
    private Object value;
    public Library set(Object v) { value = v; return this; }
    public Object get() { return value; }
    public static int nine(int a, int b, int c, int d, int e, int f, int g, int h, int i) {
        return a + b + c + d + e + f + g + h + i;
    }
}
"""
MAIN = """
import dep.Library;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

@CContext(Main.Headers.class)
public class Main {
    public static class Headers implements CContext.Directives {}
    @CFunction(value = "HASH", transition = CFunction.Transition.NO_TRANSITION)
    static native int linkedHash(int a, int b);

    public static void main(String[] args) {
        int x = Integer.parseInt(args[0]);
        int result = 0;
        for (int i = 0; i < 10000; i++) {
            if (new Library().set(args).get() != args) throw new AssertionError();
            int hash = Library.hash(x, i);
            if (hash != linkedHash(x, i)) throw new AssertionError();
            x = hash;
            long v = Library.mix(x, -i);
            result += Library.narrow(x, v) ^ Integer.rotateLeft(x, i) ^ Long.hashCode(v) ^ Library.four(x, i, i + 1, ~x);
            result ^= Library.nine(i, x, 1, 2, 3, 4, 5, 6, 7) + Library.sum(i & 127);
        }
        System.out.println(result);
    }
}
"""


def edit_pack(pack, member, change, update_digest=False):
    with zipfile.ZipFile(pack) as archive:
        data = {name: archive.read(name) for name in archive.namelist()}
    path = "META-INF/rote/" + member
    data[path] = change(data[path])
    if update_digest:
        manifest = "META-INF/rote/manifest.json"
        info = json.loads(data[manifest])
        key = {"templates.bin": "templates", "graphs.tsv": "graphDigest", "functions.jsonl": "functions"}[member]
        info[key] = hashlib.sha256(data[path]).hexdigest()
        data[manifest] = json.dumps(info).encode()
    with zipfile.ZipFile(pack, "w") as archive:
        for name, content in data.items():
            archive.writestr(name, content)


def check(sdk, llvm, work):
    gcc = shutil.which("gcc")
    if not gcc:
        raise RuntimeError("The compiler fallback check requires GCC on PATH")
    tools = sdk / "bin"
    library = work / "Library.java"
    library.write_text(LIBRARY)
    module_info = work / "module-info.java"
    module_info.write_text("module test.library { exports dep; }")
    classes = work / "classes"
    subprocess.run([tools / "javac", "-proc:none", "-d", classes, library, module_info], check=True)
    binary = work / "library.jar"
    subprocess.run([tools / "jar", "cf", binary, "-C", classes, "."], check=True)
    subprocess.run([tools / "java", "-jar", sdk / "lib/svm/rote-javac.jar", binary], check=True)
    PACKAGE["generate"](sdk, llvm, work, [binary], [])
    bc, rows = link_input(binary, "x86_64-unknown-linux-gnu")
    symbol, = [row[4] for row in rows if row[1:4] == ["dep/Library", "hash", "(II)I"]]
    module = work / "library.bc"
    module.write_bytes(bc)
    main = work / "Main.java"
    # Only the control build supplies a manual link input. The remaining builds have ordinary
    # Java callers and use the target object only when the builder elects to lower a method.
    java_main = re.sub(r"    @CFunction\(.*?static native int linkedHash.*?;",
                       "    static int linkedHash(int a, int b) { return 31 * a + b; }", MAIN, flags=re.S)
    java_main = re.sub(r"import org.graalvm.*?CContext.Directives \{\}", "public class Main {", java_main, flags=re.S)
    for directory, source in (("control", MAIN.replace("HASH", symbol)), ("app", java_main)):
        main.write_text(source)
        subprocess.run([tools / "javac", "-proc:none", "-cp", binary, "-d", work / directory, main], check=True)
    pack = work / "library-rote-methods.jar"
    good = pack.read_bytes()
    seeds = ("7", "-1", "-2147483648", "2147483647")
    expected = [subprocess.check_output([tools / "java", "-cp", "app:library.jar", "Main", seed], cwd=work) for seed in seeds]
    for mode in ("off", "cold", "warm", "verify", "changed", "template", "corrupt", "target", "swapped", "gcc", "listed", "methods-only", "module-facts", "modules"):
        paths = ["-cp", "control:library.jar" if mode == "off" else "app:library.jar"]
        if mode == "listed":
            pack.write_bytes(good)
            for kind in ("index", "methods"):
                (work / kind).mkdir()
                file = "library-rote-" + kind + ".jar"
                (work / file).rename(work / kind / file)
        if mode == "methods-only":
            paths = ["-cp", "app:library.jar:methods/library-rote-methods.jar"]
        if mode in ("listed", "module-facts", "modules"):
            classifiers = "index/library-rote-index.jar:methods/library-rote-methods.jar"
            if mode == "listed":
                paths = ["-cp", "app:library.jar:" + classifiers]
            elif mode == "module-facts":
                paths = ["--module-path", classifiers, "-cp", "app:library.jar"]
            else:
                # All three filenames would otherwise suggest the same automatic module.
                modules = work / "modules"
                modules.mkdir()
                binary.rename(modules / "library-1.0.jar")
                for kind in ("index", "methods"):
                    (work / kind / f"library-rote-{kind}.jar").rename(modules / f"library-1.0-rote-{kind}.jar")
                paths = ["--module-path", "modules", "--add-modules", "test.library", "-cp", "app"]
        # A changed expression with consistent local checksums must still fail the live proof.
        if mode == "changed":
            edit_pack(pack, "graphs.tsv", lambda data: data.replace(b"\tAdd:", b"\tSub:", 1), True)
        if mode == "template":
            pack.write_bytes(good)
            edit_pack(pack, "templates.bin", lambda data: data.replace(b"iadd(s,i)", b"isub(s,i)", 1), True)
        if mode == "target":
            pack.write_bytes(good)
            edit_pack(pack, "x86_64-unknown-linux-gnu.bc", lambda data: data + b"x")
        if mode == "corrupt":
            pack.write_bytes(good)
            edit_pack(pack, "portable.bc", lambda data: data + b"x")
        if mode == "swapped":
            # Both method graphs are genuine. Swap only their native names, with consistent
            # digests, leaving two unaffected functions in the same module.
            pack.write_bytes(good)
            other, = [row[4] for row in rows if row[2] == "mix"]

            def swap(data):
                return data.replace(symbol.encode(), b"PLACEHOLDER").replace(other.encode(), symbol.encode()).replace(b"PLACEHOLDER", other.encode())

            for member in ("graphs.tsv", "functions.jsonl"):
                edit_pack(pack, member, swap, True)
        if mode == "gcc":
            pack.write_bytes(good)
        args = [tools / "native-image", "-Ob", "--parallelism=8", "-J-XX:ActiveProcessorCount=8", "-J-Xmx6g",
                "-J-Dsvm.graphCache.trace=true",
                f"-J-Dsvm.rote.cacheDir={work / 'cache'}", "-H:+UnlockExperimentalVMOptions",
                "-H:NeverInline=dep.Library.*"]
        if mode == "gcc":
            args.append(f"-H:CCompilerPath={gcc}")
        else:
            args.extend([f"-H:CCompilerPath={llvm}/clang", "-H:NativeLinkerOption=-fuse-ld=lld"])
        if mode == "off":
            args.extend(["-H:NativeLinkerOption=-flto=thin", "-H:NativeLinkerOption=-Xlinker", f"-H:NativeLinkerOption={module}"])
        if mode == "cold":
            args.extend(["-J-ea", "-J-esa"])
        if mode == "warm":
            args.append("-J-Dsvm.roteBitcode=false")
        args.append("-H:-UnlockExperimentalVMOptions")
        if mode != "off":
            args.append("-J-Dsvm.graphCache=true")
        if mode == "verify":
            args.append("-J-Dsvm.graphCache.verify=true")
        proc = subprocess.run([*args, *paths, "Main", "probe"], cwd=work,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if proc.returncode:
            raise RuntimeError(proc.stdout)
        trace = "\n".join(line for line in proc.stdout.splitlines() if line.startswith(("Rote ", "Platform graph ")))
        print(mode, trace, sep="\n", flush=True)
        checks = {
            "off": [],
            "cold": [r"library.jar indexed=4 restored=4 rejected=0", r"SDK indexed=\d+ restored=[1-9]", r"analysis summaries=[1-9]",
                     r"library.jar indexed=3 access=2 loops=1 rejected=0", r"Rote bitcode bound dep.Library.four",
                     r"Rote bitcode bound dep.Library.mix", r"Rote bitcode .*lowered=[1-9]"],
            "warm": [r"library.jar indexed=4 restored=4", r"Platform graph cache .* skipped=[1-9]", r"library.jar captured=0 skipped=1"],
            "verify": [r"Platform graph cache .* verified=[1-9]", r"library.jar captured=0 skipped=0 verified=1",
                       r"library.jar indexed=4 restored=0 rejected=0 verified=4", r"library.jar indexed=3 access=0 loops=0 rejected=0 verified=3"],
            "changed": [r"library.jar indexed=4 restored=3 rejected=1"],
            "template": [r"library.jar indexed=3 access=2 loops=0 rejected=1"],
            "target": [r"Rote bitcode ignored .*library-rote-methods.jar .*Damaged Rote target", r"library.jar indexed=4 restored=4"],
            "corrupt": [r"Rote methods ignored .*library-rote-methods.jar .*portable.bc"],
            "swapped": [r"library.jar indexed=4 restored=4 rejected=0", r"Rote bitcode bound dep.Library.four", r"Rote bitcode bound dep.Library.narrow"],
            "gcc": [r"library.jar indexed=4 restored=4 rejected=0", r"Rote bitcode .*lowered=0 modules=0"],
            "listed": [r"library.jar indexed=4 restored=4 rejected=0"],
            "methods-only": [r"library.jar indexed=4 restored=4 rejected=0", r"library.jar captured=0 skipped=0"],
            "module-facts": [r"library.jar indexed=4 restored=4 rejected=0", r"library.jar captured=0 skipped=1"],
            "modules": [r"modules/library-1\.0\.jar indexed=4 restored=4 rejected=0", r"library-1\.0\.jar captured=0 skipped=1"],
        }
        if (mode == "off" and (trace or (work / "cache").exists())) or any(not re.search(p, trace) for p in checks[mode]):
            raise AssertionError(f"Unexpected reuse in {mode}\n{trace}")
        if mode in ("warm", "verify") and "Rote bitcode" in trace:
            raise AssertionError("Bitcode linkage was disabled")
        if mode in ("target", "corrupt") and "Rote bitcode bound dep.Library." in trace:
            raise AssertionError("Used a damaged module")
        if mode == "swapped" and re.search(r"Rote bitcode bound dep.Library.(hash|mix)", trace):
            raise AssertionError("Linked a symbol belonging to another graph")
        actual = [subprocess.check_output([work / "probe", seed]) for seed in seeds]
        if actual != expected:
            raise AssertionError(f"Wrong result in {mode}: {actual}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path)
    parser.add_argument("llvm_bin", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        check(args.sdk.resolve(), args.llvm_bin.resolve(), Path(directory))
