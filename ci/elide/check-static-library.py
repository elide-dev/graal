#!/usr/bin/env python3
"""Link the same C client against standalone and combined Native Image libraries."""
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile


WINDOWS = sys.platform == "win32"
DARWIN = sys.platform == "darwin"


def check_artifacts(output, name, archive, shared, import_lib):
    artifacts = json.loads((output / "build-artifacts.json").read_text())
    expected = {
        "executables": [],
        "static_libraries": [archive] if archive else [],
        "shared_libraries": [shared] if shared else [],
        "import_libraries": [import_lib] if import_lib else [],
        "c_headers": [f"{base}{suffix}" for base in (name, "graal_isolate") for suffix in (".h", "_dynamic.h")],
    }
    for kind, files in expected.items():
        if sorted(artifacts.get(kind, [])) != sorted(files):
            raise AssertionError(f"Expected {kind}={files} in {artifacts}")
        for file in files:
            if not (output / file).is_file():
                raise AssertionError(f"Missing {kind} artifact {file}")
    if "add_numbers_fn_t" not in (output / f"{name}_dynamic.h").read_text():
        raise AssertionError("Missing entry point in dynamic header")


def check_archive(output, archive):
    if WINDOWS:
        command = ["dumpbin", "/nologo", "/linkermember:1", archive]
    elif DARWIN:
        command = ["nm", "-gU", archive]
    else:
        command = ["nm", "-g", "--defined-only", archive]
    symbols = subprocess.check_output(command, cwd=output, text=True, errors="replace")
    if not re.search(r"\s_?add_numbers\s*$", symbols, re.M) or re.search(r"\s_?main\s*$", symbols, re.M):
        raise AssertionError(f"{archive} must define add_numbers and omit executable main")


def check_client(output, name, archive, shared, import_lib):
    (output / "main.c").write_text("""
#include <stddef.h>
#include "%s.h"

int main(void) {
    graal_isolatethread_t *thread = NULL;
    if (graal_create_isolate(NULL, NULL, &thread) != 0) return 1;
    if (add_numbers(thread, 20, 22) != 42) return 2;
    return graal_tear_down_isolate(thread);
}
""" % name)
    # Compile once per image, then link the very same object against each output.
    compiler = ["cl", "/nologo", "/MD", "/I.", "/c"] if WINDOWS else ["cc", "-I.", "-c"]
    subprocess.run([*compiler, "main.c"], cwd=output, check=True)

    def link_and_run(mode, libraries):
        binary = f"probe-{mode}" + (".exe" if WINDOWS else "")
        linker = ["cl", "/nologo", "/MD", "main.obj", f"/Fe:{binary}"] if WINDOWS else ["cc", "main.o", "-o", binary]
        subprocess.run([*linker, *libraries], cwd=output, check=True)
        subprocess.run([output / binary], cwd=output, check=True, timeout=30)

    if shared:
        if WINDOWS:
            link_and_run("shared", [import_lib])
            (output / import_lib).unlink()
        else:
            rpath = "@loader_path" if DARWIN else "$ORIGIN"
            link_and_run("shared", [f"./{shared}", f"-Wl,-rpath,{rpath}"])
        # A static client must still link and run with the shared outputs gone.
        (output / shared).unlink()
    if archive:
        check_archive(output, archive)
        if WINDOWS:
            libs = [archive, "/link", "/FILEALIGN:4096", "/NODEFAULTLIB:LIBCMT", "advapi32.lib", "ws2_32.lib",
                    "secur32.lib", "iphlpapi.lib", "userenv.lib", "mswsock.lib", "shell32.lib", "ole32.lib", "version.lib"]
        else:
            libs = [archive, "-lz", "-lm", "-pthread", "-ldl"]
            libs += ["-framework", "CoreFoundation", "-framework", "Foundation"] if DARWIN else ["-lrt"]
        link_and_run("static", libs)


def check(tools, work):
    native_image = tools / ("native-image.cmd" if WINDOWS else "native-image")
    javac = tools / ("javac.exe" if WINDOWS else "javac")
    (work / "Api.java").write_text("""
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.function.CEntryPoint;

public class Api {
    @CEntryPoint(name = "add_numbers")
    public static int add(IsolateThread thread, int a, int b) {
        return a + b;
    }
}
""")
    subprocess.run([javac, "--add-modules", "org.graalvm.nativeimage", "-d", "classes", "Api.java"],
                   cwd=work, check=True)
    build = [native_image, "-Ob", "-cp", "classes"]
    if sys.platform == "linux":
        for flags in (["--static-lib"], ["--shared", "--static-lib"]):
            for option in ("--static", "--static-nolibc"):
                result = subprocess.run([*build, *flags, option, "-o", "engine"], cwd=work, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, text=True)
                if result.returncode == 0 or "Cannot pass both options" not in result.stdout or not re.search(re.escape(option) + r"(?![\w-])", result.stdout):
                    raise AssertionError(result.stdout)

    archive = "libengine.lib" if WINDOWS else "libengine.a"
    suffix = ".dll" if WINDOWS else ".dylib" if DARWIN else ".so"
    for mode, name, flags, inputs in (
        ("static", "engine", ["--static-lib"], []),
        ("shared", "engine", ["--shared"], []),
        ("both", "engine", ["--shared", "--static-lib"], ["Api"]),
        ("reverse", "libengine", ["--static-lib", "--shared"], []),
    ):
        output = work / f"out {mode}"
        output.mkdir()
        command = [*build, *flags, "-o", f"{output.name}/{name}", "-H:+UnlockExperimentalVMOptions",
                   "-H:+GenerateBuildArtifactsFile", *inputs]
        if (tools.parent / "lib/svm/rote/code-Ob.bin").is_file():
            # Check the shared configuration against fresh compilation, then reuse with the
            # opposite flag order. Entry points are always compiled for this image.
            verify = mode == "both"
            if verify:
                command.append("-J-Dsvm.roteCode.verify=true")
            result = subprocess.run([*command, "-J-Dsvm.graphCache=true", "-J-Dsvm.graphCache.trace=true"], cwd=work, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, errors="replace")
            print(result.stdout, flush=True)
            result.check_returncode()
            if not re.search(r"^Platform graph cache .* skipped=[1-9]\d* ", result.stdout, re.M):
                raise AssertionError(f"Expected SDK graph reuse in {mode}")
            metric = "verified" if verify else "reused"
            if not re.search(rf"^Rote machine code .* {metric}=[1-9]\d* .*changed=0$", result.stdout, re.M):
                raise AssertionError(f"Expected {metric} SDK methods and no mismatches in {mode}")
        else:
            subprocess.run(command, cwd=work, check=True)
        static = archive if "--static-lib" in flags else None
        shared = name + suffix if "--shared" in flags else None
        import_lib = None
        if WINDOWS and shared:
            # Using -o libengine would otherwise make both libraries libengine.lib.
            import_lib = "libengine.dll.lib" if name == "libengine" else "engine.lib"
        check_artifacts(output, name, static, shared, import_lib)
        check_client(output, name, static, shared, import_lib)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        check(Path(sys.argv[1]).resolve() / "bin", Path(tmp))
