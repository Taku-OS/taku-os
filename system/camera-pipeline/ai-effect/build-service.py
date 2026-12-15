#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Build the locked MLKit app_process APK on the host; never installs or contacts Android."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile
import platform

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
DEFAULT_OUTPUT = ROOT / 'out/camera-pipeline-p0/ai-effect/service'

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def verify_arm64_elf(data, name):
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01':
        raise SystemExit(f'{name}: expected complete little-endian ELF64')
    header = struct.unpack_from('<16sHHIQQQIHHHHHH', data)
    if header[2] != 183:
        raise SystemExit(f'{name}: expected AArch64 ELF')
    for label, offset, size, count in [('PHDR', header[5], header[9], header[10]),
                                      ('SHDR', header[6], header[11], header[12])]:
        if offset + size * count > len(data):
            raise SystemExit(f'{name}: truncated {label} table')
    return {'bytes': len(data), 'programHeaderEnd': header[5] + header[9] * header[10],
            'sectionHeaderEnd': header[6] + header[11] * header[12]}

def atomic_bytes(target, data):
    temporary = target.with_suffix(target.suffix + '.building')
    temporary.write_bytes(data)
    temporary.replace(target)

def lut_sources():
    """Only production LUT sources; CLI entry points are host-only."""
    directory = HERE.parent / 'lut'
    return ([directory / 'java/org/taku/camera/lut' / name
             for name in ('CubeLut.java', 'NativeLut.java', 'RecipeLut.java', 'VelaColorProfile.java', 'CrtProfile.java', 'NativeCrt.java',
                          'FilmPreset.java', 'NativeFilm.java', 'FilmAssets.java', 'FilmCatalog.java')] +
            [directory / 'native' / name
             for name in ('taku_lut.c', 'taku_lut_jni.c', 'taku_lut.h', 'taku_crt.c', 'taku_crt_jni.c', 'taku_crt.h',
                          'taku_film.c', 'taku_film_jni.c', 'taku_film.h')])

def build_lut_native(output, commands):
    """Compile the first-party JNI from snapshotted sources into this build only."""
    # A Java-only relay update may reuse the existing native build, with exact
    # source and binary verification. The default remains an NDK source build.
    supplied = os.environ.get('TAKU_LUT_PREBUILT_BUILD')
    if supplied:
        receipt = Path(supplied).resolve()
        original = json.loads(receipt.read_text())
        native = original['lutNativeBuild']
        expected = {item['path']: item['sha256'] for item in native['sources']}
        current = {str(path.relative_to(ROOT)): sha(path) for path in lut_sources()
                   if path.suffix in ('.c', '.h')}
        if current != expected:
            raise SystemExit('LUT reuse requires the exact original complete native source set')
        library = receipt.parent / native['file']
        if sha(library) != native['sha256']:
            raise SystemExit('LUT binary differs from its source-build receipt')
        bounds = verify_arm64_elf(library.read_bytes(), library.name)
        directory = output / '.lut-native-build' / 'arm64-v8a'
        directory.mkdir(parents=True, exist_ok=True)
        target = directory / 'libtakulut.so'
        shutil.copyfile(library, target)
        return target, {**native, 'elfBounds': bounds,
                         'reuseReceiptSha256': sha(receipt), 'unchangedSourceReuse': True}
    host = {'Darwin': 'darwin-x86_64', 'Linux': 'linux-x86_64'}.get(platform.system())
    if host is None: raise SystemExit('Unsupported Android NDK build host')
    ndk = Path(os.environ.get('ANDROID_NDK_HOME',
               str(ROOT / 'out/camera-pipeline-p0/toolchain/android-ndk-r27d')))
    toolchain = Path(os.environ.get('TAKU_LUT_TOOLCHAIN',
                     str(ndk / 'toolchains/llvm/prebuilt' / host / 'bin')))
    compiler = Path(os.environ.get('TAKU_LUT_CC', str(toolchain / 'aarch64-linux-android30-clang')))
    strip = toolchain / 'llvm-strip'
    if not compiler.is_file() or not strip.is_file():
        raise SystemExit('Android ARM64 NDK compiler and llvm-strip required; set ANDROID_NDK_HOME')
    directory = output / '.lut-native-build' / 'arm64-v8a'
    directory.mkdir(parents=True, exist_ok=True)
    target = directory / 'libtakulut.so'
    sources = [path for path in lut_sources() if path.suffix in ('.c', '.h')]
    before = {path: sha(path) for path in sources}
    flags = ['-O3', '-ffp-contract=off', '-fno-fast-math', '-fPIC', '-shared',
             '-fvisibility=hidden', '-Wall', '-Wextra', '-Werror']
    command = [str(compiler), *flags, '-I' + str(HERE.parent / 'lut/native'),
               *[str(path) for path in sources if path.suffix == '.c'],
               '-Wl,--no-undefined', '-Wl,-soname,libtakulut.so',
               '-Wl,-z,max-page-size=16384', '-lm', '-o', str(target)]
    commands.append(command); subprocess.run(command, check=True)
    command = [str(strip), '--strip-unneeded', str(target)]
    commands.append(command); subprocess.run(command, check=True)
    for path, expected in before.items():
        if sha(path) != expected: raise SystemExit('LUT native source changed during compilation: ' + str(path))
    bounds = verify_arm64_elf(target.read_bytes(), target.name)
    return target, {'file': 'lib/libtakulut.so', 'sha256': sha(target), 'elfBounds': bounds,
                    'abi': 'arm64-v8a', 'api': 30, 'flags': flags,
                    'sources': [{'path': str(path.relative_to(ROOT)), 'sha256': before[path]} for path in sources],
                    'compiler': str(compiler), 'compilerSha256': sha(compiler.resolve()),
                    'stripSha256': sha(strip.resolve())}

