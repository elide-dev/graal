#
# Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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

import filecmp
import gzip
import json
import os
import pathlib
import platform
import re
import shutil
import tempfile
import textwrap
import zipfile
import zlib
import zipfile
from glob import glob
from contextlib import contextmanager
from itertools import islice
import importlib
from os.path import join, exists, dirname, basename
import shlex
from argparse import ArgumentParser, ArgumentTypeError, SUPPRESS
import fnmatch
import collections
from abc import ABC, abstractmethod
from io import StringIO

import mx
import mx_compiler
import mx_gate
import mx_unittest
import mx_sdk
import mx_sdk_vm
import mx_sdk_vm_impl
import mx_javamodules
import mx_subst
import mx_util
import mx_native
import mx_substratevm_docs
from mx import is_linux
from mx_compiler import GraalArchiveParticipant
from mx_gate import Task
from mx_sdk_vm_impl import svm_experimental_options
from mx_unittest import _run_tests, _VMLauncher

import sys

# re-export custom mx project classes, so they can be used from suite.py

importlib.import_module('mx_substratevm_benchmark')
importlib.import_module('mx_substratevm_namespace')
import mx_substratevm_graalos_support # pylint: disable=unused-import
from mx_sdk_shaded import ShadedLibraryProject # pylint: disable=unused-import
from mx_substratevm_myna import MynaJavaProject, myna_inputs # pylint: disable=unused-import
suite = mx.suite('substratevm')
svmSuites = [suite]

def get_jdk():
    return mx.get_jdk(tag='default')

def graal_compiler_flags():
    version_tag = get_jdk().javaCompliance.value
    compiler_flags = mx.dependency('substratevm:svm-compiler-flags-builder').compute_graal_compiler_flags_map()
    if str(version_tag) not in compiler_flags:
        missing_flags_message = 'Missing graal-compiler-flags for {0}.\n Did you forget to run "mx build"?'
        mx.abort(missing_flags_message.format(version_tag))
    def adjusted_exports(line):
        """
        Turns e.g.
        --add-exports=jdk.internal.vm.ci/jdk.vm.ci.code.stack=jdk.graal.compiler,org.graalvm.nativeimage.builder
        into:
        --add-exports=jdk.internal.vm.ci/jdk.vm.ci.code.stack=ALL-UNNAMED
        """
        if line.startswith('--add-exports='):
            before, sep, _ = line.rpartition('=')
            return before + sep + 'ALL-UNNAMED'
        else:
            return line

    return [adjusted_exports(line) for line in compiler_flags[str(version_tag)]]

def classpath(args, extra_excludes=None):
    if not args:
        return [] # safeguard against mx.classpath(None) behaviour

    transitive_excludes = set()
    def include_in_excludes(dep, dep_edge):
        # We need to exclude on the granularity of mx.Project entries so that classpath()
        # can also give us a builder-free classpath if args contains mx.Project entries.
        if dep.isJavaProject() or dep.isDistribution():
            transitive_excludes.add(dep)

    excludes = mx_sdk_vm_impl.NativePropertiesBuildTask.implicit_excludes
    if extra_excludes:
        excludes += extra_excludes
    implicit_excludes_deps = [mx.dependency(entry) for entry in excludes]
    mx.walk_deps(implicit_excludes_deps, visit=include_in_excludes)
    cpEntries = mx.classpath_entries(names=args, includeSelf=True, preferProjects=False, excludes=transitive_excludes)
    return mx._entries_to_classpath(cpEntries=cpEntries, resolve=True, includeBootClasspath=False, jdk=mx_compiler.jdk, unique=False, ignoreStripped=False)

def platform_name():
    return mx.get_os() + "-" + mx.get_arch()

def svm_suite():
    return svmSuites[-1]

def svmbuild_dir(suite=None):
    if not suite:
        suite = svm_suite()
    out_root = suite.get_output_root()
    return join(out_root, 'svmbuild')


def _abort_if_skills_are_not_synchronized():
    repo_root = pathlib.Path(suite.dir).parent.resolve()
    substrate_skills_dir = pathlib.Path(os.path.join(suite.dir, 'skills')).resolve()
    docs_skills_dir = pathlib.Path(os.path.join(suite.dir, '..', 'docs', 'reference-manual', 'native-image', 'assets', 'skills')).resolve()

    missing_dirs = [str(path) for path in (substrate_skills_dir, docs_skills_dir) if not path.is_dir()]
    if missing_dirs:
        mx.abort('Could not verify synchronized skills directories:\n  ' + '\n  '.join(missing_dirs))

    def _relative_files(root):
        return {path.relative_to(root).as_posix() for path in root.rglob('*') if path.is_file()}

    substrate_files = _relative_files(substrate_skills_dir)
    docs_files = _relative_files(docs_skills_dir)

    only_in_substrate = sorted(substrate_files - docs_files)
    only_in_docs = sorted(docs_files - substrate_files)
    mismatched_files = sorted(
        rel_path for rel_path in substrate_files & docs_files
        if not filecmp.cmp(substrate_skills_dir / rel_path, docs_skills_dir / rel_path, shallow=False)
    )

    if only_in_substrate or only_in_docs or mismatched_files:
        substrate_skills_rel = os.path.relpath(substrate_skills_dir, repo_root)
        docs_skills_rel = os.path.relpath(docs_skills_dir, repo_root)
        details = []
        if only_in_substrate:
            details.append(f'Only in {substrate_skills_rel}:\n  ' + '\n  '.join(only_in_substrate))
        if only_in_docs:
            details.append(f'Only in {docs_skills_rel}:\n  ' + '\n  '.join(only_in_docs))
        if mismatched_files:
            details.append('Different file contents:\n  ' + '\n  '.join(mismatched_files))
        mx.abort(
            'The skills shipped with Graal must stay synchronized with the Native Image reference manual assets.\n'
            'Sync these directories:\n'
            f'  {substrate_skills_dir}\n'
            f'  {docs_skills_dir}\n'
            + '\n'.join(details)
        )

def is_musl_supported():
    jdk = get_jdk()
    if mx.is_linux() and mx.get_arch() == "amd64" and jdk.javaCompliance == '11':
        musl_library_path = join(jdk.home, 'lib', 'static', 'linux-amd64', 'musl')
        return exists(musl_library_path)
    return False


def build_native_image_agent(native_image):
    agentfile = mx_subst.path_substitutions.substitute('<lib:native-image-agent>')
    agentname = join(svmbuild_dir(), agentfile.rsplit('.', 1)[0])  # remove platform-specific file extension
    native_image(['--macro:native-image-agent-library', '-o', agentname])
    return svmbuild_dir() + '/' + agentfile


class GraalVMConfig(collections.namedtuple('GraalVMConfig', 'primary_suite_dir, dynamicimports, exclude_components, native_images')):
    @classmethod
    def build(cls, primary_suite_dir=None, dynamicimports=None,
              exclude_components=None, native_images=None):
        dynamicimports = list(dynamicimports or [])
        for x, _ in mx.get_dynamic_imports():
            if x not in dynamicimports:
                dynamicimports.append(x)
        new_config = cls(primary_suite_dir, tuple(dynamicimports),
                         tuple(exclude_components or ()), tuple(native_images or ()))
        return new_config

    def mx_args(self):
        args = []
        if self.dynamicimports:
            args += ['--dynamicimports', ','.join(self.dynamicimports)]
        if self.exclude_components:
            args += ['--exclude-components=' + ','.join(self.exclude_components)]
        if self.native_images:
            args += ['--native-images=' + ','.join(self.native_images)]
        else:
            args += ['--native-images=false']
        return args


def _run_graalvm_cmd(cmd_args, config, nonZeroIsFatal=True, out=None, err=None, timeout=None, env=None, quiet=False):
    if config:
        config_args = config.mx_args()
        primary_suite_dir = config.primary_suite_dir
    else:
        config_args = []
        if not mx_sdk_vm_impl._jlink_libraries():
            config_args += ['--no-jlinking']
        native_images = mx_sdk_vm_impl._parse_cmd_arg('native_images')
        if native_images:
            config_args += ['--native-images=' + ','.join(native_images)]
        components = mx_sdk_vm_impl._components_include_list()
        if components:
            config_args += ['--components=' + ','.join(c.name for c in components)]
        dynamic_imports = [('/' if subdir else '') + di for di, subdir in mx.get_dynamic_imports()]
        if dynamic_imports:
            config_args += ['--dynamicimports=' + ','.join(dynamic_imports)]
        primary_suite_dir = mx.primary_suite().dir

    args = config_args + cmd_args
    suite = primary_suite_dir or svm_suite().dir
    return mx.run_mx(args, suite=suite, nonZeroIsFatal=nonZeroIsFatal, out=out, err=err, timeout=timeout, env=env, quiet=quiet)


_vm_homes = {}


def _vm_home(config):
    if config not in _vm_homes:
        if config is None:
            result = mx_sdk_vm.graalvm_home(fatalIfMissing=False)
        else:
            # get things initialized (e.g., cloning)
            _run_graalvm_cmd(['graalvm-home'], config, out=mx.OutputCapture())
            capture = mx.OutputCapture()
            _run_graalvm_cmd(['graalvm-home'], config, out=capture, quiet=True)
            result = capture.data.strip()
        _vm_homes[config] = result
    return _vm_homes[config]


def locale_US_args():
    return ['-Duser.country=US', '-Duser.language=en']


class Tags(set):
    def __getattr__(self, name):
        if name in self:
            return name
        raise AttributeError

GraalTags = Tags([
    'codecompression_smoketest',
    'helloworld',
    'terminus',
    'debuginfotest',
    'standalone_pointsto_unittests',
    'hosted_unittests',
    'native_unittests',
    'generic_field_type',
    'runtime_assertions',
    'all_native_unittests',
    'java_desktop_integration',
    'build',
    'benchmarktest',
    "nativeimagehelp",
    'hellomodule',
    'condconfig',
    'truffle_unittests',
    'check_libcontainer_annotations',
    'check_libcontainer_namespace',
    'check_svm_invariants',
    'java_agent'
])

# AVX-512 features that intrinsic stubs check at run time in AOT code (see RuntimeCPUFeatureCheck).
RUNTIME_CHECKED_AVX512_FEATURES = ['AVX', 'AVX2', 'AVX512F', 'AVX512DQ', 'AVX512BW', 'AVX512VL', 'AVX512_VPCLMULQDQ', 'AVX512_VAES', 'AVX512_VBMI']

NATIVE_UNITTEST_CUSTOM_BATCHES = ('1/2', '2/2')

def vm_native_image_path(config=None):
    return vm_executable_path('native-image', config)


def vm_executable_path(executable, config=None):
    if mx.get_os() == 'windows':
        executable += '.cmd'  # links are `.cmd` on windows
    return join(_vm_home(config), 'bin', executable)


def _escape_for_args_file(arg):
    if not (arg.startswith('\\Q') and arg.endswith('\\E')):
        arg = arg.replace('\\', '\\\\')
        if ' ' in arg:
            arg = '\"' + arg + '\"'
    return arg


def _maybe_convert_to_args_file(args):
    total_command_line_args_length = sum(len(arg) for arg in args)
    if total_command_line_args_length < 80:
        # Do not use argument file when total command line length is reasonable,
        # so that both code paths are exercised on all platforms
        return args
    else:
        # Use argument file to avoid exceeding the command line length limit on Windows
        with tempfile.NamedTemporaryFile(delete=False, mode='w', encoding='utf-8', prefix='ni_args_', suffix='.args') as args_file:
            args_file.write('\n'.join([_escape_for_args_file(a) for a in args]))
        return ['@' + args_file.name]


@contextmanager
def native_image_context(common_args=None, hosted_assertions=True, native_image_cmd='', config=None, build_if_missing=False):
    common_args = [] if common_args is None else common_args
    base_args = [
        '-H:+ReportExceptionStackTraces',
    ] + svm_experimental_options([
        '-H:+EnforceMaxRuntimeCompileMethods',
        '-H:Path=' + svmbuild_dir(),
    ])
    if mx.get_opts().verbose:
        base_args += ['--verbose']
    if mx.get_opts().very_verbose:
        base_args += ['--verbose']
    if hosted_assertions:
        base_args += native_image_context.hosted_assertions
    if native_image_cmd:
        if not exists(native_image_cmd):
            mx.abort('Given native_image_cmd does not exist')
    else:
        native_image_cmd = vm_native_image_path(config)

    if not exists(native_image_cmd):
        mx.log('Building GraalVM for config ' + str(config) + ' ...')
        _run_graalvm_cmd(['build'], config)
        native_image_cmd = vm_native_image_path(config)
        if not exists(native_image_cmd):
            mx.abort('The built GraalVM for config ' + str(config) + ' does not contain a native-image command')

    def _native_image(args, **kwargs):
        return mx.run([native_image_cmd] + _maybe_convert_to_args_file(args), **kwargs)

    def is_launcher(launcher_path):
        with open(launcher_path, 'rb') as fp:
            first_two_bytes = fp.read(2)
            first_two_bytes_launcher = b'::' if mx.is_windows() else b'#!'
            return first_two_bytes == first_two_bytes_launcher
        return False

    if build_if_missing and is_launcher(native_image_cmd):
        mx.log('Building image from launcher ' + native_image_cmd + ' ...')
        verbose_image_build_option = ['--verbose'] if mx.get_opts().verbose else []
        _native_image(verbose_image_build_option + ['--macro:native-image-launcher'])

    def query_native_image(all_args):
        stdoutdata = []
        def stdout_collector(x):
            stdoutdata.append(x.rstrip())
        stderrdata = []
        def stderr_collector(x):
            stderrdata.append(x.rstrip())
        # mx decodes captured output as UTF-8, including Unicode names printed by the JVM driver.
        query_env = os.environ.copy()
        query_env['JAVA_TOOL_OPTIONS'] = query_env.get('JAVA_TOOL_OPTIONS', '') + ' -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8'
        exit_code = _native_image(['--dry-run', '--verbose'] + all_args, nonZeroIsFatal=False, out=stdout_collector, err=stderr_collector, env=query_env)
        if exit_code != 0:
            for line in stdoutdata:
                print(line)
            for line in stderrdata:
                print(line)
            mx.abort('Failed to query native-image.')

        def remove_quotes(val):
            if len(val) >= 2 and val.startswith("'") and val.endswith("'"):
                return val[1:-1].replace("\\'", "'")
            else:
                return val

        path_regex = re.compile(r'^-H:Path(@[^=]*)?=')
        name_regex = re.compile(r'^-H:Name(@[^=]*)?=')
        path = name = None
        for line in stdoutdata:
            arg = remove_quotes(line.rstrip('\\').strip())
            path_matcher = path_regex.match(arg)
            if path_matcher:
                path = arg[path_matcher.end():]
            name_matcher = name_regex.match(arg)
            if name_matcher:
                name = arg[name_matcher.end():]

        assert path is not None and name is not None
        return path, name

    def native_image_func(args, **kwargs):
        all_args = base_args + common_args + args
        # Information-only options terminate before an image path is available.
        info_only_options = {
            '--help',
            '--help-extra',
            '--version',
            '--print-options',
            '--expert-options',
            '--expert-options-all',
            '--expert-options-detail',
        }
        if any(
                arg in info_only_options
                or arg.startswith('--print-options=')
                or arg.startswith('--expert-options-detail=')
                for arg in all_args
        ):
            return _native_image(all_args, **kwargs)
        path, name = query_native_image(all_args)
        image = join(path, name)
        _native_image(all_args, **kwargs)
        return image

    yield native_image_func

native_image_context.hosted_assertions = ['-J-ea', '-J-esa']
# Features added here are loaded into the shared `svmjunit` image used by unrelated native unit
# tests as well. Keep them limited to generic test support; do not register product-specific global
# state or ImageSingleton markers here (for example anything that makes `svmjunit` look like a
# `libjvm` image).
_native_unittest_features = '--features=' + ','.join(('com.oracle.svm.test.junit.nativeimage.ImageInfoTest$TestFeature',
                                                      'com.oracle.svm.test.junit.nativeimage.services.ServiceLoaderTest$TestFeature',
                                                      'com.oracle.svm.test.junit.nativeimage.services.SecurityServiceTest$TestFeature',
                                                      'com.oracle.svm.test.junit.nativeimage.ReflectionRegistrationTest$TestFeature',
                                                      'com.oracle.svm.test.junit.nativeimage.foreign.ForeignTests$TestFeature',
                                                      'com.oracle.svm.test.junit.nativeimage.BootstrapMethodTest$TestFeature'))

IMAGE_ASSERTION_FLAGS = svm_experimental_options(['-H:+VerifyGraalGraphs', '-H:+VerifyPhases'])
RUNTIME_CLASSLOADERS_INIT_ARG = '--initialize-at-run-time=jdk.internal.loader.ClassLoaders'


def image_demo_task(extra_image_args=None, flightrecorder=True):
    image_args = ['--output-path', svmbuild_dir()]
    if extra_image_args is not None:
        image_args += extra_image_args
    javac_image(image_args)
    javac_command = ['--javac-command', ' '.join(javac_image_command(svmbuild_dir()))]
    helloworld(image_args + javac_command)
    if '--static' not in image_args:
        helloworld(image_args + ['--shared'])  # Build and run helloworld as shared library
    if flightrecorder and not mx.is_windows():
        helloworld(image_args + ['-J-XX:StartFlightRecording=dumponexit=true'])  # Build and run helloworld with FlightRecorder at image build time
    if '--static' not in image_args:
        cinterfacetutorial(extra_image_args)
    clinittest(extra_image_args)


def truffle_args(extra_build_args):
    assert isinstance(extra_build_args, list)
    build_args = [
        '--build-args', '--macro:truffle', '--language:nfi',
        '--add-exports=java.base/jdk.internal.module=ALL-UNNAMED',
        '-H:MaxRuntimeCompileMethods=5000',
    ]
    run_args = ['--run-args', '--very-verbose', '--enable-timing']
    return build_args + extra_build_args + run_args


def truffle_unittest_task(extra_build_args=None):
    extra_build_args = extra_build_args or []
    # White Box Truffle compilation tests that need access to compiler graphs.
    if '-Ob' not in extra_build_args:
        tests = [
            # GR-44492
            'jdk.graal.compiler.truffle.test.ContextLookupCompilationTest',
            # Verify that native-image folds ConstantOptionKey#getConstantValue
            'jdk.graal.compiler.truffle.test.ConstantOptionKeyPartialEvaluationTest',
            # GR-75881
            'jdk.graal.compiler.truffle.test.GR75881Test',
            # Downcalls through constant FFM method handles are compiled to direct calls of the
            # downcall stub during partial evaluation. The test registers its downcalls through a feature.
            'jdk.graal.compiler.truffle.test.FFMDowncallPartialEvaluationTest',
        ]
        test_build_args = (extra_build_args +
                           svm_experimental_options(['-H:-SupportCompileInIsolates']) +
                           ['-Dpolyglot.ConstantOptionKeyPartialEvaluationLanguage.ConstantOption1=true',
                            '--features=jdk.graal.compiler.truffle.test.FFMDowncallPartialEvaluationTest$TestFeature'])
        native_unittest(tests + truffle_args(test_build_args))

        if mx.get_arch() == 'amd64':
            # The Truffle native API suite tests FMA at the default target. Use a separate
            # compatibility image to exercise the software fallback without retargeting other tests.
            fma_build_args = [arg for arg in extra_build_args if not arg.startswith('-march=')] + ['-march=compatibility']
            native_unittest(['com.oracle.truffle.api.test.polyglot.MathFmaPartialEvaluationTest'] + truffle_args(fma_build_args))

        # Static objects with field-based storage are pods in an image. With VirtualizePods (the
        # default), escape analysis scalar-replaces them in runtime compilation (elide-dev/graal#65),
        # except when the assertions of DebugInfoBuilder, which assume virtual objects have only
        # Java fields, are enabled, as they are in test images. So disable them here.
        pod_build_args = ['-R:+VirtualizePods', '-da:jdk.graal.compiler.core.gen.DebugInfoBuilder']
        native_unittest(['jdk.graal.compiler.truffle.test.StaticObjectAllocationTest'] + truffle_args(test_build_args + pod_build_args))
        # Compiled code that materializes and deoptimizes pods, with compilation in isolates.
        native_unittest(['jdk.graal.compiler.truffle.test.StaticObjectEscapeTest'] + truffle_args(extra_build_args + pod_build_args))

    # C interface calls (an inlinable NO_TRANSITION leaf, and transitioning function pointer and
    # CFunction calls, which must be emitted as calls to their AOT stubs) in runtime-compiled
    # Truffle code. The test class carries its own @NativeImageBuildArgs (--macro:truffle).
    native_unittest(['com.oracle.svm.truffle.test.CFunctionRuntimeCompilationTest', '--build-args'] + extra_build_args + ['--run-args', '--verbose'])
    # Runtime compiled code that uses classes initialized at run time: a folded static field of a
    # class whose initializer is simulated, and an inlined method of a class that is not simulated
    # (elide-dev/graal#209). The test class carries its own @NativeImageBuildArgs (--macro:truffle).
    native_unittest(['com.oracle.svm.truffle.test.SimulatedClassInitializerRuntimeCompilationTest', '--build-args'] + extra_build_args + ['--run-args', '--verbose'])
    # Intrinsic stubs called from runtime-compiled code reach the stub variant for the host's CPU
    # features, e.g., the AVX-512 VBMI Base64 variants. The test class carries its own
    # @NativeImageBuildArgs (--macro:truffle).
    native_unittest(['com.oracle.svm.truffle.test.IntrinsicStubRuntimeCompilationTest', '--build-args'] + extra_build_args + ['--run-args', '--verbose'])
    # Vector API loads and stores on shared-arena memory segments from runtime-compiled Truffle
    # code (elide-dev/graal#261). The test class carries its own @NativeImageBuildArgs.
    native_unittest(['com.oracle.svm.truffle.test.SharedArenaVectorRuntimeCompilationTest', '--build-args'] + extra_build_args + ['--run-args', '--verbose'])
    # The encoded graphs are outlined from the mapped image into the jit role (.svm_outlined.jit):
    # mapped at the first compilation, and without them Truffle runs interpreter-only.
    native_unittest(['com.oracle.svm.truffle.test.OutlinedJitDataRuntimeCompilationTest', '--build-args'] + extra_build_args + ['--run-args', '--verbose'])

    # Run the image tier once. The JIT smoke test below is repeated with multiple
    # unrelated configurations (NMT, PLT/GOT, Ristretto, JDWP and collectors).
    truffle_aot_tier_native_tests(extra_build_args)
    truffle_linked_aot_tests(extra_build_args)
    truffle_linked_aot_tests(['--control'] + extra_build_args)

    _truffle_runtime_compilation_test(extra_build_args)
    # Compilation isolates hand the installed code's metadata over to the client isolate, which
    # must keep native memory tracking consistent (elide-dev/graal#194).
    _truffle_runtime_compilation_test(extra_build_args + ['--enable-monitoring=nmt'])
    # Runtime compilation must also work when AOT calls are routed through the PLT/GOT. Then
    # runtime-compiled code reaches PLT stubs via vtables.
    _truffle_runtime_compilation_test(extra_build_args + svm_experimental_options([
        '-H:+EnablePLTGOT',
        '--features=com.oracle.svm.hosted.pltgot.IdentityMethodAddressResolverFeature',
    ]))
    # Ristretto (JIT compilation of bytecode loaded at run time) in the same image as Truffle runtime
    # compilation. The image must build, Truffle code must deoptimize to its AOT entry points, and
    # Ristretto code, eagerly or while its frame is active, to the interpreter. With run-time class
    # loading, Truffle's runtime compilation must not reach blocklisted methods through overridden
    # exception methods when host calls unwrap reflective exceptions.
    _truffle_runtime_compilation_test(extra_build_args + svm_experimental_options([
        '-H:+RuntimeClassLoading',
        '-H:+GraalJITCompileAtRuntime',
        # The runtime-only lambda fixture needs its JDK functional interfaces in the image.
        '-H:Preserve=package=java.util.function',
    ]) + [
        '--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.interpreter.ristretto=ALL-UNNAMED',
        '--features=com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoDeoptimizationTest$TestFeature',
    ], extra_tests=['com.oracle.svm.test.junit.nativeimage.PackedCompressedReferenceTest',
                    'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoDeoptimizationTest', 'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoVarHandleTest',
                    'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoMethodHandleTest', 'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoDispatchTest',
                    'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoCallerClassTest', 'com.oracle.svm.test.junit.nativeimage.ristretto.RistrettoHubExtensionTest',
                    'com.oracle.truffle.sl.test.SLHostExceptionCauseOverrideTest'],
                    # RistrettoCallerClassTest checks that its caller lookups walk generated
                    # bytecode-handler stubs and handlers inlined into them (tail-call threading).
                    extra_run_args=['-Dcom.oracle.svm.test.ristretto=true', '-Dcom.oracle.svm.test.caller.expectStubs=true',
                                    '-Dcom.oracle.svm.test.caller.expectHandlerPairs=true'])
    # JDWP support enables the PLT/GOT and requires frame information for all methods, which must
    # not force deoptimization targets for runtime compilation. Its startup hook must also allow
    # the isolates used for runtime compilation.
    _truffle_runtime_compilation_test(extra_build_args + svm_experimental_options(['-H:+JDWP']))
    # JDWP keeps frame information for all methods, including image heap constants that are not
    # backed by a hosted object (e.g., from simulated class initialization, here in Guava classes
    # on the class path). The builder verifies that they are encoded (with builder assertions).
    native_unittest(['com.oracle.truffle.api.test.polyglot.LoomTest'] + truffle_args(extra_build_args + svm_experimental_options(['-H:+JDWP'])))

    # Continuation-backed virtual threads together with runtime compilation (JIT frames that are
    # frozen, invalidated while parked, and thawed). The tests fail instead of being skipped if the
    # image unexpectedly has no continuation support.
    continuations_build_args = extra_build_args + svm_experimental_options(['-H:+VMContinuationsWithRuntimeCompilation']) + [
        '--features=jdk.graal.compiler.truffle.test.NativeVirtualThreadTruffleTest$CustomSchedulerFeature',
        '--add-opens=java.base/java.lang=ALL-UNNAMED',
    ]
    native_unittest(['jdk.graal.compiler.truffle.test.NativeVirtualThreadTruffleTest', 'com.oracle.truffle.api.test.polyglot.LoomTest'] +
                    truffle_args(continuations_build_args) + ['-Dtruffle.test.RequireContinuationVirtualThreads=true'])


def _truffle_runtime_compilation_test(extra_build_args, extra_tests=None, extra_run_args=None):
    """Runs an SL test with immediate compilation and checks that runtime-compiled code was installed.

    extra_tests are built into the same image and run with it; extra_run_args are passed to the image.
    """
    with tempfile.NamedTemporaryFile(mode='w', delete=False) as logfile:
        logfile_name = logfile.name
    success = False
    try:
        native_unittest(['com.oracle.truffle.sl.test.SLFactorialTest'] + (extra_tests or []) + truffle_args(extra_build_args) +[
                    '-Dpolyglot.engine.AllowExperimentalOptions=true',
                    '-Dpolyglot.engine.CompileImmediately=true',
                    '-Dpolyglot.engine.BackgroundCompilation=false',
                    f'-Dpolyglot.log.file={logfile_name}',
                    '-Djdk.graal.PrintCompilation=true'
        ] + (extra_run_args or []))
        compilation_pattern = re.compile(r"^SubstrateCompilation-.*root_eval.*allocated start=0x([0-9a-f]*)$")
        with open(logfile_name, encoding='utf-8') as f:
            for line in f:
                match = compilation_pattern.match(line)
                if match and int(match.group(1), 16) != 0:
                    success = True
                    break
        if not success:
            mx.abort(f"Failed to find expected PrintCompilation output in log file: {logfile_name}.")
    finally:
        if success:
            os.unlink(logfile_name)


def _truffle_test_image_args_without_preinitialization():
    """
    truffle-test.jar (on the class path of every compiler native unit test) sets
    polyglot.image-build-time.PreinitializeContexts in its native-image.properties, which the image builder applies after,
    and so overrides, the command line. Excludes that file and passes its other arguments explicitly instead.
    """
    properties_path = 'META-INF/native-image/native-image.properties'
    with zipfile.ZipFile(mx.distribution('truffle:TRUFFLE_TEST').path) as jar:
        text = jar.read(properties_path).decode('utf-8')
    # Continuation lines end with a backslash; Args is then a single line.
    args_value = next((line.split('=', 1)[1] for line in text.replace('\\\n', ' ').splitlines() if line.strip().startswith('Args')), '')
    args = [a for a in shlex.split(args_value) if not a.startswith('-Dpolyglot.image-build-time.PreinitializeContexts=')]
    # Explicit engine fixtures preinitialize a different language and consume the global sources.
    args = [",".join(x for x in arg.split(",") if "ContextPreInitializationNativeImageTest$" not in x) for arg in args]
    return ['--exclude-config', '.*/truffle-test.jar', properties_path] + args


class _NativeImageBuildFailed(Exception):
    """An image build of native_unittest failed (see _capturing_image_build)."""


def _capturing_image_build(lines):
    """
    A native_image_wrapper for native_unittest: the image builds echo their output and also append it to `lines`, line by
    line, and a failing build raises _NativeImageBuildFailed instead of aborting mx.
    """
    def wrap(native_image):
        def build(args, **kwargs):
            def collect(line):
                line = line.rstrip('\r\n')
                lines.append(line)
                mx.log(line)
            image = native_image(args, out=collect, err=collect, nonZeroIsFatal=False, **kwargs)
            # The image is built into a new directory, so it only exists if this build succeeded.
            if not exists(image) and not exists(image + '.exe'):
                raise _NativeImageBuildFailed(image)
            return image
        return build
    return wrap


_TRUFFLE_AOT_SUMMARY_PREFIX = '[truffle-aot] '


def _check_truffle_aot_summary(output, expected):
    """
    Checks the `[truffle-aot]` build summary in the build output `output`: it has one line per root, exactly for the roots
    of `expected` (root name -> expected line, without the prefix and the root name), with the expected line. For a
    compiled root, the expected line is 'compiled', which matches any compilation statistics. Returns the errors.
    """
    compiled = re.compile(r'^ nodes=\d+ allocs=\d+ assumptions=\d+ as \S+ codeSize=\d+$')
    kept = re.compile(r'^ nodes=\d+ allocs=\d+ assumptions=\d+ as \S+ codeSize=\d+(: .*)$')
    errors = []
    lines = {}
    for line in output:
        if not line.startswith(_TRUFFLE_AOT_SUMMARY_PREFIX):
            continue
        status, _, rest = line[len(_TRUFFLE_AOT_SUMMARY_PREFIX):].partition(' ')
        name = re.match(r'[^ :]*', rest).group(0)
        if status not in ('compiled', 'skipped', 'kept') or not name:
            errors.append(f'unexpected Truffle AOT tier summary line: {line}')
        elif name in lines:
            errors.append(f'root {name} is in the Truffle AOT tier summary more than once: {lines[name]} and {line}')
        elif name not in expected:
            errors.append(f'unexpected root in the Truffle AOT tier summary: {line}')
        else:
            lines[name] = line
    for name, expected_line in expected.items():
        line = lines.get(name)
        if line is None:
            errors.append(f'root {name} is not in the Truffle AOT tier summary, expected: {expected_line}')
            continue
        status, _, rest = line[len(_TRUFFLE_AOT_SUMMARY_PREFIX):].partition(' ')
        details = rest[len(name):]
        expected_status, _, expected_details = expected_line.partition(' ')
        if expected_status != status:
            ok = False
        elif status == 'compiled':
            ok = compiled.match(details) is not None
        elif status == 'kept':
            match = kept.match(details)
            ok = match is not None and match.group(1) == ': ' + expected_details
        else:
            ok = details == ': ' + expected_details
        if not ok:
            errors.append(f'root {name}: expected "{expected_line}" in the Truffle AOT tier summary, found: {line}')
    return errors


# The size of AOT tier code the test images may compile per root: nodes after partial evaluation, and allocation sites
# (see TruffleBuildTimeCompilationFeature.allocationSites). A root above its limit fails the tests, to catch node and
# allocation explosions early. An exception names the root with its limit and the sites that need it. Allocations in
# callees that stay out of line (e.g., TruffleString operations) are not counted.
_AOT_MAX_NODES = 250
_AOT_MAX_NODES_EXCEPTIONS = {}
_AOT_MAX_ALLOCS = 0
_AOT_RESULT_BOX = 'Box(int): the result, boxed by the Object return of the root'
_AOT_THROW = 'Materialize(AOTTestException)x3, Materialize(TruffleStackTrace$LazyStackTrace), Materialize(TruffleStackTrace$TracebackElement): the thrown exception'
_AOT_MAX_ALLOCS_EXCEPTIONS = {
    **{name: (1, _AOT_RESULT_BOX) for name in ('assume', 'branch', 'ctxstable', 'deopt', 'instr', 'instrfirst', 'lateinval', 'twoassume', 'inlined')},
    **{name: (1, 'Box(long): the result, boxed by the Object return of the root') for name in ('assumeloop', 'loop', 'pollspin', 'spin')},
    **{f'add{i}': (2, 'Box(int), Box(long): the result, boxed by the Object return of the root, as an int or, on overflow, a long') for i in range(1, 8)},
    **{name: (3, 'Box(int)x2: results; Materialize(Object[]): the arguments of the recursive call') for name in ('recurse', 'drecurse')},
    **{name: (5, _AOT_THROW) for name in ('throw', 'thrower', 'throwinvalcallee', 'callapithrower')},
}


