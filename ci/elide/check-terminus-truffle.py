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


LANGUAGE = """\
package demo;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import org.graalvm.polyglot.Context;

@TruffleLanguage.Registration(id = "answer", name = "Answer", version = "1")
public final class Example extends TruffleLanguage<TruffleLanguage.Env> {
    @Override
    protected Env createContext(Env env) {
        return env;
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        int n = Integer.parseInt(request.getSource().getCharacters().toString());
        return new RootNode(this) {
            @Override
            public Object execute(VirtualFrame frame) {
                return n + 1;
            }
        }.getCallTarget();
    }

    public static void main(String[] args) {
        try (var context = Context.create("answer")) {
            System.out.println(context.eval("answer", "41").asInt());
        }
    }
}
"""


def check(home, work, native, processor):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    inputs = work / "inputs"
    inputs.mkdir()
    modules = ["--module-path", home / "lib/truffle/truffle-api.jar", "--add-modules", "org.graalvm.truffle"]
    if processor:
        source = inputs / "Example.java"
        source.write_text(LANGUAGE, encoding="utf-8")
        run(home / "bin/javac", *modules, "-processorpath", processor, "-d", inputs, source)
        main, expected = "demo.Example", "42"
    else:
        source = inputs / "TruffleSmoke.java"
        source.write_text(SOURCE, encoding="utf-8")
        run(home / "bin/javac", *modules, source)
        main, expected = "TruffleSmoke", "Interpreted = 42"
    driver = home / "bin/native-image"
    options = [
        "-Dorg.graalvm.nativeimage.vmaccess.name=espresso",
        "-Dtruffle.TruffleRuntime=com.oracle.truffle.api.impl.DefaultTruffleRuntime",
        "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime",
        "-H:+RelativeCodePointers", "-H:-UnlockExperimentalVMOptions", *modules,
        *(["--initialize-at-build-time=demo"] if processor else []),
        "-Ob", "-cp", inputs, "-o", "truffle-smoke", main,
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
    if output != expected:
        raise RuntimeError(f"Unexpected Truffle output: {output!r}")
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--native-builder", action="store_true")
    parser.add_argument("--language-processor", type=Path, metavar="JAR",
                        help="Use truffle-dsl-processor.jar to register a language and exercise Context.eval")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-truffle-") as tmp:
        check(args.home.resolve(), Path(tmp), args.native_builder, args.language_processor.resolve() if args.language_processor else None)
