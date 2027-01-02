"""Build the reusable Linux AMD64 CE generator as a Bazel action."""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

from terminus_builder import build_runner, generator_args


def main(home, gc, provider, output):
    driver = home / "bin/native-image"
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)

        def run(*cmd, **kwargs):
            return subprocess.run(cmd, cwd=work, text=True, check=True, **kwargs)

        # Request the Espresso module path without binding the runner to a particular workload.
        args = generator_args(run, driver, ["-Dorg.graalvm.nativeimage.vmaccess.name=espresso", "com.sun.tools.javac.Main"])
        options = ("--gc=shenandoah", "-H:-UseCompressedReferences", f"-H:CLibraryPath={gc.parent}",
                   "-H:ShenandoahGCMode=adaptive-svm", "-H:-DeleteLocalSymbols", "-H:+PreserveFramePointer",
                   "-H:+IncludeNodeSourcePositions", "-H:+RuntimeDebugInfo", "-H:RuntimeDebugInfoFormat=perfmap",
                   "-J-Xmx48g", "--parallelism=16", "-march=haswell")
        build_runner(run, driver, args, work, runtime_class_loading=True, truffle_jit=True, ristretto=True,
                     provider=provider, optimization="-O3", builder_options=options)
        output.mkdir(exist_ok=True)
        shutil.move(work / "builder", output / "builder")
        # Truffle embeds internal resources unless it must copy a language home.
        if (work / "resources").is_dir():
            shutil.move(work / "resources", output / "resources")


if __name__ == "__main__":
    main(*(Path(arg).absolute() for arg in sys.argv[1:]))