def _check_truffle_aot_sizes(output):
    """Checks the node and allocation counts of every compiled root in the `[truffle-aot]` summary of `output`."""
    errors = []
    for line in output:
        m = re.match(re.escape(_TRUFFLE_AOT_SUMMARY_PREFIX) + r'(?:compiled|kept) (\S+) nodes=(\d+) allocs=(\d+) ', line)
        if not m:
            continue
        name, nodes, allocs = m.group(1), int(m.group(2)), int(m.group(3))
        mx.log(f'[truffle-aot-size] {name} nodes={nodes} allocs={allocs}')
        max_nodes = _AOT_MAX_NODES_EXCEPTIONS.get(name, (_AOT_MAX_NODES,))[0]
        max_allocs = _AOT_MAX_ALLOCS_EXCEPTIONS.get(name, (_AOT_MAX_ALLOCS,))[0]
        if nodes > max_nodes:
            errors.append(f'root {name} compiles to {nodes} nodes, more than {max_nodes}')
        if allocs > max_allocs:
            errors.append(f'root {name} allocates at {allocs} sites, more than {max_allocs}')
    return errors


def truffle_aot_tier_native_tests(extra_build_args=None, run_args=None):
    """
    Builds a test image that compiles pre-initialized Truffle call targets at build time (the AOT tier), checks its
    build summary, and runs the AOT tier native tests. Then checks that -H:+TruffleAOTFailOnError fails the build.
    """
    with tempfile.TemporaryDirectory(prefix='truffle-aot-') as tmp:
        _run_truffle_aot_tier_native_tests(tmp, extra_build_args or [], run_args)


def _run_truffle_aot_tier_native_tests(tmp, extra_build_args, run_args):
    fixtures = {}
    for name, code in [('add1', 'add:1'), ('add2', 'add:2'), ('add3', 'add:3'), ('refuse', 'refuse'), ('throw', 'throw'), ('recurse', 'recurse'), ('call', 'call'),
                       ('add4', 'add:4'), ('assume', 'assume'), ('buildinval', 'buildinval'), ('spin', 'spin'), ('add5', 'add:5'), ('add6', 'add:6'),
                       ('throwcall', 'throwcall'), ('deopt', 'deopt'), ('drecurse', 'drecurse'), ('branch', 'branch'), ('pollspin', 'pollspin'),
                       ('instr', 'instr'), ('instrfirst', 'instrfirst'), ('assumeloop', 'assumeloop'), ('loop', 'loop'), ('throwinval', 'throwinval'),
                       ('lateinval', 'lateinval'), ('typed', 'typed'), ('typedcall', 'typedcall'),
                       ('twoassume', 'twoassume'), ('callapi', 'callapi'), ('retcall', 'retcall'), ('strcat', 'strcat'), ('inlined', 'inlined')]:
        path = os.path.join(tmp, name + '.aot')
        with open(path, 'w', encoding='utf-8') as f:
            f.write(code)
        fixtures[name] = path
    sources = ','.join('AOTTierTestLanguage:' + p for p in fixtures.values())
    image_options = ['-H:MaxRuntimeCompileMethods=5500', '-H:-SupportCompileInIsolates', '-H:+TruffleAOTPrintSummary',
                     # Fails the build if a deoptimization target lacks an entry point that AOT tier code needs.
                     '-H:+VerifyDeoptSourceEntryPoints']
    build_args = extra_build_args + svm_experimental_options(image_options) + _truffle_test_image_args_without_preinitialization() + [
        '-Dpolyglot.image-build-time.PreinitializeContexts=AOTTierTestLanguage',
        '-Dpolyglot.image-build-time.PreinitializeCodeSharing=true',
        '-Dpolyglot.image-build-time.PreinitializeSources=' + sources,
        '-Dpolyglot.image-build-time.AOTCompile=true',
        # AOTTestBuildTimeInvalidationFeature invalidates an assumption of the "buildinval" root after it was compiled, and
        # one of "lateinval" after the image heap snapshot was sealed. AOTTestPreinitializedSourcesFeature registers the
        # "add7" source with a MIME type (org.graalvm.polyglot.PreinitializedSources).
        '--features=jdk.graal.compiler.truffle.test.aot.AOTTestBuildTimeInvalidationFeature,jdk.graal.compiler.truffle.test.aot.AOTTestPreinitializedSourcesFeature',
    ]
    # The final state of each root in the build summary, which has no other roots: all fixtures are compiled, except these.
    # "call", "throwcall", "throwinval", "typedcall", "callapi" and "retcall" also create the roots "callee", "thrower",
    # "throwinvalcallee", "typedcallee", "callapithrower" and "retcallee". The engine's
    # RootNode.Constant root has no guest language, so it is not in the summary.
    expected_summary = {name: 'compiled' for name in list(fixtures) + ['thrower', 'throwinvalcallee', 'typedcallee', 'callapithrower', 'add7']}
    expected_summary.update({
        'refuse': 'skipped root refused AOT (cloneForAOT or prepareForAOT)',
        'callee': 'skipped executed at build time',
        'retcallee': 'skipped executed at build time',
        'buildinval': 'skipped assumption invalidated during build: aot-build-test',
        'lateinval': 'kept assumption invalidated after heap snapshot: aot-late-test',
    })
    # Each test class runs in an image run of its own (of the same image): only the first engine of a run that can use the
    # pre-initialized context adopts the pre-initialized engine, and some classes need that engine to have other options.
    test_classes = ['jdk.graal.compiler.truffle.test.aot.' + c for c in ['AOTTierNativeTest', 'AOTTierThresholdOneNativeTest', 'AOTTierConcurrencyNativeTest',
                                                                           'AOTTierDeepRecursionNativeTest', 'AOTTierPreinitRefusedNativeTest',
                                                                           'AOTTierIncompatibleOptionsNativeTest', 'AOTTierBoundEngineNativeTest', 'AOTTierPatchNativeTest']]
    build_output = []
    try:
        native_unittest(test_classes + ['--test-classes-per-run', '1'] + truffle_args(build_args) + (run_args or []),
                        native_image_wrapper=_capturing_image_build(build_output))
    except _NativeImageBuildFailed:
        mx.abort('The Truffle AOT tier test image failed to build')
    errors = _check_truffle_aot_summary(build_output, expected_summary)
    # Node and allocation explosions, e.g., "strcat" if TruffleString operations were inlined (1178 nodes instead of
    # 132, see BuildTimePEGraphDecoder.isOutOfLine).
    errors += _check_truffle_aot_sizes(build_output)

    # Without code sharing, the AOT code belongs to the pre-initialized context itself, which the first context of the
    # image run adopts and patches ("bound" pre-initialization). "patchstate" and "ctxstable" fold context state that
    # patching changes and leaves unchanged.
    bound_fixtures = {'add1': fixtures['add1']}
    for name in ('patchstate', 'ctxstable'):
        bound_fixtures[name] = os.path.join(tmp, name + '.aot')
        with open(bound_fixtures[name], 'w', encoding='utf-8') as f:
            f.write(name)
    bound_args = [a for a in build_args if not a.startswith(('-Dpolyglot.image-build-time.PreinitializeCodeSharing=', '-Dpolyglot.image-build-time.PreinitializeSources=', '--features='))]
    bound_args += ['-Dpolyglot.image-build-time.PreinitializeSources=' + ','.join('AOTTierTestLanguage:' + p for p in bound_fixtures.values())]
    bound_output = []
    try:
        native_unittest(['jdk.graal.compiler.truffle.test.aot.AOTTierBoundPreinitNativeTest'] + truffle_args(bound_args) + (run_args or []),
                        native_image_wrapper=_capturing_image_build(bound_output))
    except _NativeImageBuildFailed:
        mx.abort('The Truffle AOT tier test image without code sharing failed to build')
    errors += _check_truffle_aot_summary(bound_output, {name: 'compiled' for name in bound_fixtures})
    errors += _check_truffle_aot_sizes(bound_output)

    # A root that is not compiled fails the build with -H:+TruffleAOTFailOnError: "refuse" refuses AOT. Roots executed at
    # build time do not. So does a root above -H:TruffleAOTMaxRootNodes ("recurse": 198 nodes) or
    # -H:TruffleAOTMaxRootAllocations ("throw": 5 sites).
    fail_args = build_args + svm_experimental_options(['-H:+TruffleAOTFailOnError', '-H:TruffleAOTMaxRootNodes=150', '-H:TruffleAOTMaxRootAllocations=4'])
    fail_output = []
    expected_errors = ["Truffle AOT tier: root 'refuse' was not compiled: root refused AOT (cloneForAOT or prepareForAOT)",
                       "Truffle AOT tier: root 'recurse' has ",
                       "Truffle AOT tier: root 'throw' allocates at 5 sites, more than -H:TruffleAOTMaxRootAllocations=4: Materialize(AOTTestLanguage$AOTTestException)x3, "]
    # "callee" was executed at build time: not eligible by design, so not an error. The engine's RootNode.Constant root has
    # no guest language, so it is not even selected.
    unexpected_errors = ["Truffle AOT tier: root 'callee' was not compiled", "Truffle AOT tier: root 'RootNode.Constant"]
    try:
        native_unittest(['jdk.graal.compiler.truffle.test.aot.AOTTierNativeTest'] + truffle_args(fail_args),
                        native_image_wrapper=_capturing_image_build(fail_output))
    except _NativeImageBuildFailed:
        mx.log('TruffleAOTFailOnError failed the build as expected')
        for expected_error in expected_errors:
            if not any(expected_error in line for line in fail_output):
                errors.append(f'expected the build output of -H:+TruffleAOTFailOnError to contain: {expected_error}')
        for unexpected_error in unexpected_errors:
            if any(unexpected_error in line for line in fail_output):
                errors.append(f'expected the build output of -H:+TruffleAOTFailOnError not to contain: {unexpected_error}')
    else:
        errors.append('expected -H:+TruffleAOTFailOnError to fail the build because of the refusing root')
    if errors:
        mx.abort('Truffle AOT tier native tests failed:\n' + '\n'.join(errors))


@mx.command(suite.name, 'truffle-linked-aot-tests', '[--control] [image-builder-args...]')
def truffle_linked_aot_tests(args):
    """Run independent first-call cases. --control builds without the AOT tier."""
    control = '--control' in args
    cases = ['Control'] if control else ['', 'Loop', 'Handoff', 'Exception']
    classes = ['jdk.graal.compiler.truffle.test.aot.LinkedBytecode' + case + 'NativeTest' for case in cases]
    with tempfile.TemporaryDirectory(prefix='linked-aot-') as tmp:
        source = os.path.join(tmp, 'linked.aot')
        with open(source, 'w', encoding='utf-8') as f:
            f.write('linked')
        build_args = [a for a in args if a != '--control'] + _truffle_test_image_args_without_preinitialization() + [
            '-Dpolyglot.image-build-time.PreinitializeContexts=AOTTierTestLanguage',
            '-Dpolyglot.image-build-time.PreinitializeCodeSharing=true',
            '-Dpolyglot.image-build-time.PreinitializeSources=AOTTierTestLanguage:' + source,
            '-Dpolyglot.image-build-time.AOTCompile=' + str(not control).lower(),
        ] + svm_experimental_options(['-H:MaxRuntimeCompileMethods=5500', '-H:-SupportCompileInIsolates', '-H:+TruffleAOTPrintSummary',
                                      '-H:+VerifyDeoptSourceEntryPoints', '-H:+TruffleAOTFailOnError'])
        native_unittest(classes + ['--test-classes-per-run', '1'] + truffle_args(build_args))


@mx.command(suite.name, 'truffle-aot-native-tests', '[image-builder-args...]')
def truffle_aot_native_tests(args):
    """Builds and runs the Truffle AOT tier native unit tests; arguments are passed to the image builder."""
    truffle_aot_tier_native_tests(args)


