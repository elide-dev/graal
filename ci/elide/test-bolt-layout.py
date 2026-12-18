#!/usr/bin/env python3
"""Exercise Native Image BOLT layout feedback on Linux with LLVM 23."""

import argparse
from pathlib import Path
import subprocess
import sys
import tempfile


SOURCE = """
import com.oracle.svm.shared.NeverInline;

public final class LayoutProbe {
    @NeverInline("The BOLT test needs two distinct method symbols.")
    static int run(int n) {
        try {
            if (n % 7 == 0) {
                throw new IllegalArgumentException("branch");
            }
            if (n % 1999 == 0) {
                System.gc();
            }
            return n;
        } catch (IllegalArgumentException e) {
            if (!e.getStackTrace()[0].getMethodName().equals("run")) {
                throw new AssertionError(e);
            }
            return -n;
        }
    }

    @NeverInline("The BOLT test needs two distinct method symbols.")
    public static void main(String[] args) {
        int sum = 0;
        for (int i = 0; i < 10000; i++) {
            sum += run(i);
        }
        System.out.println(sum);
    }
}
"""


def probe(path):
    result = {}
    for line in path.read_text().splitlines():
        if line.startswith("LayoutProbe_"):
            fields = line.split("\t")
            if len(fields) != 3:
                raise RuntimeError(f"Missing block map for {fields[0]} in {path}")
            symbol, shape, blocks = fields
            result[symbol] = (shape, [block.partition(":")[0] for block in blocks.split(",")])
    if len(result) < 2:
        raise RuntimeError(f"Missing probe methods in {path}")
    return result


def check(work, home, llvm, whole, no_tables):
    def build(name, hints=None):
        args = [home / "bin/native-image", "-H:+UnlockExperimentalVMOptions",
                "-H:-DeleteLocalSymbols", "-H:-StripDebugInfo", "-H:NativeLinkerOption=-Wl,--emit-relocs",
                f"-H:BOLTLayoutOutput={work}/{name}.layout"]
        if no_tables:
            args.append("-H:-UseSwitchJumpTables")
        if hints:
            args.append(f"-H:BOLTLayoutInput={work}/{hints}")
        subprocess.run([*args, "-H:-UnlockExperimentalVMOptions", "-o", name, "LayoutProbe"], cwd=work, check=True)
        if subprocess.check_output([work / name], cwd=work, text=True).strip() != "35710716":
            raise RuntimeError(f"Wrong checksum from {name}")
        return probe(work / f"{name}.layout")

    (work / "LayoutProbe.java").write_text(SOURCE)
    shared = home / "lib/svm/builder/svm-shared.jar"
    subprocess.run([home / "bin/javac", "-cp", shared, "LayoutProbe.java"], cwd=work, check=True)
    original = build("original")
    symbols = list(original)
    if whole:
        symbols = [line.split("\t")[0] for line in (work / "original.layout").read_text().splitlines()]
    (work / "order").write_text("\n".join(reversed(symbols)) + "\n")
    bolt = llvm / "llvm-bolt" if llvm else "llvm-bolt"
    restrict = [] if whole else ["--funcs=LayoutProbe_.*"]
    subprocess.run([bolt, "original", "-o", "planning.elf", "--lite=0", *restrict, "--reorder-blocks=reverse",
                    "--reorder-functions=user", "--function-order=order", "--generate-function-order=functions",
                    "--enable-bat"], cwd=work, check=True)
    tool = Path(__file__).resolve().with_name("bolt-layout.py")
    subprocess.run([sys.executable, tool, "original.layout", "planning.elf", "plan", "--function-order", "functions",
                    *(["--llvm-bin", llvm] if llvm else [])], cwd=work, check=True)
    planned = probe(work / "plan")
    if list(planned) != list(reversed(original)) or planned == original:
        raise RuntimeError("The test must change both method and block order")
    replay = build("replay", "plan")
    if list(replay) != list(planned) or replay != planned:
        raise RuntimeError("The emitted methods or blocks do not match the plan")
    raw = build("raw", "functions")
    if list(raw) != list(planned) or raw != original:
        raise RuntimeError("Function-only feedback changed block order or missed methods")
    # A stale fingerprint and a matching fingerprint with a duplicate block must both be ignored.
    stale = []
    for i, (name, (shape, blocks)) in enumerate(planned.items()):
        if i == 0:
            shape = "stale"
        else:
            blocks[-1] = blocks[0]
        stale.append(f"{name}\t{shape}\t{','.join(blocks)}")
    (work / "stale").write_text("\n".join(stale) + "\n")
    fallback = build("fallback", "stale")
    if list(fallback) != list(planned) or fallback != original:
        raise RuntimeError("Invalid block orders must retain only method ranks")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("graalvm_home", type=Path)
    parser.add_argument("--llvm-bin", type=Path)
    parser.add_argument("--whole-image", action="store_true", help="stress all BOLT-decodable methods")
    parser.add_argument("--no-jump-tables", action="store_true", help="use direct branches for switch dispatch")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        check(Path(tmp), args.graalvm_home.resolve(), args.llvm_bin.resolve() if args.llvm_bin else None,
              args.whole_image, args.no_jump_tables)


if __name__ == "__main__":
    main()
