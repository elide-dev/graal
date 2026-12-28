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
import subprocess
import time


HELLO = """package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

@Path("/hi")
public class Hello {
    @GET
    public String hi() {
        return "hello";
    }
}
"""

POM = """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>test</groupId>
  <artifactId>simple</artifactId>
  <version>1</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>io.quarkus.platform</groupId>
        <artifactId>quarkus-bom</artifactId>
        <version>${fixture.quarkus.version}</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.quarkus</groupId>
      <artifactId>quarkus-rest</artifactId>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>io.quarkus.platform</groupId>
        <artifactId>quarkus-maven-plugin</artifactId>
        <version>${fixture.quarkus.version}</version>
        <executions><execution><goals><goal>build</goal></goals></execution></executions>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.14.1</version>
      </plugin>
    </plugins>
  </build>
</project>
"""


def check_http(work, command):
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
                client.request('GET', '/hi')
                response = client.getresponse()
                body = response.read()
                if (response.status, body) != (200, b'hello'):
                    raise RuntimeError(f'GET /hi returned {response.status} {body!r}')
            finally:
                client.close()
        finally:
            server.terminate()
            try:
                server.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server.kill()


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
    parser.add_argument('--quarkus', default='3.33.5.1', help='Quarkus platform and Maven plugin version')
    parser.add_argument('--cosmo', action='store_true', help='Use the Cosmo add-on from ELIDE_TOOLCHAIN_HOME')
    parser.add_argument('--offline', action='store_true', help='Use cached Maven artifacts only')
    args = parser.parse_args()
    home = args.home.resolve(strict=True)
    work = args.work.resolve()
    driver = home / 'bin/native-image'
    os.environ['JAVA_HOME'] = str(home)
    os.environ['PATH'] = f"{home}/bin:{os.environ['PATH']}"
    name = 'simple-1-runner'
    options = ['--parallelism=5', '-Ob']
    mvn = ['mvn', '-B', '-DskipTests', f'-Dfixture.quarkus.version={args.quarkus}', '-Dquarkus.native.enabled=true',
           '-Dquarkus.native.container-build=false', f'-Dquarkus.native.graalvm-home={home}',
           '-Dquarkus.native.native-image-xmx=3900m']
    if args.offline:
        mvn.append('-o')
    if args.cosmo:
        toolchain = Path(os.environ['ELIDE_TOOLCHAIN_HOME']).resolve()
        tools = toolchain / 'libexec/cosmocc/bin'
        os.environ['PATH'] = f"{tools}:{os.environ['PATH']}"
        name += '.com'
        options += ['--libc=cosmo', '-march=compatibility']
        # Match the APE name and suppress Quarkus's Linux objcopy --strip-debug step.
        mvn += ['-Dquarkus.package.runner-suffix=-runner.com', '-Dquarkus.native.debug.enabled=true']
    mvn += ['-Dquarkus.native.additional-build-args=' + ','.join(options), 'package']
    work.mkdir(parents=True)
    source = work / 'src/main/java/test'
    source.mkdir(parents=True)
    (source / 'Hello.java').write_text(HELLO)
    (work / 'pom.xml').write_text(POM)
    report = dict(platform=platform.platform(), architecture=platform.machine(), revision=args.revision,
                  quarkus=args.quarkus, target='cosmo' if args.cosmo else 'linux', command=mvn,
                  compilation='untested', packaging='untested', http='untested')
    try:
        report['svm_jar_sha256'] = sha256(home / 'lib/svm/builder/svm.jar')
        if args.cosmo:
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
        if args.cosmo and 'objcopy --strip-debug' in output:
            raise RuntimeError('Quarkus attempted to strip the portable executable')
        with artifact.open('rb') as binary:
            if not binary.read(4).startswith(b'MZ' if args.cosmo else b'\x7fELF'):
                raise RuntimeError(f'Unexpected executable format in {artifact}')
        report.update(packaging='passed', artifact=str(artifact), sha256=sha256(artifact),
                      artifact_bytes=artifact.stat().st_size, http='failed')
        command = [tools / 'ape-x86_64.elf', artifact] if args.cosmo else [artifact]
        check_http(work, command)
        report['http'] = '200 hello'
    finally:
        result = json.dumps(report, indent=2)
        (work / 'result.json').write_text(result + '\n')
        print(result)


if __name__ == '__main__':
    main()
