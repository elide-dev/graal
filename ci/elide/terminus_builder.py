"""Bootstrap and invoke the Linux AMD64 CE generator with an isolated Espresso guest."""

import json
import os
from pathlib import Path
import re
import shlex
import subprocess


def espresso_exports(provider=None):
    # Use the same qualified exports as the provider. Its runtime initializer runs too
    # late to link these classes during analysis of the builder executable.
    root = Path(__file__).resolve().parents[2] / "espresso-compiler-stub/src"
    source = (provider or next(root.rglob("EspressoExternalVMAccessBuilder.java"))).read_text()
    calls = re.findall(r"ModuleSupport.addExports\((.*?)\);", source, re.S)
    if not calls:
        raise RuntimeError("Cannot locate Espresso VMAccess module exports")
    for call in calls:
        target, module, *packages = re.findall(r'"([^"]+)"', call)
        for package in packages:
            yield f"--add-exports={module}/{package}={target}"


def generator_args(run, driver, options):
    # Ask the distribution's driver for the exact application and builder paths.
    try:
        dry = run(driver, "--verbose", "--dry-run", *options, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    except subprocess.CalledProcessError as error:
        if error.stdout:
            print(error.stdout, flush=True)
        raise
    lines = dry.stdout.splitlines()
    if "Executing [" not in lines:
        raise RuntimeError(f"Native Image did not emit a builder command\n{dry.stdout}")
    start = lines.index("Executing [") + 1
    end = lines.index("]", start)
    return [shlex.split(line.removesuffix("\\").strip())[0] for line in lines[start:end] if line.strip()]


def zstd_metadata():
    # The builder's zstd-jni 1.5.7-23 JAR uses its Java 22 FFM binding on JDK 25.
    # ZstdBinding initializes all handles eagerly, including dictionary and streaming APIs.
    # These are the distinct Linux AMD64 descriptors passed to downcall and downcallCritical.
    pointer, size, integer = "void*", "size_t", "int"
    progression = "struct(jlong,jlong,jlong,jlong,jint,jint)"
    dictionary = "struct(jint,struct(jint,jint,jint))"

    def call(result, *parameters, critical=False):
        entry = {"returnType": result, "parameterTypes": parameters}
        if critical:
            entry["options"] = {"critical": {"allowHeapAccess": True}}
        return entry

    calls = [
        call(pointer), call(size), call(integer),
        call(progression, pointer), call(size, pointer),
        call(size, pointer, pointer), call("void", pointer, pointer, pointer),
        call(size, pointer, integer), call(size, pointer, integer, integer),
        call(size, pointer, size, pointer, pointer, integer, dictionary),
        call(size, pointer, size, pointer, pointer, integer, integer),
        call(size, pointer, size, pointer, size),
        call(pointer, size), call(integer, size), call(size, size),
        call(size, pointer, pointer, size, critical=True),
        call(size, pointer, pointer, size, pointer, pointer, size, pointer, critical=True),
        call(size, pointer, pointer, size, pointer, pointer, size, pointer, integer, critical=True),
    ]
    for critical in (False, True):
        calls.extend([
            call(size, pointer, pointer, size, pointer, size, critical=critical),
            call(pointer, pointer, size, critical=critical),
            call(integer, pointer, size, critical=critical),
            call(size, pointer, size, critical=critical),
            call(pointer, pointer, size, integer, critical=critical),
            call(size, pointer, size, integer, critical=critical),
        ])
    return {"resources": [{"glob": "linux/amd64/libzstd-jni-*.so"}], "foreign": {"downcalls": calls}}


OPEN_WORLD_OPTIONS = ("-H:-ClosedTypeWorld", "-H:+ClassForNameRespectsClassLoader")


def build_runner(run, driver, args, work, open_world=False, *, runtime_class_loading=False, truffle_jit=False, ristretto=False,
                 provider=None, optimization="-Ob", builder_options=()):
    module_path = args[args.index("--module-path") + 1]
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
    # The builder registers @GuestInvoked methods. These adapters also expose unannotated
    # methods to Espresso, including methods inherited from the public feature APIs.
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
        "com.oracle.svm.hosted.ResourceAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIForeignAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIReflectiveAccessImpl",
        "com.oracle.svm.hosted.dynamicaccess.JVMCIJNIAccessImpl",
    )
    reflection.extend({"name": name, "allPublicMethods": True} for name in proxy_targets)
    (work / "reflect.json").write_text(json.dumps(reflection))
    zstd = driver.parents[1] / "lib/svm/builder/lib/zstd-jni.jar"
    if not zstd.is_file():
        # Bazel preserves the Maven version in the distribution.
        [zstd] = zstd.parent.glob("zstd-jni-*.jar")
    (work / "reachability-metadata.json").write_text(json.dumps(zstd_metadata()))
    # An open runner keeps the FFM isolate teardown listener reachable. Link its upcall
    # records into the runner only. The application chooses its own trampoline policy.
    if runtime_class_loading:
        runner_options = ("-H:+RuntimeClassLoading", "-H:-PreserveIncludesJNI", "-H:ForeignUpcallSlots=128")
    elif open_world:
        runner_options = ("-H:-RuntimeClassLoading", *OPEN_WORLD_OPTIONS, "-H:ForeignUpcallSlots=128")
    else:
        runner_options = ("-H:-RuntimeClassLoading",)
    modules = ["jdk.internal.vm.ci.espresso", "jdk.graal.compiler.espresso", "jdk.graal.compiler.espresso.vmaccess"]
    engine_options = ()
    if truffle_jit or ristretto:
        # The native compiler must not look up a HotSpot host environment. Use regular
        # downcall stubs and enable continuations for the generator's own virtual threads.
        engine_options = (
            "-H:ServiceLoaderFeatureExcludeServiceProviders=jdk.graal.compiler.truffle.hotspot.HotSpotTruffleHostEnvironmentLookup",
            "-H:-SupportCompileInIsolates", "-H:-BytecodeInterpreterTailCallThreading", "-H:-SpecializeForeignDowncalls",
            "-H:+VMContinuationsWithRuntimeCompilation", "-H:+LazyDeoptimization",
        )
    if truffle_jit:
        modules.append("org.graalvm.truffle.runtime")
    else:
        engine_options += ("-J-Dtruffle.UseFallbackRuntime=true",)
    if ristretto and not runtime_class_loading:
        raise ValueError("Ristretto requires runtime class loading")
    print("Building the CE runner with " + ("Truffle JIT" if truffle_jit else "interpreted Espresso") +
          (" and Ristretto" if ristretto else ""), flush=True)
    # GraalJITCompileAtRuntime controls Ristretto independently of Truffle compilation.
    run(driver, optimization, "-H:+UnlockExperimentalVMOptions", *builder_options, *engine_options,
        "-H:+GraalJITCompileAtRuntime" if ristretto else "-H:-GraalJITCompileAtRuntime",
        "-H:+RelativeCodePointers", "-H:+SharedArenaSupport",
        *runner_options,
        "--enable-url-protocols=jar", "-H:+StrictRuntimeJavaOptions", "-H:+AllowFoldMethods", "-H:+AllowJRTFileSystem",
        "-H:ReflectionConfigurationFiles=reflect.json", "-H:ConfigurationFileDirectories=.",
        "-cp", zstd, "--enable-native-access=ALL-UNNAMED",
        "-H:ServiceLoaderFeatureExcludeServiceProviders=jdk.graal.compiler.hostvmaccess.HostVMAccessBuilder",
        "-H:ServiceLoaderFeatureExcludeServices=jdk.graal.compiler.nodes.graphbuilderconf.GeneratedPluginFactory",
        "-H:-UnlockExperimentalVMOptions", "--features=com.oracle.svm.hosted.NativeImageGenerator$BuilderFeature",
        "--initialize-at-run-time=" + loader + "$NativeImageForkJoinWorkerThread",
        "--initialize-at-run-time=com.oracle.truffle.espresso.vmaccess.EspressoExternalVMAccessBuilder$ModuleAccess",
        "--module-path", module_path, "--add-modules=" + ",".join(modules),
        "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=org.graalvm.truffle.runtime.svm",
        *espresso_exports(provider), "-o", "builder",
        "-m", "org.graalvm.nativeimage.builder/com.oracle.svm.hosted.NativeImageGeneratorRunner")