def svm_gate_body(args, tasks):
    with Task('module build demo', tasks, tags=[GraalTags.hellomodule]) as t:
        if t:
            hellomodule(args.extra_image_builder_arguments)
            hellomodule(args.extra_image_builder_arguments + svm_experimental_options(['-H:+StrictRuntimeJavaOptions']))
            hellomodule(args.extra_image_builder_arguments + svm_experimental_options(['-H:+ClassForNameRespectsClassLoader', '-H:+StrictRuntimeJavaOptions']))
            hellomodule(args.extra_image_builder_arguments + svm_experimental_options(['-H:+RuntimeClassLoading', '-H:+AllowJRTFileSystem', '-H:+StrictRuntimeJavaOptions']))
            sqlmoduletest(args.extra_image_builder_arguments)
            smalljdktest(args.extra_image_builder_arguments)

    with Task('image demos', tasks, tags=[GraalTags.helloworld]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                image_demo_task(args.extra_image_builder_arguments)
                helloworld(svm_experimental_options(['-H:+RunMainInNewThread']) + args.extra_image_builder_arguments)
                # GR-81380: primitive tracking without predicates must preserve void returns.
                helloworld(['--build-only'] + svm_experimental_options(['-H:+TrackPrimitiveValues', '-H:-UsePredicates']) + args.extra_image_builder_arguments)
                # GR-74135: Instantiate the configured concrete class when its instance main is
                # inherited from an abstract superclass.
                helloworld(['--variant', 'inheritedInstance'] + args.extra_image_builder_arguments)
                # GR-82520: Run-time class loading in an image without foreign function support must
                # not touch its foreign-functions singleton when the analysis did not reach it.
                helloworld(svm_experimental_options(['-H:+RuntimeClassLoading', '-H:-ForeignAPISupport']) + args.extra_image_builder_arguments)
                if mx.is_linux() and mx.get_arch() == 'amd64':
                    # Control flow integrity in an image without virtual threads: the backend's
                    # continuation shadow stack code must not need continuations to be reachable.
                    helloworld(svm_experimental_options(['-H:CFI=SW_NONATIVE']) + args.extra_image_builder_arguments)
                    # -H:CFI=SW images trap at startup (elide-dev/graal#336): build only.
                    helloworld(['--build-only'] + svm_experimental_options(['-H:CFI=SW']) + args.extra_image_builder_arguments)
                    # -H:CFI=HW links only against shadow stack compatible static libraries
                    # (SVM_CET_STATIC_LIBS, see ShadowStackFeature). Without them, compile and
                    # write the object file but do not link.
                    cet_static_libs = mx.get_env('SVM_CET_STATIC_LIBS')
                    if cet_static_libs:
                        helloworld(svm_experimental_options(['-H:CFI=HW', '-H:CLibraryPath=' + cet_static_libs]) + args.extra_image_builder_arguments)
                    else:
                        helloworld(['--build-only'] + svm_experimental_options(['-H:CFI=HW', '-H:+ExitAfterRelocatableImageWrite']) + args.extra_image_builder_arguments)

    if platform_name() in ('linux-amd64', 'linux-aarch64'):
        with Task('Code Compression and PLT/GOT HelloWorld', tasks, tags=[GraalTags.codecompression_smoketest]) as t:
            if t:
                # Test basic PLT/GOT functionality first
                helloworld(['--output-path', join(svmbuild_dir(suite), 'pltgot-smoketest-helloworld')]
                           + IMAGE_ASSERTION_FLAGS + args.extra_image_builder_arguments
                           + ['--features=com.oracle.svm.hosted.pltgot.IdentityMethodAddressResolverFeature']
                           + svm_experimental_options(['-H:+EnablePLTGOT']))
                helloworld(['--output-path', join(svmbuild_dir(suite), 'codecompression-smoketest-helloworld')]
                           + IMAGE_ASSERTION_FLAGS + args.extra_image_builder_arguments
                           + svm_experimental_options(['-H:+EnableCodeCompression']))
                # Compressed code shares the compressed frame information of the image code info.
                helloworld(['--variant', 'stackTrace', '--output-path', join(svmbuild_dir(suite), 'codecompression-smoketest-stacktrace')]
                           + IMAGE_ASSERTION_FLAGS + args.extra_image_builder_arguments
                           + svm_experimental_options(['-H:+EnableCodeCompression']))

    with Task('terminus helloworld', tasks, tags=[GraalTags.terminus]) as t:
        if t: _run_terminus_gate(args)

    with Task('image debuginfotest', tasks, tags=[GraalTags.debuginfotest]) as t:
        if t:
            if mx.is_windows():
                mx.warn('debuginfotest does not work on Windows')
            else:
                with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                    debuginfotest(['--output-path', svmbuild_dir()] + args.extra_image_builder_arguments)

    with Task('image layereddebuginfotest', tasks, tags=[GraalTags.debuginfotest]) as t:
        if t:
            if mx.is_windows():
                mx.warn('layereddebuginfotest does not work on Windows')
            elif mx.is_darwin() and platform.machine() == "arm64":
                mx.warn('layered images do not currently work on ARM macOS')
            # Running debuginfotest with layers does not work for static builds
            elif '--static' not in args.extra_image_builder_arguments:
                with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                    layereddebuginfotest(['--output-path', svmbuild_dir()] + args.extra_image_builder_arguments)

    with Task('image debughelpertest', tasks, tags=[GraalTags.debuginfotest]) as t:
        if t:
            if mx.is_windows():
                mx.warn('debughelpertest does not work on Windows')
            else:
                with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                    gdbdebughelperstest(['--output-path', svmbuild_dir()] + args.extra_image_builder_arguments)

    with Task('standalone pointsto unittests', tasks, tags=[GraalTags.standalone_pointsto_unittests]) as t:
        if t:
            if '--static' in args.extra_image_builder_arguments:
                mx.warn('Skipping standalone pointsto unittests if --static.')
            elif mx.is_windows():
                mx.warn('Skipping standalone pointsto unittests on Windows.')
            else:
                standalone_pointsto_unittest(['espresso'])
                standalone_pointsto_unittest(['host'])

    with Task('Hosted unit tests', tasks, tags=[GraalTags.hosted_unittests]) as t:
        if t:
            # This scan runs separately under the check_svm_invariants tag.
            _hosted_unittests(exclude_tests=['com.oracle.svm.test.junit.hosted.CheckSVMInvariants'])

    with Task('native unittests', tasks, tags=[GraalTags.native_unittests, GraalTags.all_native_unittests]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS):
                native_unittests_task(args.extra_image_builder_arguments)
                # This subclass runs the compression tests with the recorder enabled. Their
                # hosted fixture lives in a separate image, outside the default test group.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.HeapBlobProfileRecordingTest', '--build-args'] + args.extra_image_builder_arguments)
                # Ristretto requires runtime compilation, which no feature configures for the
                # analysis without Truffle. Downcalls registered at build time must then not be
                # specialized for runtime compilation (elide-dev/graal#198).
                native_unittest(['com.oracle.svm.test.junit.nativeimage.foreign.ForeignTests', '--build-args'] + svm_experimental_options([
                    '-H:+RuntimeClassLoading', '-H:+GraalJITCompileAtRuntime']) + args.extra_image_builder_arguments)
                if '--static' not in args.extra_image_builder_arguments:
                    native_image_context_run(_foreign_ristretto_shared_library, args.extra_image_builder_arguments)
                # Shared arenas together with the Vector API (GR-65162). The test class declares the
                # required build arguments (--add-modules=jdk.incubator.vector, ...) with
                # @NativeImageBuildArgs, so it is excluded from the default image group above.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.foreign.SharedArenaVectorAPITest', '--build-args'] + args.extra_image_builder_arguments)
                native_unittest(['com.oracle.svm.test.junit.nativeimage.foreign.HeapSegmentVectorAPITest', '--build-args'] + args.extra_image_builder_arguments)
                # Code cache size counters (non-heap memory usage) while runtime-compiled code is
                # installed and freed, with and without compilation isolates (elide-dev/graal#227).
                # The test class declares its build arguments with @NativeImageBuildArgs.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.RuntimeCodeMemoryUsageTest', '--build-args'] + args.extra_image_builder_arguments)
                # Implicit exception metadata reduction scoped by class name patterns. The test class
                # declares the scope with @NativeImageBuildArgs.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.ScopedImplicitExceptionStackTraceTest', '--build-args'] + args.extra_image_builder_arguments)
                # Continuation-backed virtual threads with runtime compilation (elide-dev/graal#6)
                # and virtual thread mount listeners. Both test classes declare their build
                # arguments with @NativeImageBuildArgs, so they are excluded from the default image
                # group above, which runs the other continuation tests.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.continuations.ContinuationsWithRuntimeCompilationTest', '--build-args'] + args.extra_image_builder_arguments)
                native_unittest(['com.oracle.svm.test.junit.nativeimage.continuations.VirtualThreadMountListenerTest', '--build-args'] + args.extra_image_builder_arguments)
                # Deoptimization that materializes several target frames, in default mode and
                # without return address patching (deoptimization return trampoline, elide-dev/graal#337).
                # Exercise outlined deopt frames without relying on graph inflation to map them.
                native_unittest(['com.oracle.svm.test.junit.nativeimage.DeoptMaterializationTest', '--build-args'] + svm_experimental_options([
                    '-H:-CompressGraphEncodings', '-H:HeapBlobChunkSize=16384']) + args.extra_image_builder_arguments)
                native_unittest(['com.oracle.svm.test.junit.nativeimage.DeoptMaterializationTest', '--build-args'] + svm_experimental_options([
                    '-H:-DeoptPatchReturnAddresses']) + args.extra_image_builder_arguments)
                # Intrinsic stubs with AVX-512 fast paths behind run-time CPU feature checks. The default
                # image group runs this test without such checks; this image enables them, with CLMUL
                # and AES in the baseline so that the CRC32 and AES-GCM stubs exist in AOT code.
                if mx.get_arch() == 'amd64':
                    native_unittest(['com.oracle.svm.test.junit.nativeimage.RuntimeCheckedIntrinsicStubsTest', '--build-args', '-H:CPUFeatures=AES,CLMUL'] + svm_experimental_options([
                        '-H:RuntimeCheckedCPUFeatures=' + ','.join(RUNTIME_CHECKED_AVX512_FEATURES)]) + args.extra_image_builder_arguments)

    generic_field_type_tags = [GraalTags.native_unittests, GraalTags.all_native_unittests, GraalTags.generic_field_type]
    with Task('generic field type', tasks, tags=generic_field_type_tags) as t:
        if t:
            generic_field_type_test_task(args.extra_image_builder_arguments)

    runtime_assertions_tags = [GraalTags.runtime_assertions, GraalTags.native_unittests, GraalTags.all_native_unittests]
    with Task('runtime assertions', tasks, tags=runtime_assertions_tags) as t:
        if t:
            runtime_assertions_test_task(args.extra_image_builder_arguments)

    with Task('runtime classpath resource lookup', tasks, tags=[GraalTags.native_unittests]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS):
                runtime_classpath_resource_test_task(args.extra_image_builder_arguments)

    # Keep the shared native_unittests gate aligned with GitHub Actions and other low-cost presubmits.
    # The internal all_native_unittests tag opts into the more expensive custom @NativeImageBuildArgs
    # image groups without changing the behavior of existing public gate consumers. Separate Task
    # instances allow the standard mx gate --partial mechanism to distribute the custom groups.
    for custom_batch in NATIVE_UNITTEST_CUSTOM_BATCHES:
        with Task(f'all_native_unittests {custom_batch}', tasks, tags=[GraalTags.all_native_unittests]) as t:
            if t:
                with native_image_context(IMAGE_ASSERTION_FLAGS):
                    native_unittests_task(
                        args.extra_image_builder_arguments,
                        include_custom_test_groups=True,
                        include_default_test_group=False,
                        custom_batch=custom_batch,
                    )

    with Task('SVM invariants', tasks, tags=[GraalTags.check_svm_invariants]) as t:
        if t:
            jvm_unittest(["-Dsvm.invariants.VerifyReflectionUsage.mode=check_exclude_list", "CheckSVMInvariants"])

    with Task('java.desktop integration tests', tasks, tags=[GraalTags.java_desktop_integration]) as t:
        if t:
            if '--static' in args.extra_image_builder_arguments:
                mx.warn('java.desktop integration tests do not run for static images')
            else:
                with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                    java_desktop_integration_task(native_image, args.extra_image_builder_arguments)

    with Task('conditional configuration tests', tasks, tags=[GraalTags.condconfig]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                conditional_config_task(native_image)

    with Task('Run Truffle Compiler unittests with SVM image', tasks, tags=[GraalTags.truffle_unittests]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                truffle_unittest_task(args.extra_image_builder_arguments)

    with Task('Run Truffle NFI unittests with SVM image', tasks, tags=[GraalTags.truffle_unittests]) as t:
        if t:
            with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
                if '--static' in args.extra_image_builder_arguments:
                    mx.warn('NFI unittests use dlopen and thus do not work with statically linked executables')
                else:
                    testlib = mx_subst.path_substitutions.substitute('-Dnative.test.path=<path:truffle:TRUFFLE_TEST_NATIVE>')
                    native_unittest_args = ['com.oracle.truffle.nfi.test', '--build-args',
                                            '--macro:truffle',
                                            '--language:nfi',
                                            '--add-exports=java.base/jdk.internal.module=ALL-UNNAMED',
                                            '-H:MaxRuntimeCompileMethods=2000',] + args.extra_image_builder_arguments + [
                                            '--run-args', testlib, '--very-verbose', '--enable-timing']
                    native_unittest(native_unittest_args)

    with Task('Check mx native-image --help', tasks, tags=[GraalTags.nativeimagehelp]) as t:
        if t:
            mx.log('Running mx native-image --help output check.')
            # This check works by scanning stdout for the 'Usage' keyword. If that keyword does not appear, it means something broke mx native-image --help.
            def help_stdout_check(output):
                if 'Usage' in output:
                    help_stdout_check.found_usage = True

            help_stdout_check.found_usage = False
            # mx native-image --help is definitely broken if a non zero code is returned.
            mx.run(['mx', 'native-image', '--help'], out=help_stdout_check, nonZeroIsFatal=True)
            if not help_stdout_check.found_usage:
                mx.abort('mx native-image --help does not seem to output the proper message. This can happen if you add extra arguments the mx native-image call without checking if an argument was --help or --help-extra.')

            mx.log('mx native-image --help output check detected no errors.')

    with Task('Check BuildOptions.md table is up-to-date', tasks, tags=[GraalTags.nativeimagehelp]) as t:
        if t:
            mx_substratevm_docs.verify_build_options_table()

    with Task('Check ContainerLibrary annotations', tasks, tags=[GraalTags.check_libcontainer_annotations]) as t:
        if t:
            mx.command_function("check-libcontainer-annotations")([])
    with Task('Check libsvm_container namespace', tasks, tags=[GraalTags.check_libcontainer_namespace]) as t:
        if t:
            # verify that removing and reapplying the libcontainer namespaces does not lead to a diff
            mx.command_function(LIBCONTAINER_NAMESPACE)(["remove"])
            mx.command_function(LIBCONTAINER_NAMESPACE)(["add"])
            git_output = suite.vc.git_command(suite.vc_dir, ["status", "--untracked-files=no", "--porcelain"])
            if git_output != "":
                mx.log_error(f"mx {LIBCONTAINER_NAMESPACE} remove/add modified files:")
                mx.log_error(mx.colorize(git_output, color="magenta", bright=True, stream=sys.stderr))
                mx.abort(textwrap.dedent(f"""
                    This means a change broke the automated libsvm_container namespace handling.
                    Be sure that this is intentional.

                    You can resolve this by
                      * reverting the change that causes the diff
                      * adopting mx {LIBCONTAINER_NAMESPACE} to handle the new case
                      * disable this gate if there is a good reason for it
                    """))

    with Task('Validate JSON build info', tasks, tags=[GraalTags.helloworld]) as t:
        if t:
            json_and_schema_file_pairs = [
                ('build-artifacts.json', 'build-artifacts-schema-v0.9.0.json'),
                ('build-output.json', 'build-output-schema-v0.9.4.json'),
            ]

            build_output_file = join(svmbuild_dir(), 'build-output.json')
            helloworld(['--output-path', svmbuild_dir()] + svm_experimental_options([f'-H:BuildOutputJSONFile={build_output_file}', '-H:+GenerateBuildArtifactsFile']))

            schemas_dir = os.path.join(suite.dir, '..', 'docs', 'reference-manual', 'native-image', 'assets')
            mx_sdk.validate_dir_files_with_file_schema_pairs(schemas_dir, svmbuild_dir(), json_and_schema_file_pairs)

    with Task('Validate synchronized skills assets', tasks, tags=[GraalTags.helloworld]) as t:
        if t:
            _abort_if_skills_are_not_synchronized()

    with Task('java agent tests', tasks, tags=[GraalTags.java_agent]) as t:
        if t:
            java_agent_test(args.extra_image_builder_arguments)


def _verify_guest_runtime_bytecodes():
    """Check the private guest archive before launching the isolated VM."""
    runtime = mx.distribution('substratevm:SVM_GUEST_SNIPPETS')
    archive = join(_vm_home(None), 'lib', 'svm', 'builder', 'guest', 'svm-snippets.jar')
    with zipfile.ZipFile(archive) as guest:
        files = [name for name in guest.namelist() if not name.endswith('/')]
        if len(files) != len(set(files)):
            mx.abort('Duplicate entries in the Native Image guest archive.')
        classes = {name for name in files if name.endswith('.class')}
        if classes != runtime.guest_classes:
            mx.abort(f'Unexpected or missing guest class files: {sorted(classes ^ runtime.guest_classes)}')
        if set(files) - classes != {'META-INF/MANIFEST.MF', 'graal_isolate.preamble'}:
            mx.abort('Unexpected metadata in the Native Image guest archive.')
        for name in classes:
            if 'PluginFactory_' in name or name.endswith(('Feature.class', '_ServiceRegistration.class', 'TestingBackdoor.class')):
                mx.abort(f'Builder implementation leaked into the Native Image guest archive: {name}')
        with zipfile.ZipFile(mx.distribution('substratevm:SVM').path) as builder:
            if guest.read('graal_isolate.preamble') != builder.read('graal_isolate.preamble'):
                mx.abort('The guest and builder disagree on the isolate header preamble.')
            for name in builder.namelist():
                if name.endswith('.class') and name not in classes and b'Ljdk/graal/compiler/api/replacements/Snippet;' in builder.read(name):
                    mx.abort(f'Snippet class missing from the Native Image guest archive: {name}')


@mx.command(suite.name, 'terminus-builder', usage_msg='[--hosted]')
def terminus_builder(args):
    """Check the Linux AMD64 Elide CE generator with the pinned Myna loader and native clients."""
    if not mx.is_linux() or mx.get_arch() != 'amd64':
        mx.abort('The compiled Terminus builder checks require Linux AMD64 with glibc.')
    parser = ArgumentParser(prog='mx terminus-builder')
    parser.add_argument('--hosted', action='store_true', help='Run the same checks with the JVM-hosted generator.')
    options = parser.parse_args(args)
    script = join(suite.dir, '..', 'ci', 'elide', 'check-terminus-builder.py')
    mx.run([sys.executable, script, _vm_home(None), '--hosted' if options.hosted else '--without-hotspot',
            '--trust', '--foreign', '--libraries', '--myna-loader', *myna_inputs()])


@mx.command(suite.name, 'terminus-myna', usage_msg='[--host] [posix|loader|binding|generic|callbacks ...]')
def terminus_myna(args):
    """Exercise the pinned Myna generator and Linux AMD64 FFI bindings in Native Image."""
    if not mx.is_linux() or mx.get_arch() != 'amd64':
        mx.abort('The Terminus Myna checks require Linux AMD64 with glibc.')
    parser = ArgumentParser(prog='mx terminus-myna')
    parser.add_argument('--host', action='store_true', help='Use the default VMAccess implementation.')
    cases = ['posix', 'loader', 'binding', 'generic', 'callbacks']
    parser.add_argument('cases', nargs='*', metavar='CASE', help=', '.join(cases))
    options = parser.parse_args(args)
    for case in options.cases:
        if case not in cases:
            parser.error(f'Unknown case {case}. Choose from {", ".join(cases)}.')
    source, jspecify = myna_inputs()
    script = join(suite.dir, 'src', 'native-image-tests', 'terminus', 'myna', 'run.py')
    mx.run([sys.executable, script, _vm_home(None), source, jspecify, 'host' if options.host else 'espresso', *(options.cases or cases)])


def _run_terminus_headers(native_image, image_args, src, work, vm_bin):
    """Exercise guest entry points, user-defined C headers and the exported isolate API."""
    classes = join(work, 'header-classes')
    mx.run([join(vm_bin, 'javac'), '-g:none', '-parameters', '--add-modules', 'org.graalvm.nativeimage',
            '-d', classes, join(src, 'headers', 'GuestExports.java')])
    native_image(image_args + svm_experimental_options(['-H:CStandard=C11']) + [
        '--shared', '-cp', classes, '-o', join(work, 'libguest'),
    ])
    # The static declarations and the function pointer typedefs have the same include guards.
    # Compile each variant in its own translation unit.
    flags = ['cc', '-std=c11', '-Wall', '-Werror', '-I', work]
    mx.run(flags + ['-x', 'c', '-fsyntax-only', join(work, 'guest_api_dynamic.h')])
    executable = join(work, 'check-headers')
    mx.run(flags + [join(src, 'headers', 'guest.c'), '-L', work, '-lguest', '-Wl,-rpath,$ORIGIN', '-o', executable])
    mx.run([executable])


def _run_terminus_gate(args):
    # check for the espresso compiler stub suite
    espresso_compiler_stub = 'espresso-compiler-stub'
    if not mx.suite(espresso_compiler_stub, fatalIfMissing=False):
        mx.abort(f'The {espresso_compiler_stub} suite is required for running terminus.\n' +
                 f'Use `mx --dy /{espresso_compiler_stub}` to dynamically import it.')

    _verify_guest_runtime_bytecodes()
    image_args = svm_experimental_options(['-H:+RunMainInNewThread', '-H:+ValidateUniqueThreadLocalNames']) + [
        '-J-ea', '-J-esa', '-Dorg.graalvm.nativeimage.vmaccess.name=espresso',
    ] + args.extra_image_builder_arguments

    # The application and its feature are visible only in the guest. Check the C layout
    # cache produced by the same build that uses those layouts in the executable.
    with tempfile.TemporaryDirectory(prefix='terminus-cap-') as work:
        src = join(suite.dir, 'src', 'native-image-tests', 'terminus')
        classes = join(work, 'classes')
        probe = join(work, 'probe.jar')
        cache = join(work, 'cache')
        shutdown = pathlib.Path(work) / 'shutdown.log'
        vm_bin = join(_vm_home(None), 'bin')
        mx.run([join(vm_bin, mx.exe_suffix('javac')), '-d', classes, join(src, 'module-info.java'),
                join(src, 'probe', 'GuestLayouts.java'), join(src, 'probe', 'GuestRegistrations.java'),
                join(src, 'probe', 'GuestLoader.java'), join(src, 'probe', 'GuestAliases.java'),
                join(src, 'probe', 'GuestApplication.java')])
        os.remove(join(classes, 'probe', 'GuestApplication$OptionalPlugin.class'))
        with open(join(classes, 'probe', 'message.txt'), 'w', encoding='utf-8') as message:
            message.write('from the guest module')
        mx.run([join(vm_bin, mx.exe_suffix('jar')), '--create', '--file', probe, '-C', classes, '.', '-C', src, 'META-INF'])
        cache_args = svm_experimental_options(['-H:+NewCAPCache', '-H:CAPCacheDir=' + cache])
        with native_image_context() as native_image:
            executable = native_image(image_args + cache_args + [
                '-Dterminus.test.flag', '-Dterminus.test.value=first', '-Dterminus.test.value=second = last',
                '-J-Dterminus.test.private=builder', '-Dterminus.test.shutdown=' + str(shutdown),
                '--module-path=' + probe, '--initialize-at-build-time=probe.GuestApplication,probe.GuestLoader',
                '--initialize-at-run-time=probe.GuestApplication$Trigger', '--exact-reachability-metadata=probe',
                '--features=probe.GuestApplication$Registration', '--enable-native-access=terminus.probe',
                '-o', join(work, 'guestapp'),
                '-m', 'terminus.probe/probe.GuestApplication',
            ])
            if mx.is_linux() and mx.get_arch() == 'amd64':
                _run_terminus_headers(native_image, image_args, src, work, vm_bin)
        if not shutdown.is_file() or shutdown.read_text(encoding='utf-8') != 'closed':
            mx.abort('Expected the guest feature shutdown hook to run exactly once.')
        with open(join(cache, 'GuestLayouts_Headers.cap'), encoding='utf-8') as cap:
            key = 'NativeCodeInfo:GuestLayouts_Headers:ConstantInfo:TERMINUS_MODULE_PROBE:PropertyInfo:value='
            if not any(line.startswith(key) and int(line[len(key):], 16) == 731 for line in cap):
                mx.abort('Missing or incorrect C constant from the guest module.')
        # Keep the lookups dynamic so the builder cannot infer a registration.
        mx.run([executable, 'probe.GuestApplication$ConditionalTarget', 'probe.GuestApplication$PluginFactory',
                'probe.GuestRegistrations$Operation', 'probe.GuestRegistrations$Configured',
                'probe.GuestApplication$OptionalPlugin', 'probe.GuestApplication$BrokenPlugin', 'message.txt',
                'probe.GuestRegistrations$Messages'])

    # Require a linked executable with the expected output under the isolated VMAccess.
    run_helloworld_command(image_args, config=None, command_name='helloworld')


def _native_unittest_resource_args():
    # add resources that are not in jar but in the separate directory
    cp_entry_name = join(svmbuild_dir(), 'cpEntryDir')
    resources_from_dir = join(cp_entry_name, 'resourcesFromDir')
    simple_dir = join(cp_entry_name, 'simpleDir')
    micronaut_style_cp_entry_a = join(svmbuild_dir(), 'micronautStyleServicesA')
    micronaut_style_cp_entry_b = join(svmbuild_dir(), 'micronautStyleServicesB')
    micronaut_style_service_root = join('META-INF', 'native-image-resource-test')

    mx_util.ensure_dir_exists(resources_from_dir)
    mx_util.ensure_dir_exists(simple_dir)

    # Create/overwrite simple resource files (idempotent content write)
    for i in range(4):
        with open(join(resources_from_dir, f'cond-resource{i}.txt'), 'w', encoding='utf-8') as out:
            out.write(f"Conditional file{i}\n")
        with open(join(simple_dir, f'simple-resource{i}.txt'), 'w', encoding='utf-8') as out:
            out.write(f"Simple file{i}\n")

    def write_micronaut_style_service_entries(cp_entry, service_name, implementation_names):
        service_dir = join(cp_entry, micronaut_style_service_root, service_name)
        mx_util.ensure_dir_exists(service_dir)
        for implementation_name in implementation_names:
            with open(join(service_dir, implementation_name), 'w', encoding='utf-8') as out:
                out.write(implementation_name + '\n')

    write_micronaut_style_service_entries(micronaut_style_cp_entry_a, 'com.oracle.svm.test.ServiceA', [
        'com.oracle.svm.test.impl.ServiceAImpl1',
        'com.oracle.svm.test.impl.ServiceAImplShared',
    ])
    write_micronaut_style_service_entries(micronaut_style_cp_entry_a, 'com.oracle.svm.test.ServiceB', [
        'com.oracle.svm.test.impl.ServiceBImpl',
    ])
    write_micronaut_style_service_entries(micronaut_style_cp_entry_b, 'com.oracle.svm.test.ServiceA', [
        'com.oracle.svm.test.impl.ServiceAImpl2',
        'com.oracle.svm.test.impl.ServiceAImplShared',
    ])
    write_micronaut_style_service_entries(micronaut_style_cp_entry_b, 'com.oracle.svm.test.ServiceC', [
        'com.oracle.svm.test.impl.ServiceCImpl',
    ])

    return svm_experimental_options([
        '-cp', os.pathsep.join([cp_entry_name, micronaut_style_cp_entry_a, micronaut_style_cp_entry_b])
    ])


def _svm_unittest_feature_args():
    return [_native_unittest_features] + svm_experimental_options([
        '--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.jdk=ALL-UNNAMED',
        '--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.libjvm=ALL-UNNAMED',
        '--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.properties=ALL-UNNAMED',
        '--add-opens=org.graalvm.nativeimage.builder/com.oracle.svm.core.jdk=ALL-UNNAMED',
        '-H:AdditionalSecurityProviders=com.oracle.svm.test.junit.nativeimage.services.SecurityServiceTest$NoOpProvider,sun.security.pkcs11.SunPKCS11',
        '-H:AdditionalSecurityServiceTypes=com.oracle.svm.test.junit.nativeimage.services.SecurityServiceTest$JCACompliantNoOpService',
    ])


# Do not inline this, it's used from the enterprise repository.
def native_unittests_task(
        extra_build_args=None,
        include_custom_test_groups=False,
        include_default_test_group=True,
        custom_batch=None):
    computed = ['--build-args'] + (extra_build_args or [])
    if not include_custom_test_groups:
        computed = computed + ['--exclude-custom']
    if not include_default_test_group:
        computed = computed + ['--custom-only']
    native_image_context_run(
        lambda native_image, native_unittest_args: _native_unittest(
            native_image,
            native_unittest_args,
            custom_batch=custom_batch,
            configure_svm_tests=True,
        ),
        computed,
    )


def generic_field_type_test_task(extra_build_args=None):
    test_dir = join(suite.dir, 'src', 'native-image-tests', 'generic-field-type')
    output_dir = join(svmbuild_dir(), 'generic-field-type-test')
    if exists(output_dir):
        mx.rmtree(output_dir)
    mx_util.ensure_dir_exists(output_dir)

    sources = [
        join(test_dir, 'GenericFieldTypeReproducer.java'),
    ]
    mx.run([mx.get_jdk().javac, '-d', output_dir] + sources)

    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        field_build_args = svm_experimental_options([
            '-H:ReflectionConfigurationFiles=' + join(test_dir, 'reflect-config.json'),
        ]) + [
            '-cp', output_dir,
            '-o', join(output_dir, 'generic-field-type-reproducer'),
            'GenericFieldTypeReproducer',
        ]
        if extra_build_args is not None:
            field_build_args += extra_build_args
        field_image = native_image(field_build_args)

        field_output = []
        mx.run([field_image, 'referent', 'discovered', 'queue', 'next'], out=lambda line: field_output.append(line.rstrip()))
        expected_field_output = [
            'referent: T',
            'discovered: java.lang.ref.Reference<?>',
            'queue: java.lang.ref.ReferenceQueue<? super T>',
            'next: java.lang.ref.Reference',
        ]
        if field_output != expected_field_output:
            mx.abort('Unexpected generic field types: ' + str(field_output) + ' != ' + str(expected_field_output))


def runtime_assertions_test_task(extra_image_args=None):
    test_dir = join(suite.dir, 'src', 'native-image-tests', 'runtime-assertions')
    output_dir = join(svmbuild_dir(), 'runtime-assertions-test')
    if exists(output_dir):
        mx.rmtree(output_dir)
    mx_util.ensure_dir_exists(output_dir)

    sources = [
        join(test_dir, 'RuntimeAssertions.java'),
        join(test_dir, 'RuntimeLoadedAssertions.java'),
    ]
    mx.run([mx.get_jdk().javac, '-d', output_dir] + sources)

    test_class = 'runtimeassertions.RuntimeAssertions'
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        def build_assertion_image(name, assertion_args, image_options, main_class=test_class, classpath=output_dir, output_root=output_dir):
            build_args = []
            if classpath is not None:
                build_args += ['-cp', classpath]
            build_args += assertion_args + [
                '-o', join(output_root, name),
            ] + svm_experimental_options(image_options)
            if main_class is not None:
                build_args.append(main_class)
            if extra_image_args is not None:
                build_args += extra_image_args
            return native_image(build_args)

        assertion_image = build_assertion_image('runtime-assertions', [
            '-ea',
            '-esa',
        ], [
            '-H:+StrictRuntimeJavaOptions',
        ])

        # Each execution starts with fresh runtime assertion directives.
        test_cases = [
            [],
            ['-ea'],
            ['-ea', '-da'],
            ['-ea:runtimeassertions.ClassEnabled'],
            ['-ea:runtimeassertions...', '-da:runtimeassertions.ClassDisabled'],
            ['-ea', '-da:runtimeassertions...', '-ea:runtimeassertions.ClassEnabled'],
            ['-esa'],
            ['-esa', '-dsa'],
            ['-enableassertions:runtimeassertions.ClassEnabled', '-enablesystemassertions'],
            ['-enableassertions', '-disableassertions', '-enablesystemassertions', '-disablesystemassertions'],
        ]
        for runtime_args in test_cases:
            scenario = " ".join(runtime_args)
            mx.run([assertion_image] + runtime_args + ['--', scenario])

        legacy_assertion_image = build_assertion_image('runtime-assertions-legacy', [
            '-ea',
        ], [
            '-H:-StrictRuntimeJavaOptions',
        ])
        mx.run([legacy_assertion_image, 'legacy-build-time-status'])

        runtime_loaded_excluded_image = build_assertion_image('runtime-assertions-runtime-loaded-excluded', [
            '-ea',
        ], [
            '-H:IncludeResources=runtimeassertions/RuntimeLoadedAssertions.class',
            '-H:+StrictRuntimeJavaOptions',
            '-H:+RuntimeClassLoading',
        ])
        # Runtime-loaded classes must remain controlled by runtime directives even when image assertion code is excluded.
        runtime_loaded_test_cases = [
            ([], False),
            (['-ea'], True),
            (['-ea:runtimeassertions...'], True),
            (['-ea', '-da:runtimeassertions...'], False),
            (['-ea:runtimeassertions...', '-da:runtimeassertions.RuntimeLoadedAssertions'], False),
        ]
        for runtime_args, expected in runtime_loaded_test_cases:
            scenario = 'runtime-loaded:' + str(expected).lower()
            mx.run([runtime_loaded_excluded_image] + runtime_args + ['--', scenario])

        default_assertion_image = build_assertion_image('runtime-assertions-default', [], ['-H:-StrictRuntimeJavaOptions'])
        mx.run([default_assertion_image, 'code-excluded'])


@mx.command(suite.name, 'runtime-assertionstest', 'Builds and tests runtime assertion options in a native image.')
def runtime_assertionstest(args):
    runtime_assertions_test_task(args)


@mx.command(suite.name, 'crema-class-loading-benchmark', '[--no-verification] [benchmark-args]')
def crema_class_loading_benchmark(args):
    """
    Builds and runs a native image that measures how long Crema needs to parse and verify classes
    that are loaded at run time (com.oracle.svm.test.junit.nativeimage.CremaClassLoadingBenchmark).

    --no-verification builds the image without bytecode verification, to show what verification
    costs. Remaining arguments are passed to the image, for example -Dcrema.bench.rounds=20.
    """
    parser = ArgumentParser(prog='mx crema-class-loading-benchmark')
    parser.add_argument('--no-verification', action='store_true', help='Build the image with -R:ClassVerification=NONE')
    parser.add_argument('benchmark_args', nargs='*', default=[], help='Arguments passed to the image when it runs')
    parsed = parser.parse_args(args)
    svm_tests_jar = mx.distribution('substratevm:SVM_NATIVE_UNITTESTS').path
    output_path = join(svmbuild_dir(suite), 'crema-class-loading-benchmark')
    mx_util.ensure_dir_exists(output_path)
    image_path = join(output_path, 'cremaclassloadingbenchmark')
    build_args = ['-cp', svm_tests_jar] + svm_experimental_options(['-H:+RuntimeClassLoading'])
    if parsed.no_verification:
        build_args.append('-R:ClassVerification=NONE')
    build_args += ['-o', image_path, 'com.oracle.svm.test.junit.nativeimage.CremaClassLoadingBenchmark']

    def build_and_run(native_image, _):
        native_image(build_args)
        mx.run([image_path] + parsed.benchmark_args)

    native_image_context_run(build_and_run)


def _shenandoah_runtime_test_defaults(args):
    collector = next((arg.split('=', 1)[1] for arg in reversed(args) if arg.startswith('--gc=')), 'shenandoah')
    if collector == 'shenandoah':
        return ['-H:ShenandoahGCMode=passive'], ['-XX:+UnlockDiagnosticVMOptions']
    return [], []


@mx.command(suite.name, 'shenandoah-metaspace-test', '[native-image options]')
def shenandoah_metaspace_test(args):
    """Build and run isolated runtime class-loading and metaspace allocation tests."""
    output_dir = join(svmbuild_dir(), platform_name(), 'shenandoah-metaspace-test')
    classes_dir = join(output_dir, 'classes')
    payload_dir = join(output_dir, 'payload')
    for directory in [classes_dir, payload_dir]:
        mx_util.ensure_dir_exists(directory)
    source_dir = join(suite.dir, 'src', 'native-image-tests', 'shenandoah')
    mx.run([mx.get_jdk().javac, '-d', classes_dir, join(source_dir, 'RuntimeMetaspaceProbe.java')])
    # Keep the payload off the image classpath so defineClass must parse it at run time.
    mx.run([mx.get_jdk().javac, '-d', payload_dir, join(source_dir, 'RuntimeLoadedPayload.java')])
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        mode_args, runtime_args = _shenandoah_runtime_test_defaults(args)
        build_args = ['--gc=shenandoah'] + svm_experimental_options(mode_args + [
            '-H:+RuntimeClassLoading', '-H:MaxMetaspaceSize=8m'])
        image = native_image(build_args + args + ['-cp', classes_dir, '-o', join(output_dir, 'metaspace-test'), 'RuntimeMetaspaceProbe'])
        mx.run([image, '-Xms32m', '-Xmx64m', '-XX:-UsePerfData', '-XX:+PrintGC'] + runtime_args + [
                join(payload_dir, 'RuntimeLoadedPayload.class')], timeout=120)
        mx.run([mx.get_jdk().javac, '-cp', mx.classpath(['SVM']), '-d', classes_dir, join(source_dir, 'MetaspaceAllocationProbe.java')])
        allocation_image = native_image(build_args + args + [
            '--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.metaspace=ALL-UNNAMED',
            '--add-exports=org.graalvm.nativeimage.guest.staging/com.oracle.svm.guest.staging.core.heap=ALL-UNNAMED',
            '-cp', classes_dir, '-o', join(output_dir, 'allocation-test'), 'MetaspaceAllocationProbe'])
        mx.run([allocation_image, '-Xms32m', '-Xmx64m', '-XX:-UsePerfData'] + runtime_args, timeout=120)


@mx.command(suite.name, 'shenandoah-ristretto-test', '[native-image options]')
def shenandoah_ristretto_test(args):
    """Compile runtime-loaded bytecode with Ristretto and collect with compiled frames active."""
    output_dir = join(svmbuild_dir(), platform_name(), 'shenandoah-ristretto-test')
    classes_dir = join(output_dir, 'classes')
    payload_dir = join(output_dir, 'payload')
    for directory in [classes_dir, payload_dir]:
        mx_util.ensure_dir_exists(directory)
    source_dir = join(suite.dir, 'src', 'native-image-tests', 'shenandoah')
    mx.run([mx.get_jdk().javac, '-d', classes_dir, join(source_dir, 'RuntimeMetaspaceProbe.java')])
    mx.run([mx.get_jdk().javac, '-d', payload_dir, join(source_dir, 'RuntimeLoadedPayload.java')])
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        mode_args, runtime_args = _shenandoah_runtime_test_defaults(args)
        build_args = ['--gc=shenandoah'] + svm_experimental_options(mode_args + [
            '-H:+RuntimeClassLoading', '-H:+GraalJITCompileAtRuntime', '-H:MaxMetaspaceSize=64m'])
        image = native_image(build_args + args + ['-cp', classes_dir, '-o', join(output_dir, 'ristretto-test'), 'RuntimeMetaspaceProbe'])
        # Require both explicit options so an unsupported configuration fails at image build
        # time instead of silently exercising virtual threads bound to platform threads.
        switches = {arg[4:]: arg[3] == '+' for arg in args if arg.startswith(('-H:+', '-H:-'))}
        virtual_threads = switches.get('VMContinuations') and switches.get('VMContinuationsWithRuntimeCompilation')
        probe_args = [join(payload_dir, 'RuntimeLoadedPayload.class'), 'pressure']
        if virtual_threads:
            runtime_args += ['-Djdk.virtualThreadScheduler.parallelism=1', '-Djdk.virtualThreadScheduler.maxPoolSize=1']
            probe_args.append('virtual-threads')
        captured = mx.OutputCapture()
        mx.run([image, '-Xms64m', '-Xmx256m', '-XX:-UsePerfData'] + runtime_args + [
                '-XX:+JITXBatch', '-XX:JITCompileOnly=RuntimeLoadedPayload.applyAsInt',
                '-XX:+JITTraceCompilation', '-XX:+JITTraceCodeInstallations', '-XX:+PrintGC'] + probe_args,
               out=mx.TeeOutputCapture(captured), err=mx.TeeOutputCapture(captured), timeout=120)
        if '[Ristretto CodeMap] method=RuntimeLoadedPayload.applyAsInt(int)' not in captured.data:
            mx.abort('The runtime-loaded payload was not JIT compiled; an interpreter-only run does not validate code roots.')
        if virtual_threads and 'Runtime-loaded virtual thread markers verified' not in captured.data:
            mx.abort('The runtime-loaded virtual thread check did not complete.')


@mx.command(suite.name, 'shenandoah-code-roots-test', '[native-image options]')
def shenandoah_code_roots_test(args):
    """Exercise Truffle compiled constants, active frames, invalidation, and weak code roots."""
    output_dir = join(svmbuild_dir(), platform_name(), 'shenandoah-code-roots-test')
    classes_dir = join(output_dir, 'classes')
    if exists(classes_dir):
        mx.rmtree(classes_dir)
    mx_util.ensure_dir_exists(classes_dir)
    source = join(suite.dir, 'src', 'native-image-tests', 'shenandoah', 'TruffleCodeRootsProbe.java')
    runtime_classpath = mx.classpath(['truffle:TRUFFLE_RUNTIME'])
    mx.run([mx.get_jdk().javac, '-cp', runtime_classpath,
            '-processorpath', mx.classpath(['truffle:TRUFFLE_DSL_PROCESSOR']), '-d', classes_dir, source])
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        build_args = ['--gc=shenandoah', '--macro:truffle-svm', '--initialize-at-build-time=shenandoah',
                      '--add-exports=org.graalvm.truffle.runtime/com.oracle.truffle.runtime=ALL-UNNAMED']
        mode_args, runtime_args = _shenandoah_runtime_test_defaults(args)
        build_args += svm_experimental_options(mode_args + ['-H:-SupportCompileInIsolates'])
        image = native_image(build_args + args + ['-cp', classes_dir + os.pathsep + runtime_classpath, '-o', join(output_dir, 'truffle-test'), 'shenandoah.TruffleCodeRootsProbe'])
        command = [image, '-Xms128m', '-Xmx512m', '-XX:-UsePerfData',
                   '-Dpolyglot.engine.BackgroundCompilation=false', '-Dpolyglot.engine.CompilationFailureAction=Throw'] + runtime_args
        mode = next((arg for arg in reversed(args) if arg.startswith('-H:ShenandoahGCMode=')), None)
        if mode == '-H:ShenandoahGCMode=adaptive-svm':
            captured = mx.OutputCapture()
            mx.run(command + ['-XX:+VerboseGC', 'check-activity'], out=mx.TeeOutputCapture(captured), timeout=180)
            # Starts and finishes are sampled independently. Only the final sample must balance.
            samples = re.findall(r'Truffle activity: (\d+) started, (\d+) finished', captured.data)
            if not samples or samples[-1][0] == '0' or samples[-1][0] != samples[-1][1]:
                mx.abort('Expected all synchronous Truffle compilations to report completion.')
        else:
            mx.run(command, timeout=180)



@mx.command(suite.name, 'shenandoah-truffle-test', '[native-image options]')
def shenandoah_truffle_test(args):
    """Build and run Truffle runtime compilation and option validation with Shenandoah."""
    _truffle_runtime_compilation_test(['--gc=shenandoah'] + svm_experimental_options(['-H:-SupportCompileInIsolates']) + args,
                                    extra_tests=['com.oracle.svm.test.junit.nativeimage.ShenandoahRuntimeCompilationTest', 'com.oracle.truffle.sl.test.SLShenandoahCompilationTest'],
                                    extra_run_args=['-XX:-UsePerfData', '-Xms32m', '-Xmx128m', '-Dcom.oracle.truffle.sl.test.shenandoah=true'])


@mx.command(suite.name, 'shenandoah-gc-stress', '[native-image options]')
def shenandoah_gc_stress(args):
    """Build and run the Shenandoah object-graph, atomic-reference, and concurrent mutation test."""
    output_dir = join(svmbuild_dir(), platform_name(), 'shenandoah-gc-stress')
    mx_util.ensure_dir_exists(output_dir)
    source = join(suite.dir, 'src', 'native-image-tests', 'shenandoah', 'GCStress.java')
    mx.run([mx.get_jdk().javac, '-d', output_dir, source])
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        build_args = ['--gc=shenandoah'] + svm_experimental_options(['-H:ShenandoahGCMode=generational'])
        image = native_image(build_args + args + ['-cp', output_dir, '-o', join(output_dir, 'gcstress'), 'GCStress'])
        # Passive mode requires diagnostic options; the unlock is harmless for the other modes.
        mx.run([image, '-Xms32m', '-Xmx64m', '-XX:+UnlockDiagnosticVMOptions', '-XX:+PrintGC'], timeout=120)


@mx.command(suite.name, 'shenandoah-safepoint-stress', '[native-image options]')
def shenandoah_safepoint_stress(args):
    """Build and run old-generation cycles of generational Shenandoah under a storm of non-GC safepoints."""
    output_dir = join(svmbuild_dir(), platform_name(), 'shenandoah-safepoint-stress')
    mx_util.ensure_dir_exists(output_dir)
    source = join(suite.dir, 'src', 'native-image-tests', 'shenandoah', 'GenerationalSafepointStress.java')
    mx.run([mx.get_jdk().javac, '-d', output_dir, source])
    with native_image_context(IMAGE_ASSERTION_FLAGS) as native_image:
        build_args = ['--gc=shenandoah'] + args + svm_experimental_options(['-H:ShenandoahGCMode=generational'])
        image = native_image(build_args + ['-cp', output_dir, '-o', join(output_dir, 'safepointstress'), 'GenerationalSafepointStress'])
        # Promote early so that old-generation cycles (and their coalesce-and-fill phase) run often. Heap verification
        # makes every pause so slow that old cycles hardly run, so it is disabled even if requested (elide-dev/graal#203).
        mx.run([image, '-Xms32m', '-Xmx128m', '-XX:MaxTenuringThreshold=1', '-XX:+UnlockDiagnosticVMOptions', '-XX:-ShenandoahVerify', '-XX:+PrintGC'], timeout=300)


def runtime_classpath_resource_test_task(extra_build_args=None):
    svm_tests_jar = mx.distribution('substratevm:SVM_NATIVE_UNITTESTS').path
    build_args = svm_experimental_options(['-H:+ClassForNameRespectsClassLoader']) + [
        RUNTIME_CLASSLOADERS_INIT_ARG,
    ]
    if extra_build_args is not None:
        build_args += extra_build_args

    # First exercise the regular embedded-resource tests with loader-aware resource lookup enabled.
    # This keeps their expected resource: URL semantics independent from the runtime classpath jar.
    native_unittest([
        'com.oracle.svm.test.junit.nativeimage.NativeImageResourceTest',
        '--build-args',
    ] + build_args)

    runtime_classpath_build_args = build_args + [
        '-Dsvm.test.expectRuntimeClassPathResource=true',
    ]
    # Then exercise runtime classpath lookup in isolation. The SVM tests jar is intentionally added
    # only to this image run, because it changes URL/resource behavior for embedded-resource tests.
    native_unittest([
        'com.oracle.svm.test.junit.nativeimage.NativeImageRuntimeClassPathResourceTest',
        '--build-args',
    ] + runtime_classpath_build_args + [
        '--run-args',
        '--verbose',
        '-Dsvm.test.expectRuntimeClassPathResource=true',
        '-Djava.class.path=' + svm_tests_jar,
    ])


_java_desktop_junit_project = 'com.oracle.svm.test.junit.desktop'


def java_desktop_integration_task(native_image, extra_build_args=None):
    build_args = _native_unittest_resource_args() + (extra_build_args or [])
    build_args += svm_experimental_options(['-H:Preserve=module=java.desktop'])
    _native_unittest(native_image, [
        '--test-classes-per-run', '1',
        _java_desktop_junit_project + '.',
        '--build-args',
    ] + build_args)


def conditional_config_task(native_image):
    agent_path = build_native_image_agent(native_image)
    run_agent_jar_url_protocol_config_test(agent_path)
    conditional_config_filter_path = join(svmbuild_dir(), 'conditional-config-filter.json')
    with open(conditional_config_filter_path, 'w', encoding='utf-8') as conditional_config_filter:
        conditional_config_filter.write('''
{
   "rules": [
        {"includeClasses": "com.oracle.svm.configure.test.conditionalconfig.**"}
   ]
}
''')
    run_agent_conditional_config_test(agent_path, conditional_config_filter_path)
    run_nic_conditional_config_test(agent_path, conditional_config_filter_path)


def run_agent_jar_url_protocol_config_test(agent_path):
    config_dir = join(svmbuild_dir(), 'jar-url-protocol-agent-test-config')
    if exists(config_dir):
        mx.rmtree(config_dir)

    generator_class = 'com.oracle.svm.configure.test.config.ClassPathJarResourceAgentTest'
    verifier_class = 'com.oracle.svm.configure.test.config.ClassPathJarResourceAgentVerifierTest'
    agent_opts = ['config-output-dir=' + config_dir]
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-D' + generator_class + '.generator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 [generator_class + '#accessBuiltInClassPathJarResource'])
    jvm_unittest(['-D' + verifier_class + '.verifier.enabled=true',
                  '-D' + verifier_class + '.configpath=' + config_dir] +
                 _configure_test_jvmci_exports() +
                 [verifier_class + '#verifyJarUrlHandlerMetadataWasNotGenerated'])

    explicit_config_dir = join(svmbuild_dir(), 'explicit-jar-url-protocol-agent-test-config')
    if exists(explicit_config_dir):
        mx.rmtree(explicit_config_dir)
    agent_opts = ['config-output-dir=' + explicit_config_dir]
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-D' + generator_class + '.generator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 [generator_class + '#accessBuiltInClassPathJarResourceThenExplicitJarURL'])
    jvm_unittest(['-D' + verifier_class + '.verifier.enabled=true',
                  '-D' + verifier_class + '.configpath=' + explicit_config_dir] +
                 _configure_test_jvmci_exports() +
                 [verifier_class + '#verifyJarUrlHandlerMetadataWasGenerated'])

    url_class_loader_config_dir = join(svmbuild_dir(), 'url-class-loader-jar-url-protocol-agent-test-config')
    if exists(url_class_loader_config_dir):
        mx.rmtree(url_class_loader_config_dir)
    agent_opts = ['config-output-dir=' + url_class_loader_config_dir]
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-D' + generator_class + '.generator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 [generator_class + '#accessURLClassLoaderJarResource'])
    jvm_unittest(['-D' + verifier_class + '.verifier.enabled=true',
                  '-D' + verifier_class + '.configpath=' + url_class_loader_config_dir] +
                 _configure_test_jvmci_exports() +
                 [verifier_class + '#verifyJarUrlHandlerMetadataWasGenerated'])

    config_dir = join(svmbuild_dir(), 'jrt-url-protocol-agent-test-config')
    if exists(config_dir):
        mx.rmtree(config_dir)
    agent_opts = ['config-output-dir=' + config_dir]
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-D' + generator_class + '.generator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 [generator_class + '#accessJDKModuleResource'])
    jvm_unittest(['-D' + verifier_class + '.verifier.enabled=true',
                  '-D' + verifier_class + '.configpath=' + config_dir] +
                 _configure_test_jvmci_exports() +
                 [verifier_class + '#verifyJrtUrlHandlerMetadataWasNotGenerated'])

    explicit_config_dir = join(svmbuild_dir(), 'explicit-jrt-url-protocol-agent-test-config')
    if exists(explicit_config_dir):
        mx.rmtree(explicit_config_dir)
    agent_opts = ['config-output-dir=' + explicit_config_dir]
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-D' + generator_class + '.generator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 [generator_class + '#accessJDKModuleResourceThenExplicitJrtURL'])
    jvm_unittest(['-D' + verifier_class + '.verifier.enabled=true',
                  '-D' + verifier_class + '.configpath=' + explicit_config_dir] +
                 _configure_test_jvmci_exports() +
                 [verifier_class + '#verifyJrtUrlHandlerMetadataWasGenerated'])


def _configure_test_jvmci_exports():
    return [
        '--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta=ALL-UNNAMED',
        '--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=ALL-UNNAMED',
        '--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=jdk.graal.compiler.vmaccess',
        '--add-exports=jdk.internal.vm.ci/jdk.vm.ci.code=ALL-UNNAMED',
    ]


