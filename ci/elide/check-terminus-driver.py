"""Build the CE driver as application code in Espresso and verify its launch arguments."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile


def check(home, work):
    # The embedded driver is on the application class path. Only its SDK and compiler APIs
    # are exported to the unnamed module. The hosted implementation stays in the builder.
    packages = {
        "org.graalvm.nativeimage.shared": ("com.oracle.svm.shared.option", "com.oracle.svm.shared.util", "com.oracle.svm.shared.c.libc"),
        "org.graalvm.nativeimage.builder": ("com.oracle.svm.core", "com.oracle.svm.core.container", "com.oracle.svm.core.option", "com.oracle.svm.core.util"),
        "org.graalvm.nativeimage.base": ("com.oracle.svm.util",),
        "jdk.graal.compiler": ("jdk.graal.compiler.options", "jdk.graal.compiler.util.json"),
        "java.base": ("jdk.internal.jimage",),
        "jdk.jfr": ("jdk.jfr.internal",),
    }
    exports = [f"--add-exports={module}/{package}=ALL-UNNAMED" for module, names in packages.items() for package in names]
    driver = work / "bin/native-image"
    driver.parent.mkdir()
    (work / "lib").symlink_to(home / "lib", target_is_directory=True)
    (work / "bin/java").symlink_to(home / "bin/java")
    subprocess.run([
        home / "bin/native-image", "-Dorg.graalvm.nativeimage.vmaccess.name=espresso",
        "-J-Dtruffle.UseFallbackRuntime=true", "-Ob", *exports,
        "-H:+UnlockExperimentalVMOptions", "-H:-RuntimeClassLoading", "-H:-GraalJITCompileAtRuntime",
        "-H:-UnlockExperimentalVMOptions", "--link-at-build-time=com.oracle.svm.driver",
        "--initialize-at-build-time=com.oracle.svm.driver", "--features=com.oracle.svm.driver.APIOptionFeature",
        "-cp", home / "lib/graalvm/svm-driver.jar", "-o", driver, "com.oracle.svm.driver.NativeImage",
    ], cwd=work, check=True)
    # A dry run reads the SDK's native-image.properties but does not start a second builder.
    env = {**os.environ, "JAVA_HOME": str(home)}
    env.pop("NATIVE_IMAGE_OPTIONS", None)
    result = subprocess.run([
        driver, f"-Djava.home={home}", "--verbose", "--dry-run", "-Ob", "--features=example.MyFeature",
        "--initialize-at-build-time=example", "-cp", ".", "Hello",
    ], cwd=work, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=True)
    for expected in ("org.graalvm.nativeimage.builder/com.oracle.svm.hosted.NativeImageGeneratorRunner",
                     "-H:Optimize@user+api=b", "-H:Features@user+api=example.MyFeature",
                     "-H:ClassInitialization@user+api=example:build_time", "-H:DriverWarningsCount=0"):
        if expected not in result.stdout:
            raise RuntimeError(f"Missing driver argument {expected!r} in {result.stdout}")
    print("Embedded driver options passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-driver-") as tmp:
        check(args.home.resolve(), Path(tmp))
