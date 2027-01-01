"""Build and execute an interpreter-only Truffle call target in an isolated image."""

import argparse
from pathlib import Path
import subprocess
import tempfile

from terminus_builder import build_runner, generator_args
from terminus_javac import generate_with_jit
from terminus_jdk import copy_without_hotspot


SOURCE = """\
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

public final class TruffleSmoke {
    public static void main(String[] args) {
        var target = new RootNode(null) {
            @Override
            public Object execute(VirtualFrame frame) {
                return (int) frame.getArguments()[0] + 1;
            }
        }.getCallTarget();
        System.out.println(Truffle.getRuntime().getName() + " = " + target.call(41));
    }
}
"""


def check(home, work, native):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    source = work / "TruffleSmoke.java"
    source.write_text(SOURCE, encoding="utf-8")
    modules = ["--module-path", home / "lib/truffle/truffle-api.jar", "--add-modules", "org.graalvm.truffle"]
    run(home / "bin/javac", *modules, source)
    driver = home / "bin/native-image"
    options = [
        "-Dorg.graalvm.nativeimage.vmaccess.name=espresso",
        "-Dtruffle.TruffleRuntime=com.oracle.truffle.api.impl.DefaultTruffleRuntime",
        "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime",
        "-H:+RelativeCodePointers", "-H:-UnlockExperimentalVMOptions", *modules,
        "-Ob", "-cp", work, "-o", "truffle-smoke", "TruffleSmoke",
    ]
    if native:
        args = generator_args(run, driver, options)
        build_runner(run, driver, args, work, truffle_jit=True)
        target = work / "jdk"
        copy_without_hotspot(home, target)
        generate_with_jit(run, home, target, args, work)
    else:
        run(driver, "-J-Dtruffle.UseFallbackRuntime=true", *options)
    output = run(work / "truffle-smoke", stdout=subprocess.PIPE).stdout.strip()
    if output != "Interpreted = 42":
        raise RuntimeError(f"Unexpected Truffle output: {output!r}")
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--native-builder", action="store_true")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-truffle-") as tmp:
        check(args.home.resolve(), Path(tmp), args.native_builder)