def run_nic_conditional_config_test(agent_path, conditional_config_filter_path):
    """
    Invoke ConfigurationGenerator test methods across multiple runs to produce multiple partial traces,
    use native-image-utils to compute the conditional configuration, then compare against the expected
    configuration.
    """
    test_cases = [
        "createConfigPartOne",
        "createConfigPartTwo",
        "createConfigPartThree",
        "createConfigPartFour",
    ]
    config_directories = []
    nic_test_dir = join(svmbuild_dir(), 'nic-cond-config-test')
    if exists(nic_test_dir):
        mx.rmtree(nic_test_dir)
    for test_case in test_cases:
        config_dir = join(nic_test_dir, test_case)
        config_directories.append(config_dir)

        agent_opts = ['config-output-dir=' + config_dir,
                      'experimental-conditional-config-part']
        jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                      '-Dcom.oracle.svm.configure.test.conditionalconfig.PartialConfigurationGenerator.enabled=true'] +
                     _configure_test_jvmci_exports() +
                     ['com.oracle.svm.configure.test.conditionalconfig.PartialConfigurationGenerator#' + test_case])
    config_output_dir = join(nic_test_dir, 'config-output')
    nic_exe = mx.cmd_suffix(join(mx.JDKConfig(home=mx_sdk_vm_impl.graalvm_output()).home, 'bin', 'native-image-utils'))
    nic_command = [nic_exe, 'generate-conditional',
                   '--user-code-filter=' + conditional_config_filter_path,
                   '--class-name-filter=' + conditional_config_filter_path,
                   '--output-dir=' + config_output_dir] \
                  + ['--input-dir=' + config_dir for config_dir in config_directories]
    mx.run(nic_command)
    jvm_unittest(
        ['-Dcom.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier.configpath=' + config_output_dir,
         "-Dcom.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier.enabled=true"] +
        _configure_test_jvmci_exports() +
        ['com.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier'])


def run_agent_conditional_config_test(agent_path, conditional_config_filter_path):
    config_dir = join(svmbuild_dir(), 'cond-config-test-config')
    if exists(config_dir):
        mx.rmtree(config_dir)

    agent_opts = ['config-output-dir=' + config_dir,
                  'experimental-conditional-config-filter-file=' + conditional_config_filter_path,
                  'conditional-config-class-filter-file=' + conditional_config_filter_path]
    # This run generates the configuration from different test cases
    jvm_unittest(['-agentpath:' + agent_path + '=' + ','.join(agent_opts),
                  '-Dcom.oracle.svm.configure.test.conditionalconfig.ConfigurationGenerator.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 ['com.oracle.svm.configure.test.conditionalconfig.ConfigurationGenerator'])
    # This run verifies that the generated configuration matches the expected one
    jvm_unittest(['-Dcom.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier.configpath=' + config_dir,
                  '-Dcom.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier.enabled=true'] +
                 _configure_test_jvmci_exports() +
                 ['com.oracle.svm.configure.test.conditionalconfig.ConfigurationVerifier'])


def javac_image_command(javac_path):
    return [join(javac_path, 'javac'), '-proc:none'] + (
        # We need to set java.home as com.sun.tools.javac.file.Locations.<clinit> can't handle `null`.
        # However, the actual value isn't important because we won't use system classes from JDK jimage,
        # but from JDK jmods that we will pass as app modules.
        ['-Djava.home=', '--system', 'none', '-p', join(mx_compiler.jdk.home, 'jmods')]
    )


# replace with itertools.batched once python 3.12 is supported.
def batched(iterable, n):
    if n < 1:
        raise ValueError('n must be at least one')
    it = iter(iterable)
    while batch := tuple(islice(it, n)):
        yield batch


def _native_junit(
        native_image,
        unittest_args,
        candidates,
        build_args=None,
        run_args=None,
        exclude_list=None,
        include_list=None,
        preserve_image=False,
        test_classes_per_run=None,
        include_custom_test_groups=True,
        include_default_test_group=True,
        custom_batch=None,
        configure_svm_test_features=False):
    """
    Builds and runs native JUnit images for the selected tests.

    Selected tests are grouped by their effective @NativeImageBuildArgs, and each group is built
    into its own image. All groups run by default. --exclude-custom selects the default group,
    and --custom-only selects the custom groups.
    """
    build_args = build_args or []
    for key, value in get_java_properties().items():
        build_args.append("-D" + key + "=" + value)

    build_args.append('--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED')
    build_args.append('--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED')
    run_args = run_args or ['--verbose']
    junit_native_dir = join(svmbuild_dir(), platform_name(), 'junit')
    mx_util.ensure_dir_exists(junit_native_dir)
    # NativeImageBuildArgs grouping can place multiple image-specific subdirectories under this root.
    junit_root_dir = junit_native_dir if preserve_image else tempfile.mkdtemp(dir=junit_native_dir)
    try:
        unittest_file = join(junit_root_dir, 'svmjunit.tests')
        # An empty selection produces no file. Discard any selection from a preserved image.
        pathlib.Path(unittest_file).unlink(missing_ok=True)
        _run_tests(unittest_args, lambda *_: None, _VMLauncher('dummy_launcher', None, mx_compiler.jdk), ['@Test', '@Parameters'], unittest_file, exclude_list, include_list, None, None)
        if not exists(unittest_file):
            mx.abort('No matching unit tests found. Skip image build and execution.')
        # mx filters the test list but reports dependencies from before filtering.
        with open(unittest_file, encoding='utf-8') as f:
            selected_tests = f.read().splitlines()
        test_deps = {test: candidates[test.partition('#')[0]] for test in selected_tests}
        unittest_deps = list(dict.fromkeys(test_deps.values()))
        # The Java helper inspects the selected test classes and emits a grouped manifest so the
        # Python side only needs to decide which groups to build and run.
        test_groups, skipped_custom_tests = _partition_native_unittest_groups(
            _collect_native_unittest_groups(unittest_deps, unittest_file),
            include_custom_test_groups,
            include_default_test_group
        )
        if skipped_custom_tests:
            mx.log('Skipping tests that require custom @NativeImageBuildArgs because --exclude-custom was requested. '
                   'Run without --exclude-custom to include them: ' + ' '.join(skipped_custom_tests))
        if not test_groups:
            mx.abort('No tests remain after applying native-unittest group filters.')
        if not include_default_test_group:
            selected_batch = custom_batch or os.environ.get('MX_NATIVE_UNITTEST_CUSTOM_BATCH')
            test_groups = _native_unittest_batch(test_groups, custom_batch)
            if not test_groups:
                mx.log(f"No custom native-unittest groups are assigned to batch {selected_batch}.")
                return
        exclude_names = mx_sdk_vm_impl.NativePropertiesBuildTask.implicit_excludes
        failures = []
        for group_index, (group_build_args, group_tests) in enumerate(test_groups.items()):
            group_dir = _native_junit_group_dir(junit_root_dir, len(test_groups), group_index, len(group_build_args) != 0)
            group_unittest_file = join(group_dir, 'svmjunit.tests')
            with open(group_unittest_file, 'w', encoding='utf-8') as f:
                for test_class in group_tests:
                    print(test_class, file=f)
            mx.log('Building junit image for matching: ' + ' '.join(group_tests))
            group_deps = list(dict.fromkeys(test_deps[test] for test in group_tests))
            extra_image_args = mx.get_runtime_jvm_args(group_deps, jdk=mx_compiler.jdk, exclude_names=exclude_names)
            # Other groups and transitive dependencies must not enable SVM security providers in this image.
            feature_args = []
            if configure_svm_test_features and mx.distribution('substratevm:SVM_NATIVE_UNITTESTS') in group_deps:
                feature_args = _svm_unittest_feature_args()
            group_image_args = ['-ea', '-esa'] + feature_args + build_args + list(group_build_args) + extra_image_args + ['--macro:junit=' + group_unittest_file] + svm_experimental_options(['-H:Path=' + group_dir])
            unittest_image = native_image(group_image_args)
            image_pattern_replacement = unittest_image + ".exe" if mx.is_windows() else unittest_image
            # Keep failed recordings outside the temporary image directory and within CI log collection.
            failure_directory = join(mx.primary_suite().dir, 'graal_dumps', 'jfr')
            group_run_args = ['-Dtest.jfr.failureDirectory=' + failure_directory] + [arg.replace('${unittest.image}', image_pattern_replacement) for arg in run_args]
            mx.log('Running: ' + ' '.join(map(shlex.quote, [unittest_image] + group_run_args)))

            effective_test_classes_per_run = test_classes_per_run if test_classes_per_run else sys.maxsize
            for classes in batched(group_tests, effective_test_classes_per_run):
                # Run the tests with the working directory set to the image-specific directory so
                # artifacts created with default filenames stay under the suite output and do not
                # clash with other native-unittest image groups.
                ret = mx.run(
                    [unittest_image] + group_run_args + [arg for c in classes for arg in ['--run-explicit', c]],
                    nonZeroIsFatal=False,
                    cwd=group_dir
                )
                if ret != 0:
                    failures.append((ret, classes))
        if len(failures) != 0:
            fail_descs = (f"> Test run of the following classes failed with exit code {ret}: {', '.join(classes)}" for ret, classes in failures)
            mx.log('Some test runs failed:\n' + '\n'.join(fail_descs))
            mx.abort(1)
    finally:
        if not preserve_image:
            mx.rmtree(junit_root_dir)


def _native_unittest_helper_jdk(config=None):
    helper_jdk_home = _vm_home(config)
    java_executable = join(helper_jdk_home, 'bin', mx.exe_suffix('java'))
    if not exists(java_executable):
        _run_graalvm_cmd(['build'], config)
        helper_jdk_home = _vm_home(config)
    return mx.JDKConfig(home=helper_jdk_home)


def _collect_native_unittest_groups(unittest_deps, unittest_file):
    helper_deps = list(unittest_deps) + [mx.dependency('substratevm:JUNIT_SUPPORT')]
    helper_jdk = _native_unittest_helper_jdk()
    vm_args = mx.get_runtime_jvm_args(helper_deps, jdk=helper_jdk, include_system_properties=False)
    # The helper inspects selected test classes reflectively. Enable preview on the helper JVM so
    # preview-compiled tests remain loadable without forcing preview on the native-image build.
    vm_args = ['--enable-preview'] + vm_args
    manifest_file = unittest_file + '.build-args-groups.json'
    mx.run_java(vm_args + ['com.oracle.svm.junit.NativeImageBuildArgsSupport', unittest_file, manifest_file], jdk=helper_jdk)
    with open(manifest_file, encoding='utf-8') as fp:
        manifest = json.load(fp)
    return [(tuple(group['buildArgs']), group['tests']) for group in manifest]


def _partition_native_unittest_groups(grouped_test_specs, include_custom_test_groups, include_default_test_group):
    grouped_tests = collections.OrderedDict()
    skipped_custom_tests = []
    for group_key, test_classes in grouped_test_specs:
        is_default_group = len(group_key) == 0
        if (is_default_group and include_default_test_group) or (not is_default_group and include_custom_test_groups):
            grouped_tests[group_key] = test_classes
        elif not is_default_group:
            skipped_custom_tests.extend(test_classes)
    return grouped_tests, skipped_custom_tests


def _native_unittest_batch(test_groups, batch=None):
    if batch is None:
        batch = os.environ.get('MX_NATIVE_UNITTEST_CUSTOM_BATCH')
    if batch is None:
        return test_groups

    match = re.fullmatch(r'([1-9][0-9]*)/([1-9][0-9]*)', batch)
    if match is None:
        mx.abort(f"MX_NATIVE_UNITTEST_CUSTOM_BATCH must have the form '<batch>/<batch-count>', got: {batch}")
    batch_index, batch_count = map(int, match.groups())
    if batch_index > batch_count:
        mx.abort(f"MX_NATIVE_UNITTEST_CUSTOM_BATCH has a batch number greater than its batch count: {batch}")

    return collections.OrderedDict(
        (build_args, tests)
        for group_index, (build_args, tests) in enumerate(test_groups.items())
        if group_index % batch_count == batch_index - 1
    )


def _native_junit_group_dir(junit_root_dir, total_groups, group_index, has_custom_build_args):
    if total_groups == 1:
        return junit_root_dir
    group_name = f'group-{group_index + 1}'
    if not has_custom_build_args:
        group_name += '-default'
    mx_util.ensure_dir_exists(join(junit_root_dir, group_name))
    return join(junit_root_dir, group_name)

_mask_str = '$mask$'


def _mask(arg, arg_list):
    if arg in (arg_list + ['-h', '--help', '--']):
        return arg
    else:
        return arg.replace('-', _mask_str)


def unmask(args):
    return [arg.replace(_mask_str, '-') for arg in args]


def _read_native_unittest_filter(masked_path):
    path = unmask([masked_path])[0]
    try:
        with open(path, encoding='utf-8') as fp:
            return [re.compile(fnmatch.translate(line.rstrip())) for line in fp if not line.startswith('#')]
    except OSError as error:
        raise ArgumentTypeError(str(error)) from error
    except UnicodeDecodeError as error:
        raise ArgumentTypeError(f'{path}: {error}') from error


def _accepts_legacy_unittest_list_options():
    primary_suite = mx.primary_suite()
    return primary_suite is None or primary_suite.getMxCompatibility().accepts_legacy_unittest_list_options()


def _parse_native_unittest_args(cmdline_args):
    parser = ArgumentParser(prog='mx native-unittest', description='Run unittests as native image.')
    # Leave legacy options unmasked so argparse can reject them when compatibility disables them.
    all_args = ['--build-args', '--run-args', '--include-list', '--exclude-list', '--blacklist', '--whitelist',
                '-p', '--preserve-image', '--test-classes-per-run', '--all', '--exclude-custom', '--custom-only']
    cmdline_args = [_mask(arg, all_args) for arg in cmdline_args]
    parser.add_argument(all_args[0], metavar='ARG', nargs='*', default=[])
    parser.add_argument(all_args[1], metavar='ARG', nargs='*', default=[])
    parser.add_argument('--include-list', help='run testcases specified in <file> only', metavar='<file>', type=_read_native_unittest_filter)
    parser.add_argument('--exclude-list', help='run all testcases not specified in <file>', metavar='<file>', type=_read_native_unittest_filter)
    if _accepts_legacy_unittest_list_options():
        parser.add_argument('--whitelist', dest='include_list', help=SUPPRESS, metavar='<file>', type=_read_native_unittest_filter)
        parser.add_argument('--blacklist', dest='exclude_list', help=SUPPRESS, metavar='<file>', type=_read_native_unittest_filter)
    parser.add_argument('-p', '--preserve-image', help='do not delete the generated native image', action='store_true')
    parser.add_argument('--test-classes-per-run', help='run N test classes per image run, instead of all tests at once', nargs=1, type=int)
    group_selection = parser.add_mutually_exclusive_group()
    # Retain --all for compatibility with commands written before all groups ran by default.
    group_selection.add_argument('--all', help='run all selected build-argument groups (the default)', action='store_true')
    group_selection.add_argument('--exclude-custom', help='run only tests without custom @NativeImageBuildArgs', action='store_true')
    group_selection.add_argument('--custom-only', help='run only tests with custom @NativeImageBuildArgs', action='store_true')
    parser.add_argument('unittest_args', metavar='TEST_ARG', nargs='*')
    return parser.parse_args(cmdline_args)


def _native_unittest(native_image, cmdline_args, custom_batch=None, configure_svm_tests=False):
    return _run_native_unittest(native_image, _parse_native_unittest_args(cmdline_args), custom_batch=custom_batch, configure_svm_tests=configure_svm_tests)


_default_native_only_junit_projects = ['com.oracle.svm.test.junit.nativeimage', 'com.oracle.svm.with.space.test']


def _run_native_unittest(native_image, pargs, custom_batch=None, configure_svm_tests=False):
    build_args = unmask(pargs.build_args)
    if configure_svm_tests:
        build_args = _native_unittest_resource_args() + build_args
    exclude_list = list(pargs.exclude_list or [])
    include_list = pargs.include_list
    test_classes_per_run = pargs.test_classes_per_run[0] if pargs.test_classes_per_run else None

    unittest_args = unmask(pargs.unittest_args)
    vm_args, selectors = mx.extract_VM_args(unittest_args)
    candidates = mx_unittest.find_test_candidates(['@Test', '@Parameters'], None, mx_compiler.jdk)
    if selectors:
        # The truffle_unittests gate relies on explicit selectors to run tests from other suites.
        # Exclude the hosted tests and tracing-agent fixtures because they run on the JVM.
        excluded_tests = _junit_project_classes(candidates, ['com.oracle.svm.test.junit.hosted', 'com.oracle.svm.configure.test'])
        exclude_list.extend(re.compile(re.escape(c) + r'(?:#|$)') for c in excluded_tests)
    else:
        test_classes = _junit_project_classes(candidates, _default_native_only_junit_projects + ['com.oracle.svm.test.junit.shared'])
        if include_list:
            test_classes = [c for c in test_classes if any(pattern.match(c) for pattern in include_list)]
        unittest_args = vm_args
        include_list = [re.compile(_junit_test_pattern(sorted(test_classes)))]
    _native_junit(
        native_image,
        unittest_args,
        candidates,
        build_args,
        unmask(pargs.run_args),
        exclude_list,
        include_list,
        pargs.preserve_image,
        test_classes_per_run,
        include_custom_test_groups=not pargs.exclude_custom,
        include_default_test_group=not pargs.custom_only,
        custom_batch=custom_batch,
        configure_svm_test_features=configure_svm_tests,
    )


@mx.command(suite.name, 'unittest', usage_msg='[unittest options] [--] [VM options] [filters...]')
def unittest(args):
    """Run JUnit tests from the hosted and shared projects on HotSpot."""
    # Apply this restriction only when substratevm is the primary suite so importing suites
    # keep their own test selection.
    if mx.primary_suite() != suite or '-h' in args or '--help' in args:
        return _unittest_on_hotspot(args)

    return _hosted_unittests(args)


def _hosted_unittests(args=(), *, exclude_tests=()):
    return _project_unittests(['com.oracle.svm.test.junit.hosted', 'com.oracle.svm.test.junit.shared'], args, exclude_tests=exclude_tests)


def _project_unittests(project_names, args, *, exclude_tests=()):
    candidates = mx_unittest.find_test_candidates(['@Theory', '@Test', '@Parameters'], None, get_jdk())
    allowed = _junit_project_classes(candidates, project_names)
    allowed.difference_update(exclude_tests)
    if not allowed:
        mx.abort('No matching unit tests found. Did you forget to run "mx build"?')
    # Exclude tests outside the selected projects so user filters can only narrow the selection.
    return jvm_unittest(args, excluded_test_classes=sorted(candidates.keys() - allowed))


def _junit_test_classes(project_names, annotations=('@Theory', '@Test', '@Parameters')):
    candidates = mx_unittest.find_test_candidates(list(annotations), suite, get_jdk())
    return sorted(_junit_project_classes(candidates, project_names))


def _junit_project_classes(candidates, project_names):
    output_dirs = [mx.project(name).output_dir() for name in project_names]
    # Use class files to identify the owning project because test packages can differ
    # from project names and several projects can share one distribution.
    return {c for c in candidates if any(exists(join(output_dir, c.replace('.', os.sep) + '.class')) for output_dir in output_dirs)}


def _junit_test_pattern(test_classes):
    if not test_classes:
        # Match nothing so the native JUnit runner reports its usual empty-selection error.
        return r'(?!)'
    return r'^(?:' + '|'.join(re.escape(c) for c in test_classes) + r')$'


def jvm_unittest(args, *, excluded_test_classes=None):
    args = ['--suite', 'substratevm'] + list(args)
    if excluded_test_classes is None:
        return mx_unittest.unittest(args)
    return _unittest_on_hotspot(args, excluded_test_classes=excluded_test_classes)


def _unittest_on_hotspot(args, *, excluded_test_classes=None):
    if '-h' in args or '--help' in args:
        return mx_unittest.unittest(args)

    # Only parse runner options. Arguments after '--' belong to the VM and test selectors.
    delimiter = args.index('--') if '--' in args else len(args)
    parser = ArgumentParser(add_help=False)
    parser.add_argument('--exclude-list')
    if _accepts_legacy_unittest_list_options():
        parser.add_argument('--blacklist', dest='exclude_list', help=SUPPRESS)
    if excluded_test_classes is not None:
        parser.add_argument('--json-results')
    parsed, remaining = parser.parse_known_args(args[:delimiter])
    remaining += args[delimiter:]

    excluded_tests = excluded_test_classes
    if excluded_tests is None:
        excluded_tests = _junit_test_classes(_default_native_only_junit_projects + [_java_desktop_junit_project])
    with tempfile.TemporaryDirectory(prefix='svm-unittest-') as directory:
        exclude_list = join(directory, 'excluded-tests.txt')
        with open(exclude_list, 'w', encoding='utf-8') as output:
            if parsed.exclude_list:
                with open(parsed.exclude_list, encoding='utf-8') as user_exclude_list:
                    output.write(user_exclude_list.read())
                output.write('\n')
            for test_class in excluded_tests:
                output.write(test_class + '\n')
                # mx retains the method suffix when applying exclusion patterns.
                output.write(test_class + '#*\n')
        unittest_args = ['--exclude-list', exclude_list] + remaining
        if excluded_test_classes is None:
            return mx_unittest.unittest(unittest_args)

        # mx can succeed when filters leave no tests. Always request a fresh
        # report to verify that this invocation ran tests.
        report_path = parsed.json_results
        # mx writes gzip-compressed JSON when the --json-results filename ends in .gz.
        # Use the same suffix for the temporary file because we copy the report byte for byte.
        results_file = join(directory, 'results.json.gz' if report_path and report_path.endswith('.gz') else 'results.json')
        try:
            result = mx_unittest.unittest(['--json-results', results_file] + unittest_args)
        except BaseException:
            # A failed test produces a report. An interrupted JVM can leave a partial file.
            if report_path and exists(results_file):
                try:
                    _finish_junit_report(results_file, report_path)
                except (OSError, EOFError, ValueError, zlib.error) as report_error:
                    mx.warn(f'Could not publish JUnit report to {report_path}: {report_error}')
            raise
        if not _finish_junit_report(results_file, report_path):
            mx.abort('No tests executed. Check the test selectors, filters, project restrictions, and skipped tests.')
        return result


def _finish_junit_report(results_file, report_path):
    open_results = gzip.open if results_file.endswith('.gz') else open
    if not exists(results_file):
        # mx returns without starting JUnit when its filters remove all tests.
        if report_path:
            with open_results(report_path, 'wt', encoding='utf-8') as results:
                json.dump([], results)
        return False

    with open_results(results_file, 'rt', encoding='utf-8') as results:
        executed_tests = any(test['status'] != 'IGNORED' for test in json.load(results))
    if report_path:
        with open(results_file, 'rb') as source, open(report_path, 'wb') as target:
            shutil.copyfileobj(source, target)
    return executed_tests


@mx.command(suite_name=suite.name, command_name='standalone-pointsto-unittest', usage_msg='[host|espresso] [test-spec] [analysis-option ...]')
def standalone_pointsto_unittest(args):
    def espresso_vmargs():
        if not mx.suite('espresso-compiler-stub', fatalIfMissing=False):
            mx.abort('The espresso-compiler-stub suite is required for standalone pointsto tests.\n' +
                     'Use `mx --dy /espresso-compiler-stub standalone-pointsto-unittest espresso`.')

        # Mirror the terminus-style guest-context setup for Espresso-backed VMAccess tests.
        guest_modulepath_entries = [
            # Required or Espresso fails with: FindException: Module org.graalvm.nativeimage.guest.staging not found.
            'substratevm:SVM_GUEST_STAGING',
        ]
        guest_modulepath = mx.classpath(guest_modulepath_entries, unique=True)
        upgrade_modulepath = mx.classpath(['compiler:GRAAL'], unique=True)
        graaljdk_home = mx_compiler.get_graaljdk().home

        return [
            '-Dcom.oracle.graal.pointsto.standalone.vmaccess.modulepath=' + guest_modulepath,
            '-Dcom.oracle.graal.pointsto.standalone.vmaccess.upgrade.modulepath=' + upgrade_modulepath,
            '-Dcom.oracle.graal.pointsto.standalone.vmaccess.java.home=' + graaljdk_home,
        ]

    common_pool_factory_property = '-Djava.util.concurrent.ForkJoinPool.common.threadFactory=com.oracle.graal.pointsto.standalone.StandaloneCommonPoolWorkerThreadFactory'

    requested_vmaccess = 'espresso'
    requested_test_spec = 'com.oracle.graal.pointsto.standalone.test'
    external_analysis_args = []
    remaining_args = list(args)

    if remaining_args and remaining_args[0] in ('host', 'espresso'):
        requested_vmaccess = remaining_args.pop(0)
    if remaining_args and not remaining_args[0].startswith('-H:'):
        requested_test_spec = remaining_args.pop(0)
    if any(not arg.startswith('-H:') for arg in remaining_args):
        mx.abort('Usage: mx standalone-pointsto-unittest [host|espresso] [test-spec] [analysis-option ...]')
    external_analysis_args = remaining_args

    unittest_args = [
        common_pool_factory_property,
        '-Dcom.oracle.graal.pointsto.standalone.vmaccess.name=' + requested_vmaccess,
    ]
    unittest_args.extend('-Dcom.oracle.graal.pointsto.standalone.test.analysis.option.' + str(i) + '=' + option for i, option in enumerate(external_analysis_args))
    unittest_args.append('-Dcom.oracle.graal.pointsto.standalone.test.analysis.option.count=' + str(len(external_analysis_args)))
    unittest_args.append(requested_test_spec)
    if requested_vmaccess == 'espresso':
        unittest_args = espresso_vmargs() + unittest_args
    return _project_unittests(['com.oracle.graal.pointsto.standalone.test'], unittest_args)


def js_image_test(jslib, bench_location, name, warmup_iterations, iterations, timeout=None, bin_args=None, pre_args=None):
    bin_args = bin_args if bin_args is not None else []
    pre_args = pre_args if pre_args is not None else []
    jsruncmd = pre_args + [get_js_launcher(jslib)] + bin_args + [join(bench_location, 'harness.js'), '--', join(bench_location, name + '.js'),
                                      '--', '--warmup-time=' + str(15_000),
                                      '--warmup-iterations=' + str(warmup_iterations),
                                      '--iterations=' + str(iterations)]
    mx.log(' '.join(jsruncmd))

    passing = []

    stdoutdata = []
    def stdout_collector(x):
        stdoutdata.append(x)
        mx.log(x.rstrip())
    stderrdata = []
    def stderr_collector(x):
        stderrdata.append(x)
        mx.warn(x.rstrip())

    returncode = mx.run(jsruncmd, cwd=bench_location, out=stdout_collector, err=stderr_collector, nonZeroIsFatal=False, timeout=timeout)

    if returncode == mx.ERROR_TIMEOUT:
        print(f'INFO: TIMEOUT (> {timeout}): {name}')
    elif returncode >= 0:
        matches = 0
        for line in stdoutdata:
            if re.match(r'^\S+: *\d+(\.\d+)?\s*$', line):
                matches += 1
        if matches > 0:
            passing = stdoutdata

    if not passing:
        mx.abort('JS benchmark ' + name + ' failed')

def build_js_lib(native_image):
    return mx.add_lib_suffix(native_image(['--macro:jsvm-library']))

def get_js_launcher(jslib):
    return os.path.join(os.path.dirname(jslib), "..", "bin", "js")

def test_js(js, benchmarks, bin_args=None, pre_args=None):
    bench_location = join(suite.dir, '..', '..', 'js-benchmarks')
    for benchmark_name, warmup_iterations, iterations, timeout in benchmarks:
        js_image_test(js, bench_location, benchmark_name, warmup_iterations, iterations, timeout, bin_args=bin_args, pre_args=pre_args)

def test_run(cmds, expected_stdout, timeout=10, env=None):
    stdoutdata = []
    def stdout_collector(x):
        stdoutdata.append(x)
        mx.log(x.rstrip())
    stderrdata = []
    def stderr_collector(x):
        stderrdata.append(x)
        mx.warn(x.rstrip())
    returncode = mx.run(cmds, out=stdout_collector, err=stderr_collector, nonZeroIsFatal=False, timeout=timeout, env=env)
    if ''.join(stdoutdata) != expected_stdout:
        mx.abort('Error: stdout does not match expected_stdout')
    return (returncode, stdoutdata, stderrdata)

mx_gate.add_gate_runner(suite, svm_gate_body)
mx_gate.add_gate_argument('--extra-image-builder-arguments', action=mx_compiler.ShellEscapedStringAction, help='adds image builder arguments to gate tasks where applicable', default=[])


def _foreign_ristretto_shared_library(native_image, extra_image_args):
    """
    Builds a shared library that registers downcalls, with Ristretto as its only runtime compiler
    and the options of Elide's libjvmtools image (elide-dev/graal#198).
    """
    native_image(['--shared', '-cp', classpath(['com.oracle.svm.test.junit.nativeimage']),
                  '--features=com.oracle.svm.test.junit.nativeimage.foreign.ForeignTests$TestFeature',
                  '-o', join(svmbuild_dir(), 'libforeignristretto')] + svm_experimental_options([
                      '-H:+RuntimeClassLoading', '-H:+GraalJITCompileAtRuntime', '-H:+ForeignAPISupport',
                      '-H:+ParseRuntimeOptions', '-H:+UseServiceLoaderFeature', '-H:+AllowJRTFileSystem',
                      '-H:-VectorAPISupport', '-H:+UseCompressedReferences', '-H:+RelativeCodePointers']) + extra_image_args)


def _cinterfacetutorial(native_image, args=None):
    """Build and run the tutorial for the C interface"""

    args = [] if args is None else args
    tutorial_proj = mx.dependency('com.oracle.svm.tutorial')
    c_source_dir = join(tutorial_proj.dir, 'native')
    build_dir = join(svmbuild_dir(), tutorial_proj.name, 'build')

    # clean / create output directory
    if exists(build_dir):
        mx.rmtree(build_dir)
    mx_util.ensure_dir_exists(build_dir)

    # Build the shared library from Java code
    native_image(['--shared', '-o', join(build_dir, 'libcinterfacetutorial'), '-Dcom.oracle.svm.tutorial.headerfile=' + join(c_source_dir, 'mydata.h'),
                  '-H:CLibraryPath=' + tutorial_proj.dir, '-cp', tutorial_proj.output_dir()] + args)

    # Build the C executable
    if mx.get_os() != 'windows':
        mx.run(['cc', '-g', join(c_source_dir, 'cinterfacetutorial.c'),
                '-I.', '-L.', '-lcinterfacetutorial',
                '-ldl', '-Wl,-rpath,' + build_dir,
                '-o', 'cinterfacetutorial'],
               cwd=build_dir)
    else:
        mx.run(['cl', '-MD', join(c_source_dir, 'cinterfacetutorial.c'),
                '-I.', 'libcinterfacetutorial.lib'],
               cwd=build_dir)

    # Start the C executable
    mx.run([join(build_dir, 'cinterfacetutorial')])


_helloworld_variants = {
    'traditional': '''
public class HelloWorld {
    public static void main(String[] args) {
        System.out.println(System.getenv("%s"));
    }
}
''',
    # Reads its own frame information: stack traces must work in runtime-decompressed code.
    'stackTrace': '''
public class HelloWorld {
    public static void main(String[] args) {
        if (!new Throwable().getStackTrace()[0].getMethodName().equals("main")) {
            throw new AssertionError("Missing frame information");
        }
        System.out.println(System.getenv("%s"));
    }
}
''',
    'noArgs': '''
public class HelloWorld {
    static void main() {
        System.out.println(System.getenv("%s"));
    }
}
''',
    'instance': '''
class HelloWorld {
    void main(String[] args) {
        System.out.println(System.getenv("%s"));
    }
}
''',
    'instanceNoArgs': '''
class HelloWorld {
    void main() {
        System.out.println(System.getenv("%s"));
    }
}
''',
    'inheritedInstance': '''
abstract class AbstractMain {
    protected void main(String[] args) {
        System.out.println(System.getenv("%s"));
    }
}

class HelloWorld extends AbstractMain {
}
''',
    'unnamedClass': '''
void main() {
    IO.println(System.getenv("%s"));
}
''',
}


def get_java_properties():
    javaProperties = {}
    for dist in suite.dists:
        if isinstance(dist, mx.ClasspathDependency):
            for cpEntry in mx.classpath_entries(dist):
                if hasattr(cpEntry, "getJavaProperties"):
                    for key, value in cpEntry.getJavaProperties().items():
                        javaProperties[key] = value
    return javaProperties


def _helloworld(native_image, javac_command, path, build_only, args, variant=list(_helloworld_variants.keys())[0]):
    mx_util.ensure_dir_exists(path)
    hello_file = os.path.join(path, 'HelloWorld.java')
    envkey = 'HELLO_WORLD_MESSAGE'
    output = 'Hello from native-image!'
    with open(hello_file, 'w', encoding='utf-8') as fp:
        fp.write(_helloworld_variants[variant] % envkey)
        fp.flush()
    mx.run(javac_command + [hello_file])

    for key, value in get_java_properties().items():
        args.append("-D" + key + "=" + value)

    binary_path = join(path, "helloworld")
    native_image(["--native-image-info", "-o", binary_path,] +
                 svm_experimental_options(['-H:+VerifyNamingConventions']) +
                 ['-cp', path, 'HelloWorld'] + args)

    if not build_only:
        expected_output = [(output + os.linesep).encode()]
        actual_output = []
        if '--shared' in args:
            # If helloword got built into a shared library we use python to load the shared library
            # and call its `run_main`. We are capturing the stdout during the call into an unnamed
            # pipe so that we can use it in the actual vs. expected check below.
            stdout = None
            pout = None
            pin = None
            try:
                import ctypes
                so_name = mx.add_lib_suffix('helloworld')
                lib = ctypes.CDLL(join(path, so_name))
                stdout = os.dup(1)  # save original stdout
                pout, pin = os.pipe()
                os.dup2(pin, 1)  # connect stdout to pipe
                os.environ[envkey] = output
                argc = 1
                argv = (ctypes.c_char_p * argc)(b'dummy')
                lib.run_main(argc, argv)  # call run_main of shared lib
                call_stdout = os.read(pout, 120)  # get pipe contents
                actual_output.append(call_stdout)
                os.dup2(stdout, 1)  # restore original stdout
                mx.log(f'Stdout from calling run_main in shared object {so_name}:')
                mx.log(call_stdout)
            finally:
                # Clean up defensively: any of the steps above (e.g. loading the shared library)
                # may fail before 'envkey' or the pipe fds were set up. Unconditional cleanup here
                # would raise a secondary KeyError/NameError that masks the real failure.
                if stdout is not None:
                    os.dup2(stdout, 1)  # ensure original stdout is restored
                    os.close(stdout)
                os.environ.pop(envkey, None)
                if pin is not None:
                    os.close(pin)
                if pout is not None:
                    os.close(pout)
        else:
            env = os.environ.copy()
            env[envkey] = output
            def _collector(x):
                actual_output.append(x.encode())
                mx.log(x)
            mx.run([binary_path], out=_collector, env=env)

        if actual_output != expected_output:
            raise RuntimeError('Unexpected output: ' + str(actual_output) + "  !=  " + str(expected_output))

def _debuginfotest(native_image, path, build_only, args):
    sourcepath = mx.project('com.oracle.svm.test.debug').source_dirs()[0]
    # the header file for foreign types resides at the root of the
    # com.oracle.svm.test.debug source tree
    cincludepath = sourcepath
    for key, value in get_java_properties().items():
        args.append("-D" + key + "=" + value)

    native_image_args = (
            testhello_ni_args(cincludepath, sourcepath) +
            svm_experimental_options(['-H:+VerifyNamingConventions']) +
            args
    )

    def build_debug_test(variant_name, image_name, extra_args):
        per_build_path = join(path, variant_name)
        mx_util.ensure_dir_exists(per_build_path)
        build_args = native_image_args + extra_args + [
            '-o', join(per_build_path, image_name)
        ]
        mx.log(f'native_image {build_args}')
        return native_image(build_args)

    env = os.environ.copy()
    if '--libc=musl' in args:
        env['debuginfotest_musl'] = 'yes'

    # this is a non-layered build
    env['debuginfotest_layered'] = 'no'

    testhello_py = join(sourcepath, 'gdb-tests', 'testhello.py')
    testhello_args = [
        # We do not want to step into class initializer, so initialize everything at build time.
        '--initialize-at-build-time=hello',
        'hello.Hello'
    ]
    if mx.get_os() == 'linux' and not build_only:
        env['debuginfotest_arch'] = mx.get_arch()

    hello_binary = build_debug_test('default', 'hello_image', testhello_args)
    if mx.get_os() == 'linux' and not build_only:
        mx.run(gdb_base_command() + ['-x', testhello_py, hello_binary], env=env)


def _layereddebuginfotest(native_image, output_path, skip_base_layer, args):
    sourcepath = mx.project('com.oracle.svm.test.debug').source_dirs()[0]
    cincludepath = sourcepath

    for key, value in get_java_properties().items():
        args.append("-D" + key + "=" + value)

    # fetch arguments used in all layers
    testhello_args = testhello_ni_args(cincludepath, sourcepath) + args

    def build_layer(layer_path, layer_args):
        # clean / create layer output directory
        if exists(layer_path):
            mx.rmtree(layer_path)
        mx_util.ensure_dir_exists(layer_path)
        # build layer
        return native_image(testhello_args + layer_args)

    base_layer_path = join(output_path, 'base-layer')
    base_layer_name = 'libbase'
    # Build base layer if missing or not skipped.
    if not (skip_base_layer and exists(join(base_layer_path, base_layer_name + '.nil'))):
        build_layer(base_layer_path, [
            '-o', join(base_layer_path, base_layer_name),
        ] + svm_experimental_options([
            f'-H:LayerCreate={base_layer_name}.nil,module=java.base'
        ]))

    app_layer_path = join(output_path, 'app-layer')
    app_layer_name = 'hello_image'
    # build app layer
    app_layer = build_layer(app_layer_path, [
        '-o', join(app_layer_path, app_layer_name),
        # We do not want to step into class initializer, so initialize everything at build time.
        '--initialize-at-build-time=hello',
        'hello.Hello',
    ] + svm_experimental_options([
        f'-H:LayerUse={join(base_layer_path, base_layer_name)}.nil',
        f'-H:LinkerRPath={base_layer_path}'
    ]))

    # prepare environment
    env = os.environ.copy()
    env['debuginfotest_layered'] = 'yes'

    # fetch python test file
    testhello_py = join(sourcepath, 'gdb-tests', 'testhello.py')

    # run gdb
    mx.run(gdb_base_command() + ['-x', testhello_py, app_layer], cwd=app_layer_path, env=env)


def gdb_logging_command(logfile, autoload_path):
    return gdb_base_command() + [
        '-iex', 'set logging redirect on',
        '-iex', 'set logging overwrite off',
        '-iex', f"set logging file {logfile}",
        '-iex', 'set logging enabled on',
        '-iex', f"set auto-load safe-path {autoload_path}",
    ]

def gdb_base_command():
    return [
        os.environ.get('GDB_BIN', 'gdb'),
        '--nx',
        '-q',  # do not print the introductory and copyright messages
        '-iex', 'set pagination off',  # messages from enabling logging could already cause pagination, so this must be done first
    ]

def testhello_ni_args(cincludepath, sourcepath):
    return [
        '-J-ea', '-J-esa',
        '-g',
        '--native-compiler-options=-I' + cincludepath,
        '-H:CLibraryPath=' + sourcepath,
        '--native-image-info',
        '-cp', classpath('com.oracle.svm.test.debug'),
        '-Djdk.graal.LogFile=graal.log',
        '-DbuildDebugInfoTestExample=true',  # set property controlling inclusion of foreign struct header
    ] + svm_experimental_options([
        '-H:+SourceLevelDebug',
        '-H:DebugInfoSourceSearchPath=' + sourcepath,
    ])

def _gdbdebughelperstest(native_image, path, args):

    # ====== check gdb version ======
    # gdb-debughelperstests are designed for GDB 14 and higher with the GDB Python API enabled
    # abort if we encounter a version lower than 14 or the GDB Python API is not available
    gdb_version = mx.run([
        os.environ.get('GDB_BIN', 'gdb'), '--nx', '-q',
        '-ex', 'py gdb.execute("quit " + gdb.VERSION.split(".")[0])',  # try to get GDB version via Python API
        '-ex', 'quit 0'  # fallback GDB exit
        ]
        , nonZeroIsFatal=False)
    if gdb_version < 14:
        mx.abort('gdb-debughelpers test requires at least GDB version 14 with the GDB Python API enabled, ' +
                 ('GDB Python API is not available.' if gdb_version == 0 else f'found GDB version {gdb_version}.'))
    # ===============================

    test_proj = mx.dependency('com.oracle.svm.test.debug')
    test_source_path = test_proj.source_dirs()[0]
    tutorial_proj = mx.dependency('com.oracle.svm.tutorial')
    tutorial_c_source_dir = join(tutorial_proj.dir, 'native')
    tutorial_source_path = tutorial_proj.source_dirs()[0]

    test_python_source_dir = join(test_source_path, 'gdb-tests')
    test_pretty_printer_py = join(test_python_source_dir, 'test_pretty_printer.py')
    test_cinterface_py = join(test_python_source_dir, 'test_cinterface.py')
    test_class_loader_py = join(test_python_source_dir, 'test_class_loader.py')
    test_settings_py = join(test_python_source_dir, 'test_settings.py')
    test_svm_util_py = join(test_python_source_dir, 'test_svm_util.py')

    test_pretty_printer_args = [
        '-cp', classpath('com.oracle.svm.test.debug'),
        # We do not want to step into class initializer, so initialize everything at build time.
        '--initialize-at-build-time=com.oracle.svm.test.debug.helper',
        'com.oracle.svm.test.debug.helper.PrettyPrinterTest'
    ]
    test_cinterface_args = [
        '--shared',
        '-Dcom.oracle.svm.tutorial.headerfile=' + join(tutorial_c_source_dir, 'mydata.h'),
        '-cp', tutorial_proj.output_dir()
    ]
    test_class_loader_args = [
        '-cp', classpath('com.oracle.svm.test.debug'),
        '-Dcom.oracle.svm.test.debug.missing.classes=' + classpath('com.oracle.svm.test.debug.missing.classes'),
        '--initialize-at-build-time=com.oracle.svm.test.debug.helper',
        # We need the static initializer of the ClassLoaderTest to run at image build time
        '--initialize-at-build-time=com.oracle.svm.test.debug.missing.classes',
        'com.oracle.svm.test.debug.helper.ClassLoaderTest'
    ]

    def run_debug_test(image_name: str, testfile: str, source_path: str, build_cinterfacetutorial: bool = False, extra_args: list = None,
                       skip_build: bool = False) -> int:
        extra_args = [] if extra_args is None else extra_args
        build_dir = join(path, image_name)

        if not skip_build:
            # clean / create output directory
            if exists(build_dir):
                mx.rmtree(build_dir)
            mx_util.ensure_dir_exists(build_dir)

            build_args = args + [
                '-H:CLibraryPath=' + source_path,
                '--native-image-info',
                '-Djdk.graal.LogFile=graal.log',
                '-g',
            ] + svm_experimental_options([
                '-H:+VerifyNamingConventions',
                '-H:+SourceLevelDebug',
                '-H:+IncludeDebugHelperMethods',
                '-H:DebugInfoSourceSearchPath=' + source_path,
            ]) + extra_args

            if '--shared' in extra_args:
                build_args = [arg for arg in build_args if arg not in ['--libc=musl', '--static']]

            if build_cinterfacetutorial:
                build_args += ['-o', join(build_dir, 'lib' + image_name)]
            else:
                build_args += ['-o', join(build_dir, image_name)]

            mx.log(f"native-image {' '.join(build_args)}")
            native_image(build_args)

            if build_cinterfacetutorial:
                if mx.get_os() != 'windows':
                    c_command = ['cc', '-g', join(tutorial_c_source_dir, 'cinterfacetutorial.c'),
                                 '-I.', '-L.', '-lcinterfacetutorial',
                                 '-ldl', '-Wl,-rpath,' + build_dir,
                                 '-o', 'cinterfacetutorial']

                else:
                    c_command = ['cl', '-MD', join(tutorial_c_source_dir, 'cinterfacetutorial.c'), '-I.',
                                 'libcinterfacetutorial.lib']
                mx.run(c_command, cwd=build_dir)
        if mx.get_os() == 'linux':
            logfile = join(path, pathlib.Path(testfile).stem + '.log')
            os.environ.update({'gdb_logfile': logfile})
            gdb_command = gdb_logging_command(logfile, join(build_dir, 'gdb-debughelpers.py')) + [
                '-x', testfile, join(build_dir, image_name)
            ]
            # unittest may result in different exit code, nonZeroIsFatal ensures that we can go on with other test
            return mx.run(gdb_command, cwd=build_dir, nonZeroIsFatal=False)
        return 0

    status = 0
    status |= run_debug_test('prettyPrinterTest', test_pretty_printer_py, test_source_path,
                             extra_args=test_pretty_printer_args)
    status |= run_debug_test('prettyPrinterTest', test_settings_py, test_source_path,
                             extra_args=test_pretty_printer_args, skip_build=True)
    status |= run_debug_test('prettyPrinterTest', test_svm_util_py, test_source_path,
                             extra_args=test_pretty_printer_args, skip_build=True)

    status |= run_debug_test('cinterfacetutorial', test_cinterface_py, tutorial_source_path,
                             build_cinterfacetutorial=True,
                             extra_args=test_cinterface_args)

    status |= run_debug_test('classLoaderTest', test_class_loader_py, test_source_path,
                             extra_args=test_class_loader_args)

    if status != 0:
        mx.abort(status)


def _runtimedebuginfotest(native_image, output_path, args=None):
    """Build and run the runtimedebuginfotest"""

    args = [] if args is None else args

    test_proj = mx.dependency('com.oracle.svm.test.debug')
    test_source_path = test_proj.source_dirs()[0]

    test_python_source_dir = join(test_source_path, 'gdb-tests')
    test_runtime_compilation_py = join(test_python_source_dir, 'test_runtime_compilation.py')
    test_runtime_deopt_py = join(test_python_source_dir, 'test_runtime_deopt.py')
    testdeopt_js = join(test_python_source_dir, 'testdeopt.js')

    # clean / create output directory
    if exists(output_path):
        mx.rmtree(output_path)
    mx_util.ensure_dir_exists(output_path)

    # Build the native image from Java code
    build_args = [
        '-g',
        # set property controlling inclusion of foreign struct header
        '-DbuildDebugInfoTestExample=true',
        '--native-compiler-options=-I' + test_source_path,
        '-o', join(output_path, 'runtimedebuginfotest'),
        '-cp', classpath('com.oracle.svm.test.debug'),
        # We do not want to step into class initializer, so initialize everything at build time.
        '--initialize-at-build-time=com.oracle.svm.test.debug.helper',
        # We need access to ModuleSupport
        '--add-exports=org.graalvm.nativeimage.shared/com.oracle.svm.shared.util=ALL-UNNAMED',
        '--features=com.oracle.svm.test.debug.helper.RuntimeCompileDebugInfoTest$RegisterMethodsFeature',
        'com.oracle.svm.test.debug.helper.RuntimeCompileDebugInfoTest',
    ] + svm_experimental_options([
        '-H:DebugInfoSourceSearchPath=' + test_source_path,
        '-H:+SourceLevelDebug',
        '-H:+RuntimeDebugInfo',
        # We rely on '-H:RuntimeDebugInfoFormat' to default to 'objfile', which is required for this test
    ]) + args

    mx.log(f"native-image {' '.join(build_args)}")
    runtime_compile_binary = native_image(build_args)

    logfile = join(output_path, 'test_runtime_compilation.log')
    os.environ.update({'gdb_logfile': logfile})
    gdb_command = gdb_logging_command(logfile, join(output_path, 'gdb-debughelpers.py')) + [
        '-x', test_runtime_compilation_py, runtime_compile_binary
    ]
    # unittest may result in different exit code, nonZeroIsFatal ensures that we can go on with other test
    status = mx.run(gdb_command, cwd=output_path, nonZeroIsFatal=False)

    def run_js_test(eager: bool = False):
        jslib = mx.add_lib_suffix(native_image(
            args +
            svm_experimental_options([
                '-H:+SourceLevelDebug',
                '-H:+RuntimeDebugInfo',
                '-H:-LazyDeoptimization' if eager else '-H:+LazyDeoptimization',
                # We rely on '-H:RuntimeDebugInfoFormat' to default to 'objfile', which is required for this test
            ]) +
            ['-g', '--macro:jsvm-library']
        ))
        js_launcher = get_js_launcher(jslib)
        logfile = join(output_path, 'test_runtime_deopt_' + ('eager' if eager else 'lazy') + '.log')
        os.environ.update({'gdb_logfile': logfile})
        gdb_command = gdb_logging_command(logfile, join(output_path, 'gdb-debughelpers.py')) + [
            '-x', test_runtime_deopt_py, '--args', js_launcher, testdeopt_js
        ]
        # unittest may result in different exit code, nonZeroIsFatal ensures that we can go on with other test
        return mx.run(gdb_command, cwd=output_path, nonZeroIsFatal=False)

    # G1 does not work for the jsvm library
    # avoid complications with '-H:+ProtectionKeys' which is not compatible with '-H:-UseCompressedReferences'
    if '--gc=G1' not in args and '-H:-UseCompressedReferences' not in args:
        status |= run_js_test()
        status |= run_js_test(True)

    if status != 0:
        mx.abort(status)


def _javac_image(native_image, path, args=None):
    args = [] if args is None else args
    mx_util.ensure_dir_exists(path)

    # Build an image for the javac compiler, so that we test and gate-check javac all the time.
    # Dynamic class loading code is reachable (used by the annotation processor), so -H:+ReportUnsupportedElementsAtRuntime is a necessary option
    native_image(["-o", join(path, "javac"), "com.sun.tools.javac.Main", "javac"] + svm_experimental_options([
                  "-H:+ReportUnsupportedElementsAtRuntime",
                  "-H:IncludeResourceBundles=com.sun.tools.javac.resources.compiler,com.sun.tools.javac.resources.javac,com.sun.tools.javac.resources.version"]) + args)


orig_command_benchmark = mx.command_function('benchmark')


@mx.command(suite.name, 'benchmark')
def benchmark(args):
    # if '--jsvm=substratevm' in args:
    #     truffle_language_ensure('js')
    return orig_command_benchmark(args)

def _make_llvm_backend_bytedeco_requires_static():
    """
    The bytedeco LLVM binding is needed only by the original LLVM backend (CompilerBackend=llvm).
    The bitcode backend reuses the rest of org.graalvm.nativeimage.llvm (stack maps, object reading,
    code cache, lowering, runtime) without it, so the module requires bytedeco's modules statically.
    The platform module names depend on the build platform, so they are resolved here.
    """
    for dist_name in ('substratevm:SVM_LLVM', 'substratevm:SVM_BITCODE'):
        dist = mx.distribution(dist_name, fatalIfMissing=False)
        if dist is None or not hasattr(dist, 'moduleInfo'):
            continue
        requires = dist.moduleInfo.setdefault('requires', [])
        for name in ('LLVM_WRAPPER_SHADOWED', 'JAVACPP_SHADOWED', 'LLVM_PLATFORM_SPECIFIC_SHADOWED', 'JAVACPP_PLATFORM_SPECIFIC_SHADOWED'):
            library = mx.library(name, fatalIfMissing=False)
            module = library.get_declaring_module_name() if library is not None else None
            if module and ('static ' + module) not in requires:
                requires.append('static ' + module)


def mx_post_parse_cmd_line(opts):
    for dist in suite.dists:
        if dist.isJARDistribution():
            dist.set_archiveparticipant(GraalArchiveParticipant(dist, isTest=dist.name.endswith('_TEST')))
    _make_llvm_backend_bytedeco_requires_static()
    # Compilation of module-info.java classes need upgrade-module path arguments to
    # when javac is invoked. This is in particular needed when the base JDK includes no
    # JMODs.
    if opts.no_jlinking:
        all_jar_dists = set()
        for p in suite.projects_recursive():
            if p.isJavaProject():
                jd = p.get_declaring_module_distribution()
                if jd:
                    all_jar_dists.add(jd)
        for d in all_jar_dists:
            d.add_module_info_compilation_participant(NoJlinkModuleInfoCompilationParticipant(d, "jdk.graal.compiler").__process__)

    if not _cosmo_static_jdk_libs:
        selections = list(opts.multitarget or []) + [mx.get_env('MULTITARGET', '')]
        if any(target.split('-')[2:3] == ['cosmo'] for arg in selections for target in arg.split(',')):
            mx.abort('Set COSMO_STATIC_JDK_LIBS to the directory of Cosmopolitan JDK archives to build the cosmo target.')


def native_image_context_run(func, func_args=None, config=None, build_if_missing=False):
    func_args = [] if func_args is None else func_args
    with native_image_context(config=config, build_if_missing=build_if_missing) as native_image:
        func(native_image, func_args)


def _svm_extra_native_targets():
    if not mx.is_linux() or mx.get_arch() == 'riscv64':
        return None
    targets = ['linux-default-glibc', 'linux-default-musl']
    if _cosmo_static_jdk_libs:
        targets.append('linux-default-cosmo')
    return targets


_cosmo_static_jdk_libs = mx.get_env('COSMO_STATIC_JDK_LIBS')
if _cosmo_static_jdk_libs:
    if not mx.is_linux() or mx.get_arch() != 'amd64':
        mx.abort('COSMO_STATIC_JDK_LIBS requires a Linux AMD64 host.')
    if not os.path.isdir(_cosmo_static_jdk_libs):
        mx.abort('COSMO_STATIC_JDK_LIBS is not a directory: ' + _cosmo_static_jdk_libs)
    _cosmo_static_jdk_libs = os.path.abspath(_cosmo_static_jdk_libs)
    for _archive in ('libjava.a', 'libnet.a', 'libnio.a'):
        if not os.path.isfile(join(_cosmo_static_jdk_libs, _archive)):
            mx.abort(f'COSMO_STATIC_JDK_LIBS is missing {_archive}: {_cosmo_static_jdk_libs}')


svm = mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='SubstrateVM',
    short_name='svm',
    license_files=[],
    third_party_license_files=[],
    # Use short name for Truffle Runtime SVM to select by priority
    dependencies=['GraalVM compiler', 'SubstrateVM Static Libraries', 'Graal SDK Native Image', 'svmt'],
    # Note that SVM_GUEST_STAGING is loaded by the guest (`jar_distributions`) and the builder (`builder_jar_distributions`).
    # It is a transitional module will be merged to SVM_GUEST once all dependencies from the builder are removed.
    # On the other hand, SVM_SHARED contains code that is shared between the guest and the builder. Conceptually, the
    # module is loaded twice, once in the guest and once in the builder. Thus, it can not be used for data sharing,
    # e.g., via static fields. It is only for sharing implementation for functionality that is used in both.
    # ESPRESSO_SVM is a dependency of SVM_SHARED, so it must be available in both the guest and
    # the builder.
    jar_distributions=[
        'substratevm:LIBRARY_SUPPORT',
        'substratevm:SVM_GUEST',
        'substratevm:SVM_GUEST_STAGING',
        'substratevm:SVM_SHARED',
        'substratevm:SVM_JVMCI_GUEST',
        'substratevm:SVM_JVMCI_GUEST_STAGING',
        'substratevm:SVM_JVMCI_SHARED',
        'espresso-shared:ESPRESSO_SVM',
        'sdk:VMACCESS_GUEST',
    ],
    builder_jar_distributions=[
        'substratevm:SVM',
        'substratevm:SVM_CONFIGURE',
        'substratevm:SVM_GUEST_STAGING',
        'substratevm:SVM_SHARED',
        'substratevm:SVM_JVMCI_GUEST_STAGING',
        'substratevm:SVM_JVMCI_SHARED',
        'espresso-shared:ESPRESSO_SVM',
        'substratevm:OBJECTFILE',
        'substratevm:POINTSTO',
        'substratevm:SVM_CAPNPROTO_RUNTIME',
        'substratevm:NATIVE_IMAGE_BASE',
        'compiler:VMACCESS',
        'sdk:VMACCESS_GUEST',  # required by HOSTVMACCESS
        'compiler:HOSTVMACCESS',
    ] + (['substratevm:SVM_FOREIGN'] if mx_sdk_vm.base_jdk().javaCompliance >= '22' else []),
    support_distributions=['substratevm:SVM_GRAALVM_SUPPORT'],
    extra_native_targets=_svm_extra_native_targets(),
    stability="earlyadopter",
    jlink=False,
)
mx_sdk_vm.register_graalvm_component(svm)

svm_nfi = mx_sdk_vm.GraalVmLanguage(
    suite=suite,
    name='SVM Truffle NFI Support',
    short_name='svmnfi',
    dir_name='nfi',
    license_files=[],
    third_party_license_files=[],
    dependencies=['SubstrateVM', 'Truffle NFI'],
    truffle_jars=[],
    builder_jar_distributions=[],
    support_distributions=['substratevm:SVM_NFI_GRAALVM_SUPPORT'],
)
mx_sdk_vm.register_graalvm_component(svm_nfi)

svm_static_libs = mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='SubstrateVM Static Libraries',
    short_name='svmsl',
    dir_name=False,
    license_files=[],
    third_party_license_files=[],
    support_distributions=['substratevm:SVM_STATIC_LIBRARIES_SUPPORT'],
)
mx_sdk_vm.register_graalvm_component(svm_static_libs)

