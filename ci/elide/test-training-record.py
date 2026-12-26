"""Verify BOLT event selection and address attribution."""
from pathlib import Path
import struct
import subprocess
import unittest
from unittest.mock import patch
import training_record as record


class RecorderTest(unittest.TestCase):
    @patch('training_record.shutil.which', return_value='/usr/bin/perf')
    def test_perf(self, which):
        with patch('training_record.subprocess.run') as run:
            run.return_value = subprocess.CompletedProcess([], 0, stderr='45;;cycles:u;100;100.00')
            self.assertEqual(record.event(), ('cycles:u', 10007))
            for code, line in [(1, 'access denied'), (0, '<not supported>;;cycles:u;')]:
                run.return_value = subprocess.CompletedProcess([], code, stderr=line)
                self.assertEqual(record.event(), (record.TIMER, 50000))

    def test_symbols(self):
        raw = struct.pack('<7Q', 1, 16, 17, 17, 20, 33, 48)
        table = '10 04 t local\n20 03 T global\n30 02 t repeated\n40 02 t repeated'
        profile, mapped = record.aggregate(raw, table)
        self.assertEqual(mapped, 4)
        self.assertEqual(profile.splitlines()[1:], ['1 local/1 0 1', '1 local/1 1 2', '1 global 1 1'])

    def test_no_data(self):
        with self.assertRaises(ValueError):
            record.aggregate(b'', '')
        with self.assertRaises(struct.error):
            record.aggregate(b'x', '')

    def test_collector_order(self):
        local = '_ZN6svm_gc2os11elapsedTimeEv.llvm.145'
        entry = 'svm_gc_collect'
        table = (f'10 04 t {local}\n20 08 T {entry}\n30 02 t svm_gc_repeated\n40 03 t svm_gc_repeated\n'
                 '50 04 t Shenandoah_init0\n60 08 t svm_gc_cold\n70 00 t svm_gc_empty\n80 10 d svm_gc_data')
        with patch('training_record.subprocess.check_output', return_value=table):
            symbols = record.collector_symbols(Path('/bin'), Path('original'))
        self.assertEqual(symbols, {local: (16, 20), entry: (32, 40), 'svm_gc_cold': (96, 104)})
        functions = f'svm_gc_repeated/1\n{local}/1\nShenandoah_init0/1\n{entry}\n{local}/1\nsvm_gc_cold/1'
        profile = (f'no_lbr cycles:u:\n1 {entry} 2 3\n1 {local}/1 1 1\n1 {local}/1 2 5\n'
                   '1 svm_gc_repeated/1 0 1\n1 Shenandoah_init0/1 0 4\n1 svm_gc_cold/1 0 0\n1 svm_gc_cold/2 1 4')
        self.assertEqual(record.collector_order(functions, profile, symbols), ([local, entry], 9))
        self.assertEqual(record.collector_order('', profile, symbols), ([], 9))
        self.assertEqual(record.collector_order(functions, '', symbols), ([], 0))

    def test_collector_layout(self):
        original = {'a': (32, 35), 'b': (48, 50), 'c': (16, 20), 'd': (64, 72)}
        replay = {'a': (8, 11), 'b': (16, 18), 'c': (12, 16)}
        order = list(original)
        self.assertEqual(record.collector_layout(order, original, replay),
                         dict(requested=4, matched=3, ordered_pairs=1, original_span=34, final_span=10))
        self.assertEqual(record.collector_layout(order, original, {}),
                         dict(requested=4, matched=0, ordered_pairs=0, original_span=0, final_span=0))


if __name__ == '__main__':
    unittest.main()
