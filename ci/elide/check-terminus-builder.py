#!/usr/bin/env python3
"""Exercise application and library generation with the CE builder (Linux AMD64)."""

import argparse
from contextlib import chdir
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import subprocess
import tempfile

from terminus_jdk import copy_without_hotspot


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


def trust_options(store):
    return [f"-Djavax.net.ssl.trustStore={store}", "-Djavax.net.ssl.trustStoreType=JKS"]


def add_trust_probe(inputs):
    # TrustStores runs on the plain JDK. It copies public certificates into two temporary
    # stores, leaving the JDK's own trust store untouched. Only TrustCheck runs in the image.
    (inputs / "TrustCheck.java").write_text("""
package probe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.Security;
import javax.crypto.Cipher;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.DOMException;

class TrustStores {
    public static void main(String[] paths) throws Exception {
        KeyStore defaults = KeyStore.getInstance("JKS");
        try (var in = Files.newInputStream(Path.of(System.getProperty("java.home"), "lib/security/cacerts"))) {
            defaults.load(in, null);
        }
        KeyStore subset = KeyStore.getInstance("JKS");
        subset.load(null, null);
        var aliases = defaults.aliases();
        for (String path : paths) {
            var alias = aliases.nextElement();
            subset.setCertificateEntry(alias, defaults.getCertificate(alias));
            try (var out = Files.newOutputStream(Path.of(path))) {
                subset.store(out, new char[0]);
            }
        }
    }
}

public class TrustCheck {
    public static void main(String[] args) throws Exception {
        if (!"guest".equals(Security.getProperty("terminus.probe.origin"))) {
            throw new AssertionError("Missing application security properties");
        }
        // Exercise a platform message bundle discovered through reachability in java.xml.
        var document = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().newDocument();
        try {
            document.createElement("1");
            throw new AssertionError("Expected an invalid XML element name");
        } catch (DOMException ex) {
            if (ex.code != DOMException.INVALID_CHARACTER_ERR || ex.getMessage() == null || ex.getMessage().isBlank()) {
                throw ex;
            }
        }
        // Resolve an actual JCE implementation in the executable, after removing the input JARs.
        var provider = Cipher.getInstance("AES/GCM/NoPadding", "SunJCE").getProvider();
        if (!provider.getName().equals("SunJCE")) {
            throw new AssertionError("Unexpected JCE provider " + provider);
        }
        System.out.println("JCE provider " + provider.getName());
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (var manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                int count = x509.getAcceptedIssuers().length;
                if (count != Integer.parseInt(args[1])) {
                    throw new AssertionError("Expected " + args[1] + " trusted issuers, got " + count);
                }
                System.out.println("Trusted issuers " + count);
                Hello.main(args);
                return;
            }
        }
        throw new AssertionError("No X.509 trust manager");
    }
}
""")


