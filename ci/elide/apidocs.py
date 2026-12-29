#!/usr/bin/env python3
"""Elide GraalVM API reference: javadoc jars and the versioned site, rendered by elide-dev/doclet.

  apidocs.py jars  --repo <maven-repo> --version <v> --doclet <elide-doclet.jar> --out <dir> [...]
  apidocs.py fetch --maven-url <url> --version <v> --out <dir> [--module ...]
  apidocs.py fetch-site --out <dir> [--url https://graalvm.elide.help] [--skip <v>]
  apidocs.py site  --out <dir> --doclet <jar> [--archive-out <dir>] <v>=<modules-dir> [<v>=<modules-dir> ...]

`jars` regenerates every real `-javadoc.jar` that `mx maven-deploy` wrote into a Maven repository
directory with the doclet: same packages (mx's element-list), sources from the artifact's
`-sources.jar`, classpath from the repository's jars. It replaces the jar and its checksums, and
keeps each rendered site under `--out/<artifactId>` for the catalog. An artifact the doclet cannot
document keeps mx's standard javadoc jar, with a warning; `--strict` makes that an error.

`fetch` downloads the javadoc jars of the catalog modules of a published release from the Elide
Maven repository and unpacks the ones the doclet rendered (they carry api.json).

`fetch-site` downloads every version the live catalog lists (versions.json) from the catalog's
archive in R2 (or the catalog's own _archive/<v>.tar.gz), falling back to `fetch`, and prints VERSION=DIR lines for `site`.

`site` builds the versioned catalog (dev.elide.apidocs.render.Catalog) from per-version module
directories, newest version first.

Needs JDK 25 (javadoc, jar) and Node.js or Bun on PATH.
"""

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
THEME = os.path.join(HERE, "apidocs", "theme.json")
SITE_URL = "https://graalvm.elide.help"
JDK_API = "https://docs.oracle.com/en/java/javase/25/docs/api/"

# The modules of the public site, as Oracle publishes GraalVM's API reference (SDK and Truffle),
# in catalog order: module id -> groupId:artifactId.
SITE_MODULES = {
    "polyglot": "org.graalvm.polyglot:polyglot",
    "collections": "org.graalvm.sdk:collections",
    "word": "org.graalvm.sdk:word",
    "nativeimage": "org.graalvm.sdk:nativeimage",
    "webimage-preview": "org.graalvm.sdk:webimage-preview",
    "polyglot-tck": "org.graalvm.sdk:polyglot-tck",
    "truffle-api": "org.graalvm.truffle:truffle-api",
    "truffle-nfi": "org.graalvm.truffle:truffle-nfi",
    "truffle-tck": "org.graalvm.truffle:truffle-tck",
}

POM = "{http://maven.apache.org/POM/4.0.0}"
ASSET_LIMIT = 25 * 1024 * 1024
# Each version's rendered modules, as input for later catalog builds: objects in the R2 bucket
# behind static.elideusercontent.com (elide-userdata-public, prefix graalvm/apidocs-archive).
ARCHIVE_URL = "https://static.elideusercontent.com/graalvm/apidocs-archive"


# Python's default User-Agent (Python-urllib/<version>) gets HTTP 403 from Cloudflare's bot
# protection on graalvm.elide.help, so every request names this client instead.
USER_AGENT = "elide-apidocs/1.0"


def urlopen(url, timeout, method="GET"):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT}, method=method)
    return urllib.request.urlopen(request, timeout=timeout)


def log(message):
    print(message, flush=True)


def warn(message):
    if os.environ.get("GITHUB_ACTIONS"):
        print(f"::warning::{message}", flush=True)
    else:
        print(f"warning: {message}", file=sys.stderr, flush=True)


def rehash(path):
    """Rewrites the checksum files Maven deployed next to path."""
    data = open(path, "rb").read()
    for algo in ("md5", "sha1", "sha256", "sha512"):
        sidecar = f"{path}.{algo}"
        if algo in ("md5", "sha1") or os.path.exists(sidecar):
            with open(sidecar, "w") as f:
                f.write(hashlib.new(algo, data).hexdigest())


