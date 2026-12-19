"""Compare trusted native session images locally. No JDK or build tree required."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import signal
import statistics
import subprocess
import tempfile
import time

COLLECTORS = ('serial', 'shenandoah')
RUNTIME = ['-Xmx384m', '-Djdk.virtualThreadScheduler.parallelism=4']


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def load_pair(root):
    manifests = {}
    images = {}
    reference = None
    for gc in COLLECTORS:
        directory = root / gc
        image = directory / ('sessions-' + gc)
        manifest = json.loads((directory / 'manifest.json').read_text())
        peak = manifest['peak']
        if (manifest['collector'] != gc or manifest['runtime'] != RUNTIME or
                image.stat().st_size != manifest['bytes'] or sha(image) != manifest['sha256']):
            raise ValueError(f'Incorrect image or runtime for {gc}')
        if (peak['profile'] != 'zen5-ee-pgo-v1' or peak['layout'] != 'replayed' or peak['matched'] <= 0 or
                'libjvm.a' not in peak['thinlto_archives'] or
                peak['training_args'] != [*RUNTIME, '-Dsessions.training=true']):
            raise ValueError(f'Incomplete training or optimization evidence for {gc}')
        commands = []
        for name, args in zip(('train', 'original', image.name), peak['commands'], strict=True):
            if ([arg for arg in args if arg.startswith('--gc=')] != ['--gc=' + gc] or
                    '-H:+VMContinuations' not in args or '-H:-VMContinuations' in args or
                    args[args.index('-o') + 1] != name or args[-1] != 'Sessions'):
                raise ValueError(f'Unexpected Native Image arguments for {gc}')
            commands.append(['--gc' if arg == '--gc=' + gc else 'sessions' if arg == image.name else arg
                             for arg in args])
        identity = ([manifest[key] for key in ('source_sha256', 'class_sha256', 'release_sha256', 'recipe_sha256')],
                    peak['compiler'], commands)
        if reference is not None and identity != reference:
            raise ValueError('Different sample inputs or build flags')
        reference = identity
        manifests[gc], images[gc] = manifest, image
    return manifests, images


def parse(stdout):
    data = json.loads(stdout)
    if (set(data) != {'sessions', 'updates', 'elapsed_ns', 'period_ns', 'p50_ns', 'p99_ns', 'max_ns', 'missed'} or
            any(type(v) is not int for v in data.values()) or data['sessions'] != 4096 or
            data['updates'] != 196608 or data['period_ns'] != 50_000_000 or data['elapsed_ns'] < 2_399_000_000 or
            not 0 <= data['p50_ns'] <= data['p99_ns'] <= data['max_ns'] or
            not 0 <= data['missed'] <= data['updates'] or
            (data['max_ns'] >= data['period_ns']) != bool(data['missed'])):
        raise ValueError('Invalid session result')
    return data


def measure(image):
    with tempfile.TemporaryDirectory() as directory:
        rss = Path(directory) / 'rss'
        start = time.monotonic_ns()
        command = ['/usr/bin/time', '-f', '%M', '-o', rss, image, *RUNTIME]
        with subprocess.Popen(command, cwd=directory, stdout=subprocess.PIPE, start_new_session=True) as child:
            try:
                out, _ = child.communicate(timeout=30)
            except BaseException:
                os.killpg(child.pid, signal.SIGKILL)
                raise
            if child.returncode:
                raise subprocess.CalledProcessError(child.returncode, command)
        wall = time.monotonic_ns() - start
        result = parse(out)
        return dict(result, process_ns=wall, peak_rss_kib=int(rss.read_text()),
                    updates_per_second=result['updates'] * 1e9 / result['elapsed_ns'])


def run(root, pairs):
    if pairs < 1:
        raise ValueError('Expected a positive pair count')
    manifests, images = load_pair(root.resolve())
    report = dict(workload='virtual-sessions-v1', manifests=manifests, platform=platform.platform(),
                  cpu=subprocess.check_output(['lscpu'], text=True), affinity=sorted(os.sched_getaffinity(0)),
                  start_unix_ns=time.time_ns(), load_average=os.getloadavg(), samples=[], medians={})
    for index in range(pairs):
        for gc in (COLLECTORS[::-1] if index % 2 else COLLECTORS):
            report['samples'].append(dict(pair=index + 1, collector=gc, **measure(images[gc])))
    for gc in COLLECTORS:
        rows = [row for row in report['samples'] if row['collector'] == gc]
        report['medians'][gc] = {key: statistics.median(row[key] for row in rows)
                                 for key in rows[0] if key not in ('pair', 'collector')}
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--pairs', type=int, default=4)
    options = parser.parse_args()
    print(json.dumps(run(options.directory, options.pairs), indent=2))