def _native_image_launcher_main_class():
    """
    Gets the name of the entry point for running com.oracle.svm.driver.NativeImage.
    """
    return "com.oracle.svm.driver.NativeImage"


def _native_image_launcher_extra_jvm_args():
    """
    Gets the extra JVM args needed for running com.oracle.svm.driver.NativeImage.
    """
    # Support for running as Java module
    res = [f'-XX:{max_heap_size_flag}']
    if not mx_sdk_vm.jdk_enables_jvmci_by_default(get_jdk()):
        res.extend(['-XX:+UnlockExperimentalVMOptions', '-XX:+EnableJVMCI'])
    # Graal should not be used as the JIT compiler since SVM specific compiler extensions
    # are put on the module path which can cause problems when running Graal as a HotSpot JIT.
    res.append('-XX:-UseJVMCICompiler')
    return res

driver_build_args = [
    '--features=com.oracle.svm.driver.APIOptionFeature',
    '--initialize-at-build-time=com.oracle.svm.driver',
    '--link-at-build-time=com.oracle.svm.driver,com.oracle.svm.driver.metainf',
]

max_heap_size_flag = f"MaxHeapSize={round(0.8 * 256 * 1024 * 1024)}" # 80% of 256MB

driver_exe_build_args = driver_build_args + svm_experimental_options([
    '-H:+AllowJRTFileSystem',
    '-H:IncludeResources=com/oracle/svm/driver/launcher/.*',
    '-H:-ParseRuntimeOptions',
    f'-R:{max_heap_size_flag}',
]) + [
    '--initialize-at-run-time=com.oracle.svm.shared.util.LogUtils',
]

additional_ni_dependencies = []

native_image = mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='Native Image',
    short_name='ni',
    dir_name='svm',
    license_files=[],
    third_party_license_files=[],
    dependencies=['SubstrateVM', 'nil'] + additional_ni_dependencies,
    provided_executables=[],
    support_distributions=[],
    launcher_configs=[
        mx_sdk_vm.LauncherConfig(
            use_modules='image',
            main_module="org.graalvm.nativeimage.driver",
            destination="bin/<exe:native-image>",
            jar_distributions=["substratevm:SVM_DRIVER"],
            main_class=_native_image_launcher_main_class(),
            build_args=driver_exe_build_args,
            extra_jvm_args=_native_image_launcher_extra_jvm_args(),
            home_finder=False,
        ),
    ],
    library_configs=[
        mx_sdk_vm.LibraryConfig(
            use_modules='image',
            destination="<lib:native-image-agent>",
            jvm_library=True,
            jar_distributions=[
                'substratevm:SVM_CONFIGURE',
                'substratevm:JVMTI_AGENT_BASE',
                'substratevm:SVM_AGENT',
            ],
            build_args=driver_build_args + [
                '--features=com.oracle.svm.agent.NativeImageAgent$RegistrationFeature',
                '--enable-url-protocols=jar',
            ] + svm_experimental_options([
                '-H:+TreatAllTypeReachableConditionsAsTypeReached',
            ]),
            headers=False,
            home_finder=False,
        ),
        mx_sdk_vm.LibraryConfig(
            use_modules='image',
            destination="<lib:native-image-diagnostics-agent>",
            jvm_library=True,
            jar_distributions=[
                'substratevm:JVMTI_AGENT_BASE',
                'substratevm:SVM_DIAGNOSTICS_AGENT',
            ],
            build_args=driver_build_args + [
                '--features=com.oracle.svm.diagnosticsagent.NativeImageDiagnosticsAgent$RegistrationFeature',
            ],
            headers=False,
            home_finder=False,
        ),
    ],
    stability="earlyadopter",
    jlink=False,
)
mx_sdk_vm.register_graalvm_component(native_image)

mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='Native Image licence files',
    short_name='nil',
    dir_name='svm',
    license_files=['LICENSE_NATIVEIMAGE.txt'],
    third_party_license_files=[],
    dependencies=[],
    support_distributions=['substratevm:NATIVE_IMAGE_LICENSE_GRAALVM_SUPPORT'],
    priority=1,
    stability="earlyadopter",
    jlink=False,
))

# Apple Silicon and Windows x64 use only the binding-independent LLVM code.
# The original LLVM backend (GR-34811) and its bytedeco bindings remain unavailable.
llvm_bridge_only = (mx.is_darwin() and mx.get_arch() == "aarch64") or (mx.is_windows() and mx.get_arch() == "amd64")
ce_llvm_backend = mx_sdk_vm.GraalVmSvmTool(
    suite=suite,
    name='Native Image LLVM Backend',
    short_name='svml',
    dir_name='llvm-backend',
    license_files=[],
    third_party_license_files=[],
    dependencies=[
        'SubstrateVM',
    ] + ([] if llvm_bridge_only else ['LLVM.org toolchain']),
    builder_jar_distributions=[
        'substratevm:SVM_LLVM',
    ] + ([] if llvm_bridge_only else [
        'substratevm:LLVM_WRAPPER_SHADOWED',
        'substratevm:JAVACPP_SHADOWED',
        'substratevm:LLVM_PLATFORM_SPECIFIC_SHADOWED',
        'substratevm:JAVACPP_PLATFORM_SPECIFIC_SHADOWED',
    ]),
    support_distributions=[] if llvm_bridge_only else ['substratevm:SVM_LLVM_GRAALVM_SUPPORT'],
    stability="experimental-earlyadopter",
    jlink=False,
)
llvm_supported = not (mx.is_windows() or llvm_bridge_only)
if llvm_supported or llvm_bridge_only:
    mx_sdk_vm.register_graalvm_component(ce_llvm_backend)

# The bitcode backend reuses the LLVM backend's binding-independent code from svm-llvm.jar (in the
# llvm-backend tool directory, see tool-bitcode.properties) and reaches LLVM in-process through
# elide-toolchain's libLLVM-C instead of the bytedeco binding.
ce_bitcode_backend = mx_sdk_vm.GraalVmSvmTool(
    suite=suite,
    name='Native Image Bitcode Backend',
    short_name='svmbc',
    dir_name='bitcode-backend',
    license_files=[],
    third_party_license_files=[],
    dependencies=[
        'Native Image LLVM Backend',
    ],
    builder_jar_distributions=[
        'substratevm:SVM_BITCODE',
    ],
    support_distributions=['substratevm:SVM_BITCODE_GRAALVM_SUPPORT'],
    stability="experimental",
    jlink=False,
)
if mx.is_linux() or llvm_bridge_only:
    mx_sdk_vm.register_graalvm_component(ce_bitcode_backend)

# Legacy Truffle Macro
mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVMSvmMacro(
    suite=suite,
    name='Truffle Macro',
    short_name='tflm',
    dir_name='truffle',
    license_files=[],
    third_party_license_files=[],
    dependencies=['tfl', 'tflllm'],
    support_distributions=['substratevm:TRUFFLE_GRAALVM_SUPPORT'],
    stability="supported",
))

# Legacy Language Library Macro
mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVMSvmMacro(
    suite=suite,
    name='Community Truffle Language Library Macro',
    short_name='tflllm',
    dir_name='truffle-language-library-community',
    license_files=[],
    third_party_license_files=[],
    dependencies=[],
    support_distributions=['substratevm:TRUFFLE_LANGUAGE_LIBRARY_COMMUNITY_GRAALVM_SUPPORT'],
    stability="supported",
))


# Truffle Unchained SVM Macro
mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVMSvmMacro(
    suite=suite,
    name='Truffle SVM Macro',
    short_name='tflsm',
    dir_name='truffle-svm',
    license_files=[],
    third_party_license_files=[],
    dependencies=['svmt'],
    priority=0,
    support_distributions=['substratevm:TRUFFLE_SVM_GRAALVM_SUPPORT', 'substratevm:SVM_TRUFFLE_RUNTIME_GRAALVM_SUPPORT'],
    stability="supported",
))

truffle_runtime_svm = mx_sdk_vm.GraalVmTruffleLibrary(
    suite=suite,
    name='Truffle Runtime SVM',
    short_name='svmt',
    dir_name='truffle',
    license_files=[],
    third_party_license_files=[],
    dependencies=[],
    builder_jar_distributions=[
        'substratevm:TRUFFLE_RUNTIME_SVM',
    ],
    support_distributions=[],
    stability="supported",
    jlink=False,
)
mx_sdk_vm.register_graalvm_component(truffle_runtime_svm)

mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVMSvmMacro(
    suite=suite,
    name='Native Image JUnit',
    short_name='nju',
    dir_name='junit',
    license_files=[],
    third_party_license_files=[],
    dependencies=['SubstrateVM'],
    jar_distributions=['substratevm:JUNIT_SUPPORT', 'mx:JUNIT_TOOL', 'mx:JUNIT', 'mx:HAMCREST'],
    support_distributions=['substratevm:NATIVE_IMAGE_JUNIT_SUPPORT'],
    jlink=False,
))

# Jars copied to the <graalvm-home>/lib/graalvm of the libgraal GraalVM that
# are also added to the value of the `-imagecp` Native Image option when
# building libgraal.
libgraal_jar_distributions = [
    'sdk:JNIUTILS',
    'compiler:LIBGRAAL',
    'compiler:LIBGRAAL_LOADER']

def allow_build_path_in_libgraal():
    """
    Determines if the ALLOW_ABSOLUTE_PATHS_IN_OUTPUT env var is any other value than ``false``.
    """
    return mx.get_env('ALLOW_ABSOLUTE_PATHS_IN_OUTPUT', None) != 'false'

def prevent_build_path_in_libgraal():
    """
    If `allow_build_path_in_libgraal() == False`, returns linker
    options to prevent the build path from showing up in a string in libgraal.
    """
    if not allow_build_path_in_libgraal():
        if mx.is_linux():
            return ['-H:NativeLinkerOption=-Wl,-soname=libjvmcicompiler.so']
        if mx.is_darwin():
            return [
                '-H:NativeLinkerOption=-Wl,-install_name,@rpath/libjvmcicompiler.dylib',

                # native-image doesn't support generating debug info on Darwin
                # but the helper C libraries are built with debug info which
                # can include the build path. Use the -S to strip the debug info
                # info from the helper C libraries to avoid these paths.
                '-H:NativeLinkerOption=-Wl,-S'
            ]
        if mx.is_windows():
            return ['-H:NativeLinkerOption=-pdbaltpath:%_PDB%']
    return []

libgraal_build_args = [
    '--features=jdk.graal.compiler.libgraal.LibGraalFeature',

    # Need jdk.internal.module.Modules to do exporting
    '-J--add-exports=java.base/jdk.internal.module=ALL-UNNAMED',

    # This is the truffle:TRUFFLE_COMPILER dependency that defines
    # the Truffle compiler API.
    '--initialize-at-build-time=com.oracle.truffle.compiler',

    '-H:+ReportExceptionStackTraces',

    # Set minimum based on libgraal-ee-pgo
    '-J-Xms7g'
] + ([
    # If building on the console, use as many cores as available
    f'--parallelism={mx.cpu_count()}',
] if mx.is_interactive() else []) + svm_experimental_options([
    "-H:LibGraalClassLoader=jdk.graal.compiler.libgraal.loader.HostedLibGraalClassLoader",
    "-Dlibgraal.module.path=${.}/../../../graalvm/libgraal.jar",
    '-H:-UseServiceLoaderFeature',
    '-H:+AllowFoldMethods',
    '-Dtruffle.TruffleRuntime=',
    '-H:+JNIEnhancedErrorCodes',
    '-H:InitialCollectionPolicy=LibGraal',

    # Libgraal receives its final runtime option values from HotSpot after JNI_CreateJavaVM
    # returns, so startup hooks must wait for the later explicit VMRuntime.initialize() call.
    '-H:-InitializeVM',

    # A libgraal image contains classes with the same FQN loaded by different classloaders.
    # I.e. the SVM runtime depends on
    # - jdk.vm.ci.* classes loaded by the bootstrap classloader
    # - jdk.graal.compiler.options.* classes loaded by the platform classloader
    # - org.graalvm.collections.* classes loaded by the app classloader
    # But potentially different versions of those classes are also loaded by the
    # LibGraalClassLoader as part of the classes that libgraal consist of.
    # Thus, we cannot use the naive default ClassForName implementation that only
    # works if there are no two different classes in the image with the same FQN.
    '-H:+ClassForNameRespectsClassLoader',

    # Needed for initializing jdk.vm.ci.services.Services.IS_BUILDING_NATIVE_IMAGE.
    # Remove after JDK-8346781.
    '-Djdk.vm.ci.services.aot=true',

    # These 2 arguments provide walkable call stacks for a crash in libgraal.
    # In the context of hs_err logs:
    # - On Linux and Mac, stack walking relies on -H:+PreserveFramePointer, and symbol
    #   resolution relies on the presence of local symbols in the symbol table
    #   (-H:-DeleteLocalSymbols), so no debug info is needed.
    # - On Windows, stack walking relies on unwind info (GR-49517), while symbol
    #   resolution relies on PDBs, so debug info is needed for usable stack traces.
    '-H:+PreserveFramePointer',
    '-H:-DeleteLocalSymbols',

    # Configure -Djdk.graal.internal.HeapDumpOnOutOfMemoryError=true
    '--enable-monitoring=heapdump',
    '-H:HeapDumpDefaultFilenamePrefix=libgraal_pid',

    # Do not cripple exceptions in libgraal
    '-H:-ReduceImplicitExceptionStackTraceInformation',

    # Generate a .bgv dump upon compilation failure
    '-H:+DumpOnError',

    # No VM-internal threads may be spawned for libgraal and the reference handling is executed manually.
    '-H:-AllowVMInternalThreads',
    '-R:-AutomaticReferenceHandling',

    # URLClassLoader causes considerable increase of the libgraal image size and should be excluded.
    '-H:ReportAnalysisForbiddenType=java.net.URLClassLoader',

    # No need for container support in libgraal as HotSpot already takes care of it
    '-H:-UseContainerSupport',

    # Reduce image size by outlining all write barriers.
    # Benchmarking showed no performance degradation.
    '-H:WriteBarrierOutlining=Always',

    # Libgraal must not change the process-wide locale settings.
    '-H:-UseSystemLocale',
] + ([
    # Force page size to support libgraal on AArch64 machines with a page size up to 64K.
    '-H:PageSize=64K'
] if mx.get_arch() == 'aarch64' else []) + ([
    # Build libgraal with 'Full RELRO' to prevent GOT overwriting exploits on Linux (GR-46838)
    '-H:NativeLinkerOption=-Wl,-z,relro,-z,now',
] if mx.is_linux() else [])) + prevent_build_path_in_libgraal()

libgraal = mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='LibGraal',
    short_name='lg',
    dir_name=False,
    license_files=[],
    third_party_license_files=[],
    dependencies=[],
    jar_distributions=[],
    builder_jar_distributions=[],
    support_distributions=[],
    priority=0,
    library_configs=[
        mx_sdk_vm.LibraryConfig(
            destination="<lib:jvmcicompiler>",
            jvm_library=True,
            jar_distributions=libgraal_jar_distributions,
            build_args=libgraal_build_args,
            add_to_module='java.base',
            headers=False,
            home_finder=False,
        ),
    ],
    support_libraries_distributions=[],
    stability="supported",
    jlink=False,
)
mx_sdk_vm.register_graalvm_component(libgraal)

libsvmjdwp_build_args = [
    "-H:+UnlockExperimentalVMOptions",
    "-H:+IncludeDebugHelperMethods",
    "-H:-DeleteLocalSymbols",
    "-H:+PreserveFramePointer",
]

libsvmjdwp_lib_config = mx_sdk_vm.LibraryConfig(
    destination="<lib:svmjdwp>",
    jvm_library=True,
    use_modules='image',
    jar_distributions=['substratevm:SVM_JDWP_SERVER'],
    build_args=libsvmjdwp_build_args + [
        '--features=com.oracle.svm.jdwp.server.ServerJDWPFeature,com.oracle.svm.hosted.classloading.SymbolsFeature',
    ],
    headers=False,
)

libsvmjdwp = mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='SubstrateVM JDWP Debugger',
    short_name='svmjdwp',
    dir_name="svm",
    license_files=[],
    third_party_license_files=[],
    dependencies=[],
    jar_distributions=[],
    builder_jar_distributions=[],
    support_distributions=[],
    priority=1,
    library_configs=[libsvmjdwp_lib_config],
    stability="experimental",
    jlink=False,
)

mx_sdk_vm.register_graalvm_component(libsvmjdwp)

# Only add packages here to work around the fact that libjvm currently splits AOT and dynamically
# loaded JDK code at class granularity, not at method or field granularity. Packages get added as
# needed based on partial-class errors such as "Trying to dispatch to compiled code for AOT method
# ..." or "Cannot load undefined field: ...". This list must not be used for optimization.
lib_jvm_preserved_packages = [
    'com.sun.jmx.remote.util',
    'com.sun.jndi.url.rmi',
    'java.awt',
    'java.awt.datatransfer',
    'java.io',
    'java.lang',
    'java.lang.annotation',
    'java.lang.classfile',
    'java.lang.classfile.attribute',
    'java.lang.classfile.constantpool',
    'java.lang.classfile.instruction',
    'java.lang.constant',
    'java.lang.foreign',
    'java.lang.instrument',
    'java.lang.invoke',
    'java.lang.module',
    'java.lang.ref',
    'java.lang.reflect',
    'java.lang.runtime',
    'java.math',
    'java.net',
    'java.net.spi',
    'java.nio',
    'java.nio.charset',
    'java.nio.channels',
    'java.nio.channels.spi',
    'java.nio.file',
    'java.rmi',
    'java.security',
    'java.security.cert',
    'java.security.spec',
    'java.text',
    'java.text.spi',
    'java.time',
    'java.time.chrono',
    'java.time.format',
    'java.time.temporal',
    'java.util',
    'java.util.concurrent',
    'java.util.concurrent.atomic',
    'java.util.concurrent.locks',
    'java.util.function',
    'java.util.jar',
    'java.util.logging',
    'java.util.regex',
    'java.util.spi',
    'java.util.stream',
    'java.util.zip',
    'javax.lang.model.element',
    'javax.lang.model.util',
    'javax.naming',
    'javax.net',
    'javax.crypto.spec',
    'javax.management.remote.rmi',
    'javax.security.auth.x500',
    'javax.security.auth.kerberos',
    'javax.security.sasl',
    'jdk.internal.access',
    'jdk.internal.classfile.impl',
    'jdk.internal.constant',
    'jdk.internal.logger',
    'jdk.internal.misc',
    'jdk.internal.util',
    'jdk.jfr',
    'org.ietf.jgss',
    'sun.invoke.util',
    'sun.jvmstat',
    'sun.jvmstat.monitor',
    'sun.jvmstat.monitor.event',
    'sun.jvmstat.monitor.remote',
    'sun.jvmstat.perfdata.monitor',
    'sun.jvmstat.perfdata.monitor.protocol.file',
    'sun.jvmstat.perfdata.monitor.protocol.local',
    'sun.jvmstat.perfdata.monitor.protocol.rmi',
    'sun.jvmstat.perfdata.monitor.v1_0',
    'sun.jvmstat.perfdata.monitor.v2_0',
    'sun.misc',
    'sun.nio.cs.ext',
    'sun.security.util',
    'sun.util',
    'sun.util.locale',
    'sun.util.locale.provider',
]

lib_jvm_preserved_modules = [
    'java.base',
    'java.compiler',
    'java.datatransfer',
    'java.desktop',
    'java.instrument',
    'java.management',
    'java.management.rmi',
    'java.naming',
    'java.security.jgss',
    'java.security.sasl',
    'jdk.naming.rmi',
    'java.prefs',
    'java.rmi',
    'java.xml',
    'java.xml.crypto',
    'jdk.charsets',
]

# Keep 'resource' available for application filesystem providers.
lib_jvm_experimental_build_args = (['-H:ResourceProtocol=org.graalvm.nativeimage.libjvm.resource',
                                    '-H:-PreserveIncludesJNI'] +
                                   ['-H:Preserve=module=' + module for module in lib_jvm_preserved_modules] +
                                   ['-H:Preserve=package=' + pkg for pkg in lib_jvm_preserved_packages])
if mx.is_linux():
    lib_jvm_experimental_build_args += [
        '-H:ExportedSymbolsVersion=SUNWprivate_1.1',
    ]

# Resolve JVMStat provider modules so their preserved protocol packages are available for runtime loading.
lib_jvm_build_args = (
    ['--add-modules=jdk.internal.jvmstat,jdk.jstatd'] +
    ['--link-at-build-time=module=' + module for module in lib_jvm_preserved_modules] +
    ['--link-at-build-time=package=' + pkg for pkg in lib_jvm_preserved_packages] +
    svm_experimental_options(lib_jvm_experimental_build_args)
)
if mx.is_linux():
    lib_jvm_build_args += [
        '-H:NativeLinkerOption=-Wl,-soname=libjvm.so'
    ]
elif mx.is_darwin():
    lib_jvm_build_args += [
        '-H:NativeLinkerOption=-Wl,-install_name,@rpath/libjvm.dylib',
        '-H:NativeLinkerOption=-Wl,-rpath,@loader_path/.',
        '-H:NativeLinkerOption=-Wl,-rpath,@loader_path/..',
        '-H:NativeLinkerOption=-Wl,-current_version,1.0.0',
        '-H:NativeLinkerOption=-Wl,-compatibility_version,1.0.0',
    ]

# Keep libjvm -H:Preserve selectors with the image builder metadata instead of
# native-image.properties so they use the same origin path as explicit builder arguments.
mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='SubstrateVM java',
    short_name='svmjava',
    dir_name='svm',
    license_files=[],
    third_party_license_files=[],
    dependencies=[],
    jar_distributions=[],
    builder_jar_distributions=[],
    support_distributions=[],
    priority=0,
    library_configs=[
        mx_sdk_vm.LibraryConfig(
            use_modules='image',
            # Keep the library in the per-VM directory used by the JDK launcher.
            destination='svm/<lib:jvm>',
            jar_distributions=['substratevm:SVM_LIBJVM'],
            build_args=lib_jvm_build_args,
            jvm_library=True,
            headers=False,
            home_finder=False,
        ),
    ],
    jvm_configs=[{
        'configs': ['-svm KNOWN'],
        'priority': 3,  # 0 is invalid; < 0 prepends to the default configs; > 0 appends
    }],
    support_libraries_distributions=[],
    stability="experimental",
    jlink=False,
))

if os.environ.get('LIBJVM_IMAGE_AS_DEFAULT') == 'true':
    mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVmJreComponent(
        suite=suite,
        name='SubstrateVM java as default',
        short_name='svmjavad',
        dir_name='svm',
        license_files=[],
        third_party_license_files=[],
        dependencies=[],
        jar_distributions=[],
        builder_jar_distributions=[],
        support_distributions=[],
        priority=0,
        jvm_configs=[{
            'configs': ['-svm KNOWN'],
            'priority': -1,  # 0 is invalid; < 0 prepends to the default configs; > 0 appends
        }],
        support_libraries_distributions=[],
        stability="experimental",
        jlink=False,
    ))

def _native_image_utils_extra_jvm_args():
    packages = ['jdk.graal.compiler/jdk.graal.compiler.phases.common', 'jdk.internal.vm.ci/jdk.vm.ci.meta', 'jdk.internal.vm.ci/jdk.vm.ci.services', 'jdk.graal.compiler/jdk.graal.compiler.core.common.util']
    args = ['--add-exports=' + packageName + '=ALL-UNNAMED' for packageName in packages]
    if not mx_sdk_vm.jdk_enables_jvmci_by_default(get_jdk()):
        args.extend(['-XX:+UnlockExperimentalVMOptions', '-XX:+EnableJVMCI'])
    return args

mx_sdk_vm.register_graalvm_component(mx_sdk_vm.GraalVmJreComponent(
    suite=suite,
    name='Native Image Configure Tool',
    short_name='nic',
    dir_name='svm',
    license_files=[],
    third_party_license_files=[],
    dependencies=['ni'],
    support_distributions=[],
    launcher_configs=[
        mx_sdk_vm.LauncherConfig(
            use_modules='image',
            main_module='org.graalvm.nativeimage.configure',
            destination='bin/<exe:native-image-utils>',
            links=['bin/<exe:native-image-configure>'], # retain the previous name as a symlink
            jar_distributions=['substratevm:SVM_CONFIGURE'],
            main_class='com.oracle.svm.configure.ConfigurationTool',
            build_args=svm_experimental_options([
                '-H:-ParseRuntimeOptions',
                '-H:+TreatAllTypeReachableConditionsAsTypeReached',
            ]),
            extra_jvm_args=_native_image_utils_extra_jvm_args(),
            home_finder=False,
        )
    ],
    jlink=False,
    priority=10,
))


def run_helloworld_command(args, config, command_name):
    parser = ArgumentParser(prog='mx ' + command_name)
    all_args = ['--output-path', '--javac-command', '--build-only', '--variant', '--list']
    masked_args = [_mask(arg, all_args) for arg in args]
    default_variant = list(_helloworld_variants.keys())[0]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[svmbuild_dir(suite)])
    parser.add_argument(all_args[1], metavar='<javac-command>', help='A javac command to be used', default=mx.get_jdk().javac)
    parser.add_argument(all_args[2], action='store_true', help='Only build the native image')
    parser.add_argument(all_args[3], choices=_helloworld_variants.keys(), default=default_variant, help=f'The Hello World source code variant to use (default: {default_variant})')
    parser.add_argument(all_args[4], action='store_true', help='Print the Hello World source and exit')
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    javac_command = unmask(parsed.javac_command.split())
    output_path = unmask(parsed.output_path)[0]
    build_only = parsed.build_only
    image_args = unmask(parsed.image_args)
    if parsed.list:
        mx.log(_helloworld_variants[parsed.variant])
        return
    native_image_context_run(
        lambda native_image, a:
        _helloworld(native_image, javac_command, output_path, build_only, a, variant=parsed.variant), unmask(image_args),
        config=config,
    )


@mx.command(suite_name=suite.name, command_name='debuginfotest', usage_msg='[options]')
def debuginfotest(args, config=None):
    """
    builds a debuginfo Hello native image and tests it with gdb.
    """
    parser = ArgumentParser(prog='mx debuginfotest')
    all_args = ['--output-path', '--build-only']
    masked_args = [_mask(arg, all_args) for arg in args]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[svmbuild_dir()])
    parser.add_argument(all_args[1], action='store_true', help='Only build the native image')
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    output_path = unmask(parsed.output_path)[0]
    build_only = parsed.build_only
    native_image_context_run(
        lambda native_image, a:
            _debuginfotest(native_image, output_path, build_only, a), unmask(parsed.image_args),
        config=config
    )

@mx.command(suite_name=suite.name, command_name='layereddebuginfotest', usage_msg='[options]')
def layereddebuginfotest(args, config=None):
    """
    Builds a layered native image and tests it with gdb.
    Base layer: java.base
    App Layer: hello.Hello
    """
    parser = ArgumentParser(prog='mx layereddebuginfotest')
    all_args = ['--output-path', '--skip-base-layer']
    masked_args = [_mask(arg, all_args) for arg in args]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[join(svmbuild_dir(), "layereddebuginfotest")])
    parser.add_argument(all_args[1], action='store_true', help='Skip building the base layer if it already exists')
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    output_path = unmask(parsed.output_path)[0]
    skip_base_layer = parsed.skip_base_layer
    native_image_context_run(
        lambda native_image, a:
        _layereddebuginfotest(native_image, output_path, skip_base_layer, a), unmask(parsed.image_args),
        config=config
    )

@mx.command(suite_name=suite.name, command_name='debuginfotestshared', usage_msg='[options]')
def debuginfotestshared(args, config=None):
    """
    builds a debuginfo ctutorial image but does not yet test it with gdb"
    """
    # set an explicit path to the source tree for the tutorial code
    sourcepath = mx.project('com.oracle.svm.tutorial').source_dirs()[0]
    all_args = svm_experimental_options(['-H:GenerateDebugInfo=1', '-H:+SourceLevelDebug', '-H:DebugInfoSourceSearchPath=' + sourcepath, '-H:-DeleteLocalSymbols']) + args
    # build and run the native image using debug info
    # ideally we ought to script a gdb run
    native_image_context_run(_cinterfacetutorial, all_args)

@mx.command(suite_name=suite.name, command_name='gdbdebughelperstest', usage_msg='[options]')
def gdbdebughelperstest(args, config=None):
    """
    builds and tests gdb-debughelpers.py with multiple native images with debuginfo
    """
    parser = ArgumentParser(prog='mx gdbdebughelperstest')
    all_args = ['--output-path']
    masked_args = [_mask(arg, all_args) for arg in args]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[join(svmbuild_dir(), "gdbdebughelperstest")])
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    output_path = unmask(parsed.output_path)[0]
    native_image_context_run(
        lambda native_image, a:
            _gdbdebughelperstest(native_image, output_path, a), unmask(parsed.image_args),
        config=config
    )


@mx.command(suite.name, 'runtimedebuginfotest', 'Runs the runtime debuginfo generation test')
def runtimedebuginfotest(args, config=None):
    """
    runs a native image that compiles code and creates debug info at runtime.
    """
    parser = ArgumentParser(prog='mx runtimedebuginfotest')
    all_args = ['--output-path']
    masked_args = [_mask(arg, all_args) for arg in args]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[join(svmbuild_dir(), "runtimedebuginfotest")])
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    output_path = unmask(parsed.output_path)[0]
    native_image_context_run(
        lambda native_image, a:
        _runtimedebuginfotest(native_image, output_path, a), unmask(parsed.image_args),
        config=config
    )


@mx.command(suite_name=suite.name, command_name='helloworld', usage_msg='[options]')
def helloworld(args, config=None):
    """
    builds a Hello, World! native image.
    """
    run_helloworld_command(args, config, "helloworld")


@mx.command(suite_name=suite.name, command_name='hellomodule')
def hellomodule(args):
    """
    builds a Hello, World! native image from a Java module.
    """

    def _bool_option_value(name, defaults):
        on = f"-H:+{name}"
        off = f"-H:-{name}"
        values = [arg for arg in args if arg in (on, off)]
        return values[-1] == on if values else defaults[name]

    def _assert_runtime_option_rejected(image, option):
        stdout = mx.LinesOutputCapture()
        stderr = mx.LinesOutputCapture()
        returncode = mx.run([image, option], out=stdout, err=stderr, nonZeroIsFatal=False)
        if returncode == 0:
            mx.abort(f"Expected {option} to be rejected by the non-Crema image")
        output = '\n'.join(stdout.lines + stderr.lines)
        expected = f"The option '{option}' is not supported by Native Image without runtime class loading"
        if expected not in output:
            mx.abort(f"Expected substring in output for {option} was not found:\nsubstring: {expected}\noutput: {output}")

    def _hosted_boolean_option_defaults(native_image):
        """
        Parses output of `--expert-options-all` to collect the defaults for each boolean hosted option.
        """
        defaults = {}
        lines = mx.LinesOutputCapture()
        # Force UTF-8 stream encodings so mx can decode the ± boolean marker on Windows.
        native_image(['-J-Dfile.encoding=UTF-8', '-J-Dstdout.encoding=UTF-8', '-J-Dstderr.encoding=UTF-8', '--expert-options-all'], out=lines, err=lines)
        option_pattern = re.compile(r'^\s*-H:±([A-Za-z0-9_]+)\b')
        default_pattern = re.compile(r'.* Default: ([+\-]) ')
        current_option = None
        for line in lines.lines:
            option_match = option_pattern.match(line)
            if option_match:
                current_option = option_match.group(1)
            default_match = default_pattern.search(line)
            if current_option and default_match:
                defaults[current_option] = default_match.group(1) == '+'
                current_option = None
        return defaults


    # Build a helloworld Java module with maven
    module_path = []
    proj_dir = join(suite.dir, 'src', 'native-image-module-tests', 'hello.lib')
    mx.run_maven(['-e', 'install'], cwd=proj_dir)
    module_path.append(join(proj_dir, 'target', 'hello-lib-1.0-SNAPSHOT.jar'))
    proj_dir = join(suite.dir, 'src', 'native-image-module-tests', 'hello.app')
    mx.run_maven(['-e', 'install'], cwd=proj_dir)
    module_path.append(join(proj_dir, 'target', 'hello-app-1.0-SNAPSHOT.jar'))
    runtime_module_path = list(module_path)
    proj_dir = join(suite.dir, 'src', 'native-image-module-tests', 'hello.runtime')
    mx.run_maven(['-e', 'install'], cwd=proj_dir)
    runtime_module_path.append(join(proj_dir, 'target', 'hello-runtime-1.0-SNAPSHOT.jar'))
    with native_image_context(hosted_assertions=False) as native_image:
        boolean_option_defaults = _hosted_boolean_option_defaults(native_image)
        module_path_sep = ';' if mx.is_windows() else ':'
        runtime_class_loading = _bool_option_value('RuntimeClassLoading', boolean_option_defaults)
        strict_runtime_java_options = _bool_option_value('StrictRuntimeJavaOptions', boolean_option_defaults)

        def moduletest_args(modules, *, on_jvm, extra_args=None):
            return (['-ea'] if on_jvm or not strict_runtime_java_options else []) + (extra_args or []) + [
                '--add-exports=moduletests.hello.lib_\u00fc/hello.privateLib=moduletests.hello.app',
                '--add-opens=moduletests.hello.lib_\u00fc/hello.privateLib2=moduletests.hello.app',
                '-p', module_path_sep.join(modules), '-m', 'moduletests.hello.app'
            ]

        moduletest_run_args = moduletest_args(module_path, on_jvm=True)
        mx.log('Running module-tests on JVM:')
        build_dir = join(svmbuild_dir(), 'hellomodule')
        mx.run([
            # On Windows, java is always an .exe, never a .cmd symlink
            join(_vm_home(None), 'bin', mx.exe_suffix('java')),
            ] + moduletest_run_args)
        if runtime_class_loading:
            mx.log('Running module-tests on JVM with runtime module path:')
            runtime_module_path_jvm_args = ['-Dsvm.test.expectRuntimeModulePathFallback=true']
            if runtime_class_loading:
                runtime_module_path_jvm_args.append('-Dsvm.test.expectRuntimeDefinedModuleLayer=true')
            mx.run([
                # On Windows, java is always an .exe, never a .cmd symlink
                join(_vm_home(None), 'bin', mx.exe_suffix('java')),
                ] + moduletest_args(runtime_module_path, on_jvm=True, extra_args=runtime_module_path_jvm_args))

        # Build module into native image
        moduletest_run_args = moduletest_args(module_path, on_jvm=False)
        mx.log('Building image from java modules: ' + str(module_path))
        moduletest_build_args = list(moduletest_run_args)
        if runtime_class_loading:
            # Assert that QName is loaded from the runtime JRT filesystem by
            # runtime-loaded code, not made AOT-reachable in the image build.
            moduletest_build_args = svm_experimental_options(['-H:AbortOnTypeReachable=javax.xml.namespace.QName']) + moduletest_build_args
        built_image = native_image(
            ['--verbose'] + svm_experimental_options(['-H:Path=' + build_dir]) + args + moduletest_build_args
        )
        mx.log('Running image ' + built_image + ' built from module without runtime module path:')
        runtime_ea = ["-ea"] if "-ea" not in moduletest_build_args else []
        mx.run([built_image] + runtime_ea)
        if runtime_class_loading:
            mx.log('Running image ' + built_image + ' built from module with runtime module path:')
            runtime_module_path_args = [built_image] + runtime_ea + ['-Dsvm.test.expectRuntimeModulePathFallback=true']
            runtime_module_path_args.append('-Dsvm.test.expectRuntimeDefinedModuleLayer=true')
            runtime_module_path_args.append('-Djava.home=' + _vm_home(None))
            runtime_module_path_args.append('--module-path=' + module_path_sep.join(runtime_module_path))
            mx.run(runtime_module_path_args)
        elif _bool_option_value('StrictRuntimeJavaOptions', boolean_option_defaults):
            # Verify that Crema-only runtime options fail clearly in a non-Crema image.
            _assert_runtime_option_rejected(built_image, '--module-path=unused')
            _assert_runtime_option_rejected(built_image, '-Xbootclasspath/a:unused')


@mx.command(suite.name, 'cinterfacetutorial', 'Runs the ')
def cinterfacetutorial(args):
    """
    runs all tutorials for the C interface.
    """
    native_image_context_run(_cinterfacetutorial, args)


# The platform and Graal modules of a small JDK that can run the image builder: no java.se and no
# java.sql, which is what a distribution that ships a slimmed-down JDK (rather than a full one)
# would leave out. jlink adds whatever these require.
_small_jdk_modules = [
    'java.base',
    'java.compiler',
    'java.instrument',
    'java.logging',
    'java.management',
    'jdk.graal.compiler',
    'jdk.graal.compiler.management',
    'jdk.graal.compiler.options',
    'jdk.internal.vm.ci',
    'jdk.jfr',
    'jdk.management',
    'jdk.management.jfr',
    'jdk.zipfs',
    'org.graalvm.collections',
    'org.graalvm.nativeimage',
    'org.graalvm.nativeimage.libgraal',
    'org.graalvm.polyglot',
    'org.graalvm.truffle.compiler',
    'org.graalvm.word',
]


def _build_small_jdk(vm_home, output_dir, modules):
    """
    Builds a small JDK that can run native-image, from the GraalVM at vm_home: a jlink image of the
    given modules, plus the native-image launcher and the lib directories the launcher needs. The
    builder's own modules stay on their module path in lib/svm/builder, as in the GraalVM, and are
    resolved against the small JDK when native-image starts. lib/truffle is copied too: the driver
    adds the Truffle runtime to the builder module path if it is there.
    """
    if exists(output_dir):
        mx.rmtree(output_dir)
    mx_util.ensure_dir_exists(dirname(output_dir))
    mx.run([join(vm_home, 'bin', mx.exe_suffix('jlink')),
            '--module-path', join(vm_home, 'jmods'),
            '--add-modules', ','.join(modules),
            '--output', output_dir])
    for lib_dir in ('graalvm', 'svm', 'static', 'truffle'):
        source = join(vm_home, 'lib', lib_dir)
        if exists(source):
            shutil.copytree(source, join(output_dir, 'lib', lib_dir), symlinks=False)
    # Preserve the relative symlink on Unix or the .cmd wrapper on Windows.
    launcher = mx.cmd_suffix('native-image')
    shutil.copy2(join(vm_home, 'bin', launcher), join(output_dir, 'bin', launcher), follow_symlinks=False)
    return output_dir


def _smalljdktest(args):
    """
    Builds a small JDK without java.sql from the GraalVM, and builds and runs a hello world image
    with the native-image of that small JDK. The image builder must not need java.sql.
    """
    vm_home = _vm_home(None)
    small_jdk = _build_small_jdk(vm_home, join(svmbuild_dir(), 'small-jdk'), _small_jdk_modules)

    listed = mx.OutputCapture()
    mx.run([join(small_jdk, 'bin', mx.exe_suffix('java')), '--list-modules'], out=listed)
    modules = [line.split('@')[0] for line in listed.data.splitlines()]
    for excluded in ('java.sql', 'java.xml'):
        if excluded in modules:
            mx.abort('The small JDK contains ' + excluded + ', so it does not test that the builder can do without it.')

    build_dir = join(svmbuild_dir(), 'small-jdk-hello')
    if exists(build_dir):
        mx.rmtree(build_dir)
    mx_util.ensure_dir_exists(build_dir)
    with open(join(build_dir, 'HelloWorld.java'), 'w', encoding='utf-8') as source:
        source.write('public class HelloWorld { public static void main(String[] args) { System.out.println("Hello from a small JDK"); } }\n')
    mx.run([join(vm_home, 'bin', mx.exe_suffix('javac')), '-d', build_dir, join(build_dir, 'HelloWorld.java')])

    with native_image_context(hosted_assertions=False, native_image_cmd=join(small_jdk, 'bin', mx.cmd_suffix('native-image'))) as native_image:
        native_image(['-cp', build_dir, '-o', join(build_dir, 'helloworld'), 'HelloWorld'] + args)
    output = mx.OutputCapture()
    mx.run([join(build_dir, mx.exe_suffix('helloworld'))], out=output)
    if output.data.strip() != 'Hello from a small JDK':
        mx.abort('Unexpected output of the image built with the small JDK: ' + output.data)


@mx.command(suite.name, 'smalljdktest', 'Runs native-image from a small JDK without java.sql')
def smalljdktest(args):
    """
    builds a small JDK without java.sql from the GraalVM and builds a hello world image with it.
    """
    _smalljdktest(args)