class Artifact:
    def __init__(self, repo, pom, version):
        self.dir = os.path.dirname(pom)
        root = ET.parse(pom).getroot()
        self.group = root.findtext(f"{POM}groupId") or root.findtext(f"{POM}parent/{POM}groupId")
        self.artifact = root.findtext(f"{POM}artifactId")
        self.version = version
        self.deps = [
            (d.findtext(f"{POM}groupId"), d.findtext(f"{POM}artifactId"))
            for d in root.iter(f"{POM}dependency")
        ]
        self.external = [
            (d.findtext(f"{POM}groupId"), d.findtext(f"{POM}artifactId"), d.findtext(f"{POM}version"))
            for d in root.iter(f"{POM}dependency")
            if d.findtext(f"{POM}scope") in (None, "compile", "runtime", "provided")
            and d.findtext(f"{POM}optional") != "true"
        ]
        base = os.path.join(self.dir, f"{self.artifact}-{version}")
        self.jar = base + ".jar"
        self.sources = base + "-sources.jar"
        self.javadoc = base + "-javadoc.jar"

    @property
    def key(self):
        return f"{self.group}:{self.artifact}"

    def packages(self):
        """The packages mx documented, from its javadoc jar; empty for a placeholder jar."""
        if not (os.path.exists(self.javadoc) and os.path.exists(self.sources)):
            return []
        with zipfile.ZipFile(self.javadoc) as z:
            names = set(z.namelist())
            listing = "element-list" if "element-list" in names else "package-list" if "package-list" in names else None
            if listing is None:
                return []
            lines = z.read(listing).decode("utf-8").splitlines()
        return [line.strip() for line in lines if line.strip() and not line.startswith("module:")]


def artifacts(repo, version):
    found = {}
    for dirpath, _, files in os.walk(repo):
        for name in files:
            if name.endswith(f"-{version}.pom"):
                a = Artifact(repo, os.path.join(dirpath, name), version)
                if os.path.exists(a.jar):
                    found[a.key] = a
    return found


def ordered(found, selected):
    """selected in dependency order, so each site can link to the sites of its dependencies."""
    result, seen = [], set()

    def visit(key):
        if key in seen:
            return
        seen.add(key)
        for dep in found[key].deps:
            dep_key = f"{dep[0]}:{dep[1]}"
            if dep_key in selected:
                visit(dep_key)
        result.append(found[key])

    for key in sorted(selected):
        visit(key)
    return result


def external_jars(found, central, cache):
    """Jars of the direct dependencies that are not in the repository, from Maven Central: javadoc
    needs them to resolve the documented sources."""
    os.makedirs(cache, exist_ok=True)
    present = {(a.group, a.artifact) for a in found.values()}
    wanted = sorted({d for a in found.values() for d in a.external if (d[0], d[1]) not in present})
    jars = []
    for group, artifact, version in wanted:
        if not version or "$" in version:
            continue
        url = f"{central.rstrip('/')}/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.jar"
        jar = os.path.join(cache, f"{group}.{artifact}-{version}.jar")
        if not os.path.exists(jar):
            try:
                with urlopen(url, timeout=120) as r, open(jar + ".part", "wb") as f:
                    shutil.copyfileobj(r, f)
                os.replace(jar + ".part", jar)
            except urllib.error.URLError as e:
                log(f"no jar for {group}:{artifact}:{version} ({e}); not on the classpath")
                continue
        jars.append(jar)
    return jars


def jdk_packages(java_home):
    """JDK package -> module, from the runtime image."""
    out = subprocess.run(
        [os.path.join(java_home, "bin", "jimage"), "list", os.path.join(java_home, "lib", "modules")],
        check=True, capture_output=True, text=True).stdout
    packages, module = {}, None
    for line in out.splitlines():
        if line.startswith("Module: "):
            module = line.split(": ", 1)[1].strip()
        elif module and line.strip().endswith(".class"):
            pkg = os.path.dirname(line.strip()).replace("/", ".")
            if pkg and not pkg.startswith("META-INF"):
                packages.setdefault(pkg, module)
    return packages


