"""Build Linux amd64 samples from a staged, versioned GraalVM distribution."""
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

import peak_samples as peak

COMMON = 'regex/regex truffle/truffle-api sdk/collections polyglot/polyglot sdk/nativeimage sdk/word shadowed/icu4j shadowed/xz truffle/truffle-runtime truffle/truffle-compiler'
EXTRA = {'js': 'js/js-language', 'python': 'python/python-language tools/profiler-tool shadowed/json python/python-resources'}
FLAGS = ['-Ob', '-J-Xmx16g', '--parallelism=12']
SYMBOL_FLAGS = ['-H:+UnlockExperimentalVMOptions', '-H:-DeleteLocalSymbols', '-H:-UnlockExperimentalVMOptions']
PROBE = Path(__file__).resolve().with_name('RssProbe.java')
HELLO = b'Hello, World!\n'


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


CREMA = ('crema-interpreter', 'crema-jit')


def crema_args(jdk, work, language):
    (work / 'Launch.java').write_text("""import java.nio.file.Files;
import java.nio.file.Path;

public final class Launch extends ClassLoader {
    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("Greeting.class"));
        Class<?> guest = new Launch().defineClass("Greeting", bytes, 0, bytes.length);
        var greeting = (java.util.function.Supplier<?>) guest.getConstructor().newInstance();
        System.out.println(greeting.get());
        RssProbe.afterWork();
    }
}
""")
    subprocess.run([jdk / 'bin/javac', '-proc:none', '-d', '.', PROBE, 'Launch.java'], cwd=work, check=True)
    jit = '+' if language == 'crema-jit' else '-'
    return ['-H:+UnlockExperimentalVMOptions', '-H:+RuntimeClassLoading',
            f'-H:{jit}GraalJITCompileAtRuntime', '-H:-UnlockExperimentalVMOptions', 'Launch']


def split_symbols(exe):
    # Keep symbols private to CI. Link them only in the disposable profile copy.
    subprocess.run(['objcopy', '--only-keep-debug', exe, str(exe) + '.debug'], check=True)
    # A recently launched VM can still hold the executable open (ETXTBSY).
    stripped = exe.with_suffix('.stripped')
    subprocess.run(['objcopy', '--strip-all', exe, stripped], check=True)
    stripped.replace(exe)
    ids = []
    for file in (exe, str(exe) + '.debug'):
        notes = subprocess.check_output(['readelf', '-n', file], text=True, stderr=subprocess.PIPE)
        [identifier] = re.findall(r'Build ID: ([0-9a-f]+)', notes)
        ids.append(identifier)
    if ids[0] != ids[1]:
        raise ValueError('Native Image symbol identity mismatch')


def build(root, jdk, repo, version, language, stock=False, symbols=False, optimized=True):
    work = root / language
    work.mkdir()
    args = []
    jars = {}
    if language in CREMA:
        args += crema_args(jdk, work, language)
    elif language == 'javac':
        subprocess.run([jdk / 'bin/javac', '-proc:none', '-d', '.', PROBE, PROBE.with_name('Compile.java')],
                       cwd=work, check=True)
        args += ['-H:+UnlockExperimentalVMOptions', '-H:+ReportUnsupportedElementsAtRuntime',
                 '-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version',
                 '-H:-UnlockExperimentalVMOptions', 'Compile']
    else:
        deps = EXTRA[language] + ' ' + COMMON + (' sdk/jniutils' if stock else '')
        for ga in deps.split():
            name = f'org/graalvm/{ga}/{version}/{ga.split("/")[1]}-{version}.jar'
            jars[name] = digest(repo / name)
        cp = ':'.join(str(repo / name) for name in jars)
        expression = "print('Hello, World!')"
        (work / 'Hello.java').write_text(f"""import org.graalvm.polyglot.Context;
class Hello {{
    public static void main(String[] args) throws Exception {{
        try (var context = Context.create("{language}")) {{
            context.eval("{language}", "{expression}");
        }}
        RssProbe.afterWork();
    }}
}}
""")
        subprocess.run([jdk / 'bin/javac', '-proc:none', '-cp', cp, '-d', '.', PROBE, 'Hello.java'], cwd=work, check=True)
        args += ['-cp', '.:' + cp, 'Hello']
    if optimized:
        if language == 'javac':
            javac_fixture(work, jdk)
        evidence = peak.compile_image(work, jdk, language, args, stock, repo)
        elapsed = evidence['phases_ns'][language]
    else:
        start = time.perf_counter_ns()
        extra = SYMBOL_FLAGS if symbols else []
        subprocess.run([jdk / 'bin/native-image', *extra, *FLAGS, *args, language], cwd=work, check=True)
        elapsed = time.perf_counter_ns() - start
    exe = work / language
    if symbols or optimized:
        split_symbols(exe)
        if not symbols:
            exe.with_suffix('.debug').unlink()
    record = dict(build_ns=elapsed, bytes=exe.stat().st_size, sha256=digest(exe), jars=jars)
    if language in CREMA:
        record['options'] = args if optimized else [*FLAGS, *args]
    if optimized:
        record['peak'] = evidence
    return record


