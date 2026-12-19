"""Verify BOLT event selection and address attribution."""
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


if __name__ == '__main__':
    unittest.main()
