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

"""Build Native Image's C bindings with the pinned Myna generator."""

from pathlib import Path
import shutil
from tempfile import TemporaryDirectory

import mx


def myna_inputs():
    archive = Path(mx.library('SVM_MYNA').get_path(True))
    [source] = archive.glob('myna-*')
    return str(source), mx.library('SVM_MYNA_JSPECIFY').get_path(True)


class MynaJavaProject(mx.JavaProject):
    """Compile a project's Java sources and the Native Image side of its bindings/*.seam."""

    def __init__(self, suite, name, subDir, srcDirs, deps, workingSets, d, **kwargs):
        super().__init__(suite, name, subDir, srcDirs, deps, workingSets=workingSets, d=d, **kwargs)
        self.checkstyleProj = kwargs.get('checkstyle', name)
        self.checkPackagePrefix = True
        self.declaredAnnotationProcessors = kwargs.get('annotationProcessors', [])
        self.bindings = sorted((Path(d) / 'bindings').glob('*.seam'))
        if not self.bindings:
            self.abort('Expected at least one .seam file in bindings/')

    def getBuildTask(self, args):
        jdk = mx.get_jdk(self.javaCompliance, tag=mx.DEFAULT_JDK_TAG, purpose='building ' + self.name)
        return MynaJavaBuildTask(args, self, jdk)


class MynaJavaBuildTask(mx.JavaBuildTask):
    def _generated_sources(self):
        package = Path(*self.subject.mynaPackage.split('.'))
        for seam in self.subject.bindings:
            for suffix in ('', 'Directives'):
                yield seam, package / (seam.stem + suffix + '.java')

    def _collect_files(self):
        if self._javafiles is None:
            super()._collect_files()
            for _, relative in self._generated_sources():
                source = Path(self.subject.source_gen_dir()) / relative
                binary = Path(self.subject.output_dir()) / relative.with_suffix('.class')
                self._javafiles[str(source)] = str(binary)
        return self

    def needsBuild(self, newestInput):
        for _, relative in self._generated_sources():
            if not (Path(self.subject.source_gen_dir()) / relative).is_file():
                return True, f'missing generated binding {relative}'
        inputs = mx.TimeStampFile.newest([__file__, self.subject.suite.suite_py(), *map(str, self.subject.bindings)])
        if newestInput is None or newestInput.isOlderThan(inputs):
            newestInput = inputs
        return super().needsBuild(newestInput)

    @staticmethod
    def _target_args():
        # Linux AArch64 uses unsigned char. Let Myna fingerprint its own ABI even
        # though all loader signatures use char behind pointers. On platforms without
        # a corresponding Myna triple the POSIX seams specify the LP64 Java carriers.
        target = {
            ('linux', 'amd64'): 'x86_64-unknown-linux-gnu',
            ('linux', 'aarch64'): 'aarch64-unknown-linux-gnu',
            ('darwin', 'amd64'): 'x86_64-apple-darwin',
            ('darwin', 'aarch64'): 'aarch64-apple-darwin',
        }.get((mx.get_os(), mx.get_arch()))
        return ['--target', target] if target else []

    def build(self):
        source, jspecify = myna_inputs()
        src = Path(source) / 'src' / 'main' / 'java'
        with TemporaryDirectory(prefix='svm-myna-') as temp:
            generator = str(Path(temp) / 'generator')
            mx.run([self.jdk.javac, '-proc:none', '-encoding', 'UTF-8', '-cp', jspecify, '-sourcepath', str(src),
                    '-d', generator, str(src / 'dev/elide/myna/cli/Main.java')])
            for seam in self.subject.bindings:
                out = str(Path(temp) / seam.stem)
                mx.run([self.jdk.java, '-cp', generator, 'dev.elide.myna.cli.Main', 'generate', str(seam), '--out', out, *self._target_args()])
            # Only the two generated Java sources belong in this module. The C context embeds
            # its own header. Application FFM features and JavaArgs would affect every image.
            for seam, relative in self._generated_sources():
                output = Path(self.subject.source_gen_dir()) / relative
                output.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(Path(temp) / seam.stem / relative.name, output)
        super().build()
        notices = Path(self.subject.output_dir()) / 'META-INF' / 'licenses' / 'myna'
        notices.mkdir(parents=True, exist_ok=True)
        for name in ('LICENSE-MIT', 'LICENSE-APACHE'):
            shutil.copyfile(Path(source) / name, notices / name)
