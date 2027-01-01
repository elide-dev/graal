"""Exercise dry-run selection, exact-file promotion and public revalidation offline."""

import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch


release = runpy.run_path(str(Path(__file__).with_name("release-candidate.py")))
VERSION = "25.7.0-elide.21"
REPO = "elide-dev/graal"
SHA = "ab" * 20
TAG = f"gvm-elide-{VERSION}-dryrun"


class CandidateTest(unittest.TestCase):
    def setUp(self):
        self.run_info = dict(id=42, run_attempt=2, head_branch=TAG, head_sha=SHA, event="push",
                             path=release["WORKFLOW"], repository=dict(full_name=REPO),
                             head_repository=dict(full_name=REPO), status="completed",
                             conclusion="success", html_url="https://example.com/run/42")
        self.artifact = dict(name=f"release-{VERSION}-2", expired=False)

    def select(self):
        def get(path):
            if path.startswith("actions/workflows/"):
                self.assertIn("head_sha=" + SHA, path)
                return {"workflow_runs": [self.run_info]}
            self.assertTrue(path.startswith("actions/runs/42/artifacts"))
            return {"artifacts": [self.artifact]}

        return release["candidate"](VERSION, SHA, REPO, get)

    def test_select_only_matching_release(self):
        self.assertEqual((42, 2), self.select())
        for key, value in (("head_sha", "cd" * 20), ("head_branch", TAG[:-1]), ("event", "workflow_dispatch"),
                           ("path", "other.yml"), ("repository", {"full_name": "other/repo"}),
                           ("head_repository", {"full_name": "other/repo"})):
            with self.subTest(key=key), patch.dict(self.run_info, {key: value}):
                self.assertIsNone(self.select())

    def test_missing_or_expired_artifact_requires_build(self):
        for change in (dict(expired=True), dict(name=f"release-{VERSION}-1")):
            with patch.dict(self.artifact, change):
                self.assertIsNone(self.select())

    def test_failed_or_incomplete_run_blocks_promotion(self):
        for change in (dict(status="in_progress", conclusion=None), dict(conclusion="failure"),
                       dict(conclusion="cancelled")):
            with patch.dict(self.run_info, change), self.assertRaises(ValueError):
                self.select()

    def test_promote_and_verify_public_bytes(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {
            "GITHUB_REPOSITORY": REPO, "GITHUB_REF": f"refs/tags/{TAG}", "GITHUB_SHA": SHA,
            "GITHUB_RUN_ID": "42", "GITHUB_RUN_ATTEMPT": "2",
        }):
            root = Path(tmp)
            stage = root / "stage"
            for prefix in ("", "graaljs/", "graalpython/", "replay/"):
                pom = stage / prefix / VERSION / "org" / f"sample-{VERSION}.pom"
                pom.parent.mkdir(parents=True)
                pom.write_bytes(b"pom")
            sdk = stage / VERSION / "dist" / f"graalvm-ce-{VERSION}-linux-amd64.tar.gz"
            sdk.parent.mkdir()
            sdk.write_bytes(b"archive")
            release["seal"](stage, VERSION)
            os.environ["GITHUB_REF"] = f"refs/tags/gvm-elide-{VERSION}"
            verify = release["verify"]
            verify(stage, VERSION, 42, 2)
            for run, attempt in ((43, 2), (42, 1)):
                with self.assertRaises(ValueError):
                    verify(stage, VERSION, run, attempt)
            with patch.dict(os.environ, GITHUB_SHA="cd" * 20), self.assertRaises(ValueError):
                verify(stage, VERSION, 42, 2)
            extra = stage / VERSION / "extra"
            extra.write_bytes(b"unexpected")
            with self.assertRaises(ValueError):
                verify(stage, VERSION, 42, 2)
            extra.unlink()
            local = root / "download"
            local.mkdir()
            manifest = release["MANIFEST"]
            (local / manifest).write_bytes((stage / manifest).read_bytes())
            fetch = release["fetch"]
            fetch(local, VERSION, "linux-amd64", stage.as_uri())
            self.assertEqual((local / sdk.relative_to(stage)).read_bytes(), sdk.read_bytes())
            sdk.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                verify(stage, VERSION, 42, 2)
            with self.assertRaises(ValueError):
                fetch(local, VERSION, "linux-amd64", stage.as_uri())
            pom.unlink()
            with self.assertRaisesRegex(ValueError, "Missing Maven repository"):
                verify(stage, VERSION, 42, 2)


if __name__ == "__main__":
    unittest.main()
