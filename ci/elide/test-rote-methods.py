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
    static long choose(int x, int y, long less, long equal, long greater) {
        if (x == y) return equal;
        return x < y ? less : greater;
    }
    static boolean inside(long x, long lo, long hi) { return x >= lo && x < hi; }
    static int merge(int a, int b, int c, int d, int e, int f, int g, int h) {
        int n;
        if (a > b) n = c + d;
        else n = e - f;
        return (n ^ g) + h;
    }
    static int tooMany(int a, int b, int c, int d, int e, int f, int g, int h, int i) { return i; }
    static int guarded(int x) { return x == 0 ? 0 : 5 / x; }
    static int divide(int x) { return 5 / x; }
    static synchronized long monitor(long x) { return x; }
    int stored;
    Example(int seed) { stored = seed; }
    static void publish(java.util.function.Consumer<Example> target, int seed) { target.accept(new Example(seed)); }
    static int call(Example receiver, int v) { return receiver.read() + v; }
    static int update(Example receiver, int v) { field = receiver.stored + v; return field; }
    static long forward(long x, int n, long y) { return Long.rotateLeft(y, n); }
    static void fail(RuntimeException error) { throw error; }
    int read() { return stored; }
    void write(int value) { stored = value; }
    static int sum(int n) {
        int s = 0;
        for (int i = 0; i < n; i++) s += i;
        return s;
    }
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
    if set(symbols) != {"hash", "shift", "narrow", "choose", "inside", "merge"}:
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
        if (manifest["graphFormat"], manifest["analysisFormat"]) != ("graal-scalar-v2", "scalar-return-v2"):
            raise AssertionError(manifest)
        check_templates(pack, manifest, methods)
        check_flows(java, work, pack, manifest, methods)
        recipes = pack.read("META-INF/rote/graphs.tsv")
        if b"\tSelectLT:" not in recipes or b"\tSelectEQ:" not in recipes:
            raise AssertionError("Missing signed comparison or equality")
        graphs = dict(line.split(b"\t", 1) for line in recipes.splitlines())
        for index, method in enumerate(row["methods"]):
            if "graph" in method:
                # Check the symbol independently of the shared producer and hosted reader.
                key = ("LExample;." + method["name"]).encode() + graphs[method["graph"].encode()]
                if method["graph"] != f"rote_{hashlib.sha256(key).hexdigest()}_{index}":
                    raise AssertionError("Symbol does not match its method, ABI and graph")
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
                for instruction in (b"icmp slt i32", b"icmp slt i64", b"icmp eq i32", b"select i1"):
                    if instruction not in ir:
                        raise AssertionError(instruction)
            else:
                if (target.encode() not in ir or b"target datalayout" not in ir or b"^0 = module:" not in ir
                        or b"hash: (" not in ir or b"hash: (0, 0, 0, 0, 0)" in ir or b"summaries: (function:" not in ir):
                    raise AssertionError(target)
                check_link(work, llvm, target, bc, symbols)
                if "windows" not in target:
                    check_native_object(work, llvm, target, bc, symbols)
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


def check_templates(pack, manifest, methods):
    read_bci = methods["read"]["sites"][0][0]
    write_bci = methods["write"]["sites"][0][0]
    if (methods["read"]["template"] != f"LoadField:0@{read_bci};Return:field"
            or methods["write"]["template"] != f"StoreField:0@{write_bci}:1;Return:void"
            or methods["tooMany"]["template"] != "Return:8"
            or any("template" in methods[name] for name in ("guarded", "monitor", "divide"))):
        raise AssertionError(methods)
    loop = methods["sum"]["template"]
    if (loop.count("Phi:") != 2 or not loop.startswith("LoopBegin:") or ";IfLT:" not in loop
            or ";LoopEnd:" not in loop or ";LoopExit:" not in loop or not loop.endswith(";Return:s")):
        raise AssertionError(loop)

    # The hosted reader consumes the compact stream independently of the class facts. For this
    # ASCII fixture each writeUTF string has a two-byte length followed by the original bytes.
    expected = bytearray([1])
    for method in methods.values():
        if "template" in method:
            expected.append(2 if method["name"] == "sum" else 1)
            for value in ("jar", "LExample;." + method["name"] + method["descriptor"], method["template"]):
                expected.extend(len(value).to_bytes(2, "big"))
                expected.extend(value.encode("ascii"))
    actual = pack.read("META-INF/rote/templates.bin")
    if (manifest["templateFormat"] != "graal-method-v1" or manifest["templates"] != hashlib.sha256(actual).hexdigest()
            or expected != actual):
        raise AssertionError("Inconsistent Rote method templates")


