#!/usr/bin/env python3
"""Check LLVM stack maps and final text bounds on Mach-O arm64 and Windows x64 from any host."""

import argparse
from pathlib import Path
import re
import subprocess
import sys
import tempfile


IR = """declare void @g()
declare void @caught()
declare i32 @svm_personality(ptr, ptr, ptr, ptr)
declare void @llvm.experimental.stackmap(i64, i32, ...)
define void @f() gc "statepoint-example" personality ptr @svm_personality {
  call void (i64, i32, ...) @llvm.experimental.stackmap(i64 4101404306310000, i32 0)
  invoke void @g() "statepoint-id"="4101404306310001" to label %ok unwind label %handler
ok:
  ret void
handler:
  %lp = landingpad token catch ptr null
  call void @caught() "statepoint-id"="4101404306310002"
  ret void
}
"""

# Only the object linkage is under test. The target binaries are never executed.
CALLEE = """define void @g() { ret void }
define void @caught() { ret void }
define i32 @svm_personality(ptr %a, ptr %b, ptr %c, ptr %d) { ret i32 1 }
"""

CHECK = """import java.nio.file.Files;
import java.nio.file.Path;
import com.oracle.svm.core.graal.llvm.util.RelocatableObjectFile;

public class ObjectCheck {
    public static void main(String[] args) throws Exception {
        String prefix = args[0];
        boolean darwin = !prefix.isEmpty();
        String textName = darwin ? "__text" : ".text";
        String mapName = darwin ? "__llvm_stackmaps" : ".llvm_stackmaps";
        var original = RelocatableObjectFile.read(Files.readAllBytes(Path.of("batch.o")));
        var maps = original.findSection(mapName);
        var data = maps.contents();
        var relocations = original.relocationsFor(maps);
        if (data.get(0) != 3 || data.getInt(4) != 1 || data.getInt(12) != 3 ||
            data.getLong(40) != 4101404306310000L || data.getLong(64) != 4101404306310001L ||
            data.getLong(128) != 4101404306310002L ||
            relocations.size() != 1 || relocations.getFirst().offset() != 16 ||
            !relocations.getFirst().symbol().name().equals(prefix + "f")) {
            throw new AssertionError("Unexpected statepoint records " + relocations);
        }
        int firstCall = original.statepointReturnOffset(maps, 0, data.getInt(72));
        int secondCall = original.statepointReturnOffset(maps, 0, data.getInt(136));
        if (!darwin) {
            var code = original.findSection(textName).contents();
            // A call through [rsp-112] ends in a 0x90 displacement. It has no trailing NOP.
            code.put(0, new byte[]{(byte) 0xff, 0x54, 0x24, (byte) 0x90});
            if (original.statepointReturnOffset(maps, 0, 4) != 4) {
                throw new AssertionError("Confused a displacement with a padding NOP");
            }
        }
        var linked = RelocatableObjectFile.read(Files.readAllBytes(Path.of("linked.o")));
        long size = linked.findSection(textName).size();
        byte[] bytes = Files.readAllBytes(Path.of("stripped.o"));
        RelocatableObjectFile.resolveTextBoundaries(bytes, prefix + "__svm_code_section", prefix + "__svm_text_end", size);
        var resolved = RelocatableObjectFile.read(bytes);
        if (size <= 0 || resolved.findSection(mapName) != null ||
            resolved.findSection(darwin ? "__gcc_except_tab" : ".xdata") == null ||
            resolved.findSection(darwin ? "__compact_unwind" : ".pdata") == null) {
            throw new AssertionError("Incorrect stripped object");
        }
        Files.write(Path.of("final.o"), bytes);
        System.out.println(size + " " + firstCall + " " + secondCall);
    }
}
"""


