"""Build a matched fork-only pair outside the release bundle."""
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
    for name in ('train', 'original', 'sessions-' + collector):
        if f'Garbage collector: {collector.title()} GC' not in (work / (name + '.log')).read_text():
            raise ValueError(f'Missing {collector} evidence for {name}')


def build(jdk, dest, collector):
    peak_samples.check_target()
    name = 'sessions-' + collector
    work = dest / collector
    work.mkdir(parents=True)
    subprocess.run([jdk / 'bin/javac', '-proc:none', '-d', work, SOURCE], check=True)
    args = ['--gc=' + collector, '-H:+UnlockExperimentalVMOptions', '-H:+VMContinuations',
            '-H:-UnlockExperimentalVMOptions', 'Sessions']
    training = ([*RUNTIME, '-Dsessions.training=true'], b'sessions ok\n')
    evidence = peak_samples.compile_image(work, jdk, name, args, False, SOURCE.parent, training_case=training)
    verify_training(work, collector, evidence)
    image = work / name
    native_samples.split_symbols(image)
    manifest = dict(collector=collector, source_sha256=peak_samples.digest(SOURCE),
                    class_sha256=peak_samples.digest(work / 'Sessions.class'),
                    release_sha256=peak_samples.digest(jdk / 'release'),
                    recipe_sha256=peak_samples.recipe_digest(), runtime=RUNTIME,
                    bytes=image.stat().st_size, sha256=peak_samples.digest(image), peak=evidence)
    (work / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jdk', type=Path)
    parser.add_argument('destination', type=Path)
    parser.add_argument('--collector', choices=['serial', 'shenandoah'])
    options = parser.parse_args()
    for gc in ([options.collector] if options.collector else ['serial', 'shenandoah']):
        build(options.jdk.resolve(), options.destination.resolve(), gc)
