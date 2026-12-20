#!/usr/bin/env python3
"""Generate and verify experimental Native Image graph archives for a staged SDK."""
import argparse
import os
from pathlib import Path
import platform
import re
import runpy
import shutil
import subprocess
import sys
import tempfile


def monitored_options(arch, system):
    """Match the monitored, vector-enabled Truffle embedding target in Elide."""
    monitoring = "jfr,jvmstat,heapdump" + ("" if system == "win32" else ",jcmd")
    options = ["--enable-monitoring=" + monitoring, "--add-modules=jdk.incubator.vector",
               "--future-defaults=run-time-initialize-security-providers",
               "-H:+RelativeCodePointers", "-H:+VMContinuationsWithRuntimeCompilation",
               "-H:+TrackPrimitiveValues", "-H:+TrackAccessChain", "-H:-ReduceCodeSize",
               "-H:-CompressHeapBlobs", "-H:+TrackJavaHomeAccess", "-H:+UseApplicationCodeSourceLocation",
               "-H:+UsePredicates", "-H:-InitializeVM", "-H:-UseSystemLocale", "-H:+ForeignAPISupport",
               "-H:+InstallExitHandlers", "-H:+ParseRuntimeOptions", "-H:+VectorAPISupport",
               "-H:CStandard=C11", "-H:DefaultCharset=UTF-8", "-H:+AddAllCharsets",
               "-H:+AllowJRTFileSystem", "-H:+UseServiceLoaderFeature", "-H:+LayerOptionVerification",
               "-H:InitialCollectionPolicy=BySpaceAndTime", "-H:AlignedHeapChunkSize=262144",
               "-H:LargeArrayThreshold=65536", "-H:MaxReservedAddressSpaceSize=0"]
    if system == "linux":
        options.append("--libc=glibc")
    if arch == "haswell":
        # Elide applies the optimization level last. It determines whether long
        # jumps are optimized, including disabling the pass at -Ob.
        options.append("-H:RuntimeCheckedCPUFeatures=AVX,AVX2,AVX512F,AVX512DQ,AVX512BW,AVX512VL,"
                       "AVX512_VPCLMULQDQ,AVX512_VAES,AVX512_VBMI")
    return options


def frame_options(monitored):
    arch = {"x86_64": "haswell", "amd64": "haswell", "arm64": "armv8.1-a", "aarch64": "armv8.1-a"}[platform.machine().lower()]
    options = ["-H:+PreserveFramePointer", "-march=" + arch]
    if monitored:
        options.extend(monitored_options(arch, sys.platform))
    return options


def archive_name(prefix, profile):
    suffix = ("-" + profile).removeprefix("-default")
    return prefix + suffix + ".bin"


