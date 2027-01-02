"""Check the Bazel launcher's defaults without network access or a BuildBuddy account."""

import os
from pathlib import Path
import runpy
import shlex
import tempfile
import unittest
from unittest.mock import patch


launcher = runpy.run_path(str(Path(__file__).parent / "bin/bazel"))


class BazelLauncherTest(unittest.TestCase):
    def test_layer_packages_and_module_are_isolated(self):
        options = launcher["layer_options"]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cache = root / "cache"
            source = root / "checkout"
            (source / "ci/elide/layers").mkdir(parents=True)
            fixture = source / "substratevm/src/native-image-tests/sl-layer"
            fixture.mkdir(parents=True)
            (source / "ci/elide/layers/BUILD.bazel").touch()
            (source / "ci/elide/layers/layers.py").touch()
            (fixture / "Example.java").touch()
            with patch.dict(os.environ, clear=True), patch.dict(options.__globals__, pinned_rules=lambda *_: cache / "rules"):
                flags = options(cache, source)
                self.assertEqual(options(cache, source), flags)
            self.assertFalse(any("RULES_MX_CHECKOUTS" in flag for flag in flags))
            self.assertIn(f"--override_module=rules_graalvm={cache / 'rules'}", flags)
            self.assertIn(f"--package_path=%workspace%:{cache / 'layer-tests'}", flags)
            layer = cache / "layer-tests/graal/layers"
            self.assertTrue((layer / "BUILD.bazel").samefile(source / "ci/elide/layers/BUILD.bazel"))
            self.assertTrue((layer / "sl-layer/Example.java").samefile(fixture / "Example.java"))

    def test_peer_pins_follow_the_selected_suites(self):
        with tempfile.TemporaryDirectory() as directory, patch("subprocess.run") as run:
            root = Path(directory)
            (root / "common.json").write_text("{}")
            js = root / "graaljs/graal-js"
            python = root / "graalpython"
            peers = {"graaljs": js.parent, "graalpython": python}
            for suite in (js, python):
                metadata = suite / f"mx.{suite.name}/suite.py"
                metadata.parent.mkdir(parents=True)
                metadata.write_text("suite = {}")
            refresh = launcher["refresh_pins"]
            refresh(root, root, peers)
            refresh(root, root, peers)
            run.assert_called_once()
            self.assertEqual(run.call_args.args[0][-4:],
                             ["--peer", f"graal-js={js}", "--peer", f"graalpython={python}"])
            (js / "mx.graal-js/suite.py").write_text("suite = {'name': 'graal-js'}")
            refresh(root, root, peers)
            self.assertEqual(run.call_count, 2)

    def test_automatic_profile(self):
        for system, arch, profile in (
            ("Linux", "x86_64", "remote"),
            ("Linux", "aarch64", "graal-cache"),
            ("Darwin", "arm64", "graal-cache"),
        ):
            with self.subTest(system=system, arch=arch), patch.dict(os.environ, GRAAL_BAZEL_REMOTE="auto"), \
                    patch("platform.system", return_value=system), patch("platform.machine", return_value=arch):
                self.assertEqual(launcher["remote_profile"]("test-key"), profile)
                self.assertIsNone(launcher["remote_profile"](""))

    def test_explicit_profile(self):
        for mode in ("cache", "rbe"):
            with patch.dict(os.environ, GRAAL_BAZEL_REMOTE=mode):
                for invalid in ("", "invalid\noption"):
                    with self.assertRaises(SystemExit):
                        launcher["remote_profile"](invalid)
        with patch.dict(os.environ, GRAAL_BAZEL_REMOTE="off"):
            self.assertIsNone(launcher["remote_profile"]("test-key"))

    def test_only_project_credentials_are_used(self):
        key = launcher["project_key"]
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, clear=True):
            rc = Path(directory) / "user.bazelrc"
            with patch.dict(key.__globals__, ROOT=rc.parent), patch("subprocess.run") as config:
                config.return_value.stdout = ""
                os.environ["GRAAL_BUILDBUDDY_API_KEY"] = "other-organization"
                self.assertEqual(key(), "")
                for prefix in ("", "x-buildbuddy-api-key="):
                    rc.write_text(f"common --remote_header={prefix}project-key\n")
                    self.assertEqual(key(), "project-key")
                os.environ["CI"] = "true"
                self.assertEqual(key(), "")

    def test_metadata_uses_the_source_checkout(self):
        env = dict(GITHUB_SHA="workflow", GITHUB_REF_TYPE="branch", GITHUB_REF_NAME="elide-25.7.x",
                   GITHUB_WORKFLOW="Elide API references", GRAAL_VERSION="25.7.0-elide.5")
        with patch.dict(os.environ, env, clear=True), patch("subprocess.run") as git, \
                patch("subprocess.check_output", side_effect=["release", ""]):
            git.return_value.returncode = 0
            options = [shlex.split(line)[1] for line in launcher["build_metadata"](Path("graal"))]
            self.assertIn("--build_metadata=COMMIT_SHA=release", options)
            self.assertIn("--build_metadata=TAG_WORKFLOW=Elide API references", options)
            self.assertIn("--build_metadata=TAG_VERSION=25.7.0-elide.5", options)
            self.assertFalse(any("BRANCH_NAME=" in flag for flag in options))

    def test_auth_is_private_and_removed_after_failure(self):
        main = launcher["main"]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            rc = work / "user.bazelrc"
            env = dict(BAZEL_REAL="/bin/bazel", BAZEL_OUTPUT_USER_ROOT=directory,
                       GRAAL_BAZEL_REMOTE="rbe", BUILDBUDDY_API_KEY="test-key", CI="true")

            def run(args, cwd):
                self.assertEqual(cwd, work)
                self.assertNotIn("BUILDBUDDY_API_KEY", os.environ)
                self.assertEqual(os.environ["USE_BAZEL_VERSION"], env["BAZEL_REAL"])
                self.assertNotIn("test-key", str(args))
                options = rc.read_text()
                self.assertNotIn("test-key", options)
                self.assertIn("build --config=remote", options)
                self.assertIn("build --config=ci", options)
                settings, self.auth = [Path(shlex.split(line)[1]) for line in options.splitlines()
                                       if line.startswith("import ")]
                defaults = settings.read_text()
                self.assertIn("build --build_metadata=VISIBILITY=PUBLIC", defaults.splitlines())
                self.assertIn("build:remote --remote_executor=grpcs://rbe.elide.dev", defaults)
                self.assertIn("build:remote --jobs=100", defaults)
                self.assertIn("x-buildbuddy-platform.use-self-hosted-executors=true", defaults)
                self.assertIn("x-buildbuddy-platform.Pool=bb-native-standard", defaults)
                self.assertIn("build:graal-cache --remote_cache=grpcs://remote.buildbuddy.io", defaults)
                self.assertNotIn("graalvm.buildbuddy.io", defaults)
                self.assertEqual(self.auth.stat().st_mode & 0o077, 0)
                self.assertEqual(self.auth.read_text().count("test-key"), 2)
                return 1

            with patch.dict(os.environ, env, clear=True), patch("subprocess.call", run), \
                    patch.dict(main.__globals__, workspace=lambda *_: work, refresh_pins=lambda *_: None,
                               build_metadata=lambda _: []):
                self.assertEqual(main(["build", "//graal:build"]), 1)
            self.assertFalse(rc.exists())
            self.assertFalse(self.auth.exists())


if __name__ == "__main__":
    unittest.main()
