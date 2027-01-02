"""Check native generator launch settings without bootstrapping a compiler."""

from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock

from zipfile import ZipFile

from pack_terminus import pack_snippets
from terminus_builder import run_generator
from terminus_javac import parse_args


class GeneratorTest(unittest.TestCase):
    def test_guest_snippets(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "SVM.jar"
            output = root / "guest.jar"
            with ZipFile(source, "w") as jar:
                jar.writestr("com/oracle/svm/core/Outer.class", b"outer")
                jar.writestr("com/oracle/svm/core/Outer$Inner.class", b"inner")
                jar.writestr("com/oracle/svm/core/BuilderOnly.class", b"private")
                jar.writestr("META-INF/services/HostedService", b"private")
                jar.writestr("graal_isolate.preamble", b"header")
            classes = ["Outer", "Outer.Inner"]
            distribution = {
                "guestClasses": {"SVM": {"core": classes}},
                "layout": {"graal_isolate.preamble": "extracted-dependency:SVM/graal_isolate.preamble"},
            }
            pack_snippets(output, distribution, None, {"SVM": source})
            with ZipFile(output) as guest:
                self.assertEqual(guest.namelist(), ["com/oracle/svm/core/Outer$Inner.class",
                                                   "com/oracle/svm/core/Outer.class", "graal_isolate.preamble"])
                self.assertEqual(guest.read("graal_isolate.preamble"), b"header")
            classes.remove("Outer")
            with self.assertRaisesRegex(ValueError, "Missing enclosing"):
                pack_snippets(output, distribution, None, {"SVM": source})
            classes.append("Outer.Inner")
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                pack_snippets(output, distribution, None, {"SVM": source})

    def test_native_javac_jit(self):
        native = ["--without-hotspot", "jdk"]
        self.assertTrue(parse_args(native).builder_jit)
        self.assertTrue(parse_args([*native, "--builder-jit"]).builder_jit)
        self.assertFalse(parse_args(native).ristretto)
        self.assertTrue(parse_args([*native, "--ristretto"]).builder_jit)
        interpreted = parse_args([*native, "--no-builder-jit", "--ristretto"])
        self.assertFalse(interpreted.builder_jit)
        self.assertTrue(interpreted.ristretto)

    def test_hosted_modes(self):
        for mode in ("--reference", "--hosted"):
            self.assertFalse(parse_args([mode, "jdk"]).builder_jit)
            for option in ("--builder-jit", "--no-builder-jit"):
                with redirect_stderr(StringIO()), self.assertRaises(SystemExit):
                    parse_args([mode, "jdk", option])

    def test_heap_settings_apply_to_generator_only(self):
        run = Mock()
        launcher = ["jdk/bin/java", "-XX:+UseParallelGC", "-Xms2g", "-Xmx8g", "-Xmx24g", "-Xmn4g"]
        image = ["-imagecp", "app.jar", "-R:MaxHeapSize=128m", "-H:Class=Main"]
        run_generator(run, Path("jdk"), Path("guest"), launcher + image, engine_options=("-Xms8g",))
        command = run.call_args.args
        split = command.index("-imagecp")
        self.assertEqual(list(command[split:]), image)
        self.assertCountEqual([arg for arg in command[:split] if arg.startswith("-X")], ["-Xms8g", "-Xmx24g", "-Xmn4g"])


if __name__ == "__main__":
    unittest.main()
