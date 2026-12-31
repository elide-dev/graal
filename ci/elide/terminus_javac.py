"""Build a native javac and run an annotation processor that was absent during image generation."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile

from terminus_builder import build_runner, generator_args, run_generator
from terminus_jdk import copy_without_hotspot


SOURCES = Path(__file__).resolve().parent / "terminus-javac"


def javac_options():
    # Match the processor-facing compiler modules of Elide's JVM tools image.
    return [
        "-Ob", "--gc=serial", "-H:+UnlockExperimentalVMOptions",
        "-H:+RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime", "-H:+AllowJRTFileSystem",
        "-H:+RelativeCodePointers", "-H:+ForeignAPISupport", "-H:+SharedArenaSupport",
        "-H:Preserve=package=java.lang", "-H:Preserve=package=java.util", "-H:Preserve=package=java.io",
        "-H:-PreserveIncludesJNI", "-H:Preserve=module=java.compiler", "-H:Preserve=module=jdk.compiler",
        "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version",
        # Dynamically loaded processors use invokedynamic for string concatenation and NIO for paths.
        "-H:Preserve=package=java.lang.invoke", "-H:Preserve=package=java.nio.file",
        "-H:-UnlockExperimentalVMOptions", "--initialize-at-run-time=jdk.internal.shellsupport.doc.JavadocHelper",
        "--add-modules=java.logging,java.management,java.xml,jdk.zipfs", "-o", "njavac", "com.sun.tools.javac.Main",
    ]


def check_processor(home, compiler, work, target_home):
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
    run(compiler, f"-Djava.home={target_home}", "-proc:full", "--processor-path", "processor.jar",
        "-s", "generated", "-d", "output", SOURCES / "Client.java",
        env={**os.environ, "JAVA_HOME": str(target_home), "GRAALVM_HOME": str(target_home), "PATH": "/usr/bin:/bin"})
    if not (work / "generated/client/Generated.java").is_file():
        raise RuntimeError("javac did not generate source in the invocation directory")
    # Run the compiled classes on the reference JDK, without the processor JAR.
    run(home / "bin/java", "-cp", "output", "client.Client")


def check(home, work, reference, without_hotspot=False):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    driver = home / "bin/native-image"
    vm = [] if reference else ["-Dorg.graalvm.nativeimage.vmaccess.name=espresso"]
    target_home = work / "jdk"
    if without_hotspot:
        args = generator_args(run, driver, [*vm, *javac_options()])
        build_runner(run, driver, args, work, runtime_class_loading=True)
        copy_without_hotspot(home, target_home)
        run_generator(run, home, target_home, args)
    else:
        if not reference:
            vm.append("-J-Dtruffle.UseFallbackRuntime=true")
        run(driver, *vm, *javac_options())
        copy_without_hotspot(home, target_home)
    # Relative processor, source and output paths must resolve in the invocation directory.
    invocation = work / "invocation"
    invocation.mkdir()
    check_processor(home, work / "njavac", invocation, target_home)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path, help="Elide 25.7 CE JDK")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--reference", action="store_true", help="Use the default shared VM for the control build")
    mode.add_argument("--hosted", action="store_true", help="Use a hosted builder with isolated Espresso VM access")
    mode.add_argument("--without-hotspot", action="store_true", help="Bootstrap a native CE builder and use it with a JDK stripped of HotSpot")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-javac-") as tmp:
        try:
            check(args.home.resolve(), Path(tmp), args.reference, args.without_hotspot)
        except subprocess.CalledProcessError as error:
            raise SystemExit(error.returncode) from None
