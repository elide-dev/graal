"""Build and execute a Truffle call target with the isolated or reference image builder."""

import argparse
import os
from pathlib import Path
import runpy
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
import com.oracle.truffle.api.staticobject.DefaultStaticProperty;
import com.oracle.truffle.api.staticobject.StaticShape;
import org.graalvm.polyglot.Context;

@TruffleLanguage.Registration(id = "answer", name = "Answer", version = "1")
public final class Example extends TruffleLanguage<TruffleLanguage.Env> {
    // These types belong to the application class loader in the isolated build.
    public static class Storage {
    }

    public interface Factory {
        Storage create();
    }

    public interface InvalidFactory {
        Storage create(int missingConstructorArgument);
    }

    private void checkStaticObjects() {
        var number = new DefaultStaticProperty("number");
        var reference = new DefaultStaticProperty("reference");
        var shape = StaticShape.newBuilder(this)
                .property(number, long.class, false)
                .property(reference, Object.class, false)
                .build(Storage.class, Factory.class);
        Storage storage = shape.getFactory().create();
        number.setLong(storage, 0x1234_5678_9abc_def0L);
        reference.setObject(storage, this);
        if (number.getLong(storage) != 0x1234_5678_9abc_def0L || reference.getObject(storage) != this) {
            throw new AssertionError("Static property round trip failed");
        }
        try {
            StaticShape.newBuilder(this).build(Storage.class, InvalidFactory.class);
            throw new AssertionError("Accepted a factory with no matching storage constructor");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("does not match any constructor")) {
                throw expected;
            }
        }
    }

    @Override
    protected Env createContext(Env env) {
        return env;
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        checkStaticObjects();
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


def check(home, work, native, processor, *, reference=False, guest_jit=False):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    inputs = work / "inputs"
    inputs.mkdir()
    jars = ["truffle-api.jar"]
    roots = ["org.graalvm.truffle"]
    runtime = "com.oracle.truffle.api.impl.DefaultTruffleRuntime"
    if guest_jit:
        jars += ["truffle-runtime.jar", "truffle-compiler.jar", "jniutils.jar"]
        roots.append("org.graalvm.truffle.runtime")
        runtime = "com.oracle.svm.truffle.api.SubstrateTruffleRuntime"
    module_path = os.pathsep.join(str(home / "lib/truffle" / jar) for jar in jars)
    modules = ["--module-path", module_path, "--add-modules", ",".join(roots)]
    if guest_jit:
        # Share the Rote probe's runtime identity, inCompiledCode and invalidation checks.
        # Only the generated executable can satisfy them, even when Espresso itself has a JIT.
        source = inputs / "TruffleProbe.java"
        probe = runpy.run_path(str(Path(__file__).with_name("check-rote-truffle.py")))
        source.write_text(probe["SOURCE"], encoding="utf-8")
        run(home / "bin/javac", *modules, "-proc:none", source)
        main, expected = "TruffleProbe", "Truffle compiled, deoptimized and recompiled"
    elif processor:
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
        *([] if reference else ["-Dorg.graalvm.nativeimage.vmaccess.name=espresso"]),
        f"-Dtruffle.TruffleRuntime={runtime}",
        *modules, "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime",
        # Exercise the engine distribution's external resources path as well as the default
        # embedded mode covered by the interpreter and language probes.
        *(["-H:+CopyLanguageResources", "-H:-IncludeLanguageResources"] if guest_jit else []),
        # The application can resolve the vector module while declining its hosted intrinsics.
        # A native builder must honor the target option even when bootstrapped with the default.
        *(["--add-modules=jdk.incubator.vector", "-H:-VectorAPISupport"] if guest_jit else []),
        # The root must still compile when its callee cannot participate in partial evaluation.
        *(["-H:-SupportCompileInIsolates", "-Dprobe.checkBoundary=true",
           "-H:TruffleRuntimeCompilationExcludes=TruffleProbe.excluded"] if guest_jit else []),
        "-H:+RelativeCodePointers", "-H:-UnlockExperimentalVMOptions",
        *(["--initialize-at-build-time=TruffleProbe"] if guest_jit else []),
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
        host_options = [] if reference else ["-J-Dtruffle.UseFallbackRuntime=true"]
        run(driver, *host_options, *options)
    # The default Silent action can leave the probe interpreting after the first compiler
    # failure. Surface its cause while retaining the compiled-code and invalidation assertions.
    diagnostics = ["-Dpolyglot.engine.CompilationFailureAction=Print"] if guest_jit else []
    output = run(work / "truffle-smoke", *diagnostics, stdout=subprocess.PIPE, timeout=120 if guest_jit else None).stdout.strip()
    if output != expected:
        raise RuntimeError(f"Unexpected Truffle output: {output!r}")
    print(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    builder = parser.add_mutually_exclusive_group()
    builder.add_argument("--native-builder", action="store_true", help="Run the generator against a JDK without HotSpot")
    builder.add_argument("--reference", action="store_true", help="Use the conventional Native Image builder")
    probe = parser.add_mutually_exclusive_group()
    probe.add_argument("--guest-jit", action="store_true", help="Require the target to compile, deoptimize and recompile a Truffle root")
    probe.add_argument("--language-processor", type=Path, metavar="JAR",
                       help="Use truffle-dsl-processor.jar to register a language and exercise Context.eval")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-truffle-") as tmp:
        processor = args.language_processor.resolve() if args.language_processor else None
        check(args.home.resolve(), Path(tmp), args.native_builder, processor, reference=args.reference, guest_jit=args.guest_jit)
