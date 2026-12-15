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
    def test_automatic_profile(self):
        for system, arch, profile in (
            ("Linux", "x86_64", "buildbuddy-rbe"),
            ("Linux", "aarch64", "buildbuddy"),
            ("Darwin", "arm64", "buildbuddy"),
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

    def test_auth_is_private_and_removed_after_failure(self):
        main = launcher["main"]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            rc = work / "user.bazelrc"
            env = dict(BAZEL_REAL="/bin/bazel", BAZEL_OUTPUT_USER_ROOT=directory,
                       GRAAL_BAZEL_REMOTE="rbe", BUILDBUDDY_API_KEY="test-key")

            def run(args, cwd):
                self.assertEqual(cwd, work)
                self.assertNotIn("BUILDBUDDY_API_KEY", os.environ)
                self.assertEqual(os.environ["USE_BAZEL_VERSION"], env["BAZEL_REAL"])
                self.assertNotIn("test-key", str(args))
                options = rc.read_text()
                self.assertNotIn("test-key", options)
                self.assertIn("build --config=buildbuddy-rbe", options)
                self.assertIn("build --config=rbc", options)
                self.assertIn("build --remote_download_outputs=toplevel", options)
                import_line = next(line for line in options.splitlines() if line.startswith("import "))
                self.auth = Path(shlex.split(import_line)[1])
                self.assertEqual(self.auth.stat().st_mode & 0o077, 0)
                self.assertEqual(self.auth.read_text().count("test-key"), 2)
                return 1

            with patch.dict(os.environ, env, clear=True), patch("subprocess.call", run), \
                    patch.dict(main.__globals__, workspace=lambda *_: work, refresh_pins=lambda *_: None):
                self.assertEqual(main(["build", "//graal:build"]), 1)
            self.assertFalse(rc.exists())
            self.assertFalse(self.auth.exists())


if __name__ == "__main__":
    unittest.main()
