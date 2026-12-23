"""Validate session pairing and output without building native images."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import build_sessions
import peak_samples
import run_sessions as sessions


class SessionTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        for gc in sessions.COLLECTORS:
            folder = self.root / gc
            folder.mkdir()
            image = folder / ('sessions-' + gc)
            image.write_bytes(gc.encode())
            stock = gc == 'g1'
            digit = '1' if stock else '2'
            phases = [('train', [])]
            if not stock:
                phases.append(('original', sessions.PLAN))
            phases.append((image.name, [] if stock else sessions.REPLAY))
            commands = [['--pgo-instrument' if name == 'train' else '--pgo=default.iprof',
                         *layout, '-o', name, '--gc=G1' if stock else '--gc=shenandoah',
                         '-H:+UnlockExperimentalVMOptions', '-H:+VMContinuations',
                         '-H:-UnlockExperimentalVMOptions', 'Sessions'] for name, layout in phases]
            peak = dict(compiler='test', profile='zen5-ee-pgo-v1', matched=1,
                        layout='unsupported' if stock else 'replayed', thinlto_archives=['libjvm.a'], commands=commands,
                        training_args=[*sessions.RUNTIME, '-Dsessions.training=true'])
            manifest = dict(collector=gc, sha256=sessions.sha(image), bytes=len(gc), source_sha256='src',
                            class_sha256='cls', release_sha256=digit*64, recipe_sha256='recipe',
                            distribution='stock' if stock else 'elide', edition='ee', version='25',
                            archive_sha256=digit*64, revision=digit*40, runtime=sessions.RUNTIME, peak=peak)
            self.file = folder / 'manifest.json'
            self.file.write_text(json.dumps(manifest))

    def test_alternation(self):
        with patch('run_sessions.measure', side_effect=[dict(missed=i) for i in range(4)]), \
                patch('run_sessions.subprocess.check_output', return_value='cpu'):
            report = sessions.run(self.root, 2)
        self.assertEqual([s['collector'] for s in report['samples']], ['g1', 'shenandoah', 'shenandoah', 'g1'])
        self.assertEqual(report['medians']['g1']['missed'], 1.5)

    def test_training(self):
        profile = self.root / 'default.iprof'
        profile.write_bytes(b'profile')
        evidence = dict(iprof_sha256=sessions.sha(profile))
        for name in ('train', 'sessions-g1'):
            (self.root / (name + '.log')).write_text('Garbage collector: G1 GC')
        build_sessions.verify_training(self.root, 'g1', evidence)
        with self.assertRaises(ValueError):
            build_sessions.verify_training(self.root, 'shenandoah', evidence)
        profile.write_bytes(b'overwritten')
        with self.assertRaises(ValueError):
            build_sessions.verify_training(self.root, 'g1', evidence)

    def test_collector_replay(self):
        name = 'sessions-shenandoah'
        work = self.root.resolve() / 'bench, trial' / 'shenandoah'
        work.mkdir(parents=True)
        args = ['--gc=shenandoah', '-H:+UnlockExperimentalVMOptions', '-H:+VMContinuations',
                '-H:-UnlockExperimentalVMOptions', 'Sessions']
        (work / 'default.iprof').write_bytes(b'iprof')
        (work / 'layout.plan').touch()
        (work / 'profile.fdata').write_text('no_lbr cycles:u:\n1 svm_gc_collect/1 0 12\n')
        (work / (name + '.resolution.txt')).write_text('/libjvm.a(input)')
        (work / 'functions').write_text('svm_gc_collect/1\n')

        def command(argv, **kwargs):
            if argv[0] == self.root / 'bin/native-image':
                training = '--pgo-instrument' in argv
                level, pgo = ('2', 'instrument') if training else ('3', 'user-provided')
                kwargs['stdout'].write(f'optimization level: {level}, target machine: x86-64-v4, PGO: {pgo}\n'
                                       'Garbage collector: Shenandoah GC\n'
                                       'BOLT layout matched 2 methods, reordered blocks in 1 methods\n')
                if any('--symbol-ordering-file' in arg for arg in argv[1:]):
                    self.assertIn(name, argv)
                    for flag, file in (('--symbol-ordering-file', 'shenandoah.order'), ('--Map', 'shenandoah.map')):
                        index = argv.index(f'-H:NativeLinkerOption={flag}={work / file}')
                        self.assertEqual(argv[index - 1], '-H:NativeLinkerOption=-Xlinker')
                    (work / 'shenandoah.map').write_text('svm_gc_collect')
            return subprocess.CompletedProcess(argv, 0)

        for symbols in ({}, {'svm_gc_collect': (16, 24)}):
            (work / 'perf.data').touch()
            with patch.dict(os.environ, ELIDE_TOOLCHAIN_HOME=str(self.root)), \
                    patch('training_record.event', return_value=('cycles:u', 10007)), \
                    patch('training_record.collector_symbols', return_value=symbols), \
                    patch('peak_samples.subprocess.check_output', side_effect=['clang version 23.1.6', b'', b'', b'']), \
                    patch('peak_samples.subprocess.run', side_effect=command), patch('peak_samples.print'):
                evidence = peak_samples.compile_image(work, self.root, name, args, False, self.root,
                                                      training_case=([], b''))
            sessions.comparable_commands('shenandoah', work / name, evidence)
            build_sessions.verify_training(work, 'shenandoah', evidence)
            if not symbols:
                self.assertEqual(evidence['shenandoah_samples'], 0)
                self.assertNotIn('shenandoah_order', evidence)
                self.assertFalse((work / 'shenandoah.order').exists())
                continue
            order = work / 'shenandoah.order'
            self.assertEqual(order.read_text(), 'svm_gc_collect\n')
            self.assertEqual(evidence['shenandoah_samples'], 12)
            self.assertEqual(evidence['shenandoah_order']['sha256'], sessions.sha(order))
            order.write_text('different\n')
            with self.assertRaisesRegex(ValueError, 'order changed'):
                build_sessions.verify_training(work, 'shenandoah', evidence)
            for change in (dict(requested=13), dict(matched=2), dict(final_span=0), dict(sha256='bad')):
                modified = dict(evidence, shenandoah_order=evidence['shenandoah_order'] | change)
                with self.assertRaises(ValueError):
                    sessions.comparable_commands('shenandoah', work / name, modified)
            evidence['commands'][-1].remove(sessions.COLLECTOR_LINK[-1])
            with self.assertRaises(ValueError):
                sessions.comparable_commands('shenandoah', work / name, evidence)

    @unittest.skipUnless(sys.platform == 'linux' and shutil.which('clang') and shutil.which('ld.lld'),
                         'requires Clang and LLD on Linux')
    def test_collector_link_path(self):
        work = self.root / 'bench, trial'
        work.mkdir()
        (work / 'shenandoah.order').write_text('main\n')
        prefix = '-H:NativeLinkerOption='
        flags = [peak_samples.link_option(arg, work).removeprefix(prefix)
                 for arg in peak_samples.COLLECTOR_LINK if arg.startswith(prefix)]
        subprocess.run(['clang', '-fuse-ld=lld', *flags, '-x', 'c', '-', '-o', 'sample'],
                       cwd=self.root, input=b'int main(void) { return 0; }', check=True)
        self.assertIn('main', (work / 'shenandoah.map').read_text())

    def test_inputs(self):
        original = self.file.read_text()
        for field in ('class_sha256', 'runtime', 'release_sha256', 'recipe_sha256', 'source_sha256'):
            self.file.write_text(json.dumps(dict(json.loads(original), **{field: 'modified'})))
            with self.assertRaises(ValueError):
                sessions.load_pair(self.root)
        self.file.write_text(original)
        (self.file.parent / 'sessions-shenandoah').write_bytes(b'x' * len('shenandoah'))
        with self.assertRaises(ValueError):
            sessions.load_pair(self.root)

    def test_release_identity(self):
        lock = dict(version='25', revision='a'*40, profile='zen5-ee-pgo-v1', archive='b'*64)
        release = self.root / 'release'
        stock = 'IMPLEMENTOR="Oracle Corporation"\nGRAALVM_VERSION="25"\nSOURCE="substratevm:' + 'a'*40 + '"'
        release.write_text(stock)
        with self.assertRaises(ValueError):
            build_sessions.distribution(self.root, 'g1', lock)
        release.write_text(stock + ' graal-enterprise:abc')
        self.assertEqual(build_sessions.distribution(self.root, 'g1', lock)['distribution'], 'stock')
        with self.assertRaises(ValueError):
            build_sessions.distribution(self.root, 'shenandoah', lock)
        release.write_text(stock + ' graal-enterprise:abc\nELIDE_GRAALVM="25 graal:' + 'a'*40 + ' base:jdk"')
        self.assertEqual(build_sessions.distribution(self.root, 'shenandoah', lock)['distribution'], 'elide')
        with self.assertRaises(ValueError):
            build_sessions.distribution(self.root, 'g1', lock)

    def test_distribution(self):
        original = json.loads(self.file.read_text())
        for change in (dict(distribution='stock'), dict(edition='ce'), dict(archive_sha256='1'*64),
                       dict(release_sha256='1'*64), dict(revision='1'*40)):
            self.file.write_text(json.dumps(dict(original, **change)))
            with self.assertRaises(ValueError):
                sessions.load_pair(self.root)

    def test_stock_command(self):
        file = self.root / 'g1/manifest.json'
        data = json.loads(file.read_text())
        data['peak']['commands'][0].remove('--gc=G1')
        file.write_text(json.dumps(data))
        with self.assertRaises(ValueError):
            sessions.load_pair(self.root)

    def test_flags(self):
        original = self.file.read_text()
        for flag in ('-H:-VMContinuations', '--gc=serial', '--other'):
            data = json.loads(original)
            data['peak']['commands'][1].insert(0, flag)
            self.file.write_text(json.dumps(data))
            with self.assertRaises(ValueError):
                sessions.load_pair(self.root)

    def test_output(self):
        sample = dict(sessions=4096, updates=196608, elapsed_ns=2400000000, period_ns=50000000,
                      p50_ns=10, p99_ns=25, max_ns=1000, missed=0)
        self.assertEqual(sessions.parse(json.dumps(sample)), sample)
        for change in (dict(updates=1), dict(p99_ns=1001), dict(missed=1), dict(p50_ns=-1)):
            with self.assertRaises(ValueError):
                sessions.parse(json.dumps(dict(sample, **change)))


if __name__ == '__main__':
    unittest.main()
