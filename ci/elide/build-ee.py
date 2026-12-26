#!/usr/bin/env python3
"""Builds the EE variant of Elide's GraalVM distribution: Oracle GraalVM with the fork's code.

The base is the Oracle GraalVM early-access build made from the same upstream sources as the
fork's base (same GraalVM version and JVMCI). Its open-source jars are replaced with the fork's,
taken from the CE distribution built in the same job. The enterprise parts stay: svm-enterprise
(PGO, code compression, ...), the G1 libraries, the enterprise compiler and Truffle modules. The
fork's Shenandoah libraries (the CE build's svmgc component) are added next to Oracle's G1 ones.

Oracle's build has the compiler and several of its dependencies in lib/modules. Use the CE
classes to rebuild the corresponding JMODs and relink Oracle's module image. This leaves the
enterprise modules and native JVM libraries in place, with one copy of the compiler at runtime.
The java launcher's JIT (libgraal) stays Oracle's. Other linked modules must remain compatible.

LinkCheck.java checks the enterprise code against the replacement jars and modules before linking.
Last, rebuild the native-image launcher so that it accepts the fork's hosted options.

Oracle's build also gets the blocked-certificate list with the fix for CVE-2026-91403
(install-blocked-certs.py), which its JDK 25.0.4 does not have.

  build-ee.py <version> <platform> <ce-home> <out-dir>

Run from the workspace that holds the graal checkout. Needs ORACLE_EE_REPOSITORY and ORACLE_EE_TAG
(the early-access release to build on). Prints home=<EE home> and archive=<archive>.
"""
import filecmp
import hashlib
import http.client
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
import zipfile

# Elide platform -> Oracle's archive platform name
ASSET_PLATFORMS = {
    "linux-amd64": "linux-x64",
    "linux-aarch64": "linux-aarch64",
    "macos-aarch64": "macos-aarch64",
    "windows-amd64": "windows-x64",
}

# Directories whose jars both distributions ship are taken from the CE distribution. Other jars
# (e.g. lib/jrt-fs.jar, which belongs to the JDK) stay Oracle's.
OVERLAY_DIRS = ("lib/svm", "lib/truffle", "lib/graalvm")

# Sources of modules that Oracle's build has inside lib/modules (source directory -> module).
LINKED_SOURCES = {
    "compiler/src/jdk.graal.compiler/": "jdk.graal.compiler",
    "compiler/src/jdk.graal.compiler.management/": "jdk.graal.compiler.management",
    "compiler/src/jdk.graal.compiler.options/": "jdk.graal.compiler.options",
    "sdk/src/org.graalvm.collections/": "org.graalvm.collections",
    "sdk/src/org.graalvm.nativeimage/": "org.graalvm.nativeimage",
    "sdk/src/org.graalvm.nativeimage.libgraal/": "org.graalvm.nativeimage.libgraal",
    "sdk/src/org.graalvm.word/": "org.graalvm.word",
    "truffle/src/com.oracle.truffle.compiler/": "org.graalvm.truffle.compiler",
}
# Rebuild only the linked modules needed by the fork. LinkCheck verifies their descriptors
# and the enterprise references against the original image before jlink replaces it.
RELINK_MODULES = {
    "jdk.graal.compiler",
    "jdk.graal.compiler.management",
    "jdk.graal.compiler.options",
    "org.graalvm.collections",
    "org.graalvm.truffle.compiler",
}


def fail(message):
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def run(*args, cwd=None):
    return subprocess.run(args, cwd=cwd, check=True, stdout=subprocess.PIPE, text=True).stdout


def retrying(what, action, attempts=6):
    """Runs action, retrying network failures: GitHub sometimes answers release downloads with 504."""
    for attempt in range(1, attempts + 1):
        try:
            return action()
        except (OSError, http.client.HTTPException) as error:  # URLError, HTTPError and dropped connections
            if attempt == attempts:
                raise
            delay = 30 * attempt
            print(f"{what}: {error}; retrying in {delay}s", flush=True)
            time.sleep(delay)


