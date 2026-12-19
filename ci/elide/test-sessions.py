"""Validate session pairing and output without building native images."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import build_sessions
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
            commands = [['-o', name, '--gc=' + gc, '-H:+VMContinuations', 'Sessions']
                        for name in ('train', 'original', image.name)]
            peak = dict(compiler='test', profile='zen5-ee-pgo-v1', matched=1, layout='replayed',
                        thinlto_archives=['libjvm.a'], commands=commands,
                        training_args=[*sessions.RUNTIME, '-Dsessions.training=true'])
            manifest = dict(collector=gc, sha256=sessions.sha(image), bytes=len(gc), source_sha256='src',
                            class_sha256='cls', release_sha256='jdk', recipe_sha256='recipe',
                            runtime=sessions.RUNTIME, peak=peak)
            self.file = folder / 'manifest.json'
            self.file.write_text(json.dumps(manifest))

    def test_alternation(self):
        with patch('run_sessions.measure', side_effect=[dict(missed=i) for i in range(4)]), \
                patch('run_sessions.subprocess.check_output', return_value='cpu'):
            report = sessions.run(self.root, 2)
        self.assertEqual([s['collector'] for s in report['samples']], ['serial', 'shenandoah', 'shenandoah', 'serial'])
        self.assertEqual(report['medians']['serial']['missed'], 1.5)

    def test_training(self):
        profile = self.root / 'default.iprof'
        profile.write_bytes(b'profile')
        evidence = dict(iprof_sha256=sessions.sha(profile))
        for name in ('train', 'original', 'sessions-serial'):
            (self.root / (name + '.log')).write_text('Garbage collector: Serial GC')
        build_sessions.verify_training(self.root, 'serial', evidence)
        with self.assertRaises(ValueError):
            build_sessions.verify_training(self.root, 'shenandoah', evidence)
        profile.write_bytes(b'overwritten')
        with self.assertRaises(ValueError):
            build_sessions.verify_training(self.root, 'serial', evidence)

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