def toolchain():
    sdk = Path(os.environ.get('ANDROID_SDK_ROOT', os.environ.get('ANDROID_HOME',
                    str(Path.home() / 'Library/Android/sdk'))))
    candidates = [os.environ.get('JAVA_HOME', ''), '/opt/homebrew/opt/openjdk@21',
                  '/opt/homebrew/opt/openjdk', '/opt/homebrew/opt/openjdk@23']
    java = next((Path(x) for x in candidates if x and (Path(x) / 'bin/javac').is_file()), None)
    if java is None:
        executable = shutil.which('javac')
        if executable: java = Path(executable).resolve().parent.parent
    if java is None: raise SystemExit('Set JAVA_HOME to JDK17+')
    tools = sdk / 'build-tools' / os.environ.get('TAKU_BUILD_TOOLS', '36.0.0')
    android = sdk / 'platforms' / 'android-36' / 'android.jar'
    if not android.is_file() or not (tools / 'd8').is_file():
        raise SystemExit('Android SDK36/build-tools36.0.0 required')
    return java, tools, android

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--engine', choices=['mlkit', 'mediapipe'], default='mlkit')
    parser.add_argument('--deps', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--gradle-cache', type=Path, help='Read-only modules-2 cache to seed offline Android build plugins')
    args = parser.parse_args()
    if args.engine == 'mlkit':
        import importlib.util
        spec = importlib.util.spec_from_file_location('mlkit_runtime_build', HERE / 'runtime-build.py')
        runtime = importlib.util.module_from_spec(spec); spec.loader.exec_module(runtime)
        runtime.build(args.deps or ROOT / 'out/camera-pipeline-p0/ai-effect/deps-mlkit',
                      args.output or DEFAULT_OUTPUT.with_name('service-mlkit'), args.gradle_cache)
        return
    raise SystemExit('MediaPipe is a frozen historical baseline: use its preserved service/ artifact and dependencies.lock.json; current EffectService sources require MLKit. No automatic fallback is performed.')
    # Historical Java/D8 build retained below as implementation reference only.
    # Current service code directly references MLKit; claiming a successful old
    # SDK rebuild would be misleading. Original dependencies.lock.json is intact.
    lock_path = HERE / 'dependencies.lock.json'
    lock = json.loads(lock_path.read_text())
    for artifact in lock['artifacts']:
        path = args.deps / artifact['file']
        if not path.is_file() or path.stat().st_size != artifact['bytes'] or sha(path) != artifact['sha256']:
            raise SystemExit(f'Unverified dependency {path}; run fetch-dependencies.py')
    patches = lock.get('localPatches', [])
    for patch in patches:
        source = HERE / patch['source']
        if not source.is_file() or sha(source) != patch['sha256']:
            raise SystemExit(f'Unverified local patch {source}')
    java, tools, android = toolchain()
    args.output.mkdir(parents=True, exist_ok=True)
    native = args.output / 'lib'
    native.mkdir(exist_ok=True)
    commands = []
    env = dict(os.environ, JAVA_HOME=str(java))
    def run(command):
        commands.append([str(x) for x in command])
        subprocess.run(commands[-1], env=env, check=True)
    with tempfile.TemporaryDirectory(prefix='build-', dir=args.output) as temporary:
        work = Path(temporary)
        classes = work / 'classes'; classes.mkdir()
        dex = work / 'dex'; dex.mkdir()
        jars = []
        natives = []
        applied_patches = []
        for artifact in lock['artifacts']:
            if artifact['role'] != 'runtime': continue
            path = args.deps / artifact['file']
            if path.suffix == '.jar': jars.append(path)
            elif path.suffix == '.aar':
                with zipfile.ZipFile(path) as archive:
                    jar = work / (path.stem + '.jar')
                    original = archive.read('classes.jar')
                    artifact_patches = [p for p in patches if p['artifact'] == artifact['file']]
                    if artifact_patches:
                        removed = {}
                        for patch in artifact_patches:
                            removed.update(patch['removedClasses'])
                        with zipfile.ZipFile(io.BytesIO(original)) as upstream:
                            for name, expected in removed.items():
                                if hashlib.sha256(upstream.read(name)).hexdigest() != expected:
                                    raise SystemExit(f'Upstream patch target changed: {name}')
                            with zipfile.ZipFile(jar, 'w', zipfile.ZIP_DEFLATED) as product:
                                for entry in upstream.infolist():
                                    if entry.filename not in removed:
                                        product.writestr(entry, upstream.read(entry.filename))
                        applied_patches.extend(artifact_patches)
                    else:
                        jar.write_bytes(original)
                    jars.append(jar)
                    for name in archive.namelist():
                        if name.startswith('jni/arm64-v8a/') and name.endswith('.so'):
                            target = native / Path(name).name
                            data = archive.read(name)
                            elf = verify_arm64_elf(data, name)
                            atomic_bytes(target, data)
                            natives.append({'file': str(target.relative_to(args.output)),
                                            'sha256': sha(target), 'source': artifact['file'],
                                            'elfBounds': elf})
        sources = sorted((HERE / 'java').rglob('*.java')) + [HERE / p['source'] for p in patches]
        run([java / 'bin/javac', '--release', '17', '-encoding', 'UTF-8', '-Xlint:all',
             '-classpath', os.pathsep.join(map(str, [android] + jars)), '-d', classes, *sources])
        own_jar = work / 'service-classes.jar'
        with zipfile.ZipFile(own_jar, 'w', zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(classes.rglob('*.class')):
                archive.write(path, path.relative_to(classes).as_posix())
        run([tools / 'd8', '--release', '--min-api', '36', '--lib', android,
             '--output', dex, own_jar, *jars])
        # DEX retains class/type descriptors as UTF-8 strings. Fail the build if an omitted
        # telemetry class/dependency survives as either a definition or a reference.
        forbidden = [b'Lcom/google/mediapipe/tasks/core/logging/RemoteLoggingClient;',
                     b'Lcom/google/mediapipe/tasks/core/logging/TasksStatsProtoLogger;',
                     b'Lcom/google/mediapipe/tasks/core/logging/LoggingClient;',
                     b'Lcom/google/android/datatransport/', b'Lcom/google/firebase/',
                     b'Ljavax/inject/']
        for path in dex.glob('classes*.dex'):
            data = path.read_bytes()
            for descriptor in forbidden:
                if descriptor in data:
                    raise SystemExit(f'Remote statistics dependency survived in DEX: {descriptor!r}')
        result = args.output / 'taku-camera-effect.jar'
        temporary_result = result.with_suffix('.jar.building')
        with zipfile.ZipFile(temporary_result, 'w', zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(dex.glob('classes*.dex')): archive.write(path, path.name)
        temporary_result.replace(result)
        manifest = {'schemaVersion': 1, 'dependencyLockSha256': sha(lock_path),
                    'sources': [{'path': str(p.relative_to(ROOT)), 'sha256': sha(p)} for p in sources],
                    'output': {'file': result.name, 'sha256': sha(result), 'bytes': result.stat().st_size},
                    'nativeLibraries': natives, 'commands': commands,
                    'localPatches': applied_patches,
                    'excludedUpstreamDependencies': [a['coordinate'] for a in lock['artifacts']
                                                     if a['role'] == 'upstream-only'],
                    'checks': ['all locked artifacts and local patch targets verified',
                               'javac --release17 -Xlint:all', 'D8 min-api36',
                               'remote statistics classes/dependencies absent from final DEX'],
                    'runtime': {'main': 'org.taku.camera.effect.EffectService',
                                'abi': 'arm64-v8a', 'process': 'app_process',
                                'example': 'CLASSPATH=<controlled-dir>/taku-camera-effect.jar LD_LIBRARY_PATH=<controlled-dir>/lib:/system/lib64 app_process /system/bin org.taku.camera.effect.EffectService <args>'}}
        (args.output / 'build-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
        print(result)
        print(sha(result))

if __name__ == '__main__':
    main()
