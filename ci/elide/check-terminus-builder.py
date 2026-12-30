#!/usr/bin/env python3
"""Build the experimental CE runner, use it to compile Hello, then run Hello (Linux AMD64)."""

import argparse
import json
from pathlib import Path
import re
import shlex
import subprocess
import tempfile


def espresso_exports():
    # Use the same qualified exports as the provider. Its runtime initializer runs too
    # late to link these classes during analysis of the builder executable.
    root = Path(__file__).resolve().parents[2] / "espresso-compiler-stub/src"
    source = next(root.rglob("EspressoExternalVMAccessBuilder.java")).read_text()
    calls = re.findall(r"ModuleSupport.addExports\((.*?)\);", source, re.S)
    if not calls:
        raise RuntimeError("Cannot locate Espresso VMAccess module exports")
    for call in calls:
        target, module, *packages = re.findall(r'"([^"]+)"', call)
        for package in packages:
            yield f"--add-exports={module}/{package}={target}"


def check(home, work):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    (work / "Hello.java").write_text("""
public class Hello {
    static final String VM = System.getProperty("java.vm.name");

    public static void main(String[] args) {
        if (!VM.contains("Espresso")) {
            throw new AssertionError(VM);
        }
        System.out.println("Built by " + VM);
    }
}
""")
    run(home / "bin/javac", "-d", "app", "Hello.java")
    driver = home / "bin/native-image"
    # Ask the distribution's driver for the exact application and builder paths.
    dry = run(driver, "--verbose", "--dry-run", "-Dorg.graalvm.nativeimage.vmaccess.name=espresso",
              "-H:+UnlockExperimentalVMOptions", "-H:-RelativeCodePointers", "-H:-ForeignAPISupport",
              "-H:-SharedArenaSupport", "-H:-UnlockExperimentalVMOptions",
              "--initialize-at-build-time=Hello", "-cp", "app", "-o", "hello", "Hello",
              stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    lines = dry.stdout.splitlines()
    start = lines.index("Executing [") + 1
    end = lines.index("]", start)
    args = [shlex.split(line.removesuffix("\\").strip())[0] for line in lines[start:end] if line.strip()]
    module_path = args[args.index("--module-path") + 1]
    properties = [arg for arg in args if arg.startswith((
        "-Djava.system.class.loader=", "-Djava.util.concurrent.ForkJoinPool.common.",
        "-Dorg.graalvm.nativeimage.vmaccess.", "-Dcom.oracle.svm.provided=",
        "-Dorg.graalvm.language.java.home=", "-Dorg.graalvm.version=", "-Dsubstratevm.HostLibC="))]
    loader = "com.oracle.svm.hosted.NativeImageSystemClassLoader"
    constructors = [loader, "com.oracle.truffle.espresso.vmaccess.EspressoExternalVMAccessBuilder",
                    "org.graalvm.nativeimage.Platform$LINUX_AMD64",
                    loader + "$NativeImageForkJoinWorkerThreadFactory",
                    "com.oracle.svm.hosted.CommonPoolUncaughtExceptionHandler"]
    reflection = [{"name": name, "allDeclaredConstructors": True} for name in constructors]
    # NativeImageClassLoaderSupport resolves these three no-argument methods at startup.
    module_methods = ("implAddReadsAllUnnamed", "implAddEnableNativeAccess", "implAddEnableNativeAccessToAllUnnamed")
    reflection.append({"name": "java.lang.Module", "methods": [
        {"name": name, "parameterTypes": []} for name in module_methods]})
    # Espresso matches the guest singleton interfaces to these public host methods.
    proxy_targets = (
        "com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport",
        "com.oracle.svm.core.BuildPhaseProviderImpl",
        "com.oracle.svm.core.util.UserErrorSupportImpl",
        "com.oracle.svm.core.FutureDefaultsOptions$FutureDefaultsOptionsSupportImpl",
        "com.oracle.svm.hosted.AnnotationExtractorProxyTarget",
        "com.oracle.svm.hosted.classinitialization.ClassInitializationSupport",
        "com.oracle.svm.core.c.ProjectHeaderFile$HeaderResolversRegistry",
        "com.oracle.svm.hosted.c.SizeOfSupportImpl",
        "com.oracle.svm.core.genscavenge.GenScavengeGCFeature$HeapConfiguration",
        "com.oracle.svm.core.jdk.ServiceCatalogSupport",
        "com.oracle.svm.util.GuestCollectionHelper$ElementConsumer",
        "com.oracle.svm.util.GuestCollectionHelper$EntryConsumer",
        "com.oracle.svm.hosted.GuestResourceAccess",
        "com.oracle.svm.hosted.ResourceAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.GuestRuntimeRegistrations$Reflection",
        "com.oracle.svm.hosted.dynamicaccess.GuestRuntimeRegistrations$JNI",
        "com.oracle.svm.hosted.dynamicaccess.GuestRuntimeRegistrations$Proxies",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIForeignAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIReflectiveAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIJNIAccessImpl",
        "com.oracle.svm.hosted.FeatureImpl$DuringSetupAccessImpl",
        "com.oracle.svm.hosted.FeatureImpl$BeforeAnalysisAccessImpl",
        "com.oracle.svm.hosted.FeatureImpl$DuringAnalysisAccessImpl",
        "com.oracle.svm.hosted.FeatureImpl$BeforeCompilationAccessImpl",
        "com.oracle.svm.hosted.FeatureImpl$AfterCompilationAccessImpl",
    )
    reflection.extend({"name": name, "allPublicMethods": True} for name in proxy_targets)
    (work / "reflect.json").write_text(json.dumps(reflection))
    print("Building the CE runner with JIT disabled", flush=True)
    run(driver, "-Ob", "-J-Dtruffle.UseFallbackRuntime=true",
        "-H:+UnlockExperimentalVMOptions", "-H:-GraalJITCompileAtRuntime",
        "-H:-RelativeCodePointers", "-H:+SharedArenaSupport", "-H:-RuntimeClassLoading",
        "-H:+StrictRuntimeJavaOptions", "-H:+AllowFoldMethods", "-H:+AllowJRTFileSystem",
        "-H:ReflectionConfigurationFiles=reflect.json",
        "-H:ServiceLoaderFeatureExcludeServiceProviders=jdk.graal.compiler.hostvmaccess.HostVMAccessBuilder",
        "-H:ServiceLoaderFeatureExcludeServices=jdk.graal.compiler.nodes.graphbuilderconf.GeneratedPluginFactory",
        "-H:-UnlockExperimentalVMOptions", "--features=com.oracle.svm.hosted.NativeImageGenerator$BuilderFeature",
        "--initialize-at-run-time=" + loader + "$NativeImageForkJoinWorkerThread",
        "--initialize-at-run-time=com.oracle.truffle.espresso.vmaccess.EspressoExternalVMAccessBuilder$ModuleAccess",
        "--module-path", module_path, "--add-modules=jdk.internal.vm.ci.espresso,jdk.graal.compiler.espresso,jdk.graal.compiler.espresso.vmaccess",
        "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=org.graalvm.truffle.runtime.svm",
        *espresso_exports(), "-o", "builder",
        "-m", "org.graalvm.nativeimage.builder/com.oracle.svm.hosted.NativeImageGeneratorRunner")
    # Skip the bootstrap process's keepalive argument. Its PID is already gone.
    print("Compiling Hello with the native runner", flush=True)
    # Keep guest libjvm symbols separate from the native runner's own JVM entry points.
    run("./builder", f"-Djava.home={home}", "-Dpolyglot.java.NativeBackend=nfi-dlmopen",
        "-Dsvm.platform=org.graalvm.nativeimage.Platform$LINUX_AMD64", *properties, *args[args.index("-imagecp"):])
    run("./hello")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path, help="Elide 25.7 CE JDK with the Terminus builder")
    with tempfile.TemporaryDirectory(prefix="terminus-builder-") as tmp:
        try:
            check(parser.parse_args().home.resolve(), Path(tmp))
        except subprocess.CalledProcessError as error:
            if error.stdout:
                print(error.stdout)
            raise SystemExit(error.returncode) from None