def add_crema(root, jdk, manifest, files):
    # Compile only after linking both launchers. No greeting class is on the image classpath.
    source = root / 'Greeting.java'
    source.write_text("""public final class Greeting implements java.util.function.Supplier<String> {
    public String get() {
        return "Hello, World!";
    }
}
""")
    subprocess.run([jdk / 'bin/javac', '-proc:none', source], check=True)
    for lang in CREMA:
        work = root / lang
        with tempfile.TemporaryDirectory() as clean:
            shutil.copy(work / lang, clean)
            if subprocess.run(['./' + lang], cwd=clean, capture_output=True).returncode == 0:
                raise ValueError(f'{lang} did not require external guest bytecode')
            shutil.copy(root / 'Greeting.class', clean)
            if subprocess.check_output(['./' + lang], cwd=clean) != HELLO:
                raise ValueError(f'Unexpected output for {lang}')
        shutil.copy(root / 'Greeting.class', work)
        files.extend([f'{lang}/{lang}', f'{lang}/Greeting.class'])
    manifest['schema'] = 'native-hello-v2'


def javac_fixture(work, jdk):
    (work / 'Object.java').write_text('package java.lang; public class Object {}\n')
    (work / 'Hello.java').write_text('class Hello { static int answer() { return 42; } }\n')
    options = ['-proc:none', '-source', '8', '-target', '8', '-Xlint:-options']
    subprocess.run([jdk / 'bin/javac', *options, '-d', 'boot', 'Object.java'], cwd=work, check=True)
    return options


def package(root, jdk, dist, manifest):
    manifest['builder'] = dict(platform=platform.platform(), cpu=subprocess.check_output(
        ['lscpu'], text=True), gcc=subprocess.check_output(['gcc', '--version'], text=True).splitlines()[0])
    # A one-class boot path lets native javac compile a real class with no host JDK.
    work = root / 'javac'
    options = javac_fixture(work, jdk)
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
    add_crema(root, jdk, manifest, files)
    if manifest.get('symbol_flags') or manifest.get('split_symbols'):
        files.extend(f'{lang}/{lang}.debug' for lang in manifest['images'])
    manifest['files'] = {name: digest(root / name) for name in files}
    (root / 'samples.json').write_text(json.dumps(manifest, indent=2) + '\n')
    prefix = 'zen5-v1' if manifest.get('profile') == peak.PROFILE else 'v2'
    output = dist / f"graalvm-samples-{prefix}-{manifest['version']}-linux-amd64.tar.gz"
    with tarfile.open(output, 'w:gz', compresslevel=3, dereference=True) as archive:
        for name in ['samples.json', *files]:
            archive.add(root / name, arcname=name, recursive=False)
    output.with_suffix('.gz.sha256').write_text(f'{digest(output)}  {output.name}\n')
    print(output)


