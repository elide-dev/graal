"""Build a native javac and run an annotation processor that was absent during image generation."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from terminus_builder import build_runner, generator_args, run_generator
from terminus_jdk import copy_without_hotspot


SOURCES = Path(__file__).resolve().parent / "terminus-javac"


def javac_options(*, ristretto=False, isolated=True):
    # Match the processor-facing compiler modules of Elide's JVM tools image.
    return [
        "-Ob", "--gc=serial", "-H:+UnlockExperimentalVMOptions",
        "-H:+RuntimeClassLoading", "-H:+GraalJITCompileAtRuntime" if ristretto else "-H:-GraalJITCompileAtRuntime",
        *(("-H:-RistrettoInlineAOTMethods",) if ristretto and isolated else ()),
        "-H:+AllowJRTFileSystem",
        "-H:+RelativeCodePointers", "-H:+ForeignAPISupport", "-H:+SharedArenaSupport",
        "-H:Preserve=package=java.lang", "-H:Preserve=package=java.util", "-H:Preserve=package=java.io",
        "-H:-PreserveIncludesJNI", "-H:Preserve=module=java.compiler", "-H:Preserve=module=jdk.compiler",
        "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version",
        # Dynamically loaded processors use invokedynamic for string concatenation and NIO for paths.
        "-H:Preserve=package=java.lang.invoke", "-H:Preserve=package=java.nio.file",
        "-H:-UnlockExperimentalVMOptions", "--initialize-at-run-time=jdk.internal.shellsupport.doc.JavadocHelper",
        "--add-modules=java.logging,java.management,java.xml,jdk.zipfs", "-o", "njavac", "com.sun.tools.javac.Main",
    ]


def check_processor(home, compiler, work, target_home, *, ristretto=False):
    def run(*cmd, env=None):
        subprocess.run(cmd, cwd=work, check=True, timeout=90, env=env)

    # Compile the provider only after the image has been sealed. Do not name the processor
    # on the javac command line. Its service descriptor is the only way to discover it.
    classes = work / "processor-classes"
    run(home / "bin/javac", "-proc:none", "-d", classes, SOURCES / "Generate.java")
    services = classes / "META-INF/services"
    services.mkdir(parents=True)
    (services / "javax.annotation.processing.Processor").write_text("probe.Generate\n")
    run(home / "bin/jar", "--create", "--file", "processor.jar", "-C", classes, ".")
    jit_options = ()
    if ristretto:
        jit_options = ("-XX:+JITXBatch", "-XX:JITCompilerInvocationThreshold=10",
                       "-XX:+JITTraceCodeInstallations", "-XX:+JITPrintExceptions")
    command = (compiler, f"-Djava.home={target_home}", *jit_options, "-proc:full", "--processor-path", "processor.jar",
               "-s", "generated", "-d", "output", SOURCES / "Client.java")
    env = {**os.environ, "JAVA_HOME": str(target_home), "GRAALVM_HOME": str(target_home), "PATH": "/usr/bin:/bin"}
    if ristretto:
        # Keep the trace visible on failures, including a silent fallback to interpretation.
        result = subprocess.run(command, cwd=work, env=env, timeout=120, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        print(result.stdout, end="", flush=True)
        result.check_returncode()
        if "[Ristretto CodeMap] method=probe.Generate.next(int) entryBCI=-1 " not in result.stdout:
            raise RuntimeError("Ristretto did not install code for the runtime-loaded annotation processor")
    else:
        run(*command, env=env)
    if not (work / "generated/client/Generated.java").is_file():
        raise RuntimeError("javac did not generate source in the invocation directory")
    # Run the compiled classes on the reference JDK, without the processor JAR.
    run(home / "bin/java", "-cp", "output", "client.Client")


def check_builder_jit(trace):
    # Espresso names bytecode roots with JVM descriptors, for example Ljava/lang/String;.hashCode()I.
    compiled = 0
    deopt_bailouts = 0
    with trace.open() as log:
        for line in log:
            if "opt done" in line and " Ljava/lang/" in line:
                compiled += 1
            if "opt failed" in line:
                # Truffle stops retrying a call target that repeatedly deoptimizes. It can
                # continue in the interpreter. Report these separately from compiler errors.
                if "SourceStackTraceBailoutException" in line and "Deopt taken too many times" in line:
                    deopt_bailouts += 1
                else:
                    raise RuntimeError(f"Unexpected Truffle compilation failure: {line.strip()}")
    if not compiled:
        raise RuntimeError("No Espresso guest compilation completed in the native builder")
    print(f"Builder Truffle JIT completed {compiled} java.lang compilations, {deopt_bailouts} deoptimization bailouts overall", flush=True)


def generate_with_jit(run, home, target_home, args, work, *, engine_options=()):
    trace = work / "compilations.log"
    options = ("-Dpolyglot.engine.TraceCompilation=true", "-Dpolyglot.engine.CompilationFailureAction=Print",
               f"-Dpolyglot.log.file={trace}")
    try:
        run_generator(run, home, target_home, args, engine_options=(*engine_options, *options))
    except subprocess.CalledProcessError:
        if trace.exists():
            with trace.open() as log:
                for line in log:
                    if "opt failed" in line:
                        print(line.rstrip(), file=sys.stderr)
        raise
    check_builder_jit(trace)


def check(home, work, reference, without_hotspot=False, builder_jit=True, ristretto=False):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    driver = home / "bin/native-image"
    vm = [] if reference else ["-Dorg.graalvm.nativeimage.vmaccess.name=espresso"]
    target_home = work / "jdk"
    if without_hotspot:
        args = generator_args(run, driver, [*vm, *javac_options(ristretto=ristretto)])
        build_runner(run, driver, args, work, runtime_class_loading=True, truffle_jit=builder_jit, ristretto=ristretto)
        copy_without_hotspot(home, target_home)
        if builder_jit:
            generate_with_jit(run, home, target_home, args, work)
        else:
            run_generator(run, home, target_home, args)
    else:
        if not reference:
            vm.append("-J-Dtruffle.UseFallbackRuntime=true")
        run(driver, *vm, *javac_options(ristretto=ristretto, isolated=not reference))
        copy_without_hotspot(home, target_home)
    # Relative processor, source and output paths must resolve in the invocation directory.
    invocation = work / "invocation"
    invocation.mkdir()
    check_processor(home, work / "njavac", invocation, target_home, ristretto=ristretto)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path, help="Elide 25.7 CE JDK")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--reference", action="store_true", help="Use the default shared VM for the control build")
    mode.add_argument("--hosted", action="store_true", help="Use a hosted builder with isolated Espresso VM access")
    mode.add_argument("--without-hotspot", action="store_true", help="Bootstrap a native CE builder and use it with a JDK stripped of HotSpot")
    parser.add_argument("--builder-jit", action=argparse.BooleanOptionalAction,
                        help="Check Truffle JIT compilation in the native Espresso builder (default with --without-hotspot)")
    parser.add_argument("--ristretto", action="store_true", help="Require Ristretto to compile a method in the dynamically loaded processor")
    args = parser.parse_args(argv)
    if args.builder_jit is not None and not args.without_hotspot:
        parser.error("--builder-jit and --no-builder-jit require --without-hotspot")
    if args.builder_jit is None:
        args.builder_jit = args.without_hotspot
    return args


if __name__ == "__main__":
    args = parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-javac-") as tmp:
        try:
            check(args.home.resolve(), Path(tmp), args.reference, args.without_hotspot, args.builder_jit, args.ristretto)
        except subprocess.CalledProcessError as error:
            raise SystemExit(error.returncode) from None