def download(url, path):
    def attempt():
        print(f"downloading {url}", flush=True)
        with urllib.request.urlopen(url, timeout=300) as response, open(path, "wb") as out:
            shutil.copyfileobj(response, out, 1 << 20)
    retrying(url, attempt)


def read_url(url):
    def attempt():
        with urllib.request.urlopen(url, timeout=300) as response:
            return response.read()
    return retrying(url, attempt)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_release(home):
    values = {}
    with open(os.path.join(home, "release"), encoding="utf-8") as f:
        for line in f:
            key, sep, value = line.rstrip("\n").partition("=")
            if sep:
                values[key] = value.strip('"')
    return values


def find_home(root):
    """The JDK home in an extracted archive: <dir>, or <bundle>/Contents/Home on macOS."""
    (top,) = os.listdir(root)
    top = os.path.join(root, top)
    home = os.path.join(top, "Contents", "Home")
    return top, home if os.path.isdir(home) else top


def extract(archive, dest):
    if archive.endswith(".zip"):
        with zipfile.ZipFile(archive) as z:
            z.extractall(dest)
    else:
        # The system tar keeps symbolic links and file modes.
        subprocess.run(["tar", "-xzf", archive, "-C", dest], check=True)


def suite_version(graal):
    with open(os.path.join(graal, "sdk", "mx.sdk", "suite.py"), encoding="utf-8") as f:
        match = re.search(r'"version"\s*:\s*"([^"]+)"', f.read())
    return match.group(1)


def jvmci_tag(release):
    match = re.search(r"jvmci-[0-9.]+-b[0-9]+", release.get("JAVA_RUNTIME_VERSION", ""))
    return match.group(0) if match else None


def changed_linked_modules(graal, ee_commit, ce_home, ee_home):
    """Select the changed modules to relink and verify all other linked classes against Oracle's."""
    repository = "https://github.com/oracle/graal"
    run("git", "fetch", "--quiet", "--depth=1", repository, ee_commit, cwd=graal)
    names = run("git", "diff", "--name-only", "--no-renames", ee_commit, "HEAD", "--", *LINKED_SOURCES, cwd=graal)
    modules, fixed = set(), {}
    for path in names.splitlines():
        source = next((s for s in LINKED_SOURCES if path.startswith(s)), None)
        if source and LINKED_SOURCES[source] in RELINK_MODULES:
            modules.add(LINKED_SOURCES[source])
        elif source:
            fixed.setdefault(LINKED_SOURCES[source], []).append(path)
    for module, paths in sorted(fixed.items()):
        differing = differing_classes(graal, ce_home, ee_home, module)
        if differing:
            fail(f"the fork changes {module}, which Oracle's build has inside lib/modules and the EE "
                 f"distribution cannot upgrade: classes {', '.join(differing[:20])} differ (sources: {', '.join(paths)})")
        print(f"{module}: {len(paths)} changed sources, classes identical to Oracle's")
    return sorted(modules)


def differing_classes(graal, ce_home, ee_home, module):
    """The classes of a module in lib/modules that differ between the CE build and Oracle's, apart
    from debug information (ClassDiff.java): comment changes move line numbers."""
    dirs = []
    for home in (ce_home, ee_home):
        jimage = os.path.join(home, "bin", "jimage.exe" if os.name == "nt" else "jimage")
        out = tempfile.mkdtemp()
        run(jimage, "extract", "--dir", out, "--include", f"regex:/{module}/.*", os.path.join(home, "lib", "modules"))
        dirs.append(out)
    java = os.path.join(ee_home, "bin", "java.exe" if os.name == "nt" else "java")
    script = os.path.join(graal, "ci", "elide", "ClassDiff.java")
    differing = run(java, script, os.path.join(dirs[0], module), os.path.join(dirs[1], module)).split()
    for d in dirs:
        shutil.rmtree(d)
    return differing


