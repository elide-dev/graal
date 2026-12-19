#!/usr/bin/env python3
"""Link and run a C caller against a Native Image archive using a built GraalVM home."""
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def check(tools, work):
    windows = sys.platform == "win32"
    native_image = tools / ("native-image.cmd" if windows else "native-image")
    javac = tools / ("javac.exe" if windows else "javac")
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
    build = [native_image, "-Ob", "--static-lib", "-cp", "classes", "-o", "out dir/calc"]
    output = work / "out dir"
    output.mkdir()
    for option in (("--shared", "--static", "--static-nolibc") if sys.platform == "linux" else ("--shared",)):
        result = subprocess.run([*build, option], cwd=work, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if result.returncode == 0 or "Cannot pass both options" not in result.stdout or option not in result.stdout:
            raise AssertionError(result.stdout)

    archive = "libcalc.lib" if windows else "libcalc.a"
    command = [*build, "-H:+UnlockExperimentalVMOptions", "-H:+GenerateBuildArtifactsFile"]
    if (tools.parent / "lib/svm/rote/code-Ob.bin").is_file():
        # A packaged SDK can reuse ordinary methods while still compiling fresh entry points.
        result = subprocess.run([*command, "-J-Dsvm.graphCache.trace=true"], cwd=work, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, errors="replace")
        print(result.stdout, flush=True)
        result.check_returncode()
        if not re.search(r"^Platform graph cache .* skipped=[1-9]\d* ", result.stdout, re.M):
            raise AssertionError("Expected automatic SDK graph reuse in the static library")
        if not re.search(r"^Rote machine code .* reused=[1-9]\d* ", result.stdout, re.M):
            raise AssertionError("Expected automatic SDK method reuse in the static library")
    else:
        subprocess.run(command, cwd=work, check=True)
    artifacts = json.loads((output / "build-artifacts.json").read_text())
    if artifacts.get("static_libraries") != [archive] or artifacts.get("executables") or artifacts.get("shared_libraries"):
        raise AssertionError(artifacts)
    (output / "main.c").write_text("""
#include <stddef.h>
#include "calc.h"

int main(void) {
    graal_isolatethread_t *thread = NULL;
    if (graal_create_isolate(NULL, NULL, &thread) != 0) return 1;
    if (add_numbers(thread, 20, 22) != 42) return 2;
    return graal_tear_down_isolate(thread);
}
""")
    if windows:
        command = ["cl", "/nologo", "/MD", "/I.", "main.c", archive, "/Fe:probe.exe", "/link",
                   "/FILEALIGN:4096", "/NODEFAULTLIB:LIBCMT", "advapi32.lib", "ws2_32.lib", "secur32.lib",
                   "iphlpapi.lib", "userenv.lib", "mswsock.lib", "shell32.lib", "ole32.lib", "version.lib"]
    else:
        command = ["cc", "-I.", "main.c", archive, "-o", "probe", "-lz", "-lm", "-pthread", "-ldl"]
        if sys.platform == "darwin":
            command += ["-framework", "CoreFoundation", "-framework", "Foundation"]
        else:
            command += ["-lrt"]
    subprocess.run(command, cwd=output, check=True)
    subprocess.run([output / ("probe.exe" if windows else "probe")], cwd=output, check=True, timeout=30)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        check(Path(sys.argv[1]).resolve() / "bin", Path(tmp))
