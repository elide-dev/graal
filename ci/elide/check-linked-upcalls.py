#!/usr/bin/env python3
"""Build and exercise the Native Image FFM callback probe, optionally after BOLT layout changes."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--bolt", type=Path, help="Linux llvm-bolt with llvm-nm alongside it")
    mode.add_argument("--cosmo", action="store_true")
    args = parser.parse_args()
    tools = args.home.resolve() / "bin"
    windows = sys.platform == "win32"
    source = Path(__file__).resolve().with_name("LinkedUpcalls.java")
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        image = work / ("upcalls.exe" if windows else "upcalls.com" if args.cosmo else "upcalls")
        subprocess.run([tools / ("javac.exe" if windows else "javac"), "--add-modules", "org.graalvm.nativeimage",
                        "-d", work, source], cwd=work, check=True)
        options = ["-H:+UnlockExperimentalVMOptions", "-H:ForeignUpcallSlots=16"]
        if args.bolt:
            options += ["-H:-DeleteLocalSymbols", "-H:NativeLinkerOption=-Wl,--emit-relocs"]
        runner = []
        if args.cosmo:
            tools_dir = Path(os.environ["ELIDE_TOOLCHAIN_HOME"]) / "libexec/cosmocc/bin"
            os.environ["PATH"] = str(tools_dir) + os.pathsep + os.environ["PATH"]
            options += ["--libc=cosmo", "--static", "-march=compatibility"]
            runner.append(tools_dir / "ape-x86_64.elf")
        subprocess.run([tools / ("native-image.cmd" if windows else "native-image"), "--no-fallback",
                        "--enable-native-access=ALL-UNNAMED", "--features=LinkedUpcalls$Registration",
                        *options, "-H:-UnlockExperimentalVMOptions", "-o", image, "LinkedUpcalls"], cwd=work, check=True)
        subprocess.run([*runner, image], cwd=work, check=True, timeout=120)
        if args.bolt:
            order = [f"__svm_ffi_upcall_{i}" for i in reversed(range(16))]
            (work / "order").write_text("\n".join(order) + "\n")
            optimized = work / "optimized"
            # Graal code has PC-indexed metadata. Move just the linked leaf functions.
            subprocess.run([args.bolt.resolve(), image, "-o", optimized, "--lite=0", "--funcs=__svm_ffi_upcall_.*",
                            "--reorder-functions=user", "--function-order=order"], cwd=work, check=True)
            symbols = subprocess.check_output([args.bolt.resolve().with_name("llvm-nm"), "-n", optimized], text=True)
            if [line.split()[-1] for line in symbols.splitlines() if " __svm_ffi_upcall_" in line] != order:
                raise RuntimeError("BOLT did not reorder every linked upcall")
            subprocess.run([optimized], cwd=work, check=True)


if __name__ == "__main__":
    main()