def write_upgrade_jars(ce_home, staging, modules):
    """Stage modular jars for the link check and JMOD generation."""
    jimage = os.path.join(ce_home, "bin", "jimage.exe" if os.name == "nt" else "jimage")
    directory = os.path.join(staging, "jvmci")
    os.makedirs(directory)
    jars = []
    for module in modules:
        classes_dir = tempfile.mkdtemp()
        run(jimage, "extract", "--dir", classes_dir, "--include", f"regex:/{module}/.*", os.path.join(ce_home, "lib", "modules"))
        module_dir = os.path.join(classes_dir, module)
        if not os.path.isfile(os.path.join(module_dir, "module-info.class")):
            fail(f"no module {module} in the CE distribution")
        jar_path = os.path.join(directory, module + ".jar")
        count = 0
        with zipfile.ZipFile(jar_path, "w", zipfile.ZIP_DEFLATED) as jar:
            for dirpath, _, files in os.walk(module_dir):
                for name in sorted(files):
                    path = os.path.join(dirpath, name)
                    entry = os.path.relpath(path, module_dir).replace(os.sep, "/")
                    if entry == "module-info.java":  # jimage's rendering of the descriptor
                        continue
                    jar.write(path, entry)
                    count += name.endswith(".class")
        shutil.rmtree(classes_dir)
        print(f"staged {module} ({count} classes)")
        jars.append(jar_path)
    return jars


def relink_modules(ee_home, jars, staging):
    """Update the JMODs and runtime together. Keep Oracle's legal notices and native files."""
    if not jars:
        return
    home = Path(ee_home)
    work = Path(staging)
    suffix = ".exe" if os.name == "nt" else ""
    java = home / "bin" / ("java" + suffix)
    jmod = home / "bin" / ("jmod" + suffix)
    jmods = home / "jmods"
    before = run(java, "--list-modules")
    for jar in jars:
        module = Path(jar).stem
        original = jmods / (module + ".jmod")
        extracted = work / module
        run(jmod, "extract", "--dir", extracted, original)
        extra = {p.name for p in extracted.iterdir()} - {"classes", "legal"}
        if extra:
            fail(f"unexpected JMOD sections in {module}: {sorted(extra)}")
        legal = extracted / "legal"
        notices = ["--legal-notices", legal] if legal.exists() else []
        replacement = work / original.name
        run(jmod, "create", "--class-path", jar, *notices, replacement)
        shutil.copyfile(replacement, original)

    linked = work / "linked"
    run(home / "bin" / ("jlink" + suffix), "--module-path", jmods, "--add-modules", "ALL-MODULE-PATH", "--output", linked)
    if run(linked / "bin" / ("java" + suffix), "--list-modules") != before:
        fail("relinking changed Oracle's module list")
    shutil.copyfile(linked / "lib" / "modules", home / "lib" / "modules")
    # The original shared class archive refers to the old module image.
    run(java, "-Xshare:dump")
    run(java, "-Xshare:on", "-version")


def link_check(graal, ee_home, fork_jars, enterprise_jars):
    java = os.path.join(ee_home, "bin", "java.exe" if os.name == "nt" else "java")
    script = os.path.join(graal, "ci", "elide", "LinkCheck.java")
    result = subprocess.run([java, script, ee_home, *fork_jars, "--", *enterprise_jars], text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout, end="")
    if result.returncode != 0:
        fail("the enterprise code does not link against the fork's code (see the problems above)")


def install_blocked_certs(graal, ee_home):
    """Blocks the compromised eMudhra intermediate CAs of CVE-2026-91403 (see ci/elide/blocked.certs)."""
    script = os.path.join(graal, "ci", "elide", "install-blocked-certs.py")
    print(run(sys.executable, script, ee_home), end="")


