"""Peak Linux amd64 samples. Use the same Zen 5 ISA on both builders."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import time

import training_record

PROFILE = 'zen5-ee-pgo-v1'
FEATURES = ('AES,CLMUL,ADX,SHA,SSE4A,FLUSHOPT,CLWB,RDPID,GFNI,AVX512_VPCLMULQDQ,'
            'AVX512_VAES,AVX512_VBMI,AVX512_VBMI2,AVX512_IFMA,AVX512_VNNI,AVX512_BITALG,AVX512_VPOPCNTDQ')
LINK = ['-flto=thin', '-ffat-lto-objects', '-fuse-ld=lld', '-march=znver5',
        '-Wl,--build-id=sha1', '-Wl,--save-temps=resolution']
FLAGS = ['-O2', '-march=x86-64-v4', '-J-Xmx16g', '--parallelism=12', '-H:+UnlockExperimentalVMOptions',
         '-H:CPUFeatures=' + FEATURES, '-H:-DeleteLocalSymbols',
         *['-H:NativeLinkerOption=' + value for value in LINK], '-H:-UnlockExperimentalVMOptions']
# PGO selects O3. Keep cold loops optimizable to avoid graal#393 on VBMI machines.
OPT = ['--pgo=default.iprof', '-H:+UnlockExperimentalVMOptions', '-H:+ContextAwareInlining',
       '-H:CAIRegularCompilationCoverage=1.0', '-H:+CAIOptimizeLoopsInColdCode',
       '-H:+PGOPrintProfileQuality', '-H:-UnlockExperimentalVMOptions']
PLAN = ['-H:+UnlockExperimentalVMOptions', '-H:-StripDebugInfo', '-H:NativeLinkerOption=-Wl,--emit-relocs',
        '-H:BOLTLayoutOutput=original.layout', '-H:-UnlockExperimentalVMOptions']
REPLAY = ['-H:+UnlockExperimentalVMOptions', '-H:BOLTLayoutInput=layout.plan', '-H:-UnlockExperimentalVMOptions']
# Clang splits -Wl arguments at commas, including any in the work directory.
COLLECTOR_ORDER = '-H:NativeLinkerOption=--symbol-ordering-file=shenandoah.order'
COLLECTOR_MAP = '-H:NativeLinkerOption=--Map=shenandoah.map'
COLLECTOR_LINK = ['-H:-StripDebugInfo', '-H:NativeLinkerOption=-Xlinker', COLLECTOR_ORDER,
                  '-H:NativeLinkerOption=-Xlinker', COLLECTOR_MAP]


def image_flags(lang, stock):
    # graal#397. These workloads inflate compressed metadata on startup.
    if not stock and lang in ('javac', 'crema-interpreter', 'crema-jit'):
        return ['-H:+UnlockExperimentalVMOptions', '-H:-CompressHeapBlobs', '-H:-UnlockExperimentalVMOptions']
    return []


def check_target():
    required = set(('avx2 avx512f avx512dq avx512cd avx512bw avx512vl aes pclmulqdq adx sha_ni sse4a '
                    'clflushopt clwb rdpid gfni vpclmulqdq vaes avx512vbmi avx512_vbmi2 avx512ifma '
                    'avx512_vnni avx512_bitalg avx512_vpopcntdq').split())
    cpus = [set(line.split()) for line in Path('/proc/cpuinfo').read_text().splitlines() if line.startswith('flags')]
    missing = required - set.intersection(*cpus) if cpus else required
    if missing:
        raise RuntimeError('Missing Zen 5 sample features: ' + ', '.join(sorted(missing)))


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def recipe_digest():
    files = ['RssProbe.java', 'Compile.java', 'peak_samples.py', 'bolt-layout.py', 'training/Greeting.java', 'training_record.py', 'training/layout_timer.c']
    return hashlib.sha256(''.join(digest(Path(__file__).parent / f) for f in files).encode()).hexdigest()


def training(work, jdk, lang):
    if lang.startswith('crema-'):
        src = Path(__file__).parent / 'training/Greeting.java'
        subprocess.run([jdk / 'bin/javac', '--release', '17', '-proc:none', '-g:none', '-d', work, src], check=True)
        return ['-Xmx64m'], b'8\n'
    if lang == 'javac':
        return ['-Djava.home=.', '-proc:none', '-source', '8', '-target', '8', '-Xlint:-options',
                '-bootclasspath', 'boot', 'Hello.java'], b''
    return [], b'Hello, World!\n'


def link_option(arg, work):
    # The image builder runs the linker in its own temporary directory.
    if arg == training_record.OPTION:
        return '-H:NativeLinkerOption=' + str(work / 'layout_timer.o')
    if arg in (COLLECTOR_ORDER, COLLECTOR_MAP):
        flag, name = arg.rsplit('=', 1)
        return flag + '=' + str(work / name)
    return arg


def compile_image(work, jdk, lang, args, stock, repo, *, training_case=None):
    work = work.resolve()
    llvm = Path(os.environ['ELIDE_TOOLCHAIN_HOME']).resolve() / 'bin'
    version = subprocess.check_output([llvm / 'clang', '--version'], text=True).splitlines()[0]
    if not re.search(r'clang version 23\.1\.6\b', version):
        raise ValueError('Expected Elide toolchain 2026.12.3 (LLVM 23.1.6)')
    options = [*FLAGS, *image_flags(lang, stock), '--native-compiler-path=' + str(llvm / 'clang')]
    commands = []
    durations = {}

    def build(name, extra):
        command = [*options, *extra, '-o', name, *args]
        commands.append([a.replace(str(llvm), '$LLVM').replace(str(repo), '$REPO') for a in command])
        cmd = [link_option(arg, work) for arg in command]
        start = time.perf_counter_ns()
        with (work / (name + '.log')).open('w') as out:
            result = subprocess.run([jdk / 'bin/native-image', *cmd], cwd=work, stdout=out, stderr=subprocess.STDOUT)
        durations[name] = time.perf_counter_ns() - start
        log = (work / (name + '.log')).read_text()
        print(log, flush=True)
        result.check_returncode()
        level, pgo = ('2', r'(?:sampling\+)?instrument') if name == 'train' else ('3', 'user-provided')
        if not re.search(rf'optimization level: {level}, target machine: x86-64-v4, PGO: {pgo}\b', log):
            raise ValueError('Missing expected optimization, CPU or PGO evidence')
        return log

    def execute(name, record=False):
        argv = [str(work / name), *runtime]
        if lang == 'javac':
            (work / 'Hello.class').unlink(missing_ok=True)
        if record:
            argv = ['perf', 'record', '-q', '-e', event, '-c', str(period), '-o', str(work / 'perf.data'), '--', *argv]
        output = subprocess.check_output(argv, cwd=guest, timeout=120)
        if output != expected or (lang == 'javac' and not (work / 'Hello.class').is_file()):
            raise ValueError(f'Incorrect {lang} training output')

    # Keep dynamic guest classes outside the image builder's classpath.
    if not stock:
        event, period = training_record.event()
    build('train', ['--pgo-instrument'])
    guest = work / 'guest' if lang.startswith('crema-') else work
    guest.mkdir(exist_ok=True)
    runtime, expected = training_case or training(guest, jdk, lang)
    execute('train')
    if guest != work:
        (guest / 'default.iprof').rename(work / 'default.iprof')
    if not (work / 'default.iprof').stat().st_size:
        raise ValueError('Empty PGO profile')
    evidence = dict(profile=PROFILE, compiler=version, commands=commands, phases_ns=durations,
                    iprof_sha256=digest(work / 'default.iprof'), training_args=runtime)
    if lang.startswith('crema-'):
        evidence['training_sha256'] = digest(guest / 'Greeting.class')
    order = []
    if not stock:
        evidence.update(perf_event=event, perf_period=period)
        if event == training_record.TIMER:
            training_record.compile_timer(work, llvm)
            build('original', [*OPT, *PLAN[:-1], training_record.OPTION, PLAN[-1]])
            execute('original')
            samples = guest / 'layout.samples'
            evidence.update(timer_sha256=digest(samples), timer_samples=samples.stat().st_size // 8,
                            mapped_samples=training_record.convert(work, llvm, samples))
        else:
            build('original', [*OPT, *PLAN])
            execute('original', record=True)
            evidence['perf_sha256'] = digest(work / 'perf.data')
            subprocess.run([llvm / 'perf2bolt', 'original', '--basic-events', '-p', 'perf.data',
                            '-o', 'profile.fdata'], cwd=work, check=True)
        evidence['fdata_sha256'] = digest(work / 'profile.fdata')
        if not (work / 'profile.fdata').stat().st_size:
            raise ValueError('No BOLT profile')
        # planning.elf lacks updated Native Image metadata. Never run or package it.
        subprocess.run([llvm / 'llvm-bolt', 'original', '--data=profile.fdata', '--lite=1',
                        '--reorder-functions=cdsort', '--reorder-blocks=ext-tsp', '--enable-bat',
                        '--generate-function-order=functions', '-o', 'planning.elf'], cwd=work, check=True)
        subprocess.run([sys.executable, Path(__file__).with_name('bolt-layout.py'), 'original.layout',
                        'planning.elf', 'layout.plan', '--function-order', 'functions',
                        '--llvm-bin', llvm], cwd=work, check=True)
        evidence['layout_sha256'] = digest(work / 'layout.plan')
        if lang == 'sessions-shenandoah' and '--gc=shenandoah' in args:
            # Java block replay cannot move C++ functions in the static collector archive.
            original = training_record.collector_symbols(llvm, work / 'original')
            order, evidence['shenandoah_samples'] = training_record.collector_order(
                (work / 'functions').read_text(), (work / 'profile.fdata').read_text(), original)
            if order:
                (work / 'shenandoah.order').write_text('\n'.join(order) + '\n')
                order_digest = digest(work / 'shenandoah.order')
    replay = [*REPLAY[:-1], *COLLECTOR_LINK, REPLAY[-1]] if order else REPLAY
    log = build(lang, OPT if stock else [*OPT, *replay])
    if order:
        if not (work / 'shenandoah.map').stat().st_size:
            raise ValueError('No Shenandoah link map')
        final = training_record.collector_symbols(llvm, work / lang)
        layout = training_record.collector_layout(order, original, final)
        evidence['shenandoah_order'] = dict(layout, sha256=order_digest)
        print(f'Shenandoah BOLT order: {layout}', flush=True)
    quality = re.search(r'Profile applicability is ([\d.]+)%. Profile relevance is ([\d.]+)%', log)
    if quality:
        evidence.update(applicability_percent=float(quality[1]), relevance_percent=float(quality[2]))
    evidence['layout'] = 'unsupported' if stock else 'replayed'
    if not stock:
        match = re.search(r'BOLT layout matched ([1-9]\d*) methods, reordered blocks in (\d+) methods', log)
        if not match:
            raise ValueError('No BOLT replay evidence')
        evidence.update(matched=int(match[1]), reordered=int(match[2]))
    resolution = work / (lang + '.resolution.txt')
    libs = set(re.findall(r'/(lib[\w.-]+\.a)\(', resolution.read_text())) if resolution.exists() else set()
    if not stock and 'libjvm.a' not in libs:
        raise ValueError('No ThinLTO resolution evidence for SVM')
    evidence['thinlto_archives'] = sorted(libs)
    execute(lang)
    for filename in ('train', 'original', 'planning.elf', 'original.layout', 'perf.data'):
        (work / filename).unlink(missing_ok=True)
    return evidence
