#!/usr/bin/env python3
"""Build release artifacts from the three checked-out revisions using Bazelisk."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

import natives

ROOT = Path(__file__).resolve().parents[2]
BAZEL = [sys.executable, ROOT / "ci/elide/bin/bazel"] if os.name == "nt" else ["bazelisk"]
SVM = """SVM POINTSTO OBJECTFILE SVM_DRIVER NATIVE_IMAGE_BASE LIBRARY_SUPPORT
SVM_SHARED SVM_GUEST_STAGING SVM_CAPNPROTO_RUNTIME TRUFFLE_RUNTIME_SVM
SVM_CONFIGURE SVM_JVMCI_SHARED SVM_JVMCI_GUEST_STAGING SVM_TRUFFLE_CHECKPOINT""".split()


def bazel(*args):
    subprocess.run([*BAZEL, *args], cwd=ROOT, check=True)


def info(key):
    return Path(subprocess.check_output([*BAZEL, "info", key], cwd=ROOT, text=True).strip())


def unpack(bundle, output, platform, version):
    with zipfile.ZipFile(bundle) as archive:
        if json.loads(archive.read("release.json")) != dict(platform=platform, version=version):
            raise ValueError("Wrong native bundle platform or version")
        pending = set(natives.ARTIFACTS)
        for name in archive.namelist():
            if name == "release.json":
                continue
            artifact, _, resource = name.partition("/")
            prefix = natives.subtree(natives.ARTIFACTS[artifact][1], platform)
            if not resource.startswith(prefix) or ".." in name.split("/") or "\\" in name:
                raise ValueError(f"Unexpected native resource {name}")
            dest = output / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(name) as src, dest.open("xb") as dst:
                shutil.copyfileobj(src, dst)
            pending.discard(artifact)
        if pending:
            raise ValueError(f"Missing native resources for {sorted(pending)}")


def maven(package, bin_dir, version):
    # Use the rules_mx metadata exporter. Bazel builds the jars, POMs and repository.
    bazel("build", "--config=labsjdk", "--config=download", "//:mx")
    [cli] = (bin_dir / "external").glob("*/mx_cli")
    args = [cli, "-p", bin_dir.parent.parent / "graal/vm", "--env", "ni-ce", "--dynamicimports",
            "/graal-js,/graalpython,/wasm", "bazel-maven", "--all-suites", "--javadoc",
            "--version", version, "--output", package / "manifest.json",
            "--build-file", package / "BUILD.bazel"]
    for dist in SVM:
        args.extend(["--include", "substratevm:" + dist])
    env = os.environ.copy()
    env.pop("BUILDBUDDY_API_KEY", None)
    subprocess.run(args, cwd=ROOT / "vm", env=env, check=True)
    # The upstream exporter emits a generic Maven rule. Enable the release's
    # bytecode producer using the interpreter built from this same checkout.
    build = package / "BUILD.bazel"
    text = build.read_text()
    rule = "mx_maven_repository("
    if text.count(rule) != 1:
        raise ValueError("Expected one exported Maven repository")
    build.write_text(text.replace(rule, rule + '\n    graalpy = "@graal//graalpython:python",'))


def configure_environment(env):
    # Graph export reads UTF-8 Java sources even on Windows hosts using a legacy code page.
    env["PYTHONUTF8"] = "1"
    env.pop("MX_ALT_OUTPUT_ROOT", None)
    # The distribution's host-only LTO drivers cannot validate all targets during GC
    # graph discovery. Bazel supplies its own toolchains for the actual build.
    for key in list(env):
        if key.startswith("SVM_LTO_"):
            del env[key]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    parser.add_argument("platform", choices=natives.PLATFORMS)
    parser.add_argument("output", type=Path)
    parser.add_argument("--maven-only", action="store_true", help="Stage only the Maven tree at OUTPUT")
    args = parser.parse_args()
    if args.maven_only and args.platform != "linux-amd64":
        parser.error("Maven staging requires linux-amd64")
    configure_environment(os.environ)
    for peer in ("graaljs", "graalpython"):
        key = peer.upper() + "_SOURCE"
        os.environ[key] = str(Path(os.environ.get(key, ROOT.parent / peer)).resolve(strict=True))
    flags = ["--//graal/vm:release_version=" + args.version]
    if args.platform == "macos-aarch64":
        flags.append("--macos_minimum_os=" + os.environ["MACOS_FLOOR"])
    targets = [] if args.maven_only else ["@graal//graalpython:maven_native_resources"]
    primary = args.platform == "linux-amd64"
    bin_dir = info("workspace") / "bazel-bin"
    with tempfile.TemporaryDirectory(prefix="release_", dir=bin_dir.parent) as temp:
        package = Path(temp)
        if primary:
            maven(package, bin_dir, args.version)
            targets.append(f"//{package.name}:repository")
        bazel("build", "--config=download", "--tool_java_runtime_version=labsjdk_25", *flags, *targets)
        if not args.maven_only:
            if os.name == "nt":
                bin_dir = Path(subprocess.check_output([*BAZEL, "info", *flags, "bazel-bin"],
                                                        cwd=ROOT, text=True).strip())
            [bundle] = (bin_dir / "external").glob("*/graalpython/maven_native_resources.zip")
            unpack(bundle, args.output / "natives", args.platform, args.version)
        if primary:
            repo = args.output if args.maven_only else args.output / "maven"
            shutil.copytree(bin_dir / package.name / "repository", repo, copy_function=shutil.copyfile, dirs_exist_ok=True)
            for component in ("js/js-language", "js/js-typescript", "python/python-language",
                              "nativeimage/truffle-checkpoint"):
                jar = repo / "org/graalvm" / component / args.version / f"{Path(component).name}-{args.version}.jar"
                if not jar.is_file() or not jar.stat().st_size:
                    raise ValueError(f"Missing release artifact {jar}")
            subprocess.run([sys.executable, ROOT / "ci/elide/check-maven-closure.py", repo], check=True)
            resources = repo / "org/graalvm/python/python-resources" / args.version
            with zipfile.ZipFile(resources / f"python-resources-{args.version}.jar") as jar:
                natives.check_python_bytecode(jar.namelist())
            if args.maven_only:
                return
            bazel("test", "--tool_java_runtime_version=labsjdk_25", *flags, "//graal/graaljs:test", "//graal/graalpy:test",
                  "@graal//truffle:sl.test.Fibonacci")

    # Qualify the source-built CE image before upload. The final SDK still requires
    # the fork's platform-specific HotSpot, static libraries and backend overlays.
    tests = ["//graal/vm:release_test"]
    if args.platform != "windows-amd64":
        # Use the same HotSpot sources that supply the published GC archives.
        labs = Path(os.environ.get("RULES_MX_SUITE_LABS_OPENJDK", ROOT.parent / "labs-openjdk"))
        os.environ["RULES_MX_SUITE_LABS_OPENJDK"] = str(labs.resolve(strict=True))
        tests.append("//graal:graalvm_jdwp_release_test")
    bazel("test", "-c", "opt", "--config=source-native-image", *flags, *tests)


if __name__ == "__main__":
    main()