def check_flows(java, work, pack, manifest, methods):
    data = pack.read("META-INF/rote/flows.bin")
    if (manifest["flowFormat"] != "graal-flow-v1" or manifest["flows"] != hashlib.sha256(data).hexdigest()
            or data[0] != 1):
        raise AssertionError("Inconsistent Rote flow manifest")
    index = io.BytesIO(data[1:])

    def read_member():
        length = int.from_bytes(index.read(2), "big")
        value = index.read(length)
        if not length or len(value) != length:
            raise AssertionError("Invalid Rote flow record")
        return value

    names = {name for name, method in methods.items() if method.get("flow")}
    if not {"<init>", "publish", "call", "update", "forward", "fail"} <= names or names & {
            "guarded", "monitor", "divide", "lambda", "effects", "sum", "read", "write", "inside"}:
        raise AssertionError(names)
    for method in methods.values():
        if method.get("flow"):
            key = "LExample;." + method["name"] + method["descriptor"]
            if read_member() != b"jar" or read_member() != key.encode("ascii"):
                raise AssertionError("Inconsistent Rote flow index")
            (work / (method["name"].replace("<init>", "constructor") + ".bin")).write_bytes(read_member())
    if index.read():
        raise AssertionError("Unexpected Rote flow records")

    source = work / "FlowCheck.java"
    source.write_text(FLOW_CHECK)
    subprocess.run([java / "java", "-ea", *PACKAGE["EXPORTS"], "-cp", work, source], cwd=work, check=True)


FLOW_CHECK = """
import com.oracle.graal.pointsto.flow.RoteFlowRecipe;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.CodeAttribute;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import jdk.graal.compiler.bytecode.Bytecodes;

class FlowCheck {
    static RoteFlowRecipe.Node[] nodes(String file) throws IOException {
        return RoteFlowRecipe.decode(Files.readAllBytes(Path.of(file + ".bin"))).nodes();
    }
    static String symbol(int bci, int opcode) {
        return switch (bci) {
            case 1 -> "Example";
            case 6 -> "Example.<init>:(I)V";
            case 9 -> "java/util/function/Consumer.accept:(Ljava/lang/Object;)V";
            default -> throw new AssertionError(bci);
        };
    }
    static void reject(byte[] data) {
        try {
            RoteFlowRecipe.decode(data);
            throw new AssertionError("Accepted malformed flow");
        } catch (IOException expected) {
        }
    }
    public static void main(String[] args) throws Exception {
        var cls = ClassFile.of().parse(Path.of("Example.class"));
        var method = cls.methods().stream().filter(m -> m.methodName().equalsString("publish")).findFirst().orElseThrow();
        var bytes = ((CodeAttribute) method.code().orElseThrow()).codeArray();
        var descriptor = method.methodType().stringValue();
        var data = Files.readAllBytes(Path.of("publish.bin"));
        var recipe = RoteFlowRecipe.decode(data);
        assert recipe.matches(bytes, descriptor, true, FlowCheck::symbol);
        var n = recipe.nodes();
        assert n[0].opcode() == RoteFlowRecipe.PARAMETER && n[0].kind() == 'L' && n[1].kind() == 'I';
        assert n[3].opcode() == Bytecodes.NEW && n[3].kind() == 'L';
        assert n[6].opcode() == Bytecodes.INVOKESPECIAL && Arrays.equals(n[6].inputs(), new int[]{3, 1});
        assert n[7].opcode() == Bytecodes.INVOKEINTERFACE && Arrays.equals(n[7].inputs(), new int[]{0, 3});
        // Rewritten live constant pool indices do not affect the symbol check.
        bytes[7] = bytes[8] = 0;
        assert recipe.matches(bytes, descriptor, true, FlowCheck::symbol);
        assert !recipe.matches(bytes, descriptor, true, (bci, op) -> "Other");
        assert !recipe.matches(bytes, descriptor, false, FlowCheck::symbol);
        n[7].inputs()[1] = 0;
        assert !recipe.matches(bytes, descriptor, true, FlowCheck::symbol);
        reject(Arrays.copyOf(data, data.length - 1));
        reject(Arrays.copyOf(data, data.length + 1));
        reject(new byte[RoteFlowRecipe.MAX_BYTES + 1]);
        assert Arrays.stream(nodes("call")).anyMatch(v -> v.opcode() == Bytecodes.INVOKEVIRTUAL);
        assert Arrays.stream(nodes("constructor")).anyMatch(v -> v.opcode() == Bytecodes.PUTFIELD);
        assert Arrays.stream(nodes("update")).anyMatch(v -> v.opcode() == Bytecodes.PUTSTATIC);
        assert Arrays.stream(nodes("fail")).anyMatch(v -> v.opcode() == Bytecodes.ATHROW);
        var wide = nodes("forward");
        assert wide[0].operand() == 0 && wide[1].operand() == 2 && wide[2].operand() == 3;
        assert wide[5].opcode() == Bytecodes.INVOKESTATIC && Arrays.equals(wide[5].inputs(), new int[]{2, 1});
    }
}
"""


