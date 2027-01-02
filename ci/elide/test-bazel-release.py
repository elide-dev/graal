"""Exercise release bundle handling without downloading a toolchain."""
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from zipfile import ZipFile

import natives

release = runpy.run_path(str(Path(__file__).with_name("bazel-release.py")))


class EnvironmentTest(unittest.TestCase):
    def test_graph_export_environment(self):
        env = {"SVM_LTO_CC": "aarch64-clang", "SVM_LTO_MUSL_CC": "aarch64-musl-clang",
               "MX_ALT_OUTPUT_ROOT": "mxbuild", "PYTHONUTF8": "0", "GRAAL_BAZEL_REMOTE": "rbe"}
        release["configure_environment"](env)
        self.assertEqual(env, {"PYTHONUTF8": "1", "GRAAL_BAZEL_REMOTE": "rbe"})


class BundleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.output = Path(temp.name) / "out"
        self.bundle = Path(temp.name) / "bundle.zip"

    def write(self, platform, omit=None, extra=None):
        with ZipFile(self.bundle, "w") as archive:
            archive.writestr("release.json", json.dumps(dict(platform=platform, version="version")))
            for artifact, (_, prefix) in natives.ARTIFACTS.items():
                if artifact != omit:
                    archive.writestr(artifact + "/" + natives.subtree(prefix, platform) + "files", artifact)
            if extra:
                archive.writestr(extra, "unexpected")

    def test_all_platforms(self):
        for platform in natives.PLATFORMS:
            with self.subTest(platform=platform):
                self.write(platform)
                dest = self.output / platform
                release["unpack"](self.bundle, dest, platform, "version")
                for artifact, (_, prefix) in natives.ARTIFACTS.items():
                    self.assertEqual((dest / artifact / natives.subtree(prefix, platform) / "files").read_text(),
                                     artifact)

    def test_wrong_release(self):
        self.write("linux-amd64")
        for platform, version in [("windows-amd64", "version"), ("linux-amd64", "other")]:
            with self.assertRaises(ValueError):
                release["unpack"](self.bundle, self.output, platform, version)
        self.assertFalse(self.output.exists())

    def test_missing_resources(self):
        self.write("linux-amd64", omit="python-resources")
        with self.assertRaisesRegex(ValueError, "python-resources"):
            release["unpack"](self.bundle, self.output, "linux-amd64", "version")

    def test_invalid_path(self):
        self.write("linux-amd64", extra="python-resources/META-INF/resources/linux/amd64/../escape")
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            release["unpack"](self.bundle, self.output, "linux-amd64", "version")


if __name__ == "__main__":
    unittest.main()
