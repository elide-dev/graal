#!/usr/bin/env python3
"""Exercise application and library generation with the CE builder (Linux AMD64)."""

import argparse
from contextlib import chdir
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile

from terminus_builder import NATIVE_BACKENDS, OPEN_WORLD_OPTIONS, build_runner, generator_args, run_generator
from terminus_jdk import copy_without_hotspot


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
    service_type = inputs / "Greeting.java"
    service_type.write_text("package probe; public interface Greeting { String message(); default void added() {} }")
    (inputs / "OptionalDependency.java").write_text("package probe; public class OptionalDependency { public static void run() {} }")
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

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.util.Base64;
import java.util.ServiceLoader;

public class Hello {
    static final String VM = System.getProperty("java.vm.name");

    public static void main(String[] args) throws Exception {
        FieldAccess.check(args.length);
        // Keep the conditional encode/decode intrinsics reachable even on a baseline target.
        byte[] message = args[0].getBytes(StandardCharsets.UTF_8);
        byte[] decoded = Base64.getDecoder().decode(Base64.getEncoder().encode(message));
        if (!java.util.Arrays.equals(message, decoded)) {
            throw new AssertionError("Base64 round trip failed");
        }
        try {
            // The implementation method of this invokedynamic call site is absent at link time.
            Runnable optional = OptionalDependency::run;
            optional.run();
            throw new AssertionError("Expected the missing method reference to fail at run time");
        } catch (NoClassDefFoundError expected) {
            // The builder must synthesize the guest error even without reflection metadata.
        }
        if (!"LATIN SMALL LETTER P".equals(Character.getName(args[0].charAt(0)))) {
            throw new AssertionError("Missing character name data");
        }
        ClassLoader loader = Hello.class.getClassLoader();
        var services = ServiceLoader.load(Greeting.class, loader).iterator();
        Greeting provider = services.next();
        if (!provider.message().equals("from service") || services.hasNext()) {
            throw new AssertionError("Expected exactly one greeting provider");
        }
        try {
            provider.added();
            throw new AssertionError("Expected an incompatible provider to throw AbstractMethodError");
        } catch (AbstractMethodError expected) {
            // The provider was compiled against an older interface with a default implementation.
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
        if (!StandardCharsets.UTF_8.equals(Charset.forName(System.getProperty("probe.charset", "utf8"))) ||
                        !Charset.availableCharsets().containsKey("UTF-8")) {
            throw new AssertionError("Missing UTF-8 charset or alias");
        }
        BreakIterator first = BreakIterator.getWordInstance();
        BreakIterator second = BreakIterator.getWordInstance();
        first.setText("Hello world");
        second.setText("One two");
        if (first == second || first.next() != 5 || second.next() != 3 || first.current() != 5) {
            throw new AssertionError("Word iterators share state");
        }
        String digits = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT).getUnicodeLocaleType("nu");
        if (!"latn".equals(digits)) {
            throw new AssertionError("Unexpected numbering system " + digits);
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
        (inputs / "OffsetFeature.java").write_text("""
package probe;

import java.lang.reflect.Field;
import org.graalvm.nativeimage.hosted.Feature;

public final class OffsetFeature implements Feature {
    private Field field;

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        try {
            field = FieldAccess.class.getDeclaredField("instance");
        } catch (NoSuchFieldException e) {
            throw new AssertionError(e);
        }
        access.registerAsUnsafeAccessed(field);
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (access.objectFieldOffset(field) <= 0) {
            throw new AssertionError("Expected an image field offset for " + field);
        }
    }
}
""")
    if override:
        add_trust_probe(inputs)
    classes = inputs / "classes"
    fields = Path(__file__).resolve().with_name("FieldAccess.java")
    export = "--add-exports=java.base/jdk.internal.misc=" + ("terminus.probe" if modular else "ALL-UNNAMED")
    subprocess.run([home / "bin/javac", export, "-d", classes, fields, *sorted(inputs.glob("*.java"))], check=True)
    (classes / "probe/OptionalDependency.class").unlink()
    # Replace only the service interface. The generated dispatch stub must construct its
    # linkage error using the image VM's constructor, even in an AOT-compiled builder.
    service_type.write_text("package probe; public interface Greeting { String message(); void added(); }")
    subprocess.run([home / "bin/javac", "-d", classes, service_type], check=True)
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
        return [export, "--module-path", jar("probe.jar", "."), "-m", "terminus.probe/probe.Hello"]
    service = classes / "META-INF/services/probe.Greeting"
    service.parent.mkdir()
    service.write_text("plugin.Excluded\nplugin.Provider\n")
    if override:
        build_store = inputs / "build.jks"
        subprocess.run([home / "bin/java", "-cp", classes, "probe.TrustStores", build_store, override], check=True)
    app = jar("app.jar", "probe", "plugin/message.txt")
    (classes / "plugin/message.txt").write_text("from provider")
    provider = jar("provider.jar", "plugin", "META-INF")
    classpath = [export, "--features=probe.OffsetFeature", "-cp", f"{app}:{provider}"]
    if override:
        security = inputs / "probe.security"
        security.write_text("terminus.probe.origin=guest\n")
        return [*trust_options(build_store), f"-Djava.security.properties={security}", *classpath, "probe.TrustCheck"]
    return [*classpath, "probe.Hello"]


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


def check(home, work, hosted=False, trust=False, without_hotspot=False, libraries=False, foreign=False, myna_loader=None, open_world=False,
          native_backend=NATIVE_BACKENDS[0]):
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
        run_generator(run, home, target_home, args, native_backend=native_backend)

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
            # Exercise the default CPU target and a portable one with the same native generator.
            target = ["-march=compatibility"] if not modular else []
            generate([*target, "-H:+UnlockExperimentalVMOptions", "-H:ServiceLoaderFeatureExcludeServiceProviders=plugin.Excluded",
                      "-H:-UnlockExperimentalVMOptions", "--initialize-at-build-time=probe.Hello", "-o", output, *application])
        # No input classes, JARs, resource files or build-time trust store remain on disk.
        locale = ["-Duser.extensions=u-nu-latn", "-Duser.extensions.format=u-nu-latn"]
        if modular:
            run(f"./{output}", *locale, "plugin/message.txt", "com/sun/net/httpserver/HttpServer.class")
        elif override:
            run(f"./{output}", *locale, "plugin/message.txt", "1")
            run(f"./{output}", *locale, *trust_options(override), "plugin/message.txt", "2")
        else:
            run(f"./{output}", *locale, "plugin/message.txt")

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
    parser.add_argument("--native-backend", choices=NATIVE_BACKENDS, help="Espresso JNI backend for the native generator (default: nfi-dlmopen)")
    parser.add_argument("--open-world", action="store_true", help="Run the open-world dispatch probe instead of the default service checks")
    parser.add_argument("--trust", action="store_true", help="Also test JCE provider lookup, trust-store embedding and overrides")
    parser.add_argument("--libraries", action="store_true", help="Build static, shared and combined libraries and run C clients")
    parser.add_argument("--foreign", action="store_true", help="Exercise downcalls, upcalls, shared arenas and dispatch")
    parser.add_argument("--myna-loader", type=Path, nargs=2, metavar=("MYNA_SOURCE", "JSPECIFY_JAR"),
                        help="Check the pinned Myna dynamic loader and its build-time exports")
    args = parser.parse_args()
    if args.hosted and args.native_backend:
        parser.error("--native-backend requires the native generator")
    with tempfile.TemporaryDirectory(prefix="terminus-builder-") as tmp:
        try:
            check(args.home.resolve(), Path(tmp), hosted=args.hosted, trust=args.trust, without_hotspot=args.without_hotspot,
                  libraries=args.libraries, foreign=args.foreign, myna_loader=args.myna_loader, open_world=args.open_world,
                  native_backend=args.native_backend or NATIVE_BACKENDS[0])
        except subprocess.CalledProcessError as error:
            if error.stdout:
                print(error.stdout)
            raise SystemExit(error.returncode) from None