def module_args(source_dir, jdk):
    """--add-exports for the concealed JDK packages the sources import, as mx passes them."""
    imported = set()
    pattern = re.compile(r"^\s*import\s+(?:static\s+)?([a-zA-Z0-9_.]+)\.[A-Za-z0-9_*]+\s*;", re.M)
    for dirpath, _, files in os.walk(source_dir):
        for name in files:
            if name.endswith(".java"):
                with open(os.path.join(dirpath, name), encoding="utf-8", errors="replace") as f:
                    for match in pattern.finditer(f.read()):
                        name_parts = match.group(1).split(".")
                        # An import of a nested type names its owner; try each prefix.
                        for i in range(len(name_parts), 0, -1):
                            pkg = ".".join(name_parts[:i])
                            if pkg in jdk:
                                imported.add(pkg)
                                break
    excluded = {"jdk.graal.compiler", "jdk.graal.compiler.management",
                "jdk.internal.vm.compiler", "jdk.internal.vm.compiler.management"}
    modules = sorted({m for m in jdk.values() if m not in excluded})
    args = ["--limit-modules", ",".join(modules)]
    for pkg in sorted(imported):
        module = jdk[pkg]
        if module in excluded or pkg.startswith("java."):
            continue
        args += ["--add-exports", f"{module}/{pkg}=ALL-UNNAMED", "--add-modules", module]
    return args


def theme_for(base_theme, module_url, work):
    with open(base_theme) as f:
        theme = json.load(f)
    if module_url:
        theme["baseUrl"] = module_url
    path = os.path.join(work, "theme.json")
    with open(path, "w") as f:
        json.dump(theme, f)
    return path


def render(a, packages, args, jdk, classpath, sites, linkable):
    """Renders one artifact's site into args.out/<artifactId>; returns its directory or None."""
    out = os.path.join(args.out, a.artifact)
    if os.path.exists(out):
        shutil.rmtree(out)
    work = tempfile.mkdtemp(prefix=f"apidocs-{a.artifact}-", dir=args.work)
    try:
        src = os.path.join(work, "src")
        with zipfile.ZipFile(a.sources) as z:
            z.extractall(src)
        # Unnamed-module mode, like mx: a module descriptor at the root would switch javadoc to
        # module mode.
        for name in ("module-info.java",):
            if os.path.exists(os.path.join(src, name)):
                os.remove(os.path.join(src, name))
        module_url = f"{args.site_url}/{args.version}/api/{a.artifact}/" if args.site_url else None
        cmd = [
            os.path.join(args.java_home, "bin", "javadoc"), "-J-Xmx3g", "-quiet", "-notimestamp",
            "-encoding", "UTF-8", "-XDignore.symbol.file",
            "-doclet", "dev.elide.doclet.ElideDoclet", "-docletpath", args.doclet,
            "-d", out, "--module-name", a.artifact, "--module-version", args.version,
            "--theme", theme_for(args.theme, module_url, work),
            "--problems", args.problems,
            "-sourcepath", src, "-classpath", classpath,
        ]
        if args.signature_formatter:
            cmd += ["--signature-formatter", args.signature_formatter]
        if args.source_ref:
            cmd += ["--source-ref", args.source_ref]
        if args.snippet_path:
            cmd += ["--snippet-path", args.snippet_path]
        if args.jdk_link:
            cmd += ["-link", args.jdk_link]
        for dep in a.deps:
            dep_key = f"{dep[0]}:{dep[1]}"
            if dep_key in sites and args.site_url and dep_key in linkable:
                cmd += ["-linkoffline", f"{args.site_url}/{args.version}/api/{dep[1]}/", sites[dep_key]]
        cmd += module_args(src, jdk)
        cmd += packages
        result = subprocess.run(cmd, capture_output=True, text=True)
        noise = [l for l in (result.stdout + result.stderr).splitlines() if l.strip()]
        if result.returncode != 0 or not os.path.exists(os.path.join(out, "api.json")):
            warn(f"{a.key}: the doclet failed (exit {result.returncode}); keeping mx's javadoc jar")
            for line in noise[-40:]:
                print(f"  {line}", file=sys.stderr)
            return None
        problems = sum(1 for l in noise if "warning" in l)
        log(f"{a.key}: {len(packages)} packages, {problems} warnings")
        if args.verbose:
            for line in noise:
                print(f"  {line}")
        return out
    finally:
        shutil.rmtree(work, ignore_errors=True)