def rebuild_launcher(ee_home):
    """Rebuilds the native-image launcher from the overlaid jars.

    Oracle's launcher is a native image that validates -H: options against the option names it
    was built with, so it refuses every hosted option that only the fork has (for example
    -H:-RistrettoInlineAOTMethods, elide-dev/graal#122). The rebuilt launcher knows the options of
    both the fork's and the enterprise jars. Oracle's launcher builds it under another name: Windows
    cannot overwrite a running executable.
    """
    bin_dir = os.path.join(ee_home, "lib", "svm", "bin")
    suffix = ".exe" if os.name == "nt" else ""
    launcher = os.path.join(bin_dir, "native-image" + suffix)
    oracle_launcher = os.path.join(bin_dir, "native-image-oracle" + suffix)
    os.replace(launcher, oracle_launcher)
    # Oracle's launcher carries the module flags of Oracle's build. The fork's builder modules may
    # need more (ea.05's launcher does not export sun.reflect.annotation to guest staging, where
    # upstream since moved the reflection substitutions), so pass the merged driver flags along.
    module_flags = ["-J" + flag for flag in driver_module_flags(ee_home)]
    with tempfile.TemporaryDirectory(prefix="native-image-launcher-") as work:
        result = subprocess.run([oracle_launcher, *module_flags, "--macro:native-image-launcher"], cwd=work, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode != 0 or not os.path.exists(launcher):
        print(result.stdout)
        fail("cannot rebuild the native-image launcher (see the build output above)")
    os.remove(oracle_launcher)
    for leftover in ("native-image.debug", "native-image.pdb", "gdb-debughelpers.py", "sources"):
        path = os.path.join(bin_dir, leftover)
        if os.path.isdir(path):
            shutil.rmtree(path)
        elif os.path.exists(path):
            os.remove(path)
    print("rebuilt the native-image launcher with the fork's options")


DRIVER_JAR = "lib/graalvm/svm-driver.jar"
MODULE_FLAGS = ("--add-exports=", "--add-opens=", "--add-reads=")


def driver_module_flags(ee_home):
    """The module flags (--add-exports, ...) of the driver jar's flag file for the home's Java
    version, after merge_driver_flags: the fork's and Oracle's."""
    major = read_release(ee_home).get("JAVA_VERSION", "").split(".")[0]
    with zipfile.ZipFile(os.path.join(ee_home, DRIVER_JAR)) as jar:
        lines = jar.read(f"graal-compiler-flags-{major}.config").decode("utf-8").splitlines()
    return [line for line in lines if line.startswith(MODULE_FLAGS)]


def read_driver_flags(ee_home):
    """Oracle's image builder JVM flags (graal-compiler-flags-*.config in its driver jar), which
    also grant Oracle's enterprise modules access to JDK and JVMCI internals."""
    path = os.path.join(ee_home, DRIVER_JAR)
    if not os.path.exists(path):
        return {}
    with zipfile.ZipFile(path) as jar:
        return {name: jar.read(name).decode("utf-8") for name in jar.namelist()
                if re.fullmatch(r"graal-compiler-flags-\d+\.config", name)}


def merge_driver_flags(ee_home, oracle_flags):
    """Merges Oracle's module flags into the fork's driver jar, which replaced Oracle's.

    The fork's driver passes the image builder JVM only the open-source modules' --add-exports and
    --add-opens. Without Oracle's, the enterprise modules cannot reach the JDK and JVMCI internals
    they need (e.g. the build reporter's jdk.graal.compiler.util.json export) when the image builder
    runs through the Java driver (lib/graalvm/svm-driver.jar); Oracle's prebuilt native launcher
    carries its own flags. Each flag's targets become the union of both; other flags stay the fork's.
    """
    path = os.path.join(ee_home, DRIVER_JAR)
    if not oracle_flags or not os.path.exists(path):
        return
    with zipfile.ZipFile(path) as jar:
        entries = [(info, jar.read(info.filename)) for info in jar.infolist()]
    merged_count = 0
    out = []
    for info, data in entries:
        if info.filename in oracle_flags:
            data, added = merge_flag_lines(data.decode("utf-8"), oracle_flags[info.filename])
            data = data.encode("utf-8")
            merged_count += added
        out.append((info, data))
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as jar:
        for info, data in out:
            jar.writestr(info, data)
    print(f"driver flags: merged {merged_count} module-flag targets from Oracle's driver")


def merge_flag_lines(ours, theirs):
    """The fork's flag file with Oracle's module flags merged in, and how many targets were added."""
    def key_and_targets(line):
        option, _, rest = line.partition("=")
        source, _, targets = rest.rpartition("=")
        return (option + "=", source), [t for t in targets.split(",") if t]

    their_module_flags = {}
    for line in theirs.splitlines():
        if line.startswith(MODULE_FLAGS):
            key, targets = key_and_targets(line)
            their_module_flags.setdefault(key, []).extend(targets)
        elif line and line not in ours.splitlines():
            print(f"driver flags: keeping the fork's flags; Oracle's driver also has {line}")
    lines, seen, added = [], set(), 0
    for line in ours.splitlines():
        if line.startswith(MODULE_FLAGS):
            key, targets = key_and_targets(line)
            seen.add(key)
            extra = [t for t in their_module_flags.get(key, []) if t not in targets]
            added += len(extra)
            line = f"{key[0]}{key[1]}={','.join(targets + extra)}"
        lines.append(line)
    for key, targets in their_module_flags.items():
        if key not in seen:
            lines.append(f"{key[0]}{key[1]}={','.join(dict.fromkeys(targets))}")
            added += len(targets)
    return "\n".join(lines) + ("\n" if ours.endswith("\n") else ""), added


def overlay_jars(ce_home, ee_home):
    """Replaces Oracle's jars with the CE build's. Returns the replaced jars and the jars only
    Oracle's build has."""
    replaced, enterprise = [], []
    for directory in OVERLAY_DIRS:
        for dirpath, _, files in os.walk(os.path.join(ce_home, directory)):
            for name in files:
                if not name.endswith(".jar"):
                    continue
                relative = os.path.relpath(os.path.join(dirpath, name), ce_home)
                target = os.path.join(ee_home, relative)
                if os.path.exists(target):
                    shutil.copy2(os.path.join(ce_home, relative), target)
                    replaced.append(os.path.normcase(os.path.normpath(target)))
    print(f"replaced {len(replaced)} jars with the fork's")
    if not replaced:
        fail("no jars to overlay; is the CE home right?")
    for directory in OVERLAY_DIRS:
        for dirpath, _, files in os.walk(os.path.join(ee_home, directory)):
            for name in files:
                path = os.path.normcase(os.path.normpath(os.path.join(dirpath, name)))
                if name.endswith(".jar") and path not in replaced:
                    enterprise.append(path)
    return replaced, sorted(enterprise)


# Use the matching libffi.a and generated headers from the Truffle build for Linux.
TRUFFLE_FFI_DIRS = tuple(f"lib/svm/macros/truffle-svm/builder/linux-{arch}/{libc}"
                         for arch in ("amd64", "aarch64") for libc in ("glibc", "musl"))

# Directories where the fork ships files that Oracle's build does not have, e.g. the static zstd
# decoder that every image links and the zstd-jni jar the image builder compresses heap blobs with.
ADDITION_DIRS = (
    "lib/svm/builder/lib",
    "lib/svm/clibraries",
    # Cosmo-enabled CE builds also supply the static JDK libraries and Truffle NFI's libffi.
    # Keep Oracle's JDK libraries for all other targets.
    "lib/static/linux-amd64/cosmo",
    "lib/svm/macros/truffle-svm/builder/linux-amd64/cosmo",
    *TRUFFLE_FFI_DIRS,
)

# Native Image's own static libraries (libjvm, libchelper, svm_container and their symbol
# manifests), built from substratevm's C sources. The fork's Java code is built against the fork's
# sources, so Oracle's copies are replaced: ea.05's libjvm.a, for example, still has the
# JVM_GetManagement stub that aborts, while the fork's runtime calls the implemented one.
STATIC_LIBRARY_DIR = "lib/svm/clibraries"
STATIC_LIBRARY_SUFFIXES = (".a", ".lib", ".symbols")
# The C headers of those libraries, which the image builder's C queries read (e.g. svm_locale.h,
# whose svm_locale_props_t gained native_encoding upstream after Oracle's EA). They must match the
# fork's static libraries and Java code, so Oracle's copies are replaced too.
NATIVE_IMAGE_HEADER_DIR = "lib/svm/clibraries/include"

# The native GC libraries of the CE build's svmgc component (built from labs-openjdk's
# substratevm-gcs). Oracle's build ships its own G1 libraries, which stay: the enterprise G1 is
# smoke-tested with them. The fork's Shenandoah libraries are new files and are added.
ORACLE_NATIVE_GC_LIBRARIES = re.compile(r"^(lib)?g1gc(-[\w-]+)?\.(a|lib)$")


def install_macos_build_tools(ce_home, ee_home):
    """Use the same macOS deployment target for the CE and EE native build tools."""
    for relative in (
        "lib/svm/bin/ld64.lld",
        "lib/svm/builder/lib/libreporterchelper.dylib",
        "lib/svm/builder/clibraries/darwin-aarch64/libdarwin.a",
        "lib/svm/builder/clibraries/darwin-aarch64/libjvm.a",
        "lib/svm/builder/clibraries/darwin-aarch64/libjvm.a.symbols",
        "lib/svm/builder/clibraries/darwin-aarch64/liblibchelper.a",
        "lib/svm/macros/truffle-svm/builder/darwin-aarch64/default/libffi.a",
    ):
        shutil.copy2(os.path.join(ce_home, relative), os.path.join(ee_home, relative))


def add_fork_files(ce_home, ee_home):
    """Copies the files the fork adds in ADDITION_DIRS, leaving Oracle's files alone, and replaces
    Oracle's static libraries in STATIC_LIBRARY_DIR with the fork's. Returns the added files."""
    added, replaced = [], []
    for directory in ADDITION_DIRS:
        for dirpath, _, files in os.walk(os.path.join(ce_home, directory)):
            for name in files:
                relative = os.path.relpath(os.path.join(dirpath, name), ce_home)
                target = os.path.join(ee_home, relative)
                if not os.path.exists(target):
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    shutil.copy2(os.path.join(ce_home, relative), target)
                    added.append(relative)
                elif directory in TRUFFLE_FFI_DIRS and (name == "libffi.a" or name.endswith(".h")):
                    shutil.copy2(os.path.join(ce_home, relative), target)
                    replaced.append(relative)
                elif directory == STATIC_LIBRARY_DIR and name.endswith(STATIC_LIBRARY_SUFFIXES) and not ORACLE_NATIVE_GC_LIBRARIES.match(name):
                    shutil.copy2(os.path.join(ce_home, relative), target)
                    replaced.append(relative)
                elif os.path.dirname(relative).replace(os.sep, "/") == NATIVE_IMAGE_HEADER_DIR and name.endswith(".h"):
                    if not filecmp.cmp(os.path.join(ce_home, relative), target, shallow=False):
                        shutil.copy2(os.path.join(ce_home, relative), target)
                        replaced.append(relative)
    for relative in added:
        print(f"added the fork's {relative}")
    print(f"replaced {len(replaced)} static libraries and headers with the fork's: {', '.join(sorted(set(os.path.basename(r) for r in replaced)))}")
    return added


def package(root, name, platform, out_dir):
    stage = os.path.dirname(root)
    named = os.path.join(stage, name)
    os.rename(root, named)
    os.makedirs(out_dir, exist_ok=True)
    if platform.startswith("windows-"):
        archive = os.path.join(out_dir, f"{name}.zip")
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
            for dirpath, _, files in os.walk(named):
                for f in files:
                    path = os.path.join(dirpath, f)
                    z.write(path, os.path.relpath(path, stage))
    else:
        archive = os.path.join(out_dir, f"{name}.tar.gz")
        subprocess.run(["tar", "-C", stage, "-czf", archive, name], check=True)
    with open(f"{archive}.sha256", "w", encoding="utf-8") as f:
        f.write(f"{sha256(archive)}  {os.path.basename(archive)}\n")
    return named, archive


def main():
    if len(sys.argv) != 5:
        fail(__doc__)
    version, platform, ce_home, out_dir = sys.argv[1:]
    ce_home, out_dir = os.path.abspath(ce_home), os.path.abspath(out_dir)
    graal = os.path.abspath("graal")
    repository, tag = os.environ["ORACLE_EE_REPOSITORY"], os.environ["ORACLE_EE_TAG"]
    m = re.match(r"jdk-(\w+)-(.+)$", tag)
    if not m or platform not in ASSET_PLATFORMS:
        fail(f"cannot name the archive for tag {tag} and platform {platform}")
    extension = "zip" if platform.startswith("windows-") else "tar.gz"
    asset = f"graalvm-jdk-{m.group(1)}-{m.group(2)}_{ASSET_PLATFORMS[platform]}_bin.{extension}"
    base = f"https://github.com/{repository}/releases/download/{tag}"

    work = tempfile.mkdtemp(prefix="graalvm-ee-", dir=os.environ.get("RUNNER_TEMP"))
    archive = os.path.join(work, asset)
    download(f"{base}/{asset}", archive)
    expected = read_url(f"{base}/{asset}.sha256").decode().split()[0]
    if sha256(archive) != expected:
        fail(f"{asset}: checksum mismatch")
    extracted = os.path.join(work, "extracted")
    os.makedirs(extracted)
    extract(archive, extracted)
    os.remove(archive)
    root, ee_home = find_home(extracted)

    # Oracle's enterprise code is built against the open-source code of its build, so the fork
    # must be based on the same: same GraalVM version and JVMCI.
    ee_release, ce_release = read_release(ee_home), read_release(ce_home)
    ours = suite_version(graal)
    if not ee_release.get("GRAALVM_VERSION", "").startswith(ours):
        fail(f"{tag} is GraalVM {ee_release.get('GRAALVM_VERSION')}, the fork is {ours}")
    if jvmci_tag(ee_release) != jvmci_tag(ce_release):
        fail(f"{tag} is built on {jvmci_tag(ee_release)}, the fork on {jvmci_tag(ce_release)}")
    ee_commit = re.search(r"\bcompiler:([0-9a-f]{40})", ee_release.get("SOURCE", ""))
    if not ee_commit:
        fail(f"{tag} names no compiler source revision")
    print(f"base: Oracle GraalVM {ee_release['GRAALVM_VERSION']} ({tag}), open source {ee_commit.group(1)}")
    install_blocked_certs(graal, ee_home)

    oracle_driver_flags = read_driver_flags(ee_home)
    replaced, enterprise_jars = overlay_jars(ce_home, ee_home)
    add_fork_files(ce_home, ee_home)
    if platform == "macos-aarch64":
        install_macos_build_tools(ce_home, ee_home)
    merge_driver_flags(ee_home, oracle_driver_flags)
    with tempfile.TemporaryDirectory(prefix="ee-modules-") as staging:
        upgraded = write_upgrade_jars(ce_home, staging, changed_linked_modules(graal, ee_commit.group(1), ce_home, ee_home))
        link_check(graal, ee_home, replaced + upgraded, enterprise_jars)
        relink_modules(ee_home, upgraded, staging)
    rebuild_launcher(ee_home)

    revision = run("git", "rev-parse", "HEAD", cwd=graal).strip()
    release = os.path.join(ee_home, "release")
    with open(release, "rb") as f:
        newline = f.read().endswith(b"\n")
    with open(release, "a", encoding="utf-8") as f:
        # Oracle's release file does not end with a newline.
        f.write(("" if newline else "\n") + f'ELIDE_GRAALVM="{version} graal:{revision} base:{tag}"\n')

    if producer := os.environ.get("ROTE_RELEASE_PRODUCER"):
        methods = os.path.join(out_dir, "..", "rote", f"graalvm-ee-{version}-{platform}.zip")
        subprocess.run([sys.executable, Path(__file__).with_name("platform-facts.py"), ee_home, producer,
                        "--declarations-only", "--release-methods", methods], check=True)
    elif producer := os.environ.get("ROTE_PLATFORM_PRODUCER"):
        subprocess.run([sys.executable, Path(__file__).with_name("platform-facts.py"), ee_home, producer], check=True)

    home_in_root = os.path.relpath(ee_home, root)
    root, archive = package(root, f"graalvm-ee-{version}-{platform}", platform, out_dir)
    print(f"home={os.path.normpath(os.path.join(root, home_in_root))}")
    print(f"archive={archive}")


if __name__ == "__main__":
    main()