def package_application(home, inputs, modular, override=None):
    # Keep the provider out of the application JAR and out of the application's bytecode.
    (inputs / "Greeting.java").write_text("package probe; public interface Greeting { String message(); }")
    (inputs / "Excluded.java").write_text("""
package plugin;
public class Excluded implements probe.Greeting {
    public String message() { return "excluded"; }
}
""")
    (inputs / "Provider.java").write_text("""
package plugin;
public class Provider implements probe.Greeting {
    public String message() { return "from service"; }
}
""")
    (inputs / "Labels.java").write_text("""
package plugin;
public class Labels extends java.util.ListResourceBundle {
    protected Object[][] getContents() { return new Object[][] {{"greeting", "from class"}}; }
}
""")
    (inputs / "Hello.java").write_text("""
package probe;

import java.nio.charset.StandardCharsets;
import java.util.ServiceLoader;

public class Hello {
    static final String VM = System.getProperty("java.vm.name");

    public static void main(String[] args) throws Exception {
        if (!"LATIN SMALL LETTER P".equals(Character.getName(args[0].charAt(0)))) {
            throw new AssertionError("Missing character name data");
        }
        ClassLoader loader = Hello.class.getClassLoader();
        var services = ServiceLoader.load(Greeting.class, loader).iterator();
        if (!services.hasNext() || !services.next().message().equals("from service") || services.hasNext()) {
            throw new AssertionError("Expected exactly one greeting provider");
        }
        // The runtime argument prevents constant resource lookup during image generation.
        try (var stream = loader.getResourceAsStream(args[0])) {
            if (stream == null || !new String(stream.readAllBytes(), StandardCharsets.UTF_8).equals("from resource")) {
                throw new AssertionError(args[0]);
            }
        }
        var messages = new java.util.ArrayList<String>();
        var resources = loader.getResources(args[0]);
        while (resources.hasMoreElements()) {
            try (var stream = resources.nextElement().openStream()) {
                messages.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        var expected = Hello.class.getModule().isNamed() ? java.util.List.of("from resource")
                : java.util.List.of("from resource", "from provider");
        if (!messages.equals(expected)) {
            throw new AssertionError(messages);
        }
        try (var stream = Object.class.getResourceAsStream("Object.class")) {
            if (stream == null || new java.io.DataInputStream(stream).readInt() != 0xcafebabe) {
                throw new AssertionError("Missing java.base class resource");
            }
        }
        if (Hello.class.getModule().isNamed()) {
            Module http = ModuleLayer.boot().findModule("jdk.httpserver").orElseThrow();
            try (var stream = http.getResourceAsStream(args[1])) {
                if (stream == null || new java.io.DataInputStream(stream).readInt() != 0xcafebabe) {
                    throw new AssertionError(args[1]);
                }
            }
        }
        var months = java.text.DateFormatSymbols.getInstance(java.util.Locale.US).getMonths();
        if (!"January".equals(months[0])) {
            throw new AssertionError("Missing JDK locale data");
        }
        var bundle = java.util.ResourceBundle.getBundle("plugin.Messages", java.util.Locale.ROOT);
        if (!bundle.getString("greeting").equals("from bundle")) {
            throw new AssertionError(bundle);
        }
        var labels = java.util.ResourceBundle.getBundle(System.getProperty("probe.labels", "plugin.Labels"), java.util.Locale.ROOT);
        if (!labels.getString("greeting").equals("from class")) {
            throw new AssertionError(labels);
        }
        if (!VM.contains("Espresso")) {
            throw new AssertionError(VM);
        }
        System.out.println("Built by " + VM + " with service and resource");
    }
}
""")
    resource = {"glob": "plugin/message.txt"}
    resources = [resource, {"bundle": "plugin.Messages"}, {"bundle": "plugin.Labels", "classNames": ["plugin.Labels"]}]
    if modular:
        # JPMS providers may use a static factory instead of implementing the service themselves.
        (inputs / "Factory.java").write_text("""
package plugin;
public class Factory {
    private Factory() {}
    public static probe.Greeting provider() { return new Provider(); }
}
""")
        (inputs / "module-info.java").write_text("""
module terminus.probe {
    requires jdk.httpserver;
    uses probe.Greeting;
    provides probe.Greeting with plugin.Excluded, plugin.Factory;
    opens plugin;
}
""")
        resource["module"] = "terminus.probe"
        resources.append({"module": "jdk.httpserver", "glob": "com/sun/net/httpserver/HttpServer.class"})
    else:
        resources.append({"glob": "META-INF/services/probe.Greeting"})
    if override:
        add_trust_probe(inputs)
    classes = inputs / "classes"
    subprocess.run([home / "bin/javac", "-d", classes, *sorted(inputs.glob("*.java"))], check=True)
    (classes / "plugin/message.txt").write_text("from resource")
    (classes / "plugin/Messages.properties").write_text("greeting=from bundle")
    metadata = classes / "META-INF/native-image/terminus/probe/reachability-metadata.json"
    metadata.parent.mkdir(parents=True)
    metadata.write_text(json.dumps({"resources": resources}))

    def jar(name, *entries):
        path = inputs / name
        subprocess.run([home / "bin/jar", "--create", "--file", path, *entries], cwd=classes, check=True)
        return str(path)

    if modular:
        return ["--module-path", jar("probe.jar", "."), "-m", "terminus.probe/probe.Hello"]
    service = classes / "META-INF/services/probe.Greeting"
    service.parent.mkdir()
    service.write_text("plugin.Excluded\nplugin.Provider\n")
    if override:
        build_store = inputs / "build.jks"
        subprocess.run([home / "bin/java", "-cp", classes, "probe.TrustStores", build_store, override], check=True)
    app = jar("app.jar", "probe", "plugin/message.txt")
    (classes / "plugin/message.txt").write_text("from provider")
    provider = jar("provider.jar", "plugin", "META-INF")
    classpath = ["-cp", f"{app}:{provider}"]
    if override:
        security = inputs / "probe.security"
        security.write_text("terminus.probe.origin=guest\n")
        return [*trust_options(build_store), f"-Djava.security.properties={security}", *classpath, "probe.TrustCheck"]
    return [*classpath, "probe.Hello"]


