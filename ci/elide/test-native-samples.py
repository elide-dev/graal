"""Check sample input gates without running Native Image."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import native_samples as samples


class SampleTest(unittest.TestCase):
    @unittest.skipUnless(Path('/proc/self/smaps_rollup').exists() and shutil.which('javac') and shutil.which('java'),
                         'requires Linux smaps_rollup and a JDK')
    def test_rss_only_after_successful_opt_in(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(['javac', '-proc:none', '-d', root, samples.PROBE,
                            samples.PROBE.with_name('Compile.java')], check=True)
            source = root / 'Hello.java'
            source.write_text('class Hello {}')
            for flags in ([], ['-Dbench.rss=true']):
                result = subprocess.run(['java', *flags, 'Compile', '-proc:none', source], cwd=root,
                                        check=True, capture_output=True)
                self.assertTrue((root / 'Hello.class').is_file())
                (root / 'Hello.class').unlink()
                if flags:
                    self.assertRegex(result.stderr, rb'(?m)^bench\.rss Rss: +[1-9][0-9]* kB$')
                else:
                    self.assertNotIn(b'bench.rss', result.stderr)
            source.write_text('class')
            failed = subprocess.run(['java', '-Dbench.rss=true', 'Compile', source], cwd=root, capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertNotIn(b'bench.rss', failed.stderr)

    def test_peak_profile_all_images(self):
        with tempfile.TemporaryDirectory() as tmp, patch('native_samples.subprocess.run'), \
                patch('native_samples.split_symbols'), patch('native_samples.peak.compile_image') as compile_image:
            root = Path(tmp)
            for lang in ('js', 'python', 'javac', *samples.CREMA):
                def build(work, jdk, name, args, stock, repo):
                    self.assertEqual(lang, name)
                    self.assertNotIn('-Ob', args)
                    (work / name).write_bytes(b'fixture')
                    return dict(phases_ns={name: 1})
                compile_image.side_effect = build
                with patch('native_samples.digest', return_value='a' * 64):
                    row = samples.build(root, root, root, '25.7.0-elide.9', lang, symbols=True)
                self.assertEqual(row['build_ns'], 1)
            self.assertEqual(compile_image.call_count, 5)
            self.assertIn('-H:NativeLinkerOption=-march=znver5', samples.peak.FLAGS)
            self.assertIn('-H:NativeLinkerOption=-flto=thin', samples.peak.FLAGS)
            self.assertNotIn('-march=native', samples.peak.FLAGS)

    def test_startup_compression_policy(self):
        for name in ('javac', *samples.CREMA):
            self.assertIn('-H:-CompressHeapBlobs', samples.peak.image_flags(name, False))
            self.assertEqual(samples.peak.image_flags(name, True), [])
        for name in ('js', 'python'):
            self.assertEqual(samples.peak.image_flags(name, False), [])

    def test_peak_lock_requires_pinned_oracle_host(self):
        with tempfile.TemporaryDirectory() as tmp, patch('native_samples.produce') as produce:
            root = Path(tmp)
            url = ('https://gds.oracle.com/download/graal/25i6/archive/'
                   'graalvm-jdk-25i6-25.0.5.1_linux-x64_bin.tar.gz')
            lock = dict(version='25.6.5.1', profile=samples.peak.PROFILE, revision='a' * 40,
                        sha256={}, archive='b' * 64, url=url)
            (root / 'dist').mkdir()
            with patch('native_samples.subprocess.run') as run, patch('native_samples.digest', return_value='b' * 64):
                for changes in (dict(url=url.replace('25i6', '25i7', 1)), dict(profile='unknown')):
                    with self.assertRaises(ValueError):
                        samples.download(root, lock | changes, stock=True)
                run.assert_not_called()
                samples.download(root, lock, stock=True)
                self.assertIn('graalvm-ee-', run.call_args.args[0][-2].name)
            produce.assert_called_once_with(root, '25.6.5.1', 'a' * 40, True, symbols=True, optimized=True)

    @unittest.skipUnless(all(shutil.which(tool) for tool in ('gcc', 'objcopy', 'nm')), 'requires GNU tools')
    def test_split_symbol_table_keeps_image_runnable(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / 'sample'
            subprocess.run(['gcc', '-x', 'c', '-', '-o', exe], check=True,
                           input=b'#include <stdio.h>\nstatic int sample(void){return 0;} int main(int n, char**v){if(n>1)getchar();return sample();}')
            running = subprocess.Popen([exe, 'wait'], stdin=subprocess.PIPE)
            try:
                samples.split_symbols(exe)
            finally:
                running.communicate(input=b'x', timeout=5)
            self.assertIn(b' sample', subprocess.check_output(['nm', exe.with_suffix('.debug')]))
            self.assertNotIn(b' sample', subprocess.check_output(['nm', exe], stderr=subprocess.DEVNULL))
            subprocess.run([exe], check=True)

    @patch('native_samples.subprocess.run')
    def test_crema_launchers_differ_only_in_compilation_mode(self, run):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = [samples.crema_args(root, root, lang) for lang in samples.CREMA]
            self.assertIn('-H:+RuntimeClassLoading', args[0])
            self.assertEqual([a.replace('-H:-GraalJIT', '-H:+GraalJIT') for a in args[0]], args[1])
            self.assertIn('-H:-GraalJITCompileAtRuntime', args[0])
            self.assertFalse((root / 'Greeting.class').exists())

    @patch('native_samples.subprocess.run')
    def test_stock_host_and_version_before_download(self, run):
        lock = dict(version='25.6.5.1', url='https://example.com/archive')
        for changes in ({}, dict(version='25.7.0-elide.9')):
            with self.assertRaises(ValueError):
                samples.download(Path('.'), lock | changes, stock=True)
        run.assert_not_called()

    @patch('native_samples.produce')
    def test_stock_and_fork_share_recipe_inputs(self, produce):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            blob = root / 'fixture'
            blob.write_bytes(b'fixture')
            sha = samples.digest(blob)
            url = ('https://github.com/graalvm/graalvm-ce-builds/releases/download/'
                   'graal-25.6.5.1/graalvm-community-jdk-25i6-25.0.5.1_linux-x64_bin.tar.gz')
            jar = 'org/graalvm/sdk/jniutils/25.6.5.1/jniutils-25.6.5.1.jar'
            lock = dict(version='25.6.5.1', revision='a' * 40, url=url, archive=sha, sha256={jar: sha})

            def fetch(args, **kwargs):
                path = args[-2]
                path.parent.mkdir(parents=True)
                path.write_bytes(blob.read_bytes())

            with patch('native_samples.subprocess.run', side_effect=fetch) as run:
                samples.download(root, lock, stock=True)
            self.assertEqual([call.args[0][-1] for call in run.call_args_list],
                             [url, 'https://repo.maven.apache.org/maven2/' + jar])
            produce.assert_called_once_with(root, '25.6.5.1', 'a' * 40, True, symbols=True, optimized=False)

    def test_reject_foreign_distribution(self):
        with self.assertRaises(ValueError):
            samples.produce(Path('.'), '25.6.0-elide.1', 'a' * 40)

    @patch('native_samples.subprocess.run')
    def test_reject_checksum_before_extracting(self, run):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            archive = repo / 'dist/graalvm-ee-25.7.0-elide.1-linux-amd64.tar.gz'
            archive.parent.mkdir()
            archive.write_bytes(b'changed')
            archive.with_suffix('.gz.sha256').write_text('0' * 64)
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                samples.produce(repo, '25.7.0-elide.1', 'a' * 40)
            run.assert_not_called()


if __name__ == '__main__':
    unittest.main()
