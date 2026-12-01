"""Verify and publish the outputs of a successful rules_mx release qualification."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import re
import shutil
import tarfile
from urllib.parse import quote
from urllib.request import urlopen


PLATFORMS = ("linux-amd64", "linux-aarch64", "macos-aarch64", "windows-amd64")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inventory(version):
    gates = {}
    for platform in PLATFORMS:
        suffix = "zip" if platform.startswith("windows") else "tar.gz"
        for edition in ("ce", "ee"):
            name = f"graalvm-{edition}-{version}-{platform}.{suffix}"
            gates[platform, edition + "-archive"] = [("dist", name)]
    gates["linux-amd64", "llvm-backend"] = [("dist", f"graalvm-llvm-backend-{version}-linux-amd64.tar.gz")]
    for mode in ("asan", "msan", "tsan"):
        gates["linux-amd64", mode] = [("dist", f"graalvm-natives-{version}-linux-amd64-sanitizer-{mode}.tar.xz")]
    gates["release", "api-references"] = [("javadoc", f"{api}-{version}.tar.zst") for api in ("sdk", "truffle")]
    gates["release", "maven-closure"] = [("", f"maven-{version}.tar.zst")]
    return gates


def stage(inputs, destination, version, revision):
    report_file = inputs / f"release-qualification-{version}" / "qualification.json"
    report = json.loads(report_file.read_text())
    if (report["qualified"], report["version"], report["revision"]) != (True, version, revision):
        raise ValueError("Release qualification does not match the requested run")
    gates = {}
    for gate in report["gates"]:
        key = (gate["platform"], gate["gate"])
        if key in gates or gate["status"] != "passed" or gate["revision"] != revision:
            raise ValueError(f"Unexpected qualification record {key}")
        gates[key] = gate
    expected = inventory(version)
    required = set(expected)
    required.update((p, g) for p in PLATFORMS for g in ("ce-smoke", "ee-smoke", "stage-download"))
    required.update(("linux-amd64", g) for g in ("coverage", "native-coverage", "downstream-nil", "benchmark"))
    required.add(("release", "maven-consumer"))
    if missing := required - gates.keys():
        raise ValueError(f"Missing qualification records {sorted(missing)}")
    destination.mkdir()
    for key, files in expected.items():
        records = gates[key]["artifacts"]
        if sorted(item["name"] for item in records) != sorted(name for _, name in files):
            raise ValueError(f"Release inventory differs from the build for {key}")
        for directory, name in files:
            [record] = [r for r in records if r["name"] == name]
            [source] = inputs.glob("*/" + name)
            if source.stat().st_size != record["size_bytes"] or sha256(source) != record["sha256"]:
                raise ValueError(f"Invalid downloaded artifact {name}")
            if directory == "dist":
                if record not in gates[key[0], "stage-download"]["artifacts"]:
                    raise ValueError(f"Missing independently verified download for {name}")
                sidecar = source.with_name(name + ".sha256")
                if sidecar.read_text().split() != [record["sha256"], name]:
                    raise ValueError(f"Invalid checksum for {name}")
            if directory:
                target = destination / directory
                target.mkdir(exist_ok=True)
                shutil.copyfile(source, target / name)
                if directory == "dist":
                    shutil.copyfile(sidecar, target / sidecar.name)
            else:
                with tarfile.open(source) as bundle:
                    names = set()
                    for entry in bundle:
                        path = Path(entry.name)
                        if (not (entry.isfile() or entry.isdir()) or path in names or ".." in path.parts
                                or path.parts[:1] not in ((), ("org",))):
                            raise ValueError(f"Unexpected Maven repository entry {entry.name}")
                        names.add(path)
                        bundle.extract(entry, destination, filter="data")
                if not any((destination / "org").rglob("*.pom")):
                    raise ValueError("Empty Maven repository")
    shutil.copyfile(report_file, destination / "qualification.json")
    files = {str(p.relative_to(destination)): sha256(p) for p in sorted(destination.rglob("*")) if p.is_file()}
    (destination / "release-manifest.json").write_text(json.dumps(
        {"version": version, "rules_revision": revision, "graal_revision": report["graal_revision"], "sha256": files},
        indent=2, sort_keys=True) + "\n")


def publish(directory, version, client, bucket, public_base):
    manifest = directory / "release-manifest.json"
    release = json.loads(manifest.read_text())
    if release["version"] != version:
        raise ValueError("Manifest version mismatch")
    prefix = f"gvm-elide/{version}/"

    def write_and_read(item):
        name, expected = item
        path = directory / name
        if sha256(path) != expected:
            raise ValueError(f"Changed staging file {name}")
        try:
            with path.open("rb") as body:
                client.put_object(Bucket=bucket, Key=prefix + name, Body=body, IfNoneMatch="*")
        except client.exceptions.ClientError as error:
            if error.response["ResponseMetadata"]["HTTPStatusCode"] != 412:
                raise
        with urlopen(f"{public_base}/{version}/{quote(name)}", timeout=180) as response:
            actual = hashlib.file_digest(response, "sha256").hexdigest()
        if actual != expected:
            raise ValueError(f"Public bytes differ for {name}")

    # Reserve this exact manifest before creating any files in the version prefix.
    intent = directory / "release-intent.json"
    intent.write_text(json.dumps({"manifest_sha256": sha256(manifest)}, sort_keys=True) + "\n")
    write_and_read((intent.name, sha256(intent)))
    with ThreadPoolExecutor(max_workers=8) as workers:
        for _ in workers.map(write_and_read, release["sha256"].items()):
            pass
    write_and_read((manifest.name, sha256(manifest)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inputs", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--rules-revision", required=True)
    parser.add_argument("--r2-account")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+-elide\.[0-9]+", args.version):
        parser.error("Invalid release version")
    stage(args.inputs, args.output, args.version, args.rules_revision)
    if args.r2_account:
        import boto3
        client = boto3.client("s3", region_name="auto", endpoint_url=f"https://{args.r2_account}.r2.cloudflarestorage.com")
        publish(args.output, args.version, client, "elide-maven", "https://maven.elide.dev/gvm-elide")


if __name__ == "__main__":
    main()
