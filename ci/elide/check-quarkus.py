#!/usr/bin/env python3
"""Check compilation, packaging and HTTP separately for a Linux AMD64 Quarkus REST runner."""

import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import platform
import re
import shutil
import signal
import subprocess
import time


def check_http(work, command, bemo):
    log = work / 'server.log'
    with log.open('w') as output, subprocess.Popen(
            [*command, '-Dquarkus.http.host=127.0.0.1', '-Dquarkus.http.port=0'],
            cwd=work, stdout=output, stderr=subprocess.STDOUT) as server:
        try:
            deadline = time.monotonic() + 30
            while server.poll() is None and time.monotonic() < deadline:
                match = re.search(r'Listening on: http://127\.0\.0\.1:(\d+)\b', log.read_text())
                if match:
                    break
                time.sleep(0.1)
            else:
                raise RuntimeError(f'Server did not start. See {log}')
            client = http.client.HTTPConnection('127.0.0.1', int(match[1]), timeout=5)
            try:
                endpoints = {'/hi': b'hello'}
                if bemo:
                    endpoints['/hi/virtual'] = b'virtual'
                for path, expected in endpoints.items():
                    client.request('GET', path)
                    response = client.getresponse()
                    body = response.read()
                    if (response.status, body) != (200, expected):
                        raise RuntimeError(f'GET {path} returned {response.status} {body!r}')
            finally:
                client.close()
            if server.poll() is not None:
                raise RuntimeError(f'Server exited unexpectedly with status {server.returncode}. See {log}')
        finally:
            server.terminate()
            try:
                status = server.wait(timeout=5)
            except subprocess.TimeoutExpired as exc:
                server.kill()
                server.wait()
                raise RuntimeError(f'Server did not shut down. See {log}') from exc
        if status not in (0, -signal.SIGTERM, 128 + signal.SIGTERM):
            raise RuntimeError(f'Server shutdown returned {status}. See {log}')
        return {path: '200 ' + body.decode() for path, body in endpoints.items()}


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('home', type=Path, help='Extracted GraalVM distribution')
    parser.add_argument('work', type=Path, help='New directory for the fixture, logs and report')
    parser.add_argument('--revision', required=True, help='Distribution revision or build ID')
    parser.add_argument('--quarkus', help='Override the pinned Quarkus platform and plugin version')
    parser.add_argument('--transport', choices=['bemo', 'nio', 'cosmo'], default='bemo',
                        help='Default Bemo on Linux, plain NIO, or portable NIO with the Cosmo add-on')
    parser.add_argument('--adaptive-svm', metavar='LIBMIMALLOC', type=Path,
                        help='Exercise adaptive Shenandoah with this ThinLTO archive and ELIDE_TOOLCHAIN_HOME')
    parser.add_argument('--offline', action='store_true', help='Use cached Maven artifacts only')
    args = parser.parse_args()
    cosmo = args.transport == 'cosmo'
    bemo = args.transport == 'bemo'
    home = args.home.resolve(strict=True)
    work = args.work.resolve()
    driver = home / 'bin/native-image'
    os.environ['JAVA_HOME'] = str(home)
    os.environ['PATH'] = f"{home}/bin:{os.environ['PATH']}"
    name = 'simple-1-runner'
    options = ['--parallelism=5', '-Ob']
    mvn = ['mvn', '-B', '-ntp', '-DskipTests', '-Dquarkus.native.enabled=true',
           '-Dquarkus.native.container-build=false', f'-Dquarkus.native.graalvm-home={home}',
           '-Dquarkus.native.native-image-xmx=3900m']
    if args.quarkus:
        mvn.append(f'-Dfixture.quarkus.version={args.quarkus}')
    if args.offline:
        mvn.append('-o')
    if bemo:
        mvn.append('-Pbemo')
        # The classifier supplies the static Rust library and C API headers at build time.
        native = work / 'target/bemo/META-INF/native/linux-x86_64-gnu'
        options += ['--enable-native-access=ALL-UNNAMED', '-H:+UnlockExperimentalVMOptions',
                    f'-H:CLibraryPath={native}', f'--native-compiler-options=-I{native}',
                    '-H:NativeLinkerOption=-ldl', '-H:NativeLinkerOption=-lpthread',
                    '-H:NativeLinkerOption=-lm', '-H:-UnlockExperimentalVMOptions']
    if args.adaptive_svm and cosmo:
        parser.error('The Linux mimalloc archive targets glibc. Use --transport bemo or nio.')
    if cosmo or args.adaptive_svm:
        toolchain = Path(os.environ['ELIDE_TOOLCHAIN_HOME']).resolve(strict=True)
    if args.adaptive_svm:
        archive = args.adaptive_svm.resolve(strict=True)
        # Escape the comma for Quarkus's list of additional build arguments.
        options += ['--gc=shenandoah', '-H:+UnlockExperimentalVMOptions', '-H:ShenandoahGCMode=adaptive-svm',
                    '-H:+ShenandoahImageHeapSlotMap', f'--native-compiler-path={toolchain}/bin/clang',
                    f'-H:AdvancedMimalloc={archive}', '-H:+StaticLibStdCpp', '-H:NativeLinkerOption=-static-libgcc',
                    f'-H:NativeLinkerOption=--ld-path={toolchain}/bin/ld.lld', '-H:NativeLinkerOption=-flto=thin',
                    r'-H:NativeLinkerOption=-Wl\,--fat-lto-objects', '-H:-UnlockExperimentalVMOptions']
    if cosmo:
        tools = toolchain / 'libexec/cosmocc/bin'
        os.environ['PATH'] = f"{tools}:{os.environ['PATH']}"
        name += '.com'
        options += ['--libc=cosmo', '-march=compatibility']
        # Match the APE name and suppress Quarkus's Linux objcopy --strip-debug step.
        mvn += ['-Dquarkus.package.runner-suffix=-runner.com', '-Dquarkus.native.debug.enabled=true']
    mvn += ['-Dquarkus.native.additional-build-args=' + ','.join(options), 'package']
    fixture = Path(__file__).resolve().with_name('quarkus')
    work.mkdir(parents=True)
    shutil.copyfile(fixture / 'pom.xml', work / 'pom.xml')
    shutil.copytree(fixture / 'src', work / 'src')
    report = dict(platform=platform.platform(), architecture=platform.machine(), revision=args.revision,
                  transport=args.transport, command=mvn,
                  compilation='untested', packaging='untested', http='untested')
    try:
        report['svm_jar_sha256'] = sha256(home / 'lib/svm/builder/svm.jar')
        if cosmo:
            addon = toolchain / 'share/cosmo/cosmo.addon.json'
            if addon.exists():
                report['cosmo_addon'] = json.loads(addon.read_text())['asset']
        for key, command in [('jdk', ['java', '--version']), ('native-image', [driver, '--version']), ('maven', ['mvn', '-v'])]:
            report[key] = subprocess.check_output(command, stderr=subprocess.PIPE, text=True).strip()
        log = work / 'build.log'
        report['compilation'] = 'failed'
        with log.open('w') as output:
            build = subprocess.run(mvn, cwd=work, stdout=output, stderr=subprocess.STDOUT)
        manifest = work / 'target/simple-1-native-image-source-jar/build-artifacts.json'
        output = log.read_text()
        version = re.search(r'--- quarkus:([^: ]+):build ', output)
        if version:
            report['quarkus'] = version[1]
        libraries = manifest.parent / 'lib'
        components = ('dev.elide.bemo.', 'io.netty.netty-transport-4.', 'io.vertx.vertx-core-5.', 'io.vertx.vertx-core-4.')
        report['components'] = sorted(jar.name for jar in libraries.glob('*.jar') if any(c in jar.name for c in components))
        if bemo and (native / 'libbemo_ffi.a').is_file():
            report['bemo_archive_sha256'] = sha256(native / 'libbemo_ffi.a')
        if f'] {driver} ' not in output or not manifest.is_file():
            raise RuntimeError(f'Expected {driver} and {manifest}. See {log}')
        report['executables'] = json.loads(manifest.read_text())['executables']
        if not report['executables']:
            raise RuntimeError(f'No executable recorded in {manifest}')
        report['compilation'] = 'passed'
        report['packaging'] = 'failed'
        artifact = work / 'target' / name
        if build.returncode or name not in report['executables'] or not os.access(artifact, os.X_OK):
            raise RuntimeError(f'Expected Maven to package {artifact}. See {log}')
        if cosmo and 'objcopy --strip-debug' in output:
            raise RuntimeError('Quarkus attempted to strip the portable executable')
        with artifact.open('rb') as binary:
            if not binary.read(4).startswith(b'MZ' if cosmo else b'\x7fELF'):
                raise RuntimeError(f'Unexpected executable format in {artifact}')
        report.update(packaging='passed', artifact=str(artifact), sha256=sha256(artifact),
                      artifact_bytes=artifact.stat().st_size, http='failed')
        command = [tools / 'ape-x86_64.elf', artifact] if cosmo else [artifact]
        if args.adaptive_svm:
            report['mimalloc_sha256'] = sha256(archive)
            command += ['-Xmx256m', '-XX:+ShenandoahVerify', '-XX:ParallelGCThreads=4']
        report['http'] = check_http(work, command, bemo)
    finally:
        result = json.dumps(report, indent=2)
        (work / 'result.json').write_text(result + '\n')
        print(result)


if __name__ == '__main__':
    main()