def check(args, directory, mac, indirect=False):
    def run(tool, *options):
        return subprocess.check_output([args.llvm_bin / tool, *options], cwd=directory, text=True)

    target = "arm64-apple-darwin" if mac else "x86_64-windows-msvc"
    prefix = "_" if mac else ""
    start, end = prefix + "__svm_code_section", prefix + "__svm_text_end"
    labels = f".text\n.globl {start}\n{start}:\n.globl {end}\n{end}:\n"
    # Only Apple's linker implements -r. On other hosts embed the same labels in the probe.
    native_link = mac and sys.platform == "darwin"
    inline = "" if native_link else 'module asm "' + labels.replace("\n", r"\0A") + '"\n'
    ir = IR.replace("@f()", "@f(ptr %callee)").replace("invoke void @g()", "invoke void %callee()") if indirect else IR
    (directory / "batch.ll").write_text(inline + ir, encoding="utf-8")
    (directory / "callee.ll").write_text(CALLEE, encoding="utf-8")
    run("opt", "-passes=rewrite-statepoints-for-gc", "batch.ll", "-o", "batch.bc")
    run("llc", "-filetype=obj", "-mtriple=" + target, "batch.bc", "-o", "batch.o")
    run("llc", "-filetype=obj", "-mtriple=" + target, "callee.ll", "-o", "callee.o")
    if native_link:
        (directory / "boundaries.s").write_text(labels, encoding="utf-8")
        (directory / "batches.list").write_text("batch.o\n", encoding="utf-8")
        run("llvm-mc", "-filetype=obj", "-triple=" + target, "boundaries.s", "-o", "boundaries.o")
        subprocess.run(["/usr/bin/ld", "-r", "-arch", "arm64", "-o", "linked.o", "boundaries.o",
                        "-filelist", "batches.list"], cwd=directory, check=True)
    else:
        (directory / "linked.o").write_bytes((directory / "batch.o").read_bytes())
    section = "__LLVM_STACKMAPS,__llvm_stackmaps" if mac else ".llvm_stackmaps"
    run("llvm-objcopy", "--remove-section=" + section, "linked.o", "stripped.o")
    jar = args.sdk / "lib/svm/tools/llvm-backend/builder/svm-llvm.jar"
    result = subprocess.check_output([args.sdk / "bin/java", "--add-modules=jdk.graal.compiler",
                                      "--add-exports=jdk.graal.compiler/jdk.graal.compiler.debug=ALL-UNNAMED",
                                      "-cp", jar, "ObjectCheck.java", prefix], cwd=directory, text=True)
    size, first_pc, second_pc = map(int, result.split())
    if not mac:
        disassembly = run("llvm-objdump", "--disassemble", "--no-show-raw-insn", "batch.o")
        returns = re.findall(r"callq?\s+[^\n]+\n\s*([0-9a-f]+):", disassembly)
        if [int(pc, 16) for pc in returns] != [first_pc, second_pc]:
            raise RuntimeError(f"Statepoint return addresses differ from disassembly: {result}\n{disassembly}")
    if mac:
        run("ld64.lld", "-arch", "arm64", "-platform_version", "macos", "13", "13",
            "-e", "_f", "-o", "result", "final.o", "callee.o")
        symbols = {name: int(value, 16) for value, name in
                   re.findall(r"^(\w+) T (\S+)", run("llvm-nm", "result"), re.MULTILINE)}
    else:
        run("lld-link", "/entry:f", "/subsystem:console", "/nodefaultlib", "/map:result.map",
            "/out:result.exe", "final.o", "callee.o")
        symbols = {name: int(value, 16) for name, value in
                   re.findall(r"\s+[0-9a-fA-F]+:[0-9a-fA-F]+[ \t]+(\S+)[ \t]+([0-9a-fA-F]{16})", (directory / "result.map").read_text())}
        unwind = run("llvm-readobj", "--unwind", "result.exe")
        handler = re.search(r"Handler: \(0x([0-9A-Fa-f]+)\)", unwind)
        if not handler or int(handler[1], 16) != symbols["svm_personality"]:
            raise RuntimeError(f"Missing or incorrect Windows exception handler: {unwind}")
    if symbols[start] != symbols[prefix + "f"] or symbols[end] - symbols[start] != size:
        raise RuntimeError(f"{target} text range differs after final link: {symbols}")
    print(f"{target} return PCs {first_pc}/{second_pc}, unwind sections and {size}-byte linked text range verified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=Path, required=True)
    parser.add_argument("--llvm-bin", type=Path, required=True)
    args = parser.parse_args()
    args.sdk = args.sdk.resolve(strict=True)
    args.llvm_bin = args.llvm_bin.resolve(strict=True)
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        (directory / "ObjectCheck.java").write_text(CHECK, encoding="utf-8")
        check(args, directory, mac=True)
        check(args, directory, mac=False)
        check(args, directory, mac=False, indirect=True)


if __name__ == "__main__":
    main()
