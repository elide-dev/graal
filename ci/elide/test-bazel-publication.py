"""Exercise resumable GitHub publication without changing a public release."""

import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch


class GitHubReleaseTest(unittest.TestCase):
    def test_interrupted_upload_retries_through_verified_publication(self):
        implementation = runpy.run_path(str(Path(__file__).with_name("publish-github-release.py")))
        publish = implementation["publish"]
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory)
            for folder in ("dist", "javadoc"):
                (stage / folder).mkdir()
                (stage / folder / folder).write_bytes(folder.encode())
            (stage / "qualification.json").write_text("{}")
            assets = {str(p.relative_to(stage)): hashlib.sha256(p.read_bytes()).hexdigest()
                      for p in stage.rglob("*") if p.is_file()}
            revision = "ab" * 20
            tag = "gvm-elide-25.6.0-elide.6"
            (stage / "release-manifest.json").write_text(json.dumps({
                "version": "25.6.0-elide.6", "graal_revision": revision, "rules_revision": "cd" * 20,
                "sha256": assets,
            }))
            uploaded = {}
            release = {}
            interrupted = False

            def gh(*args):
                nonlocal interrupted
                if args[:2] == ("api", "--paginate"):
                    return tag if release else ""
                if args[:2] == ("release", "create"):
                    self.assertFalse(release)
                    release.update(isDraft=True, targetCommitish=revision)
                elif args[:2] == ("release", "view"):
                    return json.dumps(dict(release, assets=[
                        {"name": name, "digest": "sha256:" + hashlib.sha256(data).hexdigest()}
                        for name, data in uploaded.items()
                    ]))
                elif args[:2] == ("release", "upload"):
                    file = Path(args[-1])
                    if uploaded and not interrupted:
                        interrupted = True
                        raise OSError("connection interrupted")
                    self.assertNotIn(file.name, uploaded)
                    uploaded[file.name] = file.read_bytes()
                elif args[:2] == ("release", "download"):
                    name = args[args.index("--pattern") + 1]
                    (Path(args[-1]) / name).write_bytes(uploaded[name])
                elif args[:2] == ("release", "edit"):
                    release["isDraft"] = False
                elif args[0] == "api" and "/commits/" in args[1]:
                    return revision
                else:
                    self.fail(f"Unexpected command {args}")

            with patch.dict(publish.__globals__, gh=gh), patch("subprocess.check_output", return_value=""):
                with self.assertRaisesRegex(OSError, "interrupted"):
                    publish(stage)
                self.assertTrue(release["isDraft"])
                publish(stage)
                self.assertFalse(release["isDraft"])
                publish(stage)
                uploaded["dist"] = b"changed"
                with self.assertRaisesRegex(ValueError, "Existing asset differs"):
                    publish(stage)


if __name__ == "__main__":
    unittest.main()