NATIVE_BACKENDS = ("nfi-dlmopen", "nfi-native")


def run_generator(run, home, target_home, args, *, engine_options=(), native_backend=NATIVE_BACKENDS[0]):
    if native_backend not in NATIVE_BACKENDS or any(arg.startswith("-Dpolyglot.java.NativeBackend=") for arg in engine_options):
        raise ValueError("Select one Espresso NFI backend via native_backend")
    # The driver expands absolute JDK paths for both the guest and the image class path.
    if home != target_home:
        args = [arg.replace(str(home), str(target_home)) for arg in args]
    properties = [arg for arg in args if arg.startswith((
        "-Djava.system.class.loader=", "-Djava.util.concurrent.ForkJoinPool.common.", "-Dsvm.modulesupport.",
        "-Dorg.graalvm.nativeimage.vmaccess.", "-Dcom.oracle.svm.provided=",
        "-Dorg.graalvm.language.java.home=", "-Dorg.graalvm.version=", "-Dsubstratevm.HostLibC="))]
    start = next(i for i, arg in enumerate(args) if arg in ("-imagecp", "-imagemp"))
    launcher = args[:start]
    # Honor the driver's builder heap settings, including -J options from NATIVE_IMAGE_OPTIONS.
    # Keep HotSpot-specific GC flags out of the native runtime. Explicit runner options win.
    heap = []
    for flag in ("-Xms", "-Xmx", "-Xmn"):
        if not any(arg.startswith(flag) for arg in engine_options):
            values = [arg for arg in launcher if arg.startswith(flag)]
            if values:
                heap.append(values[-1])
    # Recreate the launcher's saved exports for guest initialization. The runner filters the
    # source modules, and keeps these JavaArgs grants separate from the application's exports.
    exports = [arg.removeprefix("--add-exports=") for arg in launcher
               if arg.startswith("--add-exports=") and "ALL-UNNAMED" in arg.rsplit("=", 1)[-1].split(",")]
    properties.extend(f"-Dsvm.modulesupport.builderExports.{index}={value}" for index, value in enumerate(exports))
    # Start with the image paths, skipping the bootstrap process's obsolete keepalive argument.
    # Default to a separate ELF namespace. Some JNI libraries require the process libc
    # and its thread-local state. Each invocation has its own process and Espresso VM.
    run("./builder", f"-Djava.home={target_home}", *heap, *engine_options, f"-Dpolyglot.java.NativeBackend={native_backend}",
        "-Dsvm.platform=org.graalvm.nativeimage.Platform$LINUX_AMD64", *properties, *args[start:],
        env={**os.environ, "JAVA_HOME": str(target_home), "GRAALVM_HOME": str(target_home)})
