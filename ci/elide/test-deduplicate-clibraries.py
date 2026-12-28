#!/usr/bin/env python3
"""Check the Linux CE library layout after staging and tar installation."""
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest


deduplicate = runpy.run_path(str(Path(__file__).with_name('deduplicate-clibraries.py')))['deduplicate']


class LibraryPackagingTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.home = self.root / 'sdk'
        self.src = self.home / 'lib/svm/clibraries/linux-amd64'
        self.dst = self.home / 'lib/svm/builder/clibraries/linux-amd64'
        for directory in (self.src, self.dst):
            directory.mkdir(parents=True)

    def test_install(self):
        for directory in (self.src, self.dst):
            (directory / 'cosmo').mkdir()
            (directory / 'cosmo/libjvm.a').write_bytes(b'cosmo')
            (directory / 'libg1gc.a').write_bytes(b'g1')
        (self.src / 'libshenandoahgc.a').write_bytes(b'strip')
        (self.dst / 'libshenandoahgc.a').write_bytes(b'debug')
        # Equal sizes and mtimes alone must never qualify a pair.
        for directory in (self.src, self.dst):
            os.utime(directory / 'libshenandoahgc.a', (1, 1))
        self.assertEqual((2, 7), deduplicate(self.home))
        self.assertEqual((0, 0), deduplicate(self.home))

        archive = self.root / 'sdk.tar.gz'
        subprocess.run(['tar', '-C', self.root, '-czf', archive, self.home.name], check=True)
        install = self.root / 'installed'
        install.mkdir()
        subprocess.run(['tar', '-C', install, '--strip-components=1', '-xzf', archive], check=True)
        src = install / self.src.relative_to(self.home)
        dst = install / self.dst.relative_to(self.home)
        for name in ('cosmo/libjvm.a', 'libg1gc.a'):
            self.assertTrue((src / name).samefile(dst / name))
            self.assertFalse((src / name).is_symlink() or (dst / name).is_symlink())
            self.assertEqual((self.src / name).read_bytes(), (dst / name).read_bytes())
        self.assertEqual(b'strip', (src / 'libshenandoahgc.a').read_bytes())
        self.assertEqual(b'debug', (dst / 'libshenandoahgc.a').read_bytes())

    def test_unpaired_permissions_and_links(self):
        (self.dst / 'only-here.a').touch()
        for directory in (self.src, self.dst):
            (directory / 'perms.a').touch()
        (self.src / 'perms.a').chmod(0o644)
        (self.dst / 'perms.a').chmod(0o755)
        (self.src / 'alias.a').symlink_to('perms.a')
        (self.dst / 'alias.a').touch()
        (self.src / 'glibc').mkdir()
        (self.src / 'glibc/perms.a').touch()
        (self.dst / 'glibc').symlink_to(self.src)
        self.assertEqual((0, 0), deduplicate(self.home))
        self.assertTrue((self.dst / 'only-here.a').is_file())
        self.assertTrue((self.src / 'alias.a').is_symlink())
        self.assertTrue((self.dst / 'glibc').is_symlink())


if __name__ == '__main__':
    unittest.main()
