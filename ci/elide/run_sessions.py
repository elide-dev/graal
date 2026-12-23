"""Compare trusted native session images locally. No JDK or build tree required."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import signal
import statistics
import subprocess
import tempfile
import time

COLLECTORS = ('g1', 'shenandoah')
DISTRIBUTIONS = {'g1': 'stock', 'shenandoah': 'elide'}
PLAN = ['-H:+UnlockExperimentalVMOptions', '-H:-StripDebugInfo', '-H:NativeLinkerOption=-Wl,--emit-relocs',
        '-H:BOLTLayoutOutput=original.layout', '-H:-UnlockExperimentalVMOptions']
REPLAY = ['-H:+UnlockExperimentalVMOptions', '-H:BOLTLayoutInput=layout.plan', '-H:-UnlockExperimentalVMOptions']
COLLECTOR_LINK = ['-H:-StripDebugInfo',
                  '-H:NativeLinkerOption=-Xlinker', '-H:NativeLinkerOption=--symbol-ordering-file=shenandoah.order',
                  '-H:NativeLinkerOption=-Xlinker', '-H:NativeLinkerOption=--Map=shenandoah.map']
RUNTIME = ['-Xmx384m', '-Djdk.virtualThreadScheduler.parallelism=4']


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def replay_flags(peak):
    samples = peak.get('shenandoah_samples', 0)
    if type(samples) is not int or not 0 <= samples <= peak.get('mapped_samples', samples):
        raise ValueError('Invalid Shenandoah sample count')
    if 'shenandoah_order' not in peak:
        return REPLAY
    order = peak['shenandoah_order']
    fields = ('requested', 'matched', 'ordered_pairs', 'original_span', 'final_span')
    if (not isinstance(order, dict) or not isinstance(order.get('sha256'), str) or
            not re.fullmatch('[a-f0-9]{64}', order['sha256']) or
            any(type(order.get(k)) is not int or order[k] < 0 for k in fields) or
            not 0 < order['requested'] <= samples or order['matched'] > order['requested'] or
            order['ordered_pairs'] > max(0, order['matched'] - 1) or
            any(bool(order[k]) != bool(order['matched']) for k in ('original_span', 'final_span'))):
        raise ValueError('Invalid Shenandoah link order evidence')
    return [*REPLAY[:-1], *COLLECTOR_LINK, REPLAY[-1]]


def comparable_commands(gc, image, peak):
    stock = gc == 'g1'
    if stock and ('shenandoah_order' in peak or 'shenandoah_samples' in peak):
        raise ValueError('Shenandoah profile on stock G1')
    phases = [('train', [])]
    if not stock:
        plan = PLAN
        if peak.get('perf_event') == 'monotonic-sigprof':
            if not 0 < peak['mapped_samples'] <= peak['timer_samples'] or peak['perf_period'] != 50000:
                raise ValueError('Missing timer-based BOLT samples')
            plan = [*PLAN[:-1], '-H:NativeLinkerOption=layout_timer.o', PLAN[-1]]
        phases.append(('original', plan))
    phases.append((image.name, [] if stock else replay_flags(peak)))
    commands = []
    for (name, layout), args in zip(phases, peak['commands'], strict=True):
        flag = '--gc=G1' if stock else '--gc=shenandoah'
        suffix = [*layout, '-o', name, flag, '-H:+UnlockExperimentalVMOptions', '-H:+VMContinuations',
                  '-H:-UnlockExperimentalVMOptions', 'Sessions']
        common = args[:-len(suffix)]
        pgo = '--pgo-instrument' if name == 'train' else '--pgo=default.iprof'
        if (args[-len(suffix):] != suffix or pgo not in common or
                any(arg.startswith('--gc=') or 'VMContinuations' in arg or 'BOLTLayout' in arg or
                    '--symbol-ordering-file' in arg or '--Map=' in arg for arg in common)):
            raise ValueError(f'Unexpected Native Image arguments for {gc}')
        commands.append(common)
    if not stock and commands.pop(1) != commands[-1]:
        raise ValueError('Layout planning and final build differ')
    return commands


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
        if (manifest['distribution'] != DISTRIBUTIONS[gc] or manifest['edition'] != 'ee' or
                not manifest['version'] or not re.fullmatch('[a-f0-9]{40}', manifest['revision']) or
                any(not re.fullmatch('[a-f0-9]{64}', manifest[k]) for k in ('archive_sha256', 'release_sha256'))):
            raise ValueError(f'Incorrect distribution for {gc}')
        if gc == 'g1':
            optimized = peak['layout'] == 'unsupported'
        else:
            optimized = (peak['layout'] == 'replayed' and peak['matched'] > 0 and
                         'libjvm.a' in peak['thinlto_archives'])
        if (peak['profile'] != 'zen5-ee-pgo-v1' or not optimized or
                peak['training_args'] != [*RUNTIME, '-Dsessions.training=true']):
            raise ValueError(f'Incomplete training or optimization evidence for {gc}')
        commands = comparable_commands(gc, image, peak)
        identity = ([manifest[key] for key in ('source_sha256', 'class_sha256', 'recipe_sha256')],
                    peak['compiler'], commands)
        if reference is not None and identity != reference:
            raise ValueError('Different sample inputs or build flags')
        reference = identity
        manifests[gc], images[gc] = manifest, image
    for key in ('release_sha256', 'archive_sha256', 'revision'):
        if manifests['g1'][key] == manifests['shenandoah'][key]:
            raise ValueError(f'Expected distinct EE distributions for {key}')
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
    report = dict(workload='virtual-sessions-v1', comparison='stock-ee-g1-vs-elide-ee-shenandoah',
                  manifests=manifests, platform=platform.platform(),
                  cpu=subprocess.check_output(['lscpu'], text=True), affinity=sorted(os.sched_getaffinity(0)),
                  start_unix_ns=time.time_ns(), load_average=os.getloadavg(), samples=[], medians={})
    for index in range(pairs):
        for gc in (COLLECTORS[::-1] if index % 2 else COLLECTORS):
            report['samples'].append(dict(pair=index + 1, collector=gc, distribution=DISTRIBUTIONS[gc], **measure(images[gc])))
    for gc in COLLECTORS:
        rows = [row for row in report['samples'] if row['collector'] == gc]
        report['medians'][gc] = {key: statistics.median(row[key] for row in rows)
                                 for key in rows[0] if key not in ('pair', 'collector', 'distribution')}
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--pairs', type=int, default=4)
    options = parser.parse_args()
    print(json.dumps(run(options.directory, options.pairs), indent=2))
