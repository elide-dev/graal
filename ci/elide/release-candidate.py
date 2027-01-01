"""Select a successful dry run, seal its four final repositories, or verify them before promotion."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.request import Request, urlopen


WORKFLOW = ".github/workflows/elide-release.yml"
MANIFEST = "release-manifest.json"


def candidate(version, revision, repository, get):
    """Only the exact dry-run tag in this repository can supply a publication."""
    tag = f"gvm-elide-{version}-dryrun"
    path = f"actions/workflows/elide-release.yml/runs?event=push&head_sha={revision}&per_page=100"
    for run in get(path)["workflow_runs"]:
        if (run["head_branch"] != tag or run["head_sha"] != revision or run["event"] != "push"
                or run["path"] != WORKFLOW or run["repository"]["full_name"] != repository
                or run["head_repository"]["full_name"] != repository):
            continue
        if run["status"] != "completed" or run["conclusion"] != "success":
            raise ValueError(f"Dry run {run['html_url']} is {run['conclusion'] or run['status']}")
        name = f"release-{version}-{run['run_attempt']}"
        artifacts = get(f"actions/runs/{run['id']}/artifacts?name={name}")["artifacts"]
        for artifact in artifacts:
            if artifact["name"] == name and not artifact["expired"]:
                return run["id"], run["run_attempt"]
        # Expired artifacts and older workflows without a sealed candidate require a full build.
        break
    return None


def api(path):
    url = f"{os.environ['GITHUB_API_URL']}/repos/{os.environ['GITHUB_REPOSITORY']}/{path}"
    request = Request(url, headers={"Authorization": "Bearer " + os.environ["GH_TOKEN"]})
    with urlopen(request, timeout=30) as response:
        return json.load(response)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def inventory(stage, version):
    files = {}
    for path in sorted(stage.rglob("*")):
        if path.is_symlink():
            raise ValueError(f"Unexpected symlink in release: {path}")
        if path.is_file() and path != stage / MANIFEST:
            files[path.relative_to(stage).as_posix()] = sha256(path)
    for prefix in (version, f"graaljs/{version}", f"graalpython/{version}", f"replay/{version}"):
        if not any(name.startswith(prefix + "/org/") and name.endswith(".pom") for name in files):
            raise ValueError(f"Missing Maven repository: {prefix}")
    return files


def provenance(version, run, attempt):
    return {
        "version": version, "revision": os.environ["GITHUB_SHA"],
        "repository": os.environ["GITHUB_REPOSITORY"], "ref": os.environ["GITHUB_REF"],
        "run": str(run), "attempt": str(attempt),
    }


def seal(stage, version):
    data = provenance(version, os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"])
    data["files"] = inventory(stage, version)
    (stage / MANIFEST).write_text(json.dumps(data, indent=2) + "\n")


def verify(stage, version, run, attempt):
    expected = provenance(version, run, attempt)
    expected["ref"] = f"refs/tags/gvm-elide-{version}-dryrun"
    expected["files"] = inventory(stage, version)
    if json.loads((stage / MANIFEST).read_text()) != expected:
        raise ValueError("Candidate identity or file checksums differ from the dry run")


def fetch(stage, version, platform, base):
    """Fetch the published SDKs and guest inputs, pinned to the build's own manifest."""
    manifest = json.loads((stage / MANIFEST).read_text())
    if manifest["revision"] != os.environ["GITHUB_SHA"] or manifest["version"] != version:
        raise ValueError("Unexpected release manifest")
    for name, digest in manifest["files"].items():
        path = Path(name)
        if path.is_absolute() or ".." in path.parts:
            raise ValueError(f"Invalid release path: {name}")
        sdk = (name.startswith(version + "/dist/graalvm-") and name.endswith(platform + ".tar.gz")
               and path.name.startswith(("graalvm-ce-", "graalvm-ee-", "graalvm-llvm-backend-")))
        guest = (platform == "linux-amd64" and name.startswith(version + "/org/")
                 and name.endswith((version + ".jar", version + ".pom")))
        if sdk or guest:
            target = stage / path
            target.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run(["curl", "-fsSL", "--retry", "4", "--retry-all-errors",
                            f"{base}/{name}", "-o", str(target)], check=True)
            if sha256(target) != digest:
                raise ValueError(f"Published file differs from release manifest: {name}")


def main(command, version):
    stage = Path("stage")
    if command == "find":
        result = candidate(version, os.environ["GITHUB_SHA"], os.environ["GITHUB_REPOSITORY"], api)
        if result:
            run, attempt = result
            with open(os.environ["GITHUB_OUTPUT"], "a") as output:
                print(f"run={run}\nattempt={attempt}", file=output)
            note = f"Promoting validated dry run {run}, attempt {attempt} at {os.environ['GITHUB_SHA']}."
        else:
            note = "No matching dry-run artifact. Building from source."
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print(note, file=summary)
    elif command == "seal":
        seal(stage, version)
    elif command == "verify":
        verify(stage, version, os.environ["SOURCE_RUN"], os.environ["SOURCE_ATTEMPT"])
    elif command == "fetch":
        fetch(stage, version, os.environ["PLATFORM"], os.environ["PUBLIC_BASE"])
    else:
        raise ValueError(command)


if __name__ == "__main__":
    main(*sys.argv[1:])
