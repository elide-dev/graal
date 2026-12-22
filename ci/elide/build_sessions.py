"""Build one arm of the stock G1 vs Elide Shenandoah comparison outside the release bundle."""
import argparse
import json
from pathlib import Path
import subprocess

import native_samples
import peak_samples

SOURCE = Path(__file__).resolve().parent / 'virtual-sessions/Sessions.java'
RUNTIME = ['-Xmx384m', '-Djdk.virtualThreadScheduler.parallelism=4']


def verify_training(work, collector, evidence):
    if peak_samples.digest(work / 'default.iprof') != evidence['iprof_sha256']:
        raise ValueError('Training profile changed during build')
    if ('shenandoah_order' in evidence and
            peak_samples.digest(work / 'shenandoah.order') != evidence['shenandoah_order']['sha256']):
        raise ValueError('Shenandoah order changed during build')
    for name in (['train', 'sessions-g1'] if collector == 'g1' else ['train', 'original', 'sessions-shenandoah']):
        if f'Garbage collector: {collector.title()} GC' not in (work / (name + '.log')).read_text():
            raise ValueError(f'Missing {collector} evidence for {name}')


def distribution(jdk, collector, lock):
    release = (jdk / 'release').read_text()
    version, revision = lock['version'], lock['revision']
    if collector == 'g1':
        valid = ('ELIDE_GRAALVM=' not in release and f'GRAALVM_VERSION="{version}"' in release and
                 'IMPLEMENTOR="Oracle Corporation"' in release and 'substratevm:' + revision in release)
    else:
        valid = f'ELIDE_GRAALVM="{version} graal:{revision} ' in release
    if not valid or 'graal-enterprise:' not in release or lock['profile'] != peak_samples.PROFILE:
        raise ValueError('Wrong distribution, edition, revision or profile')
    return dict(distribution='stock' if collector == 'g1' else 'elide', edition='ee',
                version=version, revision=revision, archive_sha256=lock['archive'])


def build(jdk, dest, collector, lock):
    identity = distribution(jdk, collector, lock)
    peak_samples.check_target()
    name = 'sessions-' + collector
    work = dest / collector
    work.mkdir(parents=True)
    subprocess.run([jdk / 'bin/javac', '-proc:none', '-d', work, native_samples.PROBE, SOURCE], check=True)
    args = ['--gc=G1' if collector == 'g1' else '--gc=shenandoah', '-H:+UnlockExperimentalVMOptions', '-H:+VMContinuations',
            '-H:-UnlockExperimentalVMOptions', 'Sessions']
    training = ([*RUNTIME, '-Dsessions.training=true'], b'sessions ok\n')
    evidence = peak_samples.compile_image(work, jdk, name, args, collector == 'g1', SOURCE.parent,
                                          training_case=training)
    verify_training(work, collector, evidence)
    image = work / name
    native_samples.split_symbols(image)
    manifest = dict(**identity, collector=collector, rss_probe_sha256=peak_samples.digest(native_samples.PROBE),
                    source_sha256=peak_samples.digest(SOURCE),
                    class_sha256=peak_samples.digest(work / 'Sessions.class'),
                    release_sha256=peak_samples.digest(jdk / 'release'),
                    recipe_sha256=peak_samples.recipe_digest(), runtime=RUNTIME,
                    bytes=image.stat().st_size, sha256=peak_samples.digest(image), peak=evidence)
    (work / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jdk', type=Path)
    parser.add_argument('destination', type=Path)
    parser.add_argument('--collector', choices=['g1', 'shenandoah'], required=True)
    parser.add_argument('--lock', type=Path, required=True)
    options = parser.parse_args()
    build(options.jdk.resolve(), options.destination.resolve(), options.collector, json.loads(options.lock.read_text()))
