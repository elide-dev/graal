"""Publish the qualified GraalVM assets to a retryable GitHub release."""

import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def gh(*args):
    return subprocess.check_output(["gh", *args], text=True).strip()


def publish(stage):
    manifest = json.loads((stage / "release-manifest.json").read_text())
    version, revision = manifest["version"], manifest["graal_revision"]
    tag = "gvm-elide-" + version
    names = [p for directory in ("dist", "javadoc") for p in (stage / directory).iterdir()]
    names.extend([stage / "qualification.json", stage / "release-manifest.json"])
    if len({path.name for path in names}) != len(names):
        raise ValueError("Release assets must have unique names")
    with (stage / "release-manifest.json").open("rb") as stream:
        manifest_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    expected = {p.name: manifest["sha256"][str(p.relative_to(stage))] for p in names if p.name != "release-manifest.json"}
    expected["release-manifest.json"] = manifest_hash
    repo = "elide-dev/graal"
    # List drafts as well as published releases. A failed lookup must never imply
    # that it is safe to create another release.
    releases = gh("api", "--paginate", "repos/" + repo + "/releases?per_page=100", "--jq", ".[].tag_name").splitlines()
    existing_tag = subprocess.check_output(["git", "ls-remote", "--tags", "origin", "refs/tags/" + tag], text=True)
    if existing_tag and gh("api", f"repos/{repo}/commits/{tag}", "--jq", ".sha") != revision:
        raise ValueError(f"{tag} already identifies a different Graal revision")
    if tag not in releases:
        notes = f"Built from {revision} with rules_mx {manifest['rules_revision']}. Maven repository: https://maven.elide.dev/gvm-elide/{version}/"
        gh("release", "create", tag, "-R", repo, "--draft", "--target", revision, "--title", "Elide GraalVM " + version, "--notes", notes)
    info = json.loads(gh("release", "view", tag, "-R", repo, "--json", "isDraft,targetCommitish,assets"))
    if not existing_tag and info["targetCommitish"] != revision:
        raise ValueError("Existing draft targets a different revision")
    current = {asset["name"]: asset["digest"] for asset in info["assets"]}
    if current.keys() - expected.keys():
        raise ValueError("Unexpected assets already present on the release")
    for path in names:
        if path.name in current:
            if current[path.name] != "sha256:" + expected[path.name]:
                raise ValueError(f"Existing asset differs for {path.name}")
        elif info["isDraft"]:
            gh("release", "upload", tag, "-R", repo, str(path))
        else:
            raise ValueError(f"Published release is missing {path.name}")
    with tempfile.TemporaryDirectory() as work:
        for path in names:
            output = Path(work) / path.name
            gh("release", "download", tag, "-R", repo, "--pattern", path.name, "--dir", work)
            with output.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != expected[path.name]:
                    raise ValueError(f"GitHub download differs for {path.name}")
            output.unlink()
    if info["isDraft"]:
        gh("release", "edit", tag, "-R", repo, "--draft=false")
    if gh("api", f"repos/{repo}/commits/{tag}", "--jq", ".sha") != revision:
        raise ValueError(f"Published tag differs from the qualified Graal revision")


if __name__ == "__main__":
    publish(Path(sys.argv[1]))