def _sqlmoduletest(native_image, args=None):
    """
    Builds and runs an application module that requires java.sql, with the native-image of the
    GraalVM. java.sql is a system module that the image builder itself does not require (see
    `smalljdktest`), so the driver has to add it to the builder's boot layer for the application.
    """
    args = [] if args is None else args
    build_dir = join(svmbuild_dir(), 'sql-module')
    if exists(build_dir):
        mx.rmtree(build_dir)
    module_dir = join(build_dir, 'src', 'sqlapp')
    package_dir = join(module_dir, 'example')
    mx_util.ensure_dir_exists(package_dir)
    with open(join(module_dir, 'module-info.java'), 'w', encoding='utf-8') as source:
        source.write('module sqlapp {\n    requires java.sql;\n}\n')
    with open(join(package_dir, 'Main.java'), 'w', encoding='utf-8') as source:
        source.write('package example;\n'
                     'public class Main {\n'
                     '    public static void main(String[] args) {\n'
                     '        System.out.println(java.sql.Date.valueOf("2026-09-24").toLocalDate());\n'
                     '    }\n'
                     '}\n')
    modules_dir = join(build_dir, 'modules')
    mx_util.ensure_dir_exists(modules_dir)
    mx.run([join(_vm_home(None), 'bin', mx.exe_suffix('javac')), '-d', join(modules_dir, 'sqlapp'),
            join(module_dir, 'module-info.java'), join(package_dir, 'Main.java')])

    image = join(build_dir, 'sqlapp')
    native_image(['--module-path', modules_dir, '--module', 'sqlapp/example.Main', '-o', image] + args)
    output = mx.OutputCapture()
    mx.run([image], out=output)
    if output.data.strip() != '2026-09-24':
        mx.abort('Unexpected output of the image built from the module that requires java.sql: ' + output.data)


@mx.command(suite.name, 'sqlmoduletest', 'Builds an image from an application module that requires java.sql')
def sqlmoduletest(args):
    """
    builds and runs an image from an application module that requires java.sql.
    """
    native_image_context_run(_sqlmoduletest, args)


@mx.command(suite.name, 'javaagenttest', 'Runs tests for java agent with native image')
def java_agent_test(args):
    def build_and_run(args, binary_path, native_image, agents, agents_arg):
        test_cp = os.pathsep.join([classpath('com.oracle.svm.test')] + agents)
        native_agent_premain_options = ['-XXpremain:com.oracle.svm.test.javaagent.agent1.TestJavaAgent1:test.agent1=true', '-XXpremain:com.oracle.svm.test.javaagent.agent2.TestJavaAgent2:test.agent2=true']
        image_args = ['-cp', test_cp, '-J-ea', '-J-esa', '-H:+ReportExceptionStackTraces', '-H:Class=com.oracle.svm.test.javaagent.AgentTest']
        native_image(image_args + svm_experimental_options(['-H:PremainClasses=' + agents_arg]) + ['-o', binary_path] + args)
        mx.run([binary_path] + native_agent_premain_options)

    def build_and_test_java_agent_image(native_image, args):
        args = [] if args is None else args
        build_dir = join(svmbuild_dir(), 'javaagenttest')

        # clean / create output directory
        if exists(build_dir):
            mx.rmtree(build_dir)
        mx_util.ensure_dir_exists(build_dir)
        with mx.TempDir() as tmp_dir:
            test_classpath = mx.dependency('com.oracle.svm.test').classpath_repr()
            # Create agent jar files
            # Note: we are not using MX here to avoid polluting the suite.py and requiring extra build flags
            mx.log("Building agent jars from " + test_classpath)
            agents = []
            for i in range(1, 2):
                agent = join(tmp_dir, f"testagent{i}.jar")
                agent_test_classpath = join(test_classpath, 'com', 'oracle', 'svm', 'test', 'javaagent', 'agent' + str(i))
                class_list = [join(test_classpath, 'com', 'oracle', 'svm', 'test', 'javaagent', 'agent' + str(i), f) for f in os.listdir(agent_test_classpath) if os.path.isfile(os.path.join(agent_test_classpath, f)) and f.endswith(".class")]
                mx.run([mx.get_jdk().jar, 'cmf', join(test_classpath, 'resources', 'javaagent' + str(i), 'MANIFEST.MF'), agent] + class_list, cwd = tmp_dir)
                agents.append(agent)

            mx.log("Building images with different agent orders ")
            build_and_run(args, join(tmp_dir, 'agenttest1'), native_image, agents,'com.oracle.svm.test.javaagent.agent1.TestJavaAgent1,com.oracle.svm.test.javaagent.agent2.TestJavaAgent2')

            # Switch the premain sequence of agent1 and agent2
            build_and_run(args, join(tmp_dir, 'agenttest2'), native_image, agents, 'com.oracle.svm.test.javaagent.agent2.TestJavaAgent2,com.oracle.svm.test.javaagent.agent1.TestJavaAgent1')

    native_image_context_run(build_and_test_java_agent_image, args)


@mx.command(suite.name, 'clinittest', 'Runs the ')
def clinittest(args):
    def build_and_test_clinittest_image(native_image, args):
        args = [] if args is None else args
        test_cp = classpath('com.oracle.svm.test')
        build_dir = join(svmbuild_dir(), 'clinittest')

        # clean / create output directory
        if exists(build_dir):
            mx.rmtree(build_dir)
        mx_util.ensure_dir_exists(build_dir)

        # Build and run the example
        binary_path = join(build_dir, 'clinittest')
        native_image([
                '-cp', test_cp,
                '-J--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED',
                '-J-ea', '-J-esa',
                '-o', binary_path,
                '-H:+ReportExceptionStackTraces',
                '-H:Class=com.oracle.svm.test.clinit.TestClassInitialization',
                '--initialize-at-run-time=com.oracle.svm.test.clinit',
                '-H:ConfigurationFileDirectories=' + join(suite.dir, 'src', 'com.oracle.svm.test', 'src', 'com', 'oracle', 'svm', 'test', 'clinit', 'typereached'),
                '--features=com.oracle.svm.test.clinit.TestClassInitializationFeature',
            ] + svm_experimental_options([
                '-H:+PrintClassInitialization',
            ]) + args)
        mx.run([binary_path])

        # Check the reports for initialized classes
        def check_class_initialization(classes_file_name):
            classes_file = os.path.join(build_dir, 'reports', classes_file_name)
            wrongly_initialized_lines = []

            def checkLine(line, marker, init_kind, msg, wrongly_initialized_lines):
                if marker + "," in line and not ((init_kind + ",") in line and msg in line):
                    wrongly_initialized_lines += [(line,
                                                   "Classes marked with " + marker + " must have init kind " + init_kind + " and message " + msg)]
            with open(classes_file, encoding='utf-8') as f:
                for line in f:
                    checkLine(line, "MustBeSimulated", "SIMULATED", "classes are initialized at run time by default", wrongly_initialized_lines)
                    checkLine(line, "MustBeDelayed", "RUN_TIME", "classes are initialized at run time by default", wrongly_initialized_lines)

                if len(wrongly_initialized_lines) > 0:
                    msg = ""
                    for (line, error) in wrongly_initialized_lines:
                        msg += "In line \n" + line + error + "\n"
                    mx.abort("Error in initialization reporting:\n" + msg)

        reports = os.listdir(os.path.join(build_dir, 'reports'))
        all_classes_file = next(report for report in reports if report.startswith('class_initialization_report'))

        check_class_initialization(all_classes_file)

    native_image_context_run(build_and_test_clinittest_image, args)

class NoJlinkModuleInfoCompilationParticipant:

    def __init__(self, dist, module_name):
        self.dist = dist
        self.module_name = module_name

    # Upgrade module path for compilation of module-info.java files when not using jmods from the JDK
    def __process__(self, module_desc):
        """
        :param module_desc: The JavaModuleDescriptor for this distribution
        :rtype: list of strings with extra javac arguments
        """
        def safe_path_arg(p):
            r"""
            Return `p` with all `\` characters replaced with `\\`, all spaces replaced
            with `\ ` and the result enclosed in double quotes.
            """
            return '"' + p.replace('\\', '\\\\').replace(' ', '\\ ')  + '"'
        graal_mod = None
        for m in module_desc.modulepath:
            if m.name == self.module_name:
                graal_mod = m
                break
        if graal_mod:
            return [ '--upgrade-module-path=' + safe_path_arg(graal_mod.jarpath) ]
        return []


class SubstrateJvmFuncsFallbacksBuilder(mx.Project):
    def __init__(self, suite, name, deps, workingSets, theLicense, **kwArgs):
        mx.Project.__init__(self, suite, name, None, [], deps, workingSets, suite.dir, theLicense, **kwArgs)

    def getBuildTask(self, args):
        return JvmFuncsFallbacksBuildTask(self, args, 1)

class JvmFuncsFallbacksBuildTask(mx.BuildTask):
    def __init__(self, subject, args, parallelism):
        super().__init__(subject, args, parallelism)

        libjvm = mx.dependency('substratevm:com.oracle.svm.native.jvm.' + ('windows' if mx.is_windows() else 'posix'))

        try:
            # Remove any remaining leftover src_gen subdirs in native_project_dir
            native_project_src_gen_dir = join(libjvm.dir, 'src', 'src_gen')
            if exists(native_project_src_gen_dir):
                mx.rmtree(native_project_src_gen_dir)
        except OSError:
            pass

        self.jvm_funcs_path = join(libjvm.dir, 'src', 'JvmFuncs.c')
        self.jvm_fallbacks_path = join(self.subject.get_output_root(), 'gensrc', 'JvmFuncsFallbacks.c')
        self.register_in_libjvm(libjvm)

        staticlib_path = ['lib', 'static', mx.get_os() + '-' + mx.get_arch()]
        if mx.is_linux():
            libc = mx.get_os_variant()
            # Assume we are running under glibc by default for now.
            staticlib_path = staticlib_path + [libc if libc else 'glibc']
        # Allow older labsjdk versions to work
        if not exists(join(mx_compiler.jdk.home, *staticlib_path)):
            staticlib_path = ['lib']

        staticlib_wildcard = staticlib_path + [mx_subst.path_substitutions.substitute('<staticlib:*>')]
        staticlib_wildcard_path = join(mx_compiler.jdk.home, *staticlib_wildcard)

        self.staticlibs = glob(staticlib_wildcard_path)

    # Needed because SubstrateJvmFuncsFallbacksBuilder.getBuildTask gets called from mx.clean and mx.build
    registered_in_libjvm = False

    def register_in_libjvm(self, libjvm):
        if not JvmFuncsFallbacksBuildTask.registered_in_libjvm:
            JvmFuncsFallbacksBuildTask.registered_in_libjvm = True
            # Ensure generated JvmFuncsFallbacks.c will be part of the generated libjvm
            libjvm.c_files.append(self.jvm_fallbacks_path)

    def newestOutput(self):
        return mx.TimeStampFile(self.jvm_fallbacks_path)

    def needsBuild(self, newestInput):
        sup = super().needsBuild(newestInput)
        if sup[0]:
            return sup

        outfile = self.newestOutput()
        if not outfile.timestamp:
            return True, outfile.path + ' does not exist'

        if not self.staticlibs:
            mx.abort('Please use a JDK that contains static JDK libraries.\n'
                     + 'See: https://github.com/oracle/graal/tree/master/substratevm#quick-start')

        infile = mx.TimeStampFile.newest([self.jvm_funcs_path] + self.staticlibs)
        needs_build = infile.isNewerThan(outfile)
        return needs_build, infile.path + ' is newer than ' + outfile.path

    def build(self):

        def collect_missing_symbols():
            symbols = set()

            def collect_symbols_fn(symbol_prefix):
                def collector(line):
                    if not line or line.isspace():
                        return
                    try:
                        mx.logvv('Processing line: ' + line.rstrip())
                        line_tokens = line.split()
                        if mx.is_windows():
                            # Windows dumpbin /SYMBOLS output
                            # 030 00000000 UNDEF  notype ()    External     | JVM_GetArrayLength
                            found_undef = line_tokens[2] == 'UNDEF'
                        elif mx.is_darwin():
                            # Darwin nm
                            #                  U _JVM_InitStackTraceElement
                            found_undef = line_tokens[0].upper() == 'U'
                        else:
                            # Linux objdump objdump --wide --syms
                            # 0000000000000000         *UND*	0000000000000000 JVM_InitStackTraceElement
                            found_undef = line_tokens[1] == '*UND*'
                        if found_undef:
                            symbol_candiate = line_tokens[-1]
                            mx.logvv('Found undefined symbol: ' + symbol_candiate)
                            platform_prefix = '_' if mx.is_darwin() else ''
                            if symbol_candiate.startswith(platform_prefix + symbol_prefix):
                                mx.logv('Pick symbol: ' + symbol_candiate)
                                symbols.add(symbol_candiate[len(platform_prefix):])
                    except:
                        mx.logvv('Skipping line: ' + line.rstrip())
                return collector

            symbol_dump_command = ''
            if mx.is_windows():
                symbol_dump_command = 'dumpbin /SYMBOLS'
            elif mx.is_darwin():
                symbol_dump_command = 'nm'
            elif mx.is_linux():
                symbol_dump_command = 'objdump --wide --syms'
            else:
                mx.abort('gen_fallbacks not supported on ' + sys.platform)

            seen_gnu_property_type_5_warnings = False
            def suppress_gnu_property_type_5_warnings(line):
                nonlocal seen_gnu_property_type_5_warnings
                if 'unsupported GNU_PROPERTY_TYPE (5)' not in line:
                    mx.log_error(line.rstrip())
                elif not seen_gnu_property_type_5_warnings:
                    mx.log_error(line.rstrip())
                    mx.log_error('(suppressing all further warnings about "unsupported GNU_PROPERTY_TYPE (5)")')
                    seen_gnu_property_type_5_warnings = True

            for staticlib_path in self.staticlibs:
                mx.logv('Collect from : ' + staticlib_path)
                mx.run(symbol_dump_command.split() + [staticlib_path], out=collect_symbols_fn('JVM_'), err=suppress_gnu_property_type_5_warnings)

            if len(symbols) == 0:
                mx.abort('Could not find any unresolved JVM_* symbols in static JDK libraries')
            return symbols

        def collect_implementations():
            impls = set()

            def collect_impls_fn(symbol_prefix):
                def collector(line):
                    if not line or line.isspace():
                        return
                    mx.logvv('Processing line: ' + line.rstrip())
                    # JNIEXPORT void JNICALL JVM_DefineModule(JNIEnv *env, jobject module, jboolean is_open, jstring version
                    tokens = line.split()
                    try:
                        index = tokens.index('JNICALL')
                        name_part = tokens[index + 1]
                        if name_part.startswith(symbol_prefix):
                            impl_name = name_part.split('(')[0].rstrip()
                            mx.logv('Found matching implementation: ' + impl_name)
                            impls.add(impl_name)
                    except:
                        mx.logvv('Skipping line: ' + line.rstrip())
                return collector

            with open(self.jvm_funcs_path, encoding='utf-8') as f:
                collector = collect_impls_fn('JVM_')
                for line in f:
                    collector(line)

            if len(impls) == 0:
                mx.abort('Could not find any implementations for JVM_* symbols in JvmFuncs.c')
            return impls

        def write_fallbacks(required_fallbacks, jvm_fallbacks_path):
            try:
                new_fallback = StringIO()
                new_fallback.write('/* Fallback implementations autogenerated by mx_substratevm.py */\n\n')
                new_fallback.write('#include <stdlib.h>\n')
                new_fallback.write('#include <jni.h>\n')
                jnienv_function_stub = '''
JNIEXPORT jobject JNICALL {0}(JNIEnv *env) {{
    (*env)->FatalError(env, "{0} called:  Unimplemented");
    return NULL;
}}
'''
                plain_function_stub = '''
JNIEXPORT void JNICALL {0}() {{
    fprintf(stderr, "{0} called:  Unimplemented\\n");
    abort();
}}
'''
                noJNIEnvParam = [
                    'JVM_GC',
                    'JVM_ActiveProcessorCount',
                    'JVM_GetInterfaceVersion',
                    'JVM_GetManagement',
                    'JVM_IsSupportedJNIVersion',
                    'JVM_MaxObjectInspectionAge',
                    'JVM_NativePath',
                    'JVM_ReleaseUTF',
                    'JVM_SupportsCX8',
                    'JVM_BeforeHalt', 'JVM_Halt',
                    'JVM_LoadLibrary', 'JVM_UnloadLibrary', 'JVM_FindLibraryEntry',
                    'JVM_FindSignal', 'JVM_RaiseSignal', 'JVM_RegisterSignal',
                    'JVM_FreeMemory', 'JVM_MaxMemory', 'JVM_TotalMemory',
                    'JVM_RawMonitorCreate', 'JVM_RawMonitorDestroy', 'JVM_RawMonitorEnter', 'JVM_RawMonitorExit'
                ]

                for name in required_fallbacks:
                    function_stub = plain_function_stub if name in noJNIEnvParam else jnienv_function_stub
                    new_fallback.write(function_stub.format(name))

                same_content = False
                if exists(jvm_fallbacks_path):
                    with open(jvm_fallbacks_path, encoding='utf-8') as old_fallback:
                        if old_fallback.read() == new_fallback.getvalue():
                            same_content = True
                if same_content:
                    mx.TimeStampFile(jvm_fallbacks_path).touch()
                else:
                    mx_util.ensure_dir_exists(dirname(jvm_fallbacks_path))
                    with open(jvm_fallbacks_path, mode='w', encoding='utf-8') as new_fallback_file:
                        new_fallback_file.write(new_fallback.getvalue())
                        mx.log('Updated ' + jvm_fallbacks_path)
            finally:
                if new_fallback:
                    new_fallback.close()

        required_fallbacks = collect_missing_symbols() - collect_implementations()
        write_fallbacks(sorted(required_fallbacks), self.jvm_fallbacks_path)

    def clean(self, forBuild=False):
        gen_src_dir = dirname(self.jvm_fallbacks_path)
        if exists(gen_src_dir):
            mx.rmtree(gen_src_dir)

    def __str__(self):
        return f'JvmFuncsFallbacksBuildTask {self.subject}'


class ZstdDecoderProject(mx_native.DefaultNativeProject):
    """
    The decoder-only static zstd library that images link to inflate compressed image-heap blobs.
    Its sources are not checked in: the project's only dependency is the upstream release archive
    (a resource library with urls and a digest, so the mx cache and MX_URLREWRITES apply). Each
    build extracts it once into the project output directory and compiles the "sourceFiles", with
    the "includeDirs" on the include path, both relative to "sourceRoot" in the archive ("{version}"
    is the library's version). Otherwise this is a plain DefaultNativeProject: cflags, multitarget
    and the deliverable come from suite.py as usual.
    """

    def __init__(self, suite, name, deps, workingSets, theLicense=None, **attrs):
        context = 'project ' + name
        sub_dir = attrs.pop('subDir')
        kind = attrs.pop('native')
        self._source_root_template = attrs.pop('sourceRoot')
        self._source_files = mx.Suite._pop_list(attrs, 'sourceFiles', context)
        self._include_dirs = mx.Suite._pop_list(attrs, 'includeDirs', context)
        super().__init__(suite, name, sub_dir, [], deps, workingSets, join(suite.dir, sub_dir, name), kind, theLicense=theLicense, **attrs)
        self._extracted_dir = join(self.out_dir, 'sources')

    @property
    def sources_library(self):
        assert len(self.deps) == 1, f'{self.name} must depend only on its source archive'
        return self.deps[0]

    def _stamp(self):
        return join(self._extracted_dir, '.mx-digest')

    def sources_extracted(self):
        stamp = self._stamp()
        if not exists(stamp):
            return False
        with open(stamp, encoding='utf-8') as f:
            return f.read() == str(self.sources_library.digest)

    def extract_sources(self):
        if self.sources_extracted():
            return
        mx_util.ensure_dir_exists(self.out_dir)
        tmp = tempfile.mkdtemp(prefix='sources.', dir=self.out_dir)
        try:
            archive = self.sources_library.get_path(True)
            mx.log(f'Extracting {archive}...')
            mx.Extractor.create(archive).extract(tmp)
            with open(join(tmp, '.mx-digest'), 'w', encoding='utf-8') as f:
                f.write(str(self.sources_library.digest))
            if exists(self._extracted_dir):
                mx.rmtree(self._extracted_dir)
            os.replace(tmp, self._extracted_dir)
        finally:
            if exists(tmp):
                mx.rmtree(tmp)

    @property
    def _source_root(self):
        return join(self._extracted_dir, self._source_root_template.format(version=self.sources_library.version))

    @mx_native.lazy_default
    def _source(self):
        files = collections.defaultdict(list)
        for f in self._source_files:
            files[os.path.splitext(f)[1]].append(join(self._source_root, f))
        # DefaultNativeProject puts the directories of the header files on the include path.
        files['.h'] = [join(os.path.normpath(join(self._source_root, d)), '') for d in self._include_dirs]
        return {'tree': [], 'files': files}

    @property
    def cflags(self):
        flags = super().cflags
        if mx.is_linux() or mx.is_freebsd() or mx.is_darwin():
            # Do not leak the output root via DWARF debug info, whatever MX_ALT_OUTPUT_ROOT is.
            flags = flags + [f'-fdebug-prefix-map={self._extracted_dir}={self.name}']
        return flags

    def _build_task(self, target_arch, args, toolchain=None):
        return ZstdDecoderBuildTask(args, self, target_arch, toolchain=toolchain)


class ZstdDecoderBuildTask(mx_native.NinjaBuildTask):
    def needsBuild(self, newestInput):
        if not self.subject.sources_extracted():
            return True, f'{self.subject.sources_library} is not extracted'
        return super().needsBuild(newestInput)

    def build(self):
        self.subject.extract_sources()
        super().build()

    def clean(self, forBuild=False):
        super().clean(forBuild)
        if not forBuild:
            mx.rmtree(self.subject._extracted_dir, ignore_errors=True)


class StaticLibrarySymbolsBuilder(mx.ArchivableProject, ABC):
    def __init__(self, suite, name, deps, workingSets, theLicense, **kwArgs):
        mx.ArchivableProject.__init__(self, suite, name, deps, workingSets, theLicense, **kwArgs)

    def archive_prefix(self):
        return ''

    def output_dir(self):
        return self.get_output_root()

    def isPlatformDependent(self):
        return True

    @abstractmethod
    def _static_lib_root(self):
        pass

    def _static_libs(self, recursive=True):
        static_lib_root = self._static_lib_root()
        if not exists(static_lib_root):
            return []
        pattern = mx.add_lib_prefix('*') + mx.add_static_lib_suffix('')
        if recursive:
            pattern = join('**', pattern)
        return sorted(glob(join(static_lib_root, pattern), recursive=recursive))

    def _dependency_static_libs(self):
        return self._static_libs()

    @abstractmethod
    def _manifest_path(self, static_lib):
        pass

    def _static_lib_root_file(self):
        return join(self.get_output_root(), 'static_lib_root')

    def getResults(self):
        return [self._manifest_path(static_lib) for static_lib in self._static_libs()]

    def getBuildTask(self, args):
        return StaticLibrarySymbolsBuildTask(self, args)

    def _dynamic_lib(self, static_lib):
        """Return the dynamic counterpart used to derive dependencies, if one exists."""
        return None

    def _require_dynamic_lib_for_symbols(self):
        """Whether JNI symbols are invalid when no dynamic counterpart can be found."""
        return False

    def _validate_dependencies(self, dependencies):
        """Validate dependencies before they are written to the manifest."""

    def _symbol_prefixes(self, static_lib):
        return ('JNI_OnLoad_', 'JNI_OnUnload_', 'Java_')


class BaseJDKStaticLibrarySymbolsBuilder(StaticLibrarySymbolsBuilder):
    def __init__(self, project_suite=suite, name='jdk-static-library-symbols', deps=None, workingSets=None, theLicense=None, **kwArgs):
        super().__init__(project_suite, name, deps or [], workingSets, theLicense, **kwArgs)

    def _has_dedicated_static_lib_root(self):
        return exists(join(mx_sdk_vm.base_jdk().home, 'lib', 'static'))

    def _static_lib_root(self):
        jdk_lib_root = join(mx_sdk_vm.base_jdk().home, 'lib')
        static_lib_root = join(jdk_lib_root, 'static')
        return static_lib_root if self._has_dedicated_static_lib_root() else jdk_lib_root

    def _base_jdk_static_libs(self, include_jvm):
        static_libs = super()._static_libs(recursive=self._has_dedicated_static_lib_root())
        if include_jvm:
            return static_libs
        jvm_library = mx.add_static_lib_suffix(mx.add_lib_prefix('jvm'))
        return [
            static_lib
            for static_lib in static_libs
            if os.path.basename(static_lib) != jvm_library
        ]

    def _static_libs(self):
        return self._base_jdk_static_libs(include_jvm=False)

    def _dependency_static_libs(self):
        # Keep the Base JDK jvm archive visible while deriving dependency edges. Native Image
        # provides the archive that satisfies those dependencies at link time.
        return self._base_jdk_static_libs(include_jvm=True)

    def _manifest_path(self, static_lib):
        relative_path = os.path.relpath(static_lib, self._static_lib_root())
        if self._has_dedicated_static_lib_root():
            return join(self.get_output_root(), 'static', relative_path + '.symbols')
        return join(self.get_output_root(), relative_path + '.symbols')

    def _dynamic_lib_root(self):
        return mx_sdk_vm.base_jdk().home

    def _dynamic_lib(self, static_lib):
        # Convert the platform-specific static filename back to its logical library name and
        # then to the corresponding dynamic filename (for example, libjava.a -> libjava.so).
        static_name = os.path.basename(static_lib)
        prefix = mx.add_lib_prefix('')
        suffix = mx.add_static_lib_suffix('')
        assert static_name.startswith(prefix) and static_name.endswith(suffix)
        library_name = static_name[len(prefix):-len(suffix)]
        dynamic_name = mx.add_lib_suffix(mx.add_lib_prefix(library_name))
        jdk_home = self._dynamic_lib_root()
        # Unix JDK libraries normally live below lib, whereas Windows DLLs live below bin.
        # The server variants are needed for libjvm.so, libjvm.dylib, and jvm.dll.
        for directory in ('lib', join('lib', 'server'), 'bin', join('bin', 'server')):
            candidate = join(jdk_home, directory, dynamic_name)
            if os.path.isfile(candidate):
                return candidate
        return None

    def _require_dynamic_lib_for_symbols(self):
        return True

    def _symbol_prefixes(self, static_lib):
        prefixes = super()._symbol_prefixes(static_lib)
        if os.path.basename(static_lib) == mx.add_static_lib_suffix(mx.add_lib_prefix('java')):
            # These entry points are needed by JDK libraries that dynamically link against
            # libjava. When libjava is linked statically, a shim re-exports them from the image.
            prefixes += (
                'JDK_', 'JNU_', 'jio_', 'GetStringPlatformChars', 'getErrorString',
                'getEncodingFromLangID', 'getJavaIDFromLangID',
            )
        return prefixes


class CosmoJDKStaticLibrarySymbolsBuilder(BaseJDKStaticLibrarySymbolsBuilder):
    # The Cosmo build provides flat static archives. Read JNI symbols from these archives
    # and infer JDK library dependencies from the matching base JDK's shared libraries.
    def __init__(self):
        super().__init__(name='cosmo-jdk-static-library-symbols')

    def _static_lib_root(self):
        return _cosmo_static_jdk_libs

    def _has_dedicated_static_lib_root(self):
        return False

    def _dependency_static_libs(self):
        # Keep the libjvm dependency even when only Native Image supplies the archive.
        return self._static_libs() + ['libjvm.a']


class SVMStaticLibrarySymbolsBuilder(StaticLibrarySymbolsBuilder):
    # The SVM libjvm archive is a Native Image replacement, not the static variant of a JDK
    # dynamic library. It intentionally has a symbol-only manifest and no matching dynamic
    # library from which dependencies could be inferred.
    def __init__(self):
        self.native_jvm_project_name = 'com.oracle.svm.native.jvm.windows' if mx.is_windows() else 'com.oracle.svm.native.jvm.posix'
        super().__init__(suite, 'svm-static-library-symbols', [self.native_jvm_project_name], None, None)

    def _static_lib_root(self):
        return mx.project(self.native_jvm_project_name).get_output_root()

    def _manifest_path(self, static_lib):
        relative_path = os.path.relpath(static_lib, self._static_lib_root())
        return join(self.get_output_root(), relative_path + '.symbols')

    def _validate_dependencies(self, dependencies):
        assert not dependencies, 'SVM static library manifests must not contain dependencies'

    def _symbol_prefixes(self, static_lib):
        # JDK dynamic libraries resolve these entry points in the SVM libjvm replacement.
        return super()._symbol_prefixes(static_lib) + ('JVM_', 'jio_')


