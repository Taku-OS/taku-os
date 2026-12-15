#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Build the locked, bundled MLKit APK used only as app_process payload."""
import hashlib
import contextlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def source_inputs(lut_sources):
    mlkit = HERE / 'mlkit-runtime'
    sources = sorted(path for path in (HERE / 'java').rglob('*.java') if path.name != 'MediaPipeEngine.java')
    sources += lut_sources
    sources += sorted(path for path in mlkit.rglob('*') if path.is_file() and
                      not {'.gradle', 'build'}.intersection(path.relative_to(mlkit).parts))
    sources += [HERE / name for name in ('build-service.py', 'runtime-build.py', 'fetch-dependencies.py',
                                        'mlkit-dependencies.lock.json')]
    return sources


def build(deps, output, gradle_cache=None):
    # Verify generated first-party textures/catalogue against their source manifest.
    # Build never rewrites the resources it is about to snapshot and package.
    subprocess.run([sys.executable, str(HERE.parent / 'lut/presets/generate.py'), '--check'], check=True)
    deps, output = deps.resolve(), output.resolve()
    lock_file = HERE / 'mlkit-dependencies.lock.json'
    lock = json.loads(lock_file.read_text())
    for artifact in lock['artifacts'] + lock['toolchainArtifacts']:
        path = deps / artifact['file']
        if not path.is_file() or path.stat().st_size != artifact['bytes'] or sha(path) != artifact['sha256']:
            raise SystemExit('Unverified MLKit dependency: ' + str(path) + '; run fetch-dependencies.py --engine mlkit')
    spec = importlib.util.spec_from_file_location('service_build_tools', HERE / 'build-service.py')
    service_tools = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(service_tools)
    _, tools, android = service_tools.toolchain()
    sdk = android.parent.parent.parent
    choices = [os.environ.get('JAVA_HOME', ''), '/opt/homebrew/opt/openjdk@23',
               '/opt/homebrew/opt/openjdk@21', '/opt/homebrew/opt/openjdk']
    java = next((Path(value) for value in choices if value and (Path(value) / 'bin/javac').is_file()), None)
    if java is None: raise SystemExit('Set JAVA_HOME to a JDK supported by Gradle 8.13 (17–23)')
    distribution = lock['toolchainArtifacts'][0]
    toolchain = ROOT / 'out/camera-pipeline-p0/ai-effect/mlkit-toolchain'
    gradle = toolchain / 'gradle-8.13/bin/gradle'
    if not gradle.is_file():
        toolchain.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(deps / distribution['file']) as archive:
            archive.extractall(toolchain)
        gradle.chmod(0o755)
    gradle_home = Path(os.environ.get('GRADLE_USER_HOME',
                       str(ROOT / 'out/camera-pipeline-p0/ai-effect/mlkit-gradle-home'))).resolve()
    if gradle_cache:
        source = gradle_cache.resolve()
        if source.name == 'files-2.1': source = source.parent
        if not (source / 'files-2.1').is_dir(): raise SystemExit('--gradle-cache must be a modules-2 cache')
        destination = gradle_home / 'caches/modules-2'
        if source != destination:
            shutil.copytree(source, destination, dirs_exist_ok=True, ignore=shutil.ignore_patterns('*.lock'))
    sources = source_inputs(service_tools.lut_sources())
    before = {path: sha(path) for path in sources}
    output.mkdir(parents=True, exist_ok=True)
    commands = []
    lut_library, lut_manifest = service_tools.build_lut_native(output, commands)
    env = dict(os.environ, JAVA_HOME=str(java), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk),
               GRADLE_USER_HOME=str(gradle_home))
    # Keep AGP task outputs at a stable path so small runtime fixes do not force
    # full resource/JNI/D8 work again on a memory-constrained emulator host.
    incremental = output / '.mlkit-build-cache'
    incremental.mkdir(exist_ok=True)
    with contextlib.nullcontext(str(incremental)) as temporary:
        work = Path(temporary)
        command = [str(gradle), '-p', str(HERE / 'mlkit-runtime'), '--offline', '--no-daemon',
                   '--console=plain', '--project-cache-dir', str(gradle_home / 'runtime-project-cache'),
                   '-PtakuMlkitDeps=' + str(deps), '-PtakuMlkitBuild=' + str(work / 'build'),
                   '-PtakuLutNativeDirectory=' + str(lut_library.parent.parent), 'assembleRelease']
        commands.append(command)
        subprocess.run(command, env=env, check=True)
        candidates = list((work / 'build/outputs/apk/release').glob('*.apk'))
        if len(candidates) != 1: raise SystemExit('Expected exactly one unsigned runtime APK')
        for path, expected in before.items():
            if sha(path) != expected: raise SystemExit('Build source changed during compilation: ' + str(path))
        natives, assets = [], []
        with zipfile.ZipFile(candidates[0]) as archive:
            names = archive.namelist()
            if not all(name in names for name in ('classes.dex', 'resources.arsc', 'AndroidManifest.xml',
                       'assets/segmentation_graph.binarypb',
                       'assets/selfiesegmentation_mlkit-256x256-2021_01_19-v1215.f16.tflite')):
                raise SystemExit('Incomplete MLKit APK: DEX/resources/bundled model missing')
            dex = b''.join(archive.read(name) for name in names
                           if name.startswith('classes') and name.endswith('.dex'))
            for descriptor in (b'Lorg/taku/camera/lut/CubeLut;', b'Lorg/taku/camera/lut/NativeLut;',
                               b'Lorg/taku/camera/lut/CrtProfile;', b'Lorg/taku/camera/lut/NativeCrt;',
                               b'Lorg/taku/camera/lut/FilmPreset;', b'Lorg/taku/camera/lut/NativeFilm;',
                               b'Lorg/taku/camera/lut/FilmAssets;', b'Lorg/taku/camera/lut/FilmCatalog;',
                               b'Lorg/taku/camera/lut/RecipeLut;', b'Lorg/taku/camera/lut/VelaColorProfile;',
                               b'Lorg/taku/camera/effect/LutAsset;', b'Lorg/taku/camera/effect/RecipeDeviceCheck;',
                               b'Lorg/taku/camera/effect/FilmDeviceCheck;',
                               b'Lorg/taku/camera/effect/LutEngine;', b'Lorg/taku/camera/effect/LutEngineCheck;'):
                if descriptor not in dex: raise SystemExit('LUT runtime class missing: ' + descriptor.decode())
            if (b'Lorg/taku/camera/lut/LutCli;' in dex or b'Lorg/taku/camera/lut/RecipeLutCli;' in dex
                    or b'Ljavax/imageio/' in dex):
                raise SystemExit('Host-only LUT CLI/ImageIO must not be packaged in the Android runtime')
            native_directory = output / 'lib'; native_directory.mkdir(exist_ok=True)
            for name in sorted(names):
                if name.startswith('lib/arm64-v8a/') and name.endswith('.so'):
                    data = archive.read(name)
                    bounds = service_tools.verify_arm64_elf(data, name)
                    if Path(name).name == 'libtakulut.so' and hashlib.sha256(data).hexdigest() != lut_manifest['sha256']:
                        raise SystemExit('Packaged LUT JNI differs from the verified source build')
                    target = native_directory / Path(name).name
                    service_tools.atomic_bytes(target, data)
                    natives.append({'file': 'lib/' + target.name, 'sha256': sha(target), 'elfBounds': bounds})
                if name.startswith('assets/') and not name.endswith('/'):
                    data = archive.read(name)
                    assets.append({'file': name, 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest(),
                                   'uncompressed': archive.getinfo(name).compress_type == zipfile.ZIP_STORED})
        if not any(value['file'] == 'lib/libxeno_native.so' for value in natives):
            raise SystemExit('MLKit arm64 libxeno_native.so missing')
        if not any(value['file'] == 'lib/libtakulut.so' for value in natives):
            raise SystemExit('LUT arm64 libtakulut.so missing')
        if not all(value['uncompressed'] for value in assets):
            raise SystemExit('Bundled model/graph must be uncompressed for AssetManager/native access')
        result = output / 'taku-camera-effect.apk'
        service_tools.atomic_bytes(result, candidates[0].read_bytes())
        manifest = {
            'schemaVersion': 1, 'engine': 'mlkit-selfie-stream',
            'dependencyLockSha256': sha(lock_file),
            'sources': [{'path': str(path.relative_to(ROOT)), 'sha256': before[path]} for path in sources],
            'output': {'file': result.name, 'sha256': sha(result), 'bytes': result.stat().st_size},
            'nativeLibraries': natives, 'assets': assets, 'commands': commands,
            'lutNativeBuild': lut_manifest,
            'checks': ['all runtime artifacts and Gradle distribution verified against independent MLKit lock',
                       'offline AGP 8.13.2 with local runtime AAR/JAR closure only',
                       'Java17 target, API36, arm64-v8a', 'bundled model/graph resources and JNI ELF bounds verified',
                       'first-party LUT C/JNI source provenance and exact packaged native SHA256 verified',
                       'no source changed during compilation'],
            'runtime': {'main': 'org.taku.camera.effect.EffectService', 'abi': 'arm64-v8a',
                        'process': 'app_process', 'installApk': False,
                        'developmentOnly': True, 'requiredContext': 'u:r:taku_camera_effect:s0',
                        'modes': ['solid', 'image', 'fake', 'lut'],
                        'recipe': {'version': 1, 'builderVersion': 1, 'inputColorSpace': 'srgb',
                                   'lutSize': 33, 'arbitraryRecipe': True,
                                   'runtimeBuildInFrameDeadline': False},
                        'filmPreset': {'version': 1, 'inputColorSpace': 'srgb',
                                       'compositor': 'lut-trilinear-film-v1',
                                       'wholeFilterMix': True, 'resourcesPreloaded': True,
                                       'receiptPrefix': 'config-preset'},
                        'bridgeProtocolVersion': 2, 'maxFrame': {'width': 1280, 'height': 960},
                        'contextFactory': 'MlKitRuntime.createContext(base)',
                        'sdkInitialization': 'MlKitRuntime.initialize(context), real engine creation only'},
        }
        service_tools.atomic_bytes(output / 'build-manifest.json', (json.dumps(manifest, indent=2) + '\n').encode())
        print(result)
        print(sha(result))
