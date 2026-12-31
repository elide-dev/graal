"""Check the Terminus C header and isolate fixture against Linux AMD64 library outputs."""

import json
from pathlib import Path
import subprocess


HEADERS = Path(__file__).resolve().parents[2] / "substratevm/src/native-image-tests/terminus/headers"


def check_artifacts(output, flags):
    artifacts = json.loads((output / "build-artifacts.json").read_text())
    headers = ("libguest", "guest_types", "guest_api", "graal_isolate")
    expected = {
        "executables": [],
        "static_libraries": ["libguest.a"] if "--static-lib" in flags else [],
        "shared_libraries": ["libguest.so"] if "--shared" in flags else [],
        "c_headers": [name + suffix for name in headers for suffix in (".h", "_dynamic.h")],
    }
    for kind, paths in expected.items():
        if sorted(artifacts.get(kind, [])) != sorted(paths):
            raise AssertionError(f"Expected {kind}={paths} in {artifacts}")
        for path in paths:
            if not (output / path).is_file():
                raise FileNotFoundError(output / path)


def check_client(output, flags):
    def run(*command):
        subprocess.run(command, cwd=output, check=True, timeout=60)

    # Compile the declarations and the dynamic typedefs separately. They share include guards.
    compiler = ["cc", "-std=c11", "-Wall", "-Werror", "-I."]
    run(*compiler, "-x", "c", "-fsyntax-only", "guest_api_dynamic.h")
    run(*compiler, "-c", HEADERS / "guest.c", "-o", "guest.o")
    if "--shared" in flags:
        run("cc", "guest.o", "-L.", "-l:libguest.so", "-Wl,-rpath,$ORIGIN", "-o", "check-shared")
        run("./check-shared")
        # The combined build's static client must work with the shared object removed.
        (output / "libguest.so").unlink()
    if "--static-lib" in flags:
        run("cc", "guest.o", "libguest.a", "-lz", "-lm", "-pthread", "-ldl", "-lrt", "-o", "check-static")
        run("./check-static")


def check_libraries(home, work, generate):
    """Use one guest-only Java API and the same C consumer for all output combinations."""
    subprocess.run([home / "bin/javac", "-g:none", "-parameters", "--add-modules", "org.graalvm.nativeimage",
                    "-d", "header-classes", HEADERS / "GuestExports.java"], cwd=work, check=True)
    for mode, flags, inputs in (
        ("static", ["--static-lib"], []),
        ("shared", ["--shared"], []),
        ("both", ["--shared", "--static-lib"], ["headers.GuestExports"]),
    ):
        output = work / f"out-{mode}"
        output.mkdir()
        generate(["-Ob", "-cp", "header-classes", *flags, "-o", f"{output.name}/libguest",
                  "-H:+UnlockExperimentalVMOptions", "-H:CStandard=C11", "-H:+GenerateBuildArtifactsFile",
                  "-H:-UnlockExperimentalVMOptions", *inputs])
        check_artifacts(output, flags)
        check_client(output, flags)