class StaticLibrarySymbolsBuildTask(mx.ArchivableBuildTask):
    # Version 2 extends the original symbol-only files with "dependency:<library>" records.
    # Version 3 adds the JVM and Java ABI symbols needed by dynamically loaded JDK libraries.
    # Version 4 retains jvm dependency records without generating a Base JDK jvm manifest.
    # Keeping the format version in the project stamp invalidates old manifests exactly once.
    manifest_format_version = '4'
    dependency_prefix = 'dependency:'

    def __init__(self, subject, args):
        mx.ArchivableBuildTask.__init__(self, subject, args, 1)

    def __str__(self):
        return 'Building static library symbol manifests'

    def newestOutput(self):
        results = self.subject.getResults()
        if not results:
            return mx.TimeStampFile(join(self.subject.get_output_root(), 'empty'))
        return mx.TimeStampFile.newest(results)

    def buildForbidden(self):
        if isinstance(self.subject, SVMStaticLibrarySymbolsBuilder) and not self.args.native:
            return True
        return super().buildForbidden()

    def needsBuild(self, newestInput):
        static_libs = self.subject._static_libs()
        if not static_libs:
            return False, None
        static_lib_root_file = self.subject._static_lib_root_file()
        if not exists(static_lib_root_file):
            return True, static_lib_root_file + ' does not exist'
        with open(static_lib_root_file, encoding='utf-8') as root_file:
            if root_file.read() != self._static_lib_root_file_content():
                return True, 'static library root or manifest format changed'
        for static_lib in static_libs:
            manifest = self.subject._manifest_path(static_lib)
            if not exists(manifest):
                return True, manifest + ' does not exist'
            if mx.TimeStampFile(static_lib).isNewerThan(mx.TimeStampFile(manifest)):
                return True, static_lib + ' is newer than ' + manifest
            dynamic_lib = self.subject._dynamic_lib(static_lib)
            # A nonempty Base JDK manifest cannot be reused after its dynamic counterpart
            # disappears: rebuilding will either clear a non-JNI manifest or report that JNI
            # symbols exist without dependency metadata.
            if dynamic_lib is None and self.subject._require_dynamic_lib_for_symbols() and os.path.getsize(manifest) != 0:
                return True, static_lib + ' has manifest content but no matching dynamic library'
            if dynamic_lib is not None and mx.TimeStampFile(dynamic_lib).isNewerThan(mx.TimeStampFile(manifest)):
                return True, dynamic_lib + ' is newer than ' + manifest
        return False, None

    def build(self):
        output_root = self.subject.get_output_root()
        mx_util.ensure_dir_exists(output_root)
        with open(self.subject._static_lib_root_file(), mode='w', encoding='utf-8') as root_file:
            root_file.write(self._static_lib_root_file_content())
        for static_lib in self.subject._static_libs():
            self._write_manifest(static_lib, self.subject._manifest_path(static_lib))

    def _static_lib_root_file_content(self):
        return self.subject._static_lib_root() + '\n' + self.manifest_format_version

    def clean(self, forBuild=False):
        output_root = self.subject.get_output_root()
        if exists(output_root):
            mx.rmtree(output_root)

    def _write_manifest(self, static_lib, manifest):
        symbols = self._collect_symbols(static_lib)
        if os.path.basename(static_lib) == mx.add_static_lib_suffix(mx.add_lib_prefix('java')):
            # The JDK excludes these libjava exports from STATIC_BUILD. Native Image provides
            # their implementations in its static jvm library.
            symbols.update(('jio_fprintf', 'jio_snprintf'))
            if mx.is_windows():
                # Windows zip.dll imports these non-prefixed entry points from java.dll.
                symbols.update(('getPrefixed', 'handleLseek', 'handleRead'))
        elif os.path.basename(static_lib) == mx.add_static_lib_suffix(mx.add_lib_prefix('jvm')) and isinstance(self.subject, SVMStaticLibrarySymbolsBuilder):
            # These entry points are implemented by Native Image and exported through the jvm
            # shim, but they are not native symbols in Native Image's static jvm library.
            symbols.update(('JNI_CreateJavaVM', 'JNI_GetCreatedJavaVMs', 'JNI_GetDefaultJavaVMInitArgs'))
            if mx.is_windows():
                # The public entry point uses the _default implementation as an /alternatename
                # fallback. Record the public ABI name that the jvm shim must export.
                symbols.remove('JVM_FindClassFromBootLoader_default')
                symbols.add('JVM_FindClassFromBootLoader')
        dynamic_lib = self.subject._dynamic_lib(static_lib)
        if dynamic_lib is None:
            # Base JDK JNI archives must have a dynamic counterpart from which dependencies can
            # be derived. Archives without a counterpart are valid only when their manifest is
            # empty, which identifies them as non-JNI libraries for this purpose.
            if self.subject._require_dynamic_lib_for_symbols() and symbols:
                mx.abort(f'{static_lib} exports JNI symbols but has no matching dynamic library')
            dependencies = []
        else:
            dependencies = self._collect_dependencies(dynamic_lib, self.subject._dependency_static_libs())
        self.subject._validate_dependencies(dependencies)
        # Dependency records precede symbols so consumers can distinguish both record types
        # without changing the existing .symbols filename or the symbol line representation.
        content = ''.join(self.dependency_prefix + dependency + '\n' for dependency in sorted(dependencies))
        content += ''.join(symbol + '\n' for symbol in sorted(symbols))
        old_content = None
        if exists(manifest):
            with open(manifest, encoding='utf-8') as old_manifest:
                old_content = old_manifest.read()
        if old_content == content:
            mx.TimeStampFile(manifest).touch()
            return
        mx_util.ensure_dir_exists(dirname(manifest))
        with open(manifest, mode='w', encoding='utf-8') as new_manifest:
            new_manifest.write(content)
        mx.log('Updated ' + manifest)

    def _collect_symbols(self, static_lib):
        symbols = set()

        def collect_symbol(line):
            if not line or line.isspace():
                return
            tokens = line.split()
            if mx.is_windows():
                if '|' not in line or 'External' not in tokens or 'UNDEF' in tokens:
                    mx.logvv('Skipping line: ' + line.rstrip())
                    return
                symbol = line.split('|', 1)[1].strip().split()[0]
            else:
                if len(tokens) < 2 or tokens[-2] not in ('T', 'W'):
                    mx.logvv('Skipping line: ' + line.rstrip())
                    return
                symbol = tokens[-1]
                if mx.is_darwin() and symbol.startswith('_'):
                    symbol = symbol[1:]
            if any(symbol.startswith(prefix) for prefix in self.subject._symbol_prefixes(static_lib)):
                mx.logv('Pick static library symbol: ' + symbol)
                symbols.add(symbol)

        seen_gnu_property_type_5_warnings = False

        def suppress_gnu_property_type_5_warnings(line):
            nonlocal seen_gnu_property_type_5_warnings
            if 'unsupported GNU_PROPERTY_TYPE (5)' not in line:
                mx.log_error(line.rstrip())
            elif not seen_gnu_property_type_5_warnings:
                mx.log_error(line.rstrip())
                mx.log_error('(suppressing all further warnings about "unsupported GNU_PROPERTY_TYPE (5)")')
                seen_gnu_property_type_5_warnings = True

        mx.logv('Collect static library symbols from: ' + static_lib)
        if mx.is_windows():
            mx.run(['dumpbin', '/SYMBOLS', static_lib], out=collect_symbol)
        else:
            mx.run(['nm', '-g', static_lib], out=collect_symbol, err=suppress_gnu_property_type_5_warnings)
        return symbols

    @staticmethod
    def _library_name(path):
        """Normalize static and dynamic filenames to the logical linker library name."""
        name = os.path.basename(path)
        prefix = mx.add_lib_prefix('')
        if prefix and name.startswith(prefix):
            name = name[len(prefix):]
        for suffix in (mx.add_static_lib_suffix(''), mx.add_lib_suffix('')):
            if name.endswith(suffix):
                return name[:-len(suffix)]
        return name

    @staticmethod
    def _library_name_key(name):
        """Return a comparison key respecting platform library-name case sensitivity."""
        return name.lower() if mx.is_windows() or mx.is_darwin() else name

    @classmethod
    def _collect_dependencies(cls, dynamic_lib, static_libs):
        """Return dynamic dependencies for which a corresponding JDK static archive exists."""
        dependencies = set()

        def collect_dependency(line):
            line = line.strip()
            if mx.is_windows():
                # dumpbin /DEPENDENTS prints each imported DLL on a line by itself.
                if ' ' not in line and line.lower().endswith('.dll'):
                    dependencies.add(line)
            elif mx.is_darwin():
                # otool -L prints an install name followed by compatibility information.
                if line.startswith('/') or line.startswith('@'):
                    dependencies.add(line.split(' ', 1)[0])
            else:
                # readelf -d represents DT_NEEDED entries as "Shared library: [name]".
                match = re.search(r'Shared library: \[(.+)\]', line)
                if match:
                    dependencies.add(match.group(1))

        if mx.is_windows():
            command = ['dumpbin', '/DEPENDENTS', dynamic_lib]
        elif mx.is_darwin():
            command = ['otool', '-L', dynamic_lib]
        else:
            command = ['readelf', '-d', dynamic_lib]
        mx.run(command, out=collect_dependency, err=collect_dependency)

        # Ignore operating-system dependencies such as libc: the static dependency graph only
        # models libraries that are available as JDK static archives in the same distribution.
        # Also ignore the inspected library itself.
        static_library_names = {cls._library_name_key(cls._library_name(path)): cls._library_name(path) for path in static_libs}
        dynamic_library_name = cls._library_name_key(cls._library_name(dynamic_lib))
        result = set()
        for dependency in dependencies:
            dependency_name = cls._library_name(dependency)
            static_library_name = static_library_names.get(cls._library_name_key(dependency_name))
            if static_library_name is not None and cls._library_name_key(static_library_name) != dynamic_library_name:
                result.add(static_library_name)
        return result


def mx_register_dynamic_suite_constituents(register_project, register_distribution):
    register_project(SubstrateCompilerFlagsBuilder())
    for lto_toolchain in (_lto_ninja_toolchain(), _lto_musl_ninja_toolchain()):
        if lto_toolchain:
            register_distribution(lto_toolchain)
    register_project(BaseJDKStaticLibrarySymbolsBuilder())
    register_project(SVMStaticLibrarySymbolsBuilder())

    base_jdk_home = mx_sdk_vm.base_jdk().home
    lib_static = join(base_jdk_home, 'lib', 'static')
    jvm_library = mx.add_static_lib_suffix(mx.add_lib_prefix('jvm'))
    if exists(lib_static):
        jdk_jvm_libraries = sorted(glob(join(lib_static, '**', jvm_library), recursive=True))
        layout = {
            './': [{
                'source_type': 'file',
                'path': lib_static,
                'exclude': jdk_jvm_libraries,
            }],
        }
        layout['./'].append('dependency:jdk-static-library-symbols/*')
    else:
        lib_prefix = mx.add_lib_prefix('')
        lib_suffix = mx.add_static_lib_suffix('')
        layout = {
            './': [
                {
                    'source_type': 'file',
                    'path': join(base_jdk_home, 'lib', lib_prefix + '*' + lib_suffix),
                    'exclude': [join(base_jdk_home, 'lib', jvm_library)],
                },
                'dependency:jdk-static-library-symbols/*',
            ]
        }
    if _cosmo_static_jdk_libs:
        register_distribution(_cosmo_ninja_toolchain())
        register_project(CosmoJDKStaticLibrarySymbolsBuilder())
        layout['static/linux-amd64/cosmo/'] = [
            {
                'source_type': 'file',
                'path': join(_cosmo_static_jdk_libs, 'lib*.a'),
                'exclude': [join(_cosmo_static_jdk_libs, jvm_library)],
            },
            'dependency:cosmo-jdk-static-library-symbols/*',
        ]
    register_distribution(JDKLayoutTARDistribution(suite, 'SVM_STATIC_LIBRARIES_SUPPORT', [], layout, None, True, None))


def _cosmo_ninja_toolchain():
    # Register only for explicit Cosmo builds so wildcard multitarget builds still work
    # on hosts without the Cosmopolitan toolchain.
    cc = 'x86_64-unknown-cosmo-cc'
    cxx = 'x86_64-unknown-cosmo-c++'
    ar = 'x86_64-linux-cosmo-ar'
    for tool in (cc, cxx, ar):
        if not shutil.which(tool):
            mx.abort(f'Add the Cosmopolitan toolchain directory containing {tool} to PATH.')
    toolchain = f"""
include <ninja-toolchain:GCC_NINJA_TOOLCHAIN>
CC={cc}
CXX={cxx}
AR={ar}
LDFLAGS=
"""
    layout = {'toolchain.ninja': {'source_type': 'string', 'value': toolchain}}
    return mx.LayoutDirDistribution(suite, 'COSMO_NINJA_TOOLCHAIN', ['mx:GCC_NINJA_TOOLCHAIN'], layout, None, True, None,
                                    native_toolchain={'kind': 'ninja', 'compiler': 'gcc', 'target': {'libc': 'cosmo'}})


def _lto_ninja_toolchain():
    """
    The "svm-lto" ninja toolchain for SVM's static C libraries (libjvm, libsvm_container and
    libchelper), which prefer it. It exists only if SVM_LTO_CC names a clang: the libraries are then
    built as fat LTO objects, with ThinLTO bitcode next to the machine code, so that an embedder's
    LTO link can include them while every other link keeps using the machine code. SVM_LTO_CXX and
    SVM_LTO_AR default to clang++ and llvm-ar next to SVM_LTO_CC.

    Only ELF targets support fat LTO objects, so this is Linux only. This toolchain builds the glibc
    variants; see _lto_musl_ninja_toolchain for the musl ones. Other native projects keep their
    toolchains.
    """
    cc = mx.get_env('SVM_LTO_CC')
    if not cc or not mx.is_linux():
        return None
    bin_dir = dirname(cc)
    version = re.sub(r'^clang', '', basename(cc))
    cxx = mx.get_env('SVM_LTO_CXX') or join(bin_dir, 'clang++' + version)
    ar = mx.get_env('SVM_LTO_AR') or join(bin_dir, 'llvm-ar' + version)
    flags = '-flto=thin -ffat-lto-objects -ffunction-sections -fdata-sections -fno-omit-frame-pointer -gline-tables-only'
    toolchain = f"""
include <ninja-toolchain:GCC_NINJA_TOOLCHAIN>
CC={cc}
CXX={cxx}
AR={ar}
CFLAGS={flags}
CXXFLAGS={flags}
"""
    layout = {'toolchain.ninja': {'source_type': 'string', 'value': toolchain}}
    return mx.LayoutDirDistribution(suite, 'SVM_LTO_NINJA_TOOLCHAIN', ['mx:GCC_NINJA_TOOLCHAIN'], layout, None, True, None,
                                    native_toolchain={'kind': 'ninja', 'compiler': 'svm-lto', 'target': {}})


def _lto_musl_ninja_toolchain():
    """
    The "svm-lto" ninja toolchain for the musl variants of the libraries that _lto_ninja_toolchain
    builds for glibc. It exists only if SVM_LTO_MUSL_CC names a clang that targets musl, such as an
    <arch>-unknown-linux-musl-clang whose configuration file supplies a musl sysroot. The libraries
    are then fat LTO objects as well, so a static musl image linked with ThinLTO optimizes them
    together with a libc that also carries bitcode. Without it, the musl variants are built by GCC
    (sdk:MUSL_NINJA_TOOLCHAIN) and contain machine code only. SVM_LTO_MUSL_CXX defaults to the
    matching clang++, SVM_LTO_MUSL_AR to llvm-ar next to SVM_LTO_MUSL_CC.
    """
    cc = mx.get_env('SVM_LTO_MUSL_CC')
    if not cc or not mx.is_linux():
        return None
    bin_dir = dirname(cc)
    cxx = mx.get_env('SVM_LTO_MUSL_CXX') or (cc + '++' if cc.endswith('clang') else join(bin_dir, 'clang++'))
    ar = mx.get_env('SVM_LTO_MUSL_AR') or join(bin_dir, 'llvm-ar')
    flags = '-flto=thin -ffat-lto-objects -ffunction-sections -fdata-sections -fno-omit-frame-pointer -gline-tables-only'
    toolchain = f"""
include <ninja-toolchain:GCC_NINJA_TOOLCHAIN>
CC={cc}
CXX={cxx}
AR={ar}
CFLAGS={flags}
CXXFLAGS={flags}
LDFLAGS=
"""
    layout = {'toolchain.ninja': {'source_type': 'string', 'value': toolchain}}
    return mx.LayoutDirDistribution(suite, 'SVM_LTO_MUSL_NINJA_TOOLCHAIN', ['mx:GCC_NINJA_TOOLCHAIN'], layout, None, True, None,
                                    native_toolchain={'kind': 'ninja', 'compiler': 'svm-lto', 'target': {'libc': 'musl'}})


class GuestRuntimeBytecodes(mx.LayoutJARDistribution):
    """Keep the guest's class list separate from the builder's module and service metadata."""

    def __init__(self, suite, name, deps, excluded_libs, platform_dependent, the_license, layout, path, guestClasses, **kwargs):
        # Keep the class lists in the layout so mx tracks their changes as well as the inputs.
        # A separate extracted-dependency per class would rescan the entire JAR for every entry.
        layout = dict(layout)
        sources = layout['./'] = []
        self.guest_classes = set()
        for dist, packages in guestClasses.items():
            entries = []
            for package, class_names in packages.items():
                directory = 'com/oracle/svm/' + package.replace('.', '/') + '/'
                for class_name in class_names:
                    entry = directory + class_name.replace('.', '$') + '.class'
                    if entry in self.guest_classes:
                        mx.abort(f'Duplicate class in {name}: {entry}')
                    self.guest_classes.add(entry)
                    entries.append(entry)
            # Let mx track the dependency but leave extraction to the selective reader below.
            sources.append({'source_type': 'skip', 'dependency': f'substratevm:{dist}', 'classes': entries})
        # Espresso may ask for a type's simple name during VMAccess lookup. Resolving that
        # name can load the enclosing class even if none of its methods are called.
        for entry in sorted(self.guest_classes):
            if '$' in entry:
                enclosing = entry.rsplit('$', 1)[0] + '.class'
                if enclosing not in self.guest_classes:
                    mx.abort(f'{name}: {entry} requires its enclosing class {enclosing}')
        super().__init__(suite, name, deps, layout, path, platform_dependent, the_license, excludedLibs=excluded_libs, **kwargs)

    def _install_source(self, source, output, destination, archiver):
        if 'classes' not in source:
            return super()._install_source(source, output, destination, archiver)
        dist = mx.distribution(source['dependency'])
        with zipfile.ZipFile(dist.path) as jar:
            for entry in source['classes']:
                try:
                    extracted = jar.extract(entry, output)
                except KeyError:
                    mx.abort(f'Missing guest class {entry} in {dist.name}. Update the class list in {self.name}.')
                archiver.add(extracted, entry, dist.name)


class JDKLayoutTARDistribution(mx.LayoutTARDistribution):
    def isJDKDependent(self):
        return True


class SubstrateCompilerFlagsBuilder(mx.ArchivableProject):

    flags_build_dependencies = [
        'substratevm:SVM'
    ]

    def __init__(self):
        mx.ArchivableProject.__init__(self, suite, 'svm-compiler-flags-builder', [], None, None)
        self.buildDependencies = list(SubstrateCompilerFlagsBuilder.flags_build_dependencies)

    def config_file(self, ver):
        return 'graal-compiler-flags-' + str(ver) + '.config'

    def result_file_path(self, version):
        return join(self.output_dir(), self.config_file(version))

    def output_dir(self):
        return self.get_output_root()

    def archive_prefix(self):
        return ''

    def _computeResults(self, write_config):
        """
        Returns a tuple of the paths for the files storing the configuration managed by this
        builder and a bool denoting whether any of the files were updated as their paths were
        computed.
        """
        graal_compiler_flags_map = self.compute_graal_compiler_flags_map()
        if write_config:
            mx_util.ensure_dir_exists(self.output_dir())
        versions = sorted(graal_compiler_flags_map.keys())
        file_paths = []
        changed = self.config_file_update(self.result_file_path("versions"), versions, file_paths, write_config)
        for version in versions:
            changed = self.config_file_update(self.result_file_path(version), graal_compiler_flags_map[version], file_paths, write_config) or changed
        return file_paths, changed

    def getResults(self):
        return self._computeResults(False)[0]

    def getBuildTask(self, args):
        return SubstrateCompilerFlagsBuildTask(self, args)

    def config_file_update(self, file_path, lines, file_paths, write_config):
        changed = True
        file_contents = '\n'.join(str(line) for line in lines)
        try:
            with open(file_path, encoding='utf-8') as config_file:
                if config_file.read() == file_contents:
                    changed = False
        except:
            pass

        if write_config and changed:
            with open(file_path, 'w', encoding='utf-8') as f:
                print('Write file ' + file_path)
                f.write(file_contents)

        file_paths.append(file_path)
        return changed

    # If renaming or moving this method, please update the error message in
    # com.oracle.svm.driver.NativeImage.BuildConfiguration.getBuilderJavaArgs().
    def compute_graal_compiler_flags_map(self):
        graal_compiler_flags_map = {}

        # Packages to add-export
        distributions_transitive = mx.classpath_entries(self.buildDependencies)
        required_exports = mx_javamodules.requiredExports(distributions_transitive, get_jdk())
        exports_flags = mx_sdk_vm.AbstractNativeImageConfig.get_add_exports_list(required_exports)

        min_version = 21
        graal_compiler_flags_map[str(min_version)] = exports_flags

        feature_version = get_jdk().javaCompliance.value
        if str(feature_version) not in graal_compiler_flags_map and feature_version > min_version:
            # Unless specified otherwise, newer JDK versions use the same flags as JDK 21
            graal_compiler_flags_map[str(feature_version)] = graal_compiler_flags_map[str(min_version)]

        # DO NOT ADD ANY NEW ADD-OPENS OR ADD-EXPORTS HERE!
        #
        # Instead, provide the correct requiresConcealed entries in the moduleInfo
        # section of org.graalvm.nativeimage.builder in the substratevm suite.py.

        graal_compiler_flags_base = [
            '-XX:+UnlockExperimentalVMOptions',
            '-XX:+EnableJVMCI',
            '-Dgraalvm.locatorDisabled=true',
        ]
        if not mx_sdk_vm_impl.has_component('esvm'):
            # This should not be added when using espresso as VMAccess
            graal_compiler_flags_base += [
                '-Dtruffle.TruffleRuntime=com.oracle.truffle.api.impl.DefaultTruffleRuntime', # use truffle interpreter as fallback
                '-Dgraalvm.ForcePolyglotInvalid=true', # use PolyglotInvalid PolyglotImpl fallback (when --tool:truffle is not used)
            ]
        if mx.get_os() == 'linux':
            libc = mx.get_os_variant() if mx.get_os_variant() else 'glibc'
            graal_compiler_flags_base.append('-Dsubstratevm.HostLibC=' + libc)

        for key in graal_compiler_flags_map:
            graal_compiler_flags_map[key] = graal_compiler_flags_base + graal_compiler_flags_map[key]

        return graal_compiler_flags_map


class SubstrateCompilerFlagsBuildTask(mx.ArchivableBuildTask):
    def __init__(self, subject, args):
        mx.ArchivableBuildTask.__init__(self, subject, args, 1)

    def __str__(self):
        return 'Building SVM compiler flags'

    def needsBuild(self, newestInput):
        if self.subject._computeResults(False)[1]:
            return (True, 'SVM compiler flags configuration changed')
        return (False, None)

    def build(self):
        self.subject._computeResults(True)

    def clean(self, forBuild=False):
        output_dir = self.subject.output_dir()
        if exists(output_dir):
            mx.rmtree(output_dir)

        driver_resources_dir = join(mx.dependency('substratevm:com.oracle.svm.driver').dir, 'resources')
        ancient_config_files = glob(join(driver_resources_dir, 'graal-compiler-flags-*.config'))
        for f in ancient_config_files:
            mx.warn('Removing leftover ' + f)
            os.remove(f)


@mx.command(suite.name, 'native-image')
def native_image_on_jvm(args, **kwargs):
    executable = vm_native_image_path()
    if not exists(executable):
        mx.abort("Can not find " + executable + "\nDid you forget to build? Try `mx build`")

    if not any(arg.startswith('--help') or arg == '--version' for arg in args):
        for key, value in get_java_properties().items():
            args.append("-D" + key + "=" + value)

    jacoco_args = mx_gate.get_jacoco_agent_args(agent_option_prefix='-J')
    passedArgs = args
    if jacoco_args is not None:
        passedArgs += jacoco_args
    mx.run([executable] + _debug_args() + passedArgs, **kwargs)

@mx.command(suite.name, 'native-image-utils')
def native_image_utils_on_jvm(args, **kwargs):
    executable = vm_executable_path('native-image-utils')
    if not exists(executable):
        mx.abort("Can not find " + executable + "\nDid you forget to build? Try `mx build`")
    mx.run([executable] + _debug_args() + args, **kwargs)

def _debug_args():
    debug_args = get_jdk().debug_args
    if debug_args and not mx.is_debug_disabled():
        # prefix debug args with `--vm.` for bash launchers
        return [f'--vm.{arg[1:]}' for arg in debug_args]
    return []


@mx.command(suite.name, 'native-unittest')
def native_unittest(args, native_image_wrapper=None):
    """Builds and runs native JUnit images, grouped by required build arguments."""
    pargs = _parse_native_unittest_args(args)
    with native_image_context() as native_image:
        _run_native_unittest(native_image_wrapper(native_image) if native_image_wrapper else native_image, pargs, configure_svm_tests=True)

@mx.command(suite, 'javac-image', '[image-options]')
def javac_image(args):
    """builds a javac image"""
    parser = ArgumentParser(prog='mx javac-image')
    all_args = ['--output-path']
    masked_args = [_mask(arg, all_args) for arg in args]
    parser.add_argument(all_args[0], metavar='<output-path>', nargs=1, help='Path of the generated image', default=[svmbuild_dir(suite)])
    parser.add_argument('image_args', nargs='*', default=[])
    parsed = parser.parse_args(masked_args)
    output_path = unmask(parsed.output_path)[0]
    native_image_context_run(
        lambda native_image, command_args:
            _javac_image(native_image, output_path, command_args), unmask(parsed.image_args)
    )

if is_musl_supported():
    doc_string = "Runs a musl based Hello World static native-image with custom build arguments."
    @mx.command(suite.name, command_name='muslhelloworld', usage_msg='[options]', doc_function=lambda: doc_string)
    def musl_helloworld(args, config=None):
        final_args = ['--static', '--libc=musl'] + args
        run_helloworld_command(final_args, config, 'muslhelloworld')


def _get_libcontainer_files(skip_svm_specific=False):
    paths = []
    libcontainer_project = mx.project("com.oracle.svm.native.libcontainer")
    libcontainer_dir = libcontainer_project.dir
    for src_dir in libcontainer_project.source_dirs():
        for path, _, files in os.walk(src_dir):
            for name in files:
                abs_path = pathlib.PurePath(path, name)
                rel_path = abs_path.relative_to(libcontainer_dir)
                src_svm = pathlib.PurePath("src", "svm")
                if src_svm in rel_path.parents:
                    if skip_svm_specific:
                        continue
                    # replace "svm" with "hotspot"
                    stripped_path = rel_path.relative_to(src_svm)
                    if not stripped_path.as_posix().startswith("svm_container"):
                        hotspot_path = pathlib.PurePath("src", "hotspot") / stripped_path
                        paths.append(hotspot_path.as_posix())
                else:
                    paths.append(rel_path.as_posix())
    return libcontainer_dir, paths


@mx.command(suite, 'check-libcontainer-annotations')
def check_libcontainer_annotations(args):
    """Verifies that files from libcontainer that are copied from hotspot have a @BasedOnJDKFile annotation in ContainerLibrary."""

    if not is_linux():
        mx.warn("Skipping check_libcontainer_annotations because this is a Linux specific task.")
        return

    # collect paths to check
    libcontainer_dir, paths = _get_libcontainer_files()

    java_project = mx.project("com.oracle.svm.core")
    container_library = pathlib.Path(java_project.dir, "src/com/oracle/svm/core/container/ContainerLibrary.java")
    with open(container_library, encoding='utf-8') as fp:
        annotation_lines = [x for x in fp.readlines() if "@BasedOnJDKFile" in x]

    # check all files are in an annotation
    for f in paths:
        if not any(a for a in annotation_lines if f in a):
            mx.abort(f"file {f} not found in any annotation in {container_library}")

    # check all annotations refer to a file
    for a in annotation_lines:
        if not any(f for f in paths if f in a):
            mx.abort(f"annotation {a} does not match any files in {libcontainer_dir}")


reimport_libcontainer_files_cmd = "reimport-libcontainer-files"


@mx.command(suite, reimport_libcontainer_files_cmd)
def reimport_libcontainer_files(args):
    parser = ArgumentParser(prog=f"mx {reimport_libcontainer_files_cmd}")
    parser.add_argument("--jdk-repo", required=True, help="Path to the OpenJDK repo to import the files from.")
    parsed_args = parser.parse_args(args)

    mx.log(mx.colorize(f"Before reimporting libsvm_container code, the C++ namespace should be removed (`mx {LIBCONTAINER_NAMESPACE} remove).", color="cyan"))
    # We use mx.ask_question instead of mx.ask_yes_no to avoid being affected by the `-y` flag.
    if mx.ask_question("Do you want to remove libsvm_container namespaces now", '[yn]', None).startswith('y'):
        mx.command_function(LIBCONTAINER_NAMESPACE)(["remove"])
        mx.log(mx.colorize("After removing C++ namespace, the result should be committed so that the diff after reimporting is minimal.", color="cyan"))
        if not mx.ask_question("Do you want to continue with the reimport", '[yn]', None).startswith('y'):
            mx.log("Aborting")
            return

    libcontainer_dir, paths = _get_libcontainer_files(skip_svm_specific=True)

    libcontainer_path = pathlib.Path(libcontainer_dir)
    jdk_path = pathlib.Path(parsed_args.jdk_repo)

    missing = []

    for path in paths:
        jdk_file = jdk_path / path
        svm_file = libcontainer_path / path
        if jdk_file.is_file():
            if mx.ask_yes_no(f"Should I update {path}"):
                shutil.copyfile(jdk_file, svm_file)
        else:
            missing.append(jdk_file)
            mx.warn(f"File not found: {jdk_file}")
            if mx.ask_yes_no(f"Should I delete {path}"):
                svm_file.unlink()

    mx.log(mx.colorize(f"After reviewing all the changes, reapply the C++ namespace (`mx {LIBCONTAINER_NAMESPACE} add).", color="cyan"))


LIBCONTAINER_NAMESPACE = "svm_libcontainer_namespace"


@mx.command(suite, LIBCONTAINER_NAMESPACE)
def svm_libcontainer_namespace(args):
    if not is_linux():
        mx.warn("Skipping svm_libcontainer_namespace as it is a Linux specific task.")
        return
    libcontainer_project = mx.project("com.oracle.svm.native.libcontainer")
    for src_dir in  libcontainer_project.source_dirs():
        mx.command_function("svm_namespace")(args + ["--directory", src_dir , "--namespace", "svm_container"])

@mx.command(suite, 'capnp-compile', usage_msg="Compile Cap'n Proto schema files to source code.")
def capnp_compile(args):
    capnpcjava_home = os.environ.get('CAPNPROTOJAVA_HOME')
    if capnpcjava_home is None or not exists(capnpcjava_home + '/capnpc-java'):
        mx.abort('Clone and build capnproto/capnproto-java from GitHub and point CAPNPROTOJAVA_HOME to its path.')
    srcdir = 'src/com.oracle.svm.hosted/resources/'
    outdir = 'src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/snapshot/capnproto/generated/'
    command = ['capnp', 'compile',
               '--import-path=' + capnpcjava_home + '/compiler/src/main/schema/',
               '--output=' + capnpcjava_home + '/capnpc-java:' + outdir,
               '--src-prefix=' + srcdir,
               srcdir + 'SharedLayerSnapshotCapnProtoSchema.capnp']
    mx.run(command)
    # Remove huge unused schema chunks from generated code
    outpath = outdir + 'SharedLayerSnapshotCapnProtoSchemaHolder.java' # name specified in schema
    with open(outpath, encoding='utf-8') as f:
        lines = f.readlines()
    with open(outpath, 'w', encoding='utf-8') as f:
        f.write(
"""/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
// @formatter:off
// Checkstyle: stop
""")
        for line in lines:
            if line.startswith("public final class "):
                f.write(
"""import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

/**
 * This class contains the methods used by the Native Image Layers feature to communicate with the Cap'n Proto Java runtime.
 * The Native Image Layers feature uses Cap'n Proto to serialize and deserialize metadata between layered build processes.
 * This file is generated from the {@code SharedLayerSnapshotCapnProtoSchema.capnp} schema file using {@code mx capnp-compile}
 * and should not be modified manually.
*/
@Platforms(Platform.HOSTED_ONLY.class)
@SuppressWarnings("all")
""")
            if 'public static final class Schemas {' in line:
                break
            # Replace org.capnproto with com.oracle.svm.shaded.org.capnproto in generated code
            shaded = line.replace("org.capnproto", "com.oracle.svm.shaded.org.capnproto")
            f.write(shaded)
        f.write('}\n')

class StandalonePointstoUnittestsConfig(mx_unittest.MxUnittestConfig):

    def __init__(self):
        super().__init__('standalone-pointsto-unittest')

    def processDeps(self, deps):
        if mx.suite('espresso-compiler-stub', fatalIfMissing=False):
            deps.add(mx.distribution('espresso:ESPRESSO'))
            deps.add(mx.distribution('espresso:ESPRESSO_LIBS_RESOURCES'))
            deps.add(mx.distribution('espresso-compiler-stub:ESPRESSO_VMACCESS'))
            deps.add(mx.distribution('truffle:TRUFFLE_NFI_LIBFFI'))

    def apply(self, config):
        vmArgs, mainClass, mainClassArgs = config

        # need to access jdk.graal.compiler.phases.util.Providers
        vmArgs.extend(['--add-exports=jdk.graal.compiler/jdk.graal.compiler.phases.util=ALL-UNNAMED'])
        # VMAccess needs to access jdk.internal.module.Modules
        vmArgs.extend(['--add-exports=java.base/jdk.internal.module=jdk.graal.compiler.vmaccess'])
        # Espresso loads Truffle NFI from the org.graalvm.truffle module.
        vmArgs.extend(['--enable-native-access=org.graalvm.truffle'])

        # JVMCI is dynamically exported to Graal when JVMCI is initialized. This is too late
        # for the junit harness which uses reflection to find @Test methods. In addition, the
        # tests widely use JVMCI classes so JVMCI needs to also export all its packages to
        # ALL-UNNAMED.
        mainClassArgs.extend(['-JUnitOpenPackages', 'jdk.internal.vm.ci/*=jdk.graal.compiler,ALL-UNNAMED'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'jdk.graal.compiler/*=ALL-UNNAMED'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'org.graalvm.nativeimage/*=ALL-UNNAMED'])

        return (vmArgs, mainClass, mainClassArgs)

mx_unittest.register_unittest_config(StandalonePointstoUnittestsConfig())


class SVMHostedUnittestsConfig(mx_compiler.GraalUnittestConfig):

    def __init__(self):
        super().__init__('svm-hosted-tests')

    def apply(self, config):
        vmArgs, mainClass, mainClassArgs = super().apply(config)
        mainClassArgs.extend(['-JUnitOpenPackages', 'org.graalvm.nativeimage/*=ALL-UNNAMED'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'org.graalvm.espresso.shared.svm/*=ALL-UNNAMED'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'jdk.internal.vm.ci/jdk.vm.ci.meta.annotation=jdk.graal.compiler.vmaccess'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'java.base/jdk.internal.module=jdk.graal.compiler.vmaccess'])
        mainClassArgs.extend(['-JUnitOpenPackages', 'java.base/jdk.internal.foreign=ALL-UNNAMED'])
        vmArgs.append('-Dsvm.test.CheckSVMInvariants.jars=' + os.pathsep.join([d.path for d in self._check_svm_invariants_jars()]))
        return (vmArgs, mainClass, mainClassArgs)

    def processDeps(self, deps):
        # Add all jars that are to be checked by CheckSVMInvariants to the classpath.
        deps.update(self._check_svm_invariants_jars())
        return deps

    def _check_svm_invariants_jars(self):
        return [d for s in svmSuites for d in s.dists if d.isJARDistribution() and not d.is_test_distribution()]


mx_unittest.register_unittest_config(SVMHostedUnittestsConfig())


@mx.command(suite, 'update-build-options-table', usage_msg='[--check] - Update or verify the BuildOptions.md table')
def update_build_options_table_command(args):
    """
    Update the BuildOptions.md table with the latest options from @Option annotations.
    If --check is provided, only verify that the table is up to date.
    """
    check_only = '--check' in args

    if check_only:
        if mx_substratevm_docs.verify_build_options_table():
            mx.log('BuildOptions.md table is up to date')
        else:
            mx.abort('BuildOptions.md table is out of sync. Run "mx update-build-options-table" to fix it.')
    else:
        if mx_substratevm_docs.update_build_options_table():
            mx.log('Successfully updated BuildOptions.md table')
        else:
            mx.log('BuildOptions.md table was already up to date')
