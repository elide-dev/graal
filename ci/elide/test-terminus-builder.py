"""Check native generator launch settings without bootstrapping a compiler."""

from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path
import unittest
from unittest.mock import Mock

from terminus_builder import run_generator
from terminus_javac import parse_args


class GeneratorTest(unittest.TestCase):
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
