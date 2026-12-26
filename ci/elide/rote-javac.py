#!/usr/bin/env python3
"""Install the Rote compiler extension in a staged JDK and check javac before publication."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import zipfile


HERE = Path(__file__).resolve().with_suffix("")
EXE = ".exe" if os.name == "nt" else ""
PROCESSOR = "dev.elide.javac.RoteProcessor"


def compile_producer(home, work, compiler):
    classes = work / "classes"
    jar = home / "bin" / ("jar" + EXE)
    subprocess.run([compiler, "-proc:none", "-d", classes,
                    "--add-exports=jdk.compiler/com.sun.tools.javac.api=dev.elide.javac",
                    "--add-exports=jdk.compiler/com.sun.tools.javac.util=dev.elide.javac",
                    *sorted(HERE.rglob("*.java"))], check=True)
    plugin = work / "rote-javac.jar"
    subprocess.run([jar, "--create", "--file", plugin, "--date=2000-01-01T00:00:00Z",
                    "--main-class", "dev.elide.javac.NativeDeclarations", "-C", classes, "."], check=True)
    return plugin


def compile_tools(home, work, compiler):
    plugin = compile_producer(home, work, compiler)
    launcher = work / ("javac" + EXE)
    if os.name == "nt":
        env = os.environ.copy()
        if env.get("ELIDE_VCVARS"):
            lines = subprocess.check_output('call "%ELIDE_VCVARS%" x64 >nul && set', shell=True, text=True)
            for line in lines.splitlines():
                key, _, value = line.partition("=")
                if key:
                    env[key.upper()] = value
        cl = shutil.which("cl.exe", path=env.get("PATH"))
        if not cl:
            raise RuntimeError("Rote javac launcher requires the Visual Studio C compiler")
        subprocess.run([cl, "/nologo", "/O2", "/MT", "/W4", "/std:c17", "/Fe:javac.exe",
                        HERE / "launcher.c"], env=env, cwd=work, check=True)
    else:
        subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-o", launcher, HERE / "launcher.c"],
                       cwd=work, check=True)
    return plugin, launcher


def verify(home, full=False):
    javac = home / "bin" / ("javac" + EXE)
    stock = home / "bin" / ("javac-sdk" + EXE)
    plugin = home / "lib" / "svm" / "rote-javac.jar"
    with tempfile.TemporaryDirectory(prefix="rote javac ") as temp:
        root = Path(temp)
        source = root / "Example.java"
        source.write_text("package example; public record Example(int x) { static class Nested {} }\n")
        out = root / "class output"
        subprocess.run([javac, "--release", "21", "-d", out, source], cwd=root, check=True)
        facts = out / "META-INF/rote/facts.json"
        binding = out / "META-INF/rote/artifact.sha256"
        index = json.loads(facts.read_bytes())
        digest = hashlib.sha256()
        for file in sorted(out.rglob("*.class"), key=lambda p: p.relative_to(out).as_posix().encode("utf-16-be")):
            digest.update(file.relative_to(out).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(file.read_bytes()).digest())
        row = index["declarations"]["example.Example|record"]
        if (index["format"] != "rote-jvm-native-v1" or index["release"] != "25" or index["artifact"] != digest.hexdigest()
                or row["major"] != 65 or "x:I" not in row["fields"] or "x()I" not in row["methods"]
                or binding.read_bytes() != (index["artifact"] + "\n").encode()
                or set(index["declarations"]) != {"example.Example|record", "example.Example$Nested|class"}):
            raise RuntimeError("javac did not generate matching class declarations")
        if not full:
            return
        for name, command in [
                ("stock", [stock]),
                ("processor", [stock, "-processorpath", plugin, "-processor", PROCESSOR]),
                ("requested", [javac, "-processorpath", plugin, "-processor", PROCESSOR]),
                ("disabled", [javac, "-proc:none"]),
                ("optout", [javac, "-J-Dsvm.rote.javac=false"]),
                ("custom", [javac, "-processorpath", root / "empty"]),
        ]:
            target = root / name
            subprocess.run([*command, "--release", "21", "-d", target, source], cwd=root, check=True)
            expected = name in ("processor", "requested", "custom")
            generated = target / "META-INF/rote/facts.json"
            if generated.exists() != expected or expected and generated.read_bytes() != facts.read_bytes():
                raise RuntimeError(f"Unexpected Rote metadata in {name}")
            for file in out.rglob("*.class"):
                if file.read_bytes() != (target / file.relative_to(out)).read_bytes():
                    raise RuntimeError(f"Compiler output changed in {name}")
        other = root / "Other.java"
        other.write_text("package example; public interface Other {}\n")
        subprocess.run([javac, "-d", out, other], cwd=root, check=True)
        if set(json.loads(facts.read_bytes())["declarations"]) != set(index["declarations"]) | {"example.Other|interface"}:
            raise RuntimeError("Incremental compilation omitted declarations")
        subprocess.run([javac, other], cwd=root, check=True)
        if (root / "META-INF").exists():
            raise RuntimeError("Unrequested metadata in source directory")
        existing = root / "metadata"
        copied = existing / "META-INF/rote/facts.json"
        copied.parent.mkdir(parents=True)
        copied.write_bytes(b"foreign")
        subprocess.run([javac, "-d", existing, source], cwd=root, check=True)
        if copied.read_bytes() != b"foreign":
            raise RuntimeError("Replaced foreign Rote metadata")
        verify_processors(root, javac, stock, source)
        verify_failures(root, javac, stock, source, plugin)
        verify_multi_release(root, home, javac, plugin)
        read = runpy.run_path(str(HERE.with_name("rote_facts.py")))["jar_facts"]
        # These identifiers sort in opposite order by Unicode code point and Java UTF-16 unit.
        other.write_text(r"package example; class \uD801\uDC00 {} class \uF900 {}")
        subprocess.run([javac, "-d", out, other], cwd=root, check=True)
        embedded = root / "embedded.jar"
        subprocess.run([home / "bin" / ("jar" + EXE), "cf", embedded, "-C", out, "."], check=True)
        if read(embedded) != json.loads(facts.read_bytes()):
            raise RuntimeError("Invalid embedded Rote declarations")
        jar = root / "library.jar"
        subprocess.run([home / "bin" / ("jar" + EXE), "cf", jar, "-C", out, "example"], check=True)
        subprocess.run([home / "bin" / ("java" + EXE), "-jar", plugin, jar], check=True)
        with zipfile.ZipFile(root / "library-rote-index.jar") as zf:
            sidecar = json.loads(zf.read("META-INF/rote/facts.json"))
            if (read(jar) != sidecar or sidecar["artifact"] != hashlib.sha256(jar.read_bytes()).hexdigest()
                    or sidecar["declarations"] != json.loads(facts.read_bytes())["declarations"]):
                raise RuntimeError("Invalid Rote sidecar")
        for binary in (jar, embedded):
            with zipfile.ZipFile(binary, "a") as archive:
                archive.writestr("extra.class", b"stale")
            try:
                read(binary)
            except ValueError as error:
                if str(error) == "Stale Rote binary binding":
                    continue
                raise
            raise RuntimeError(f"Accepted stale declarations for {binary.name}")


def verify_processors(root, javac, stock, source):
    # The SDK extension must not interfere with an explicitly configured annotation processor.
    processor = root / "Generate.java"
    processor.write_text("""
        import javax.annotation.processing.*;
        import javax.lang.model.element.TypeElement;
        import java.util.Set;
        @SupportedSourceVersion(javax.lang.model.SourceVersion.RELEASE_25)
        @SupportedAnnotationTypes("*")
        public class Generate extends AbstractProcessor {
            private boolean done;
            public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment env) {
                if (!done) {
                    done = true;
                    try (var out = processingEnv.getFiler().createSourceFile("example.Added").openWriter()) {
                        out.write("package example; public class Added {}");
                    } catch (java.io.IOException e) { throw new RuntimeException(e); }
                }
                return false;
            }
        }
    """)
    processor_path = root / "processors"
    subprocess.run([stock, "-proc:none", "-d", processor_path, processor], cwd=root, check=True)
    # With the SDK compiler, the JDK 25 opt-in requirement for third-party processing still holds.
    service = processor_path / "META-INF/services/javax.annotation.processing.Processor"
    service.parent.mkdir(parents=True)
    service.write_text("Generate")
    target = root / "default"
    subprocess.run([javac, "-cp", processor_path, "-d", target, source], cwd=root, check=True)
    if (target / "example/Added.class").exists():
        raise RuntimeError("Unexpected implicit annotation processing")
    target = root / "generated"
    subprocess.run([javac, "-processorpath", processor_path, "-processor", "Generate", "-d", target, source],
                   cwd=root, check=True)
    declarations = json.loads((target / "META-INF/rote/facts.json").read_bytes())["declarations"]
    if "example.Added|class" not in declarations:
        raise RuntimeError("Missing class generated during annotation processing")


def verify_failures(root, javac, stock, source, plugin):
    broken = root / "Broken.java"
    broken.write_text("public class Broken { void test() { unknown(); } }\n")
    for name, command in [
            ("automatic", [javac]),
            ("processor", [stock, "-processorpath", plugin, "-processor", PROCESSOR]),
    ]:
        out = root / ("failed-" + name)
        result = subprocess.run([*command, "-d", out, source, broken], cwd=root, capture_output=True)
        if not result.returncode or (out / "META-INF/rote").exists():
            raise RuntimeError(f"Unexpected result for a failed {name} compilation")
    # A file the producer cannot index must not turn an ordinary compilation into an error.
    out = root / "malformed"
    out.mkdir()
    (out / "Unrelated.class").write_bytes(b"not a class")
    subprocess.run([javac, "-d", out, source], cwd=root, check=True)
    if not (out / "example/Example.class").exists() or (out / "META-INF/rote").exists():
        raise RuntimeError("Unexpected result for a filtered output directory")


def verify_multi_release(root, home, javac, plugin):
    source = root / "Versioned.java"
    source.write_text("public class Versioned { public int value() { return 1; } }")
    base = root / "multi"
    version = base / "META-INF/versions/21"
    subprocess.run([javac, "--release", "21", "-d", version, source], cwd=root, check=True)
    subprocess.run([javac, "--release", "17", "-d", base, source], cwd=root, check=True)
    if (version / "META-INF/rote").exists() or (base / "META-INF/rote").exists():
        raise RuntimeError("Unexpected metadata inside a multi-release tree")
    archive = root / "multi.jar"
    with zipfile.ZipFile(archive, "w") as jar:
        jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n")
        jar.write(base / "Versioned.class", "Versioned.class")
        jar.write(version / "Versioned.class", "META-INF/versions/21/Versioned.class")
        jar.writestr("META-INF/versions/99/Versioned.class", b"future class file")
    subprocess.run([home / "bin" / ("java" + EXE), "-jar", plugin, archive], cwd=root, check=True)
    with zipfile.ZipFile(root / "multi-rote-index.jar") as sidecar:
        data = json.loads(sidecar.read("META-INF/rote/facts.json"))
        row = data["declarations"]["Versioned|class"]
        if row["major"] != 65 or row["sha256"] != hashlib.sha256((version / "Versioned.class").read_bytes()).hexdigest():
            raise RuntimeError("Selected the wrong multi-release class")


def is_launcher(path):
    marker = "-J--add-modules=dev.elide.javac".encode("utf-16le" if os.name == "nt" else "ascii")
    return marker in path.read_bytes()


def install(home):
    javac = home / "bin" / ("javac" + EXE)
    original = home / "bin" / ("javac-sdk" + EXE)
    target = home / "lib" / "svm" / "rote-javac.jar"
    # An EE overlay may contain just the CE producer, or staging may be repeated on a
    # previously extended SDK. Never rename the launcher on top of the stock compiler.
    installed = is_launcher(javac)
    if installed != original.is_file() or original.is_symlink() or installed and is_launcher(original):
        raise FileExistsError("Cannot identify the original SDK compiler")
    if target.is_symlink() or target.exists() and not zipfile.is_zipfile(target):
        raise FileExistsError(f"Unexpected file at {target}")
    if target.exists():
        with zipfile.ZipFile(target) as jar:
            if not all(f"dev/elide/javac/{name}.class" in jar.namelist() for name in ("RotePlugin", "RoteProcessor", "NativeDeclarations")):
                raise FileExistsError(f"Unexpected JAR at {target}")
    # Stage on the same filesystem for replacement and rollback, including on Windows.
    with tempfile.TemporaryDirectory(prefix="rote-javac-", dir=home) as temp:
        work = Path(temp)
        plugin, launcher = compile_tools(home, work, original if installed else javac)
        previous = work / "previous.jar"
        if target.exists():
            shutil.copy2(target, previous)
        saved = work / "previous-launcher" if installed else original
        javac.rename(saved)
        try:
            plugin.replace(target)
            launcher.replace(javac)
            verify(home)
        except BaseException:
            saved.replace(javac)
            if previous.exists():
                previous.replace(target)
            else:
                target.unlink(missing_ok=True)
            raise
    print("Installed and verified the SDK javac Rote producer", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("home", type=Path)
    parser.add_argument("--test", action="store_true", help="Exercise the existing plugin and launcher without installing")
    args = parser.parse_args()
    sdk = args.home.resolve(strict=True)
    if args.test:
        verify(sdk, full=True)
    else:
        install(sdk)