def produce(repo, version, revision, stock=False, symbols=False, optimized=True):
    pattern = r'\d+(?:\.\d+)+' if stock else r'25\.7\.\d+-elide\.\d+'
    if not re.fullmatch(pattern, version) or not re.fullmatch('[a-f0-9]{40}', revision):
        raise ValueError('Expected a valid distribution version and full revision')
    edition = 'ee' if optimized else 'ce'
    archive = repo / 'dist' / f'graalvm-{edition}-{version}-linux-amd64.tar.gz'
    checksum = digest(archive)
    if archive.with_suffix('.gz.sha256').read_text().split()[0] != checksum:
        raise ValueError('Distribution archive digest mismatch')
    if optimized:
        peak.check_target()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        jdk = root / 'jdk'
        jdk.mkdir()
        subprocess.run(['tar', 'xf', archive, '--strip-components=1', '-C', jdk], check=True)
        release = (jdk / 'release').read_text()
        marker = f'ELIDE_GRAALVM="{version} graal:' if optimized and not stock else 'substratevm:'
        if marker + revision not in release:
            raise ValueError('Distribution source revision mismatch')
        manifest = dict(version=version, revision=revision,
                        archive=checksum, flags=peak.FLAGS if optimized else FLAGS, toolchain=subprocess.check_output(
                            [jdk / 'bin/native-image', '--version'], text=True), images={})
        if optimized:
            manifest.update(rss_probe_sha256=digest(PROBE), profile=peak.PROFILE, edition=edition, recipe_sha256=peak.recipe_digest())
        if symbols and not optimized:
            manifest['symbol_flags'] = SYMBOL_FLAGS
        manifest['split_symbols'] = symbols
        manifest['producer_sha256'] = digest(Path(__file__))
        manifest['distribution'] = 'stock' if stock else 'fork'
        for language in ('js', 'python', 'javac', *CREMA):
            manifest['images'][language] = build(root, jdk, repo, version, language, stock, symbols, optimized)
        package(root, jdk, repo / 'dist', manifest)


def download(repo, lock, stock=False):
    version = lock['version']
    optimized = lock.get('profile') == peak.PROFILE
    if not optimized and ('profile' in lock or not stock):
        raise ValueError('Expected a peak profile or legacy stock lock')
    edition = 'ee' if optimized else 'ce'
    if stock:
        if not re.fullmatch(r'\d+(?:\.\d+)+', version):
            raise ValueError('Invalid stock version')
        base = f'https://github.com/graalvm/graalvm-ce-builds/releases/download/graal-{version}/'
        if optimized:
            if not re.fullmatch(r'https://gds\.oracle\.com/download/graal/(\d+i\d+)/archive/'
                                r'graalvm-jdk-\1-[\d.]+_linux-x64_bin\.tar\.gz', lock['url']):
                raise ValueError('Unexpected Oracle archive URL')
        elif not lock['url'].startswith(base) or not re.fullmatch(
                r'graalvm-community-jdk-[\w.+-]+_linux-x64_bin.tar.gz', lock['url'][len(base):]):
            raise ValueError('Unexpected Community archive URL')
    elif not re.fullmatch(r'25\.7\.\d+-elide\.\d+', version):
        raise ValueError('Unexpected release train')
    archive = f'dist/graalvm-{edition}-{version}-linux-amd64.tar.gz'
    for name, expected in {archive: lock['archive'], **lock['sha256']}.items():
        if name != archive and not re.fullmatch(r'org/graalvm/[\w.-]+/[\w.-]+/[\w.-]+/[\w.-]+\.jar', name):
            raise ValueError('Unexpected Maven coordinate')
        if '..' in name:
            raise ValueError('Invalid input path')
        path = repo / name
        url = f'https://maven.elide.dev/gvm-elide/{version}/{name}'
        if stock:
            url = lock['url'] if name == archive else 'https://repo.maven.apache.org/maven2/' + name
        subprocess.run(['curl', '-fLsS', '--retry', '2', '--create-dirs', '-o', path, url], check=True)
        if digest(path) != expected:
            raise ValueError(f'Invalid input digest for {name}')
    (repo / (archive + '.sha256')).write_text(lock['archive'] + '\n')
    produce(repo, version, lock['revision'], stock, symbols=True, optimized=optimized)


if __name__ == '__main__':
    if sys.argv[1] == '--stock':
        download(Path('community').resolve(), json.loads(Path(sys.argv[2]).read_text()), stock=True)
    elif sys.argv[1] == '--lock':
        download(Path('stage').resolve(), json.loads(Path(sys.argv[2]).read_text()))
    else:
        produce(Path(sys.argv[1]).resolve(), sys.argv[2], sys.argv[3])