def write_jar(site, jar):
    tmp = jar + ".tmp"
    with zipfile.ZipFile(tmp, "w", compression=zipfile.ZIP_DEFLATED) as z:
        for dirpath, dirs, files in os.walk(site):
            dirs.sort()
            for name in sorted(files):
                path = os.path.join(dirpath, name)
                arc = os.path.relpath(path, site).replace(os.sep, "/")
                info = zipfile.ZipInfo(arc, date_time=(1980, 2, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o644 << 16
                with open(path, "rb") as f:
                    z.writestr(info, f.read())
    os.replace(tmp, jar)
    rehash(jar)


def cmd_jars(args):
    args.repo = os.path.abspath(args.repo)
    args.out = os.path.abspath(args.out)
    args.doclet = os.path.abspath(args.doclet)
    os.makedirs(args.out, exist_ok=True)
    if args.work:
        os.makedirs(args.work, exist_ok=True)
    found = artifacts(args.repo, args.version)
    documented = {k: a.packages() for k, a in found.items()}
    documented = {k: p for k, p in documented.items() if p}
    if args.only:
        wanted = set(args.only.split(","))
        documented = {k: p for k, p in documented.items() if k in wanted or k.split(":")[1] in wanted}
    if not documented:
        sys.exit(f"no javadoc jars with packages for {args.version} in {args.repo}")
    log(f"{len(documented)} javadoc jars to render with {os.path.basename(args.doclet)}")
    jdk = jdk_packages(args.java_home)
    external = external_jars(found, args.maven_central, os.path.join(args.work or tempfile.gettempdir(), "apidocs-dependencies"))
    classpath = os.pathsep.join(sorted(a.jar for a in found.values()) + external)
    sites, failed = {}, []
    linkable = set(documented)
    for a in ordered(found, set(documented)):
        site = render(a, documented[a.key], args, jdk, classpath, sites, linkable)
        if site is None:
            failed.append(a.key)
            continue
        sites[a.key] = site
        if not args.no_replace:
            write_jar(site, a.javadoc)
    log(f"rendered {len(sites)} javadoc jars into {args.out}")
    if failed:
        message = f"kept mx's javadoc jar for {len(failed)}: {', '.join(failed)}"
        if args.strict:
            sys.exit(message)
        warn(message)
    manifest = {a.split(":")[1]: os.path.relpath(s, args.out) for a, s in sites.items()}
    with open(os.path.join(args.out, "modules.json"), "w") as f:
        json.dump(manifest, f, indent=2, sort_keys=True)


def cmd_fetch(args):
    out = os.path.abspath(args.out)
    os.makedirs(out, exist_ok=True)
    modules = args.module or list(SITE_MODULES)
    fetched = {}
    for module in modules:
        group, artifact = SITE_MODULES[module].split(":")
        url = (f"{args.maven_url.rstrip('/')}/{args.version}/{group.replace('.', '/')}/{artifact}/"
               f"{args.version}/{artifact}-{args.version}-javadoc.jar")
        jar = os.path.join(out, f"{artifact}.jar")
        try:
            with urlopen(url, timeout=120) as r, open(jar, "wb") as f:
                shutil.copyfileobj(r, f)
        except urllib.error.HTTPError as e:
            warn(f"{module}: {url}: HTTP {e.code}")
            continue
        with zipfile.ZipFile(jar) as z:
            if "api.json" not in z.namelist():
                log(f"{module}: {args.version} has a standard javadoc jar; skipped")
                os.remove(jar)
                continue
            z.extractall(os.path.join(out, artifact))
        os.remove(jar)
        fetched[artifact] = artifact
    with open(os.path.join(out, "modules.json"), "w") as f:
        json.dump(fetched, f, indent=2, sort_keys=True)
    log(f"{args.version}: {len(fetched)} modules in {out}")


def download(url, path):
    with urlopen(url, timeout=300) as r, open(path, "wb") as f:
        shutil.copyfileobj(r, f)


def published(url):
    try:
        with urlopen(url, timeout=60, method="HEAD"):
            return True
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return False
        raise


def cmd_fetch_site(args):
    """Each version the live catalog lists, from its archive, else from the Maven javadoc jars."""
    out = os.path.abspath(args.out)
    os.makedirs(out, exist_ok=True)
    try:
        with urlopen(f"{args.url.rstrip('/')}/versions.json", timeout=60) as r:
            listed = [v["id"] for v in json.load(r)["versions"]]
    except urllib.error.URLError as e:
        # Losing the history silently would drop every older version from the catalog.
        if not args.bootstrap:
            sys.exit(f"cannot read {args.url}/versions.json ({e}); pass --bootstrap for a first deployment")
        warn(f"no catalog at {args.url} ({e}); starting a new one")
        listed = []
    specs = []
    for version in listed:
        if version in (args.skip or []):
            continue
        target = os.path.join(out, version)
        archive = os.path.join(out, f"{version}.tar.gz")
        try:
            try:
                download(f"{args.archive_url.rstrip('/')}/{version}.tar.gz", archive)
            except urllib.error.HTTPError:
                # Versions published before the archives moved to R2 are still on the site.
                download(f"{args.url.rstrip('/')}/_archive/{version}.tar.gz", archive)
            with tarfile.open(archive) as tar:
                tar.extractall(target, filter="data")
            os.remove(archive)
        except urllib.error.HTTPError:
            warn(f"{version}: no archive on {args.archive_url} or {args.url}; trying the Maven javadoc jars")
            cmd_fetch(argparse.Namespace(maven_url=args.maven_url, version=version, out=target, module=None))
        with open(os.path.join(target, "modules.json")) as f:
            if json.load(f):
                specs.append(f"{version}={target}")
    print("\n".join(specs))
    if args.list:
        with open(args.list, "w") as f:
            f.write("\n".join(specs) + ("\n" if specs else ""))


def version_key(v):
    return [int(x) if x.isdigit() else x for x in re.split(r"[.-]", v)]


def cmd_site(args):
    versions = []
    for spec in args.versions:
        version, _, directory = spec.partition("=")
        directory = os.path.abspath(directory)
        with open(os.path.join(directory, "modules.json")) as f:
            available = json.load(f)
        modules = {}
        for module, coordinate in SITE_MODULES.items():
            artifact = coordinate.split(":")[1]
            if artifact in available:
                modules[module] = os.path.join(directory, available[artifact])
        if not modules:
            sys.exit(f"{version}: none of the site modules in {directory}")
        versions.append({"id": version, "modules": modules})
    versions.sort(key=lambda v: version_key(v["id"]), reverse=True)
    manifest = {"title": args.title, "latest": args.latest or versions[0]["id"], "versions": versions}
    work = tempfile.mkdtemp(prefix="apidocs-catalog-")
    try:
        path = os.path.join(work, "catalog.json")
        with open(path, "w") as f:
            json.dump(manifest, f, indent=2)
        subprocess.run([os.path.join(args.java_home, "bin", "java"), "-cp", os.path.abspath(args.doclet),
                        "dev.elide.apidocs.render.Catalog", "build", path, os.path.abspath(args.out)],
                       check=True)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    if args.archive_out:
        # The catalog rewrites every page, so the next build needs each version's rendered modules
        # as the doclet wrote them. They go to R2 (ARCHIVE_URL), not into the site: one archive is
        # about as large as a Workers static asset may be. Write the ones R2 lacks, and the ones
        # this build rendered again.
        archive_dir = os.path.abspath(args.archive_out)
        os.makedirs(archive_dir, exist_ok=True)
        for v in versions:
            if v["id"] not in (args.archive_replace or []) and \
                    published(f"{args.archive_url.rstrip('/')}/{v['id']}.tar.gz"):
                continue
            with tarfile.open(os.path.join(archive_dir, f"{v['id']}.tar.gz"), "w:gz") as tar:
                for module, directory in v["modules"].items():
                    artifact = SITE_MODULES[module].split(":")[1]
                    tar.add(directory, arcname=artifact)
                listing = {SITE_MODULES[m].split(":")[1]: SITE_MODULES[m].split(":")[1] for m in v["modules"]}
                data = json.dumps(listing, indent=2, sort_keys=True).encode()
                info = tarfile.TarInfo("modules.json")
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
    # Workers static assets take files of at most 25 MiB.
    for dirpath, _, files in os.walk(args.out):
        for name in files:
            path = os.path.join(dirpath, name)
            if os.path.getsize(path) > ASSET_LIMIT:
                sys.exit(f"{os.path.relpath(path, args.out)}: {os.path.getsize(path)} bytes, over the "
                         f"{ASSET_LIMIT}-byte Workers asset limit")
    log(f"catalog with {len(versions)} versions in {args.out}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--java-home", default=os.environ.get("JAVA_HOME"), help="JDK 25 (default: JAVA_HOME)")
    sub = parser.add_subparsers(dest="command", required=True)

    jars = sub.add_parser("jars", help="regenerate the javadoc jars of a Maven repository directory")
    jars.add_argument("--repo", required=True)
    jars.add_argument("--version", required=True)
    jars.add_argument("--doclet", required=True, help="the elide-doclet jar")
    jars.add_argument("--out", required=True, help="where to keep the rendered sites")
    jars.add_argument("--work", help="scratch directory (default: the system temporary directory)")
    jars.add_argument("--theme", default=THEME)
    jars.add_argument("--site-url", default=SITE_URL, help="the catalog's base URL, for links and canonical URLs; empty for none")
    jars.add_argument("--jdk-link", default=JDK_API)
    jars.add_argument("--snippet-path", help="roots of external {@snippet} files")
    jars.add_argument("--source-ref")
    jars.add_argument("--signature-formatter", default="none", help="elide executable, or none")
    jars.add_argument("--problems", default="warning")
    jars.add_argument("--maven-central", default="https://repo1.maven.org/maven2", help="where to find dependencies outside the repository")
    jars.add_argument("--only", help="comma-separated artifactIds or groupId:artifactIds")
    jars.add_argument("--no-replace", action="store_true", help="render the sites only; leave the jars")
    jars.add_argument("--strict", action="store_true", help="fail when the doclet cannot document an artifact")
    jars.add_argument("-v", "--verbose", action="store_true")
    jars.set_defaults(func=cmd_jars)

    fetch = sub.add_parser("fetch", help="download a published release's catalog modules")
    fetch.add_argument("--maven-url", default="https://maven.elide.dev/gvm-elide")
    fetch.add_argument("--version", required=True)
    fetch.add_argument("--out", required=True)
    fetch.add_argument("--module", action="append", choices=list(SITE_MODULES))
    fetch.set_defaults(func=cmd_fetch)

    site = sub.add_parser("site", help="build the versioned catalog")
    site.add_argument("--out", required=True)
    site.add_argument("--doclet", required=True)
    site.add_argument("--title", default="Elide GraalVM API reference")
    site.add_argument("--latest")
    site.add_argument("--archive-out", help="write the version archives that R2 lacks to this directory, for upload")
    site.add_argument("--archive-url", default=ARCHIVE_URL)
    site.add_argument("--archive-replace", action="append", help="a version to archive even if R2 has it")
    site.add_argument("versions", nargs="+", metavar="VERSION=DIR")
    site.set_defaults(func=cmd_site)

    fetch_site = sub.add_parser("fetch-site", help="download the versions the live catalog lists")
    fetch_site.add_argument("--url", default=SITE_URL)
    fetch_site.add_argument("--archive-url", default=ARCHIVE_URL)
    fetch_site.add_argument("--maven-url", default="https://maven.elide.dev/gvm-elide")
    fetch_site.add_argument("--out", required=True)
    fetch_site.add_argument("--skip", action="append", help="a version not to fetch (the one being built)")
    fetch_site.add_argument("--bootstrap", action="store_true", help="start a new catalog when there is none")
    fetch_site.add_argument("--list", help="also write the VERSION=DIR lines to this file")
    fetch_site.set_defaults(func=cmd_fetch_site)

    args = parser.parse_args()
    if not args.java_home:
        sys.exit("set JAVA_HOME or --java-home to a JDK 25")
    if getattr(args, "site_url", None) == "":
        args.site_url = None
    args.func(args)


if __name__ == "__main__":
    main()
