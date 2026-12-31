#
# Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
# DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
#
# This code is free software; you can redistribute it and/or modify it
# under the terms of the GNU General Public License version 2 only, as
# published by the Free Software Foundation.  Oracle designates this
# particular file as subject to the "Classpath" exception as provided
# by Oracle in the LICENSE file that accompanied this code.
#
# This code is distributed in the hope that it will be useful, but WITHOUT
# ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
# FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
# version 2 for more details (a copy is included in the LICENSE file that
# accompanied this code).
#
# You should have received a copy of the GNU General Public License version
# 2 along with this work; if not, write to the Free Software Foundation,
# Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
#
# Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
# or visit www.oracle.com if you need additional information or have any
# questions.
#

"""Build Myna's unchanged generated bindings, independently of any Myna checkout."""

from contextlib import contextmanager
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory


HERE = Path(__file__).resolve().parent
TARGET = 'x86_64-unknown-linux-gnu'


def run(*args, capture=False):
    return subprocess.run(args, check=True, text=True, stdout=subprocess.PIPE if capture else None).stdout


class MynaTests:
    def __init__(self, home, source, jspecify, mode):
        self.home = home
        self.source = source
        self.mode = mode
        self.svm = home / 'lib' / 'svm' / 'builder'
        self.generator = Path.cwd() / 'generator'
        self.java = home / 'bin' / 'java'
        # Myna selects the compile-only SVM dependencies from the generated sources and
        # copies their Native Image metadata. Keep those JARs off the application classpath.
        os.environ['GRAALVM_HOME'] = str(home)
        os.environ['PATH'] = str(home / 'bin') + os.pathsep + os.environ['PATH']
        self.compile = runpy.run_path(str(source / 'scripts' / 'compile-native-bindings.py'))['compile_bindings']
        src = source / 'src' / 'main' / 'java'
        run(home / 'bin' / 'javac', '-proc:none', '-cp', jspecify, '-sourcepath', src, '-d', self.generator,
            src / 'dev/elide/myna/cli/Main.java')

    def generate(self, seam, output='generated', *options):
        run(self.java, '-cp', self.generator, 'dev.elide.myna.cli.Main', 'generate', seam,
            '--out', output, '--target', TARGET, *options)

    def reference(self, main, *args):
        run(self.java, '-ea', '--enable-native-access=ALL-UNNAMED', '-cp', 'classes', main, *args)

    def build(self, main, *options):
        args = [self.home / 'bin' / 'native-image', '-J-ea', '-J-esa', '-H:+ReportExceptionStackTraces',
                '-H:+UnlockExperimentalVMOptions', '-H:+TrackDeprecatedRegistrationUsage']
        if self.mode == 'espresso':
            args += ['-Dorg.graalvm.nativeimage.vmaccess.name=espresso', '-H:+RunMainInNewThread']
        args += ['-H:-UnlockExperimentalVMOptions', '--enable-native-access=ALL-UNNAMED',
                 '-cp', 'classes', *options, '-o', 'app', main]
        # An older SDK fallback would still produce a working image. Verify the registration
        # path as well as the resulting executable.
        legacy = False
        with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
            for line in process.stdout:
                print(line, end='', flush=True)
                legacy |= 'You are using an outdated metadata registration API' in line
            if process.wait():
                raise subprocess.CalledProcessError(process.returncode, args)
        if legacy:
            raise RuntimeError('Unexpected legacy foreign registration on a ForeignAccess SDK')

    def targets(self):
        library = Path.cwd() / 'libtargets.so'
        run('cc', '-std=c11', '-O2', '-shared', '-fPIC', '-pthread',
            self.source / 'tests/dyncall/sites/targets.c', '-o', library)
        return library

    def posix(self):
        library = self.targets()
        main = 'probe.myna.PosixLoaderTest'
        self.compile('classes', [], [HERE / 'PosixLoaderTest.java'])
        self.reference(main, library, self.svm.parent / 'svm-guest-staging.jar', self.svm / 'svm.jar')
        self.build(main, '--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.posix.headers=ALL-UNNAMED')
        run('./app', library)

    def loader(self, generate=None):
        self.generate(HERE / 'calls.seam')
        library = self.targets()
        self.compile('classes', ['generated'], ['generated/DynCall.java', HERE / 'MynaLoaderTest.java'])
        metadata = Path('classes/META-INF/native-image/terminus/myna')
        metadata.mkdir(parents=True, exist_ok=True)
        shutil.copy(HERE / 'reachability-metadata.json', metadata)
        libc = Path(run('cc', '-print-file-name=libc.so.6', capture=True).strip()).resolve(strict=True)
        main = 'probe.myna.MynaLoaderTest'
        self.reference(main, libc, library)
        if generate is None:
            self.build(main)
        else:
            generate(['-Ob', '--enable-native-access=ALL-UNNAMED', '-cp', 'classes', '-o', 'app', main])
        run('./app', libc, library)

    def binding(self):
        src = self.source / 'tests' / 'ownership'
        seam = src / 'ownership.seam'
        self.generate(seam)
        # Exercise both lifetime policies using the same native functions.
        confined = Path('confined.seam')
        confined.write_text(seam.read_text().replace('threading=shared', 'threading=confined')
                            .replace('java_class=NativeApi', 'java_class=ConfinedApi'))
        self.generate(confined, 'confined')
        run('rustc', '--edition=2024', '--crate-type=lib', '--emit=obj', '-Cpanic=abort', '-Copt-level=2',
            '-Crelocation-model=pic', src / 'native.rs', '-o', 'ownership.o')
        library = Path.cwd() / 'libownership.so'
        run('cc', '-shared', 'ownership.o', '-o', library)
        bindings = [f'{base}{suffix}.java' for base in ('generated/NativeApi', 'confined/ConfinedApi')
                    for suffix in ('FFM', 'ForeignFeature')]
        self.compile('classes', ['generated', 'confined'], [*bindings, src / 'ConfinedOwner.java', src / 'FfmBindingMain.java'])
        self.reference('FfmBindingMain', library)
        self.build('FfmBindingMain', '--features=fixture.owned.NativeApiForeignFeature,fixture.owned.ConfinedApiForeignFeature')
        run('./app', library)

    def callbacks(self, direct):
        src = self.source / 'tests' / 'callbacks'
        self.generate(src / 'callbacks.seam', 'generated', '--jni')
        library = Path.cwd() / 'libcallbacks.so'
        include = self.home / 'include'
        run('cc', '-O2', '-fPIC', '-Igenerated', '-c', src / 'native.c', '-o', 'native.o')
        run('cc', '-shared', 'native.o', '-pthread', '-o', library)
        run('cc', '-O2', '-fPIC', '-I', include, '-I', include / 'linux', '-c', 'generated/seam-jni.c', '-o', 'jni.o')
        run('ar', 'rcs', 'libcallbacks_jni.a', 'jni.o', 'native.o')
        shutil.copy('generated/libcallbacks_jni.a.symbols', '.')
        sources = [f'generated/CallbackApi{suffix}.java' for suffix in ('FFM', 'JNI', 'ForeignFeature')]
        sources += [src / 'CallbackMain.java', src / 'CallbackOps.java', *sorted((src / 'svm').glob('*.java'))]
        self.compile('classes', ['generated'], sources, [self.svm / 'svm-foreign.jar', self.svm / 'svm.jar'])
        self.reference('fixture.callbacks.CallbackMain', library)
        flags = ['--features=fixture.callbacks.CallbackApiForeignFeature', '-H:+UnlockExperimentalVMOptions',
                 f'-H:CLibraryPath={Path.cwd()}', '-H:-DeleteLocalSymbols', '-H:-UnlockExperimentalVMOptions']
        if direct:
            # The fixture listener observes which stub actually handles a receiver-bound call.
            flags += ['-J--add-exports=org.graalvm.nativeimage.foreign/com.oracle.svm.core.foreign=ALL-UNNAMED']
            self.build('fixture.callbacks.SvmCallbackMain', *flags)
            run('./app', library, 'jni')
        else:
            self.build('fixture.callbacks.GenericCallbackMain', *flags)
            run('./app', library)
        symbols = run('nm', 'app', capture=True)
        if 'UpcallStubsHolder_upcallHigh_' not in symbols or ('UpcallStubsHolder_direct_upcallHigh_injrecv_' in symbols) != direct:
            raise RuntimeError('Unexpected receiver-bound callback stub reachability')


@contextmanager
def temporary_working_directory(parent=None):
    original = Path.cwd()
    with TemporaryDirectory(prefix='terminus-myna-', dir=parent) as work:
        try:
            os.chdir(work)
            yield work
        finally:
            os.chdir(original)


def main(home, source, jspecify, mode, *cases):
    print(f'Testing {source.name} with {mode}', flush=True)
    with temporary_working_directory() as work:
        tests = MynaTests(home, source, jspecify, mode)
        for case in cases:
            print(f'Running Myna {case}', flush=True)
            with temporary_working_directory(work):
                if case == 'posix':
                    tests.posix()
                elif case == 'loader':
                    tests.loader()
                elif case == 'binding':
                    tests.binding()
                elif case in ('callbacks', 'generic'):
                    tests.callbacks(case == 'callbacks')
                else:
                    raise ValueError(case)
            print(f'Myna {mode} {case} passed', flush=True)


if __name__ == '__main__':
    main(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:4]), *sys.argv[4:])
