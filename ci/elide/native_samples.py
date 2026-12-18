"""Build Linux amd64 CE samples from a staged, versioned GraalVM distribution."""
import hashlib
import json
import platform
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time

COMMON = 'regex/regex truffle/truffle-api sdk/collections polyglot/polyglot sdk/nativeimage sdk/word shadowed/icu4j shadowed/xz truffle/truffle-runtime truffle/truffle-compiler'
EXTRA = {'js': 'js/js-language', 'python': 'python/python-language tools/profiler-tool shadowed/json python/python-resources'}
FLAGS = ['-Ob', '-J-Xmx16g', '--parallelism=12']
HELLO = b'Hello, World!\n'


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def build(root, jdk, repo, version, language):
    work = root / language
    work.mkdir()
    args = [jdk / 'bin/native-image', *FLAGS]
    jars = {}
    if language == 'javac':
        args += ['-H:+UnlockExperimentalVMOptions', '-H:+ReportUnsupportedElementsAtRuntime',
                 '-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version',
                 '-H:-UnlockExperimentalVMOptions', 'com.sun.tools.javac.Main']
    else:
        for ga in (EXTRA[language] + ' ' + COMMON).split():
            name = f'org/graalvm/{ga}/{version}/{ga.split("/")[1]}-{version}.jar'
            jars[name] = digest(repo / name)
        cp = ':'.join(str(repo / name) for name in jars)
        expression = "print('Hello, World!')"
        (work / 'Hello.java').write_text(f"""import org.graalvm.polyglot.Context;
class Hello {{
    public static void main(String[] args) {{
        try (var context = Context.create("{language}")) {{
            context.eval("{language}", "{expression}");
        }}
    }}
}}
""")
        subprocess.run([jdk / 'bin/javac', '-proc:none', '-cp', cp, 'Hello.java'], cwd=work, check=True)
        args += ['-cp', '.:' + cp, 'Hello']
    start = time.perf_counter_ns()
    subprocess.run([*args, language], cwd=work, check=True)
    elapsed = time.perf_counter_ns() - start
    exe = work / language
    return dict(build_ns=elapsed, bytes=exe.stat().st_size, sha256=digest(exe), jars=jars)


def package(root, jdk, dist, manifest):
    manifest['builder'] = dict(platform=platform.platform(), cpu=subprocess.check_output(
        ['lscpu'], text=True), gcc=subprocess.check_output(['gcc', '--version'], text=True).splitlines()[0])
    # A one-class boot path lets native javac compile a real class with no host JDK.
    work = root / 'javac'
    (work / 'Object.java').write_text('package java.lang; public class Object {}\n')
    (work / 'Hello.java').write_text('class Hello { static int answer() { return 42; } }\n')
    options = ['-proc:none', '-source', '8', '-target', '8', '-Xlint:-options']
    subprocess.run([jdk / 'bin/javac', *options, '-d', 'boot', 'Object.java'], cwd=work, check=True)
    subprocess.run(['./javac', '-Djava.home=.', *options, '-bootclasspath', 'boot', 'Hello.java'],
                   cwd=work, check=True)
    result = subprocess.check_output([jdk / 'bin/javap', '-c', 'Hello.class'], cwd=work)
    if b'bipush' not in result or b'42' not in result:
        raise ValueError('Unexpected javac output')
    manifest['class_sha256'] = digest(work / 'Hello.class')
    files = ['javac/javac', 'javac/Hello.java', 'javac/boot/java/lang/Object.class']
    for lang in ('js', 'python'):
        work = root / lang
        with tempfile.TemporaryDirectory() as clean:
            shutil.copy(work / lang, clean)
            output = subprocess.check_output(['./' + lang], cwd=clean)
        if output != HELLO:
            raise ValueError(f'Unexpected output for {lang}')
        files.append(f'{lang}/{lang}')
    manifest['files'] = {name: digest(root / name) for name in files}
    (root / 'samples.json').write_text(json.dumps(manifest, indent=2) + '\n')
    output = dist / f"graalvm-samples-{manifest['version']}-linux-amd64.tar.gz"
    with tarfile.open(output, 'w:gz', compresslevel=3, dereference=True) as archive:
        for name in ['samples.json', *files]:
            archive.add(root / name, arcname=name, recursive=False)
    output.with_suffix('.gz.sha256').write_text(f'{digest(output)}  {output.name}\n')
    print(output)


def produce(repo, version, revision):
    if not re.fullmatch(r'25\.7\.\d+-elide\.\d+', version) or not re.fullmatch('[a-f0-9]{40}', revision):
        raise ValueError('Expected a 25.7.x release and full revision')
    archive = repo / 'dist' / f'graalvm-ce-{version}-linux-amd64.tar.gz'
    checksum = digest(archive)
    if archive.with_suffix('.gz.sha256').read_text().split()[0] != checksum:
        raise ValueError('CE archive digest mismatch')
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        jdk = root / 'jdk'
        jdk.mkdir()
        subprocess.run(['tar', 'xf', archive, '--strip-components=1', '-C', jdk], check=True)
        if 'substratevm:' + revision not in (jdk / 'release').read_text():
            raise ValueError('CE source revision mismatch')
        manifest = dict(schema='native-hello-v1', version=version, revision=revision,
                        archive=checksum, flags=FLAGS, toolchain=subprocess.check_output(
                            [jdk / 'bin/native-image', '--version'], text=True), images={})
        for language in ('js', 'python', 'javac'):
            manifest['images'][language] = build(root, jdk, repo, version, language)
        package(root, jdk, repo / 'dist', manifest)


def download(repo, lock):
    version = lock['version']
    if not re.fullmatch(r'25\.7\.\d+-elide\.\d+', version):
        raise ValueError('Unexpected release train')
    archive = f'dist/graalvm-ce-{version}-linux-amd64.tar.gz'
    for name, expected in {archive: lock['archive'], **lock['sha256']}.items():
        if name != archive and not re.fullmatch(r'org/graalvm/[\w.-]+/[\w.-]+/[\w.-]+/[\w.-]+\.jar', name):
            raise ValueError('Unexpected Maven coordinate')
        if '..' in name:
            raise ValueError('Invalid input path')
        path = repo / name
        subprocess.run(['curl', '-fsS', '--retry', '2', '--create-dirs', '-o', path,
                        f'https://maven.elide.dev/gvm-elide/{version}/{name}'], check=True)
        if digest(path) != expected:
            raise ValueError(f'Invalid input digest for {name}')
    (repo / (archive + '.sha256')).write_text(lock['archive'] + '\n')
    produce(repo, version, lock['revision'])


if __name__ == '__main__':
    if sys.argv[1] == '--lock':
        download(Path('stage').resolve(), json.loads(Path(sys.argv[2]).read_text()))
    else:
        produce(Path(sys.argv[1]).resolve(), sys.argv[2], sys.argv[3])
