#!/usr/bin/env python3
"""Test the incremental build boundary without requiring a GraalVM installation."""

import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("incremental", Path(__file__).with_name("incremental-native-image.py"))
ni = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ni)


class IncrementalBuildTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.sdk = root / "sdk"
        (self.sdk / "lib").mkdir(parents=True)
        (self.sdk / "release").write_text("same release")
        self.builder = self.sdk / "lib" / "builder.jar"
        self.builder.write_bytes(b"original builder")
        self.jar = root / "stable.jar"
        self.jar.write_bytes(b"stable")
        self.app = root / "main.jar"
        self.app.write_bytes(b"before")
        self.cache = root / "layers"
        self.cmd = ["--sdk", str(self.sdk), "--cache-dir", str(self.cache), "--module", "jdk.compiler",
                    "--dependency", str(self.jar), "--class-path", str(self.app), "--main", "Tool",
                    "--output", str(root / "out" / "tool")]
        env = patch.dict(os.environ, NATIVE_IMAGE_OPTIONS="", NATIVE_IMAGE_CONFIG_FILE="")
        env.start()
        self.addCleanup(env.stop)
        self.args = ni.arguments(self.cmd)

    def test_only_stable_inputs_enter_key(self):
        def identity(*extra):
            return ni.key(ni.recipe(ni.arguments(self.cmd + list(extra))))

        old = identity()
        self.app.write_bytes(b"after")
        self.assertEqual(old, identity("--parallelism", "2"))
        for pair in (("--module", "java.sql"), ("--bundle", "my.messages"),
                     ("--optimize", "3"), ("--toolchain", "other")):
            self.assertNotEqual(old, identity(*pair))
        self.jar.write_bytes(b"edited")
        self.assertNotEqual(old, identity())
        self.jar.write_bytes(b"stable")
        self.builder.write_bytes(b"patched builder")
        self.assertNotEqual(old, identity())

    def test_command_keeps_application_out_of_base(self):
        with patch.object(subprocess, "run") as execute:
            ni.build(self.args, self.cache, "libtest")
            producer = execute.call_args.args[0]
            ni.build(self.args, self.cache, "tool", base=self.cache / "libtest.nil")
            application = execute.call_args.args[0]
        self.assertIn(f"-H:LayerCreate=libtest.nil,module=jdk.compiler,path={self.jar}", producer)
        self.assertEqual(producer[producer.index("-cp") + 1], str(self.jar))
        self.assertNotIn("Tool", producer)
        self.assertEqual(application[application.index("-cp") + 1], os.pathsep.join(map(str, (self.jar, self.app))))
        self.assertIn(f"-H:LayerUse={self.cache / 'libtest.nil'}", application)
        self.assertEqual(application[-1], "Tool")

    def build(self, args, work, name, *, base=None):
        if base is None:
            (work / (name + ".nil")).write_bytes(b"analysis")
            suffix = {"win32": ".dll", "darwin": ".dylib"}.get(sys.platform, ".so")
            (work / (name + suffix)).write_bytes(self.jar.read_bytes())
        else:
            (work / args.output.name).write_bytes(self.app.read_bytes())

    def test_edit_reuses_layer_and_changed_dependency_replaces_it(self):
        with patch.object(ni, "build", side_effect=self.build) as build:
            cold = ni.run(self.args)
            self.assertFalse(cold["cache_hit"])
            self.app.write_bytes(b"after")
            warm = ni.run(self.args)
            self.assertTrue(warm["cache_hit"])
            self.assertEqual(cold["layer"], warm["layer"])
            self.assertEqual(build.call_count, 3)
            self.assertEqual(self.args.output.read_bytes(), b"after")
            self.jar.write_bytes(b"new library")
            ni.run(self.args)
            self.assertEqual(build.call_count, 5)
            self.assertEqual(len(list(self.args.output.parent.glob("libni*"))), 2)

    def test_partial_and_damaged_layers_are_never_used(self):
        with patch.object(ni, "build", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            ni.prepare(self.args)
        self.assertEqual(list(self.cache.iterdir()), [])
        with patch.object(ni, "build", side_effect=self.build):
            archive, library, _ = ni.prepare(self.args)
        for path in (archive, library):
            original = path.read_bytes()
            path.write_bytes(b"damaged")
            with self.assertRaises(ValueError):
                ni.prepare(self.args)
            path.write_bytes(original)

    def test_changing_inputs_during_build_does_not_publish(self):
        def unstable(*args, **kwargs):
            self.build(*args, **kwargs)
            self.jar.write_bytes(b"changed during compilation")

        with patch.object(ni, "build", side_effect=unstable), self.assertRaisesRegex(ValueError, "inputs changed"):
            ni.prepare(self.args)
        self.assertEqual(list(self.cache.iterdir()), [])

    def test_runtime_library_search_path(self):
        for system, expected in (("linux", "$ORIGIN"), ("darwin", "@loader_path"), ("win32", None)):
            with patch.object(sys, "platform", system), patch.object(subprocess, "run") as execute:
                ni.build(self.args, self.cache, "tool", base=self.cache / "libtest.nil")
                flags = [arg for arg in execute.call_args.args[0] if arg.startswith("-H:LinkerRPath=")]
                self.assertEqual(flags, [] if expected is None else ["-H:LinkerRPath=" + expected])

    def test_moved_layer_metadata_is_rejected(self):
        with patch.object(ni, "build", side_effect=self.build):
            archive, _, _ = ni.prepare(self.args)
        (archive.parent / "recipe.json").write_text("{}")
        with self.assertRaisesRegex(ValueError, "recipe mismatch"):
            ni.prepare(self.args)

    def test_failed_rebuild_keeps_existing_executable(self):
        with patch.object(ni, "build", side_effect=self.build):
            ni.run(self.args)
        with patch.object(ni, "build", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            ni.run(self.args)
        self.assertEqual(self.args.output.read_bytes(), b"before")


if __name__ == "__main__":
    unittest.main()