def check_coverage(work, binary):
    report = work / "methodhistogram.txt"
    report.write_text(
        "Code Size; Nodes Parsing; Nodes Before; Nodes After; Is Trivial; Deopt Target; Code Size; Method\n"
        "32; 8; 8; 8; T; D; 7; Example.hash(int, int) int\n"
        "21; 8; 8; 8; T;  ; 0; Example.hash(int, long) int\n"
        "11; 4; 4; 4; T;  ; 0; Example.inside(long, long, long) boolean\n"
        "17; 8; 8; 8; T;  ; 0; Example.narrow(int, long) int\n")
    coverage = runpy.run_path(str(Path(__file__).with_name("benchmark-rote-link.py")))["coverage"]
    stats = coverage(report, [binary])
    if (stats["compiled_methods"], stats["candidate_methods"], stats["candidate_bytes_including_deopts"]) != (4, 3, 67):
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


def check_native_object(work, llvm, target, bc, symbols):
    # Keep the automatic linker's preflight in sync with both ELF and Mach-O.
    obj = work / "methods.o"
    subprocess.run([llvm / "clang", "--no-default-config", "--target=" + target, "-c", "-x", "ir", "-O2",
                    "-fPIC", "-ffunction-sections", "-fno-lto", "-o", obj, "-"], input=bc, check=True)
    entries = subprocess.check_output([llvm / "llvm-nm", "--extern-only", "--format=posix", obj], text=True)
    actual = [tuple(line.split()[:2]) for line in entries.splitlines()]
    expected = [("_" + name, "T") if "apple" in target else (name, "W") for name in symbols.values()]
    if sorted(actual) != sorted(expected):
        raise AssertionError(f"Unexpected symbols for {target}: {entries}")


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
        extern int64_t {symbols['choose']}(int32_t, int32_t, int64_t, int64_t, int64_t);
        extern int32_t {symbols['inside']}(int64_t, int64_t, int64_t);
        extern int32_t {symbols['merge']}(int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
        int main(void) {{
            if ({symbols['hash']}(INT32_MAX, 31) != INT32_MIN) return 1;
            if ({symbols['shift']}(-1, -1) != INT64_MIN + 1) return 2;
            if ({symbols['shift']}(123, 64) != 0) return 3;
            if ({symbols['narrow']}(-63, -66) != -2) return 4;
            int32_t xs[] = {{INT32_MIN, -1, 0, 1, INT32_MAX}};
            int64_t ys[] = {{INT64_MIN, -1, 0, 1, INT64_MAX}};
            for (int i = 0; i < 5; i++) {{
                for (int j = 0; j < 5; j++) {{
                    int32_t x = xs[i], y = xs[j];
                    int64_t chosen = x == y ? 17 : (x < y ? INT64_MIN : INT64_MAX);
                    if ({symbols['choose']}(x, y, INT64_MIN, 17, INT64_MAX) != chosen) return 5;
                    int32_t merged = x > y ? 13 + 19 : 5 - 8;
                    if ({symbols['merge']}(x, y, 13, 19, 5, 8, 7, 9) != (merged ^ 7) + 9) return 6;
                    for (int k = 0; k < 5; k++) {{
                        int inside = ys[i] >= ys[j] && ys[i] < ys[k];
                        if ({symbols['inside']}(ys[i], ys[j], ys[k]) != inside) return 7;
                    }}
                }}
            }}
            return 0;
        }}
    """)
    subprocess.run(["cc", source, obj, "-o", work / "check"], check=True)
    subprocess.run([work / "check"], check=True)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        check(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), Path(tmp))