def generator_args(run, driver, options):
    # Ask the distribution's driver for the exact application and builder paths.
    dry = run(driver, "--verbose", "--dry-run", *options, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    lines = dry.stdout.splitlines()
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


def build_runner(run, driver, args, work, open_world=False):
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
        raise FileNotFoundError(zstd)
    (work / "reachability-metadata.json").write_text(json.dumps(zstd_metadata()))
    # An open runner keeps the FFM isolate teardown listener reachable. Link its upcall
    # records into the runner only. The application chooses its own trampoline policy.
    runner_options = (*OPEN_WORLD_OPTIONS, "-H:ForeignUpcallSlots=128") if open_world else ()
    print("Building the CE runner with JIT disabled", flush=True)
    run(driver, "-Ob", "-J-Dtruffle.UseFallbackRuntime=true",
        "-H:+UnlockExperimentalVMOptions", "-H:-GraalJITCompileAtRuntime",
        "-H:+RelativeCodePointers", "-H:+SharedArenaSupport", "-H:-RuntimeClassLoading",
        *runner_options,
        "--enable-url-protocols=jar", "-H:+StrictRuntimeJavaOptions", "-H:+AllowFoldMethods", "-H:+AllowJRTFileSystem",
        "-H:ReflectionConfigurationFiles=reflect.json", "-H:ConfigurationFileDirectories=.",
        "-cp", zstd, "--enable-native-access=ALL-UNNAMED",
        "-H:ServiceLoaderFeatureExcludeServiceProviders=jdk.graal.compiler.hostvmaccess.HostVMAccessBuilder",
        "-H:ServiceLoaderFeatureExcludeServices=jdk.graal.compiler.nodes.graphbuilderconf.GeneratedPluginFactory",
        "-H:-UnlockExperimentalVMOptions", "--features=com.oracle.svm.hosted.NativeImageGenerator$BuilderFeature",
        "--initialize-at-run-time=" + loader + "$NativeImageForkJoinWorkerThread",
        "--initialize-at-run-time=com.oracle.truffle.espresso.vmaccess.EspressoExternalVMAccessBuilder$ModuleAccess",
        "--module-path", module_path, "--add-modules=jdk.internal.vm.ci.espresso,jdk.graal.compiler.espresso,jdk.graal.compiler.espresso.vmaccess",
        "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=org.graalvm.truffle.runtime.svm",
        *espresso_exports(), "-o", "builder",
        "-m", "org.graalvm.nativeimage.builder/com.oracle.svm.hosted.NativeImageGeneratorRunner")


def run_generator(run, home, target_home, args):
    # The driver expands absolute JDK paths for both the guest and the image class path.
    if home != target_home:
        args = [arg.replace(str(home), str(target_home)) for arg in args]
    properties = [arg for arg in args if arg.startswith((
        "-Djava.system.class.loader=", "-Djava.util.concurrent.ForkJoinPool.common.", "-Dsvm.modulesupport.",
        "-Dorg.graalvm.nativeimage.vmaccess.", "-Dcom.oracle.svm.provided=",
        "-Dorg.graalvm.language.java.home=", "-Dorg.graalvm.version=", "-Dsubstratevm.HostLibC="))]
    # Recreate the launcher's saved exports for guest initialization. The runner filters the
    # source modules, and keeps these JavaArgs grants separate from the application's exports.
    start = next(i for i, arg in enumerate(args) if arg in ("-imagecp", "-imagemp"))
    exports = [arg.removeprefix("--add-exports=") for arg in args[:start]
               if arg.startswith("--add-exports=") and "ALL-UNNAMED" in arg.rsplit("=", 1)[-1].split(",")]
    properties.extend(f"-Dsvm.modulesupport.builderExports.{index}={value}" for index, value in enumerate(exports))
    # Start with the image paths, skipping the bootstrap process's obsolete keepalive argument.
    # Keep guest libjvm symbols separate from the native runner's own JVM entry points.
    run("./builder", f"-Djava.home={target_home}", "-Dpolyglot.java.NativeBackend=nfi-dlmopen",
        "-Dsvm.platform=org.graalvm.nativeimage.Platform$LINUX_AMD64", *properties, *args[start:],
        env={**os.environ, "JAVA_HOME": str(target_home), "GRAALVM_HOME": str(target_home)})


def check_foreign(home, work, generate):
    tests = Path(__file__).resolve().parent
    classes = work / "foreign-classes"
    subprocess.run([home / "bin/javac", "-d", classes, tests / "ForeignDispatch.java"], check=True)
    generate(["-Ob", "--enable-native-access=ALL-UNNAMED", "-H:+UnlockExperimentalVMOptions",
              f"-H:ConfigurationFileDirectories={tests / 'foreign-dispatch'}", "-H:-UnlockExperimentalVMOptions",
              "-o", "foreign-dispatch", "-cp", classes, "ForeignDispatch"])
    subprocess.run([work / "foreign-dispatch"], cwd=work, check=True, timeout=30)


def check_myna_loader(home, work, generate, inputs):
    fixture = Path(__file__).resolve().parents[2] / "substratevm/src/native-image-tests/terminus/myna/run.py"
    tests = runpy.run_path(str(fixture))["MynaTests"]
    source, jspecify = (path.resolve(strict=True) for path in inputs)
    with chdir(work):
        tests(home, source, jspecify, "espresso").loader(generate)


def check(home, work, hosted=False, trust=False, without_hotspot=False, libraries=False, foreign=False, myna_loader=None, open_world=False):
    def run(*command, **kwargs):
        return subprocess.run(command, cwd=work, check=True, text=True, **kwargs)

    driver = home / "bin/native-image"
    target_home = work / "jdk" if without_hotspot else home

    def generate(options):
        options = ["-Dorg.graalvm.nativeimage.vmaccess.name=espresso", "-H:+UnlockExperimentalVMOptions",
                   "-H:+RelativeCodePointers", "-H:+ForeignAPISupport", "-H:+SharedArenaSupport",
                   *(OPEN_WORLD_OPTIONS if open_world else ()), "-H:-UnlockExperimentalVMOptions", *options]
        if hosted:
            run(driver, "-J-Dtruffle.UseFallbackRuntime=true", *options)
            return
        args = generator_args(run, driver, options)
        if not (work / "builder").exists():
            build_runner(run, driver, args, work, open_world)
            if without_hotspot:
                copy_without_hotspot(home, target_home)
        print(f"Compiling {options[options.index('-o') + 1]} with the native runner", flush=True)
        run_generator(run, home, target_home, args)

    if open_world:
        classes = work / "dispatch-classes"
        run(home / "bin/javac", "-d", classes, Path(__file__).resolve().with_name("OpenDispatch.java"))
        generate(["-Ob", "-o", "open-dispatch", "-cp", classes, "OpenDispatch"])
        run("./open-dispatch", timeout=30)
        run("./open-dispatch", "decrement", timeout=30)

    if myna_loader:
        check_myna_loader(home, work, generate, myna_loader)

    service_checks = () if open_world and not trust else ((False, "hello"), (True, "hello-module"))
    for modular, output in service_checks:
        override = work / "override.jks" if trust and not modular else None
        with tempfile.TemporaryDirectory(prefix="inputs-", dir=work) as tmp:
            application = package_application(home, Path(tmp), modular, override)
            generate(["-H:+UnlockExperimentalVMOptions", "-H:ServiceLoaderFeatureExcludeServiceProviders=plugin.Excluded",
                      "-H:-UnlockExperimentalVMOptions", "--initialize-at-build-time=probe.Hello", "-o", output, *application])
        # No input classes, JARs, resource files or build-time trust store remain on disk.
        if modular:
            run(f"./{output}", "plugin/message.txt", "com/sun/net/httpserver/HttpServer.class")
        elif override:
            run(f"./{output}", "plugin/message.txt", "1")
            run(f"./{output}", *trust_options(override), "plugin/message.txt", "2")
        else:
            run(f"./{output}", "plugin/message.txt")

    if foreign:
        check_foreign(home, work, generate)
    if libraries:
        from native_libraries import check_libraries
        check_libraries(home, work, generate)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path, help="Elide 25.7 CE JDK with the Terminus builder")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--hosted", action="store_true", help="Use the hosted driver with Espresso for parity")
    mode.add_argument("--without-hotspot", action="store_true",
                      help="Run the compiled generator with a JDK copy that omits bin/java, bin/javac and lib/server")
    parser.add_argument("--open-world", action="store_true", help="Run the open-world dispatch probe instead of the default service checks")
    parser.add_argument("--trust", action="store_true", help="Also test JCE provider lookup, trust-store embedding and overrides")
    parser.add_argument("--libraries", action="store_true", help="Build static, shared and combined libraries and run C clients")
    parser.add_argument("--foreign", action="store_true", help="Exercise downcalls, upcalls, shared arenas and dispatch")
    parser.add_argument("--myna-loader", type=Path, nargs=2, metavar=("MYNA_SOURCE", "JSPECIFY_JAR"),
                        help="Check the pinned Myna dynamic loader and its build-time exports")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="terminus-builder-") as tmp:
        try:
            check(args.home.resolve(), Path(tmp), hosted=args.hosted, trust=args.trust, without_hotspot=args.without_hotspot,
                  libraries=args.libraries, foreign=args.foreign, myna_loader=args.myna_loader, open_world=args.open_world)
        except subprocess.CalledProcessError as error:
            if error.stdout:
                print(error.stdout)
            raise SystemExit(error.returncode) from None
