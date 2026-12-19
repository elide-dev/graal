"""Check sample input gates without running Native Image."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import native_samples as samples


class SampleTest(unittest.TestCase):
    @patch('native_samples.subprocess.run')
    def test_crema_launchers_differ_only_in_compilation_mode(self, run):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = [samples.crema_args(root, root, lang) for lang in samples.CREMA]
            self.assertIn('-H:+RuntimeClassLoading', args[0])
            self.assertEqual([a.replace('-H:-GraalJIT', '-H:+GraalJIT') for a in args[0]], args[1])
            self.assertIn('-H:-GraalJITCompileAtRuntime', args[0])
            self.assertFalse((root / 'Greeting.class').exists())

    def test_reject_foreign_distribution(self):
        with self.assertRaises(ValueError):
            samples.produce(Path('.'), '25.6.0-elide.1', 'a' * 40)

    @patch('native_samples.subprocess.run')
    def test_reject_checksum_before_extracting(self, run):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            archive = repo / 'dist/graalvm-ce-25.7.0-elide.1-linux-amd64.tar.gz'
            archive.parent.mkdir()
            archive.write_bytes(b'changed')
            archive.with_suffix('.gz.sha256').write_text('0' * 64)
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                samples.produce(repo, '25.7.0-elide.1', 'a' * 40)
            run.assert_not_called()


if __name__ == '__main__':
    unittest.main()