def generate(home, work, profile, parallelism, optimized, owners, machine_code, level="b", reuse=None):
    windows = sys.platform == "win32"
    verified = work / archive_name("code-O" + level, profile)
    monitored = profile == "truffle-fp-monitored"
    profile = profile.removesuffix("-monitored")
    frame_pointer = profile.endswith("-fp")
    profile = profile.removesuffix("-fp")
    if frame_pointer and (not reuse or not machine_code):
        raise ValueError("Frame pointer variants reuse the base analysis profile")
    builder = home / "bin" / ("native-image.cmd" if windows else "native-image")
    stage = "encoded" if optimized else "parser"
    archive = work / archive_name(stage, profile)
    candidates = work / "graph-candidates.bin"
    raw = work / "recording.bin"
    options = [str(builder), "-O" + level, "-H:+UnlockExperimentalVMOptions",
               "-H:+ReportUnsupportedElementsAtRuntime",
               "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,"
               "com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version"]
    target = ["com.sun.tools.javac.Main", "javac"]
    truffle = profile == "truffle"
    if truffle:
        probe = runpy.run_path(str(Path(__file__).with_name("check-rote-truffle.py")))
        cp = probe["prepare"](home, work, "TruffleSeed", probe["classpath"]())
        options.extend(["-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime", "--gc=serial", "--initialize-at-build-time=TruffleSeed"])
        target = ["-cp", cp, "-o", "probe", "TruffleSeed"]
    elif profile != "default":
        options.extend(["-H:+RuntimeClassLoading", "-H:+GraalJITCompileAtRuntime" if profile == "jit" else "-H:-GraalJITCompileAtRuntime"])
    if frame_pointer:
        options.extend(frame_options(monitored))
    if parallelism:
        options.append(f"-J-XX:ActiveProcessorCount={parallelism}")
    for mode in ("write", "verify", "read"):
        image = work / mode
        image.mkdir()
        graph = archive if mode == "read" else candidates
        flags = [f"-J-Dsvm.graphCache.{'write' if mode == 'write' else 'read'}={graph}",
                 "-J-Dsvm.graphCache.trace=true"]
        if reuse:
            flags = [f"-J-Dsvm.graphCache.read={reuse}", "-J-Dsvm.graphCache.trace=true"]
        if machine_code:
            if mode == "write":
                flags.append(f"-J-Dsvm.roteCode.write={raw}")
            elif mode == "verify":
                # Publish only compilations that also match an independent fresh compilation.
                flags.extend([f"-J-Dsvm.roteCode.read={raw}", "-J-Dsvm.roteCode.verify=true",
                              f"-J-Dsvm.roteCode.write={verified}"])
            else:
                flags.append(f"-J-Dsvm.roteCode.read={verified}")
        if mode == "write" and owners and not reuse:
            flags.append(f"-J-Dsvm.graphCache.owners={owners}")
        if optimized:
            flags.append("-J-Dsvm.graphCache.optimized=true")
        if mode == "verify" and not reuse:
            flags.extend(["-J-Dsvm.graphCache.verify=true", f"-J-Dsvm.graphCache.verifiedOutput={archive}"])
        if parallelism:
            # Vary queue order without changing the image builder's processor count.
            workers = max(1, parallelism - 1) if mode == "verify" else parallelism
            flags.append(f"--parallelism={workers}")
        # Verify the same method bodies against different reachability inputs. Only
        # matching graphs, compiler extensions and byte-identical code are published.
        application = target
        if mode == "verify" and machine_code:
            if truffle:
                application = ["-cp", str(work) + os.pathsep + probe["classpath"](icu=True), *target[2:]]
            if monitored:
                # The Python embedding explicitly enables shared arenas on native targets.
                flags.append("-H:+SharedArenaSupport")
                metadata = image / "metadata"
                metadata.mkdir()
                (metadata / "reflect-config.json").write_text("[]", encoding="utf-8")
                flags.append("-H:ConfigurationFileDirectories=" + str(metadata))
            if (truffle or profile == "jit") and not monitored:
                flags.append("-H:+VMContinuationsWithRuntimeCompilation")
        command = [*options, *flags, "-H:-UnlockExperimentalVMOptions", *application]
        print(f"{verified.name if machine_code else archive.name} {mode}", flush=True)
        run = subprocess.run(command, cwd=image, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, errors="replace")
        print(run.stdout, flush=True)
        run.check_returncode()
        summary = re.search(r"^Platform graph cache entries=.*", run.stdout, re.MULTILINE)
        counter = {"write": "entries", "verify": "verified", "read": "skipped"}[mode]
        if reuse:
            counter = "skipped"
        if not summary or not re.search(rf"\b{counter}=[1-9]\d*\b", summary[0]):
            raise RuntimeError(f"No {counter} reported for {archive.name}")
        if mode == "verify" and not reuse:
            entries = int(re.search(r"\bentries=(\d+)", summary[0])[1])
            verified_count = int(re.search(r"\bverified=(\d+)", summary[0])[1])
            if not archive.is_file() or entries != verified_count:
                raise RuntimeError(f"Expected only verified graphs in {archive.name}")
        if optimized and "stage=optimized" not in summary[0]:
            raise RuntimeError(f"Expected optimized graphs for {archive.name}")
        if machine_code:
            code = re.search(r"^Rote machine code entries=.*", run.stdout, re.MULTILINE)
            key = {"write": "captured", "verify": "verified", "read": "reused"}[mode]
            if not code or not re.search(rf"\b{key}=[1-9]\d*\b", code[0]):
                raise RuntimeError(f"No machine code {key} for {verified.name}")
        if truffle:
            subprocess.run([image / ("probe.exe" if windows else "probe")], cwd=image, check=True, timeout=120)
        else:
            compiler = image / ("javac.exe" if windows else "javac")
            subprocess.run([str(compiler), f"-Djava.home={home}", "-version"], cwd=image, check=True)
        # Only the archives are inputs to later stages. Keep one executable on disk at a time.
        shutil.rmtree(image)
    return archive, verified


def install(archive, dest):
    dest.mkdir(parents=True, exist_ok=True)
    target = dest / archive.name
    with tempfile.NamedTemporaryFile(dir=dest, delete=False) as temp:
        staged = Path(temp.name)
    try:
        staged.write_bytes(archive.read_bytes())
        staged.chmod(0o644)
        os.replace(staged, target)
    finally:
        staged.unlink(missing_ok=True)
    print(f"Installed {target} ({target.stat().st_size:,} bytes)")


def analysis_profiles(selection):
    return {
        "all": ("default", "locals", "jit", "truffle"),
        "both": ("default", "locals"),
        "matrix": ("default", "truffle"),
    }.get(selection, (selection,))


def code_variants(selection, profile):
    # Reuse the same analysis graph. Each level and frame layout needs its own compiled code.
    levels = {"default": ("2", "3"), "locals": (), "jit": ("2",), "truffle": ("2",)}
    if profile == "default" or selection == "all":
        for level in levels[profile]:
            yield profile, level
    if selection == "all":
        for level in ("b", *levels[profile]):
            yield profile + "-fp", level
        if profile == "truffle":
            for level in ("b", *levels[profile]):
                yield "truffle-fp-monitored", level
    elif selection == "matrix" and profile == "truffle":
        yield "truffle-fp-monitored", "b"
    elif selection in ("default", "matrix") and profile == "default":
        yield "default-fp", "b"


def sdk_archives(selection):
    for profile in analysis_profiles(selection):
        yield archive_name("encoded", profile)
        yield archive_name("code-Ob", profile)
        for variant, level in code_variants(selection, profile):
            yield archive_name("code-O" + level, variant)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path, help="GraalVM home containing the experimental builder")
    parser.add_argument("--output", type=Path, help="Destination directory, defaults to SDK/lib/svm/rote")
    parser.add_argument("--owners", type=Path, help="Rote declaration projection for recording")
    parser.add_argument("--profile", choices=["default", "locals", "jit", "truffle", "both", "matrix", "all"], default="both")
    parser.add_argument("--optimized", action="store_true", help="Store the final encoding after host optimizations")
    parser.add_argument("--machine-code", action="store_true", help="Record, independently verify and consume SDK machine code")
    parser.add_argument("--parallelism", type=int)
    parser.add_argument("--only", choices=analysis_profiles("all"), required=True)
    args = parser.parse_args()
    if sys.platform == "win32" and "ELIDE_VCVARS" in os.environ:
        # The packaging step runs after the mx process that initialized MSVC has exited.
        env = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
        for row in env.splitlines():
            key, sep, value = row.partition("=")
            if key and sep:
                os.environ[key] = value
    home = args.sdk.resolve(strict=True)
    dest = args.output or home / "lib" / "svm" / "rote"
    with tempfile.TemporaryDirectory() as temp:
        archives = []
        for profile in analysis_profiles(args.profile):
            if profile != args.only:
                continue
            work = Path(temp) / profile
            work.mkdir()
            graph, code = generate(home, work, profile, args.parallelism, args.optimized, args.owners, args.machine_code)
            archives.append(graph)
            if args.machine_code:
                archives.append(code)
                for variant, level in code_variants(args.profile, profile):
                    extra = work / (variant + level)
                    extra.mkdir()
                    _, code = generate(home, extra, variant, args.parallelism, args.optimized, args.owners,
                                       True, level, graph)
                    archives.append(code)
        for archive in archives:
            install(archive, dest)


if __name__ == "__main__":
    main()
