#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Stage and verify the source-matched, opt-in Pixel 9 camera runtime."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
SERVICE = HERE.parents[1] / 'ai-effect'
PROFILE = 'pixel9-framework-v1'
INPUT = Path('out/pixel-camera-runtime')
VENDOR = Path('vendor/taku/pixel-camera-runtime')
MANIFEST = 'runtime-manifest.json'
APK = 'taku-camera-effect.apk'
NATIVES = ('libtakulut.so', 'libxeno_native.so')
INSTALL = {
    APK: 'framework/taku-camera-effect.apk',
    **{name: 'lib64/taku-camera-effect/' + name for name in NATIVES},
    'config.properties': 'etc/taku-camera-effect/config.properties',
    'taku-camera-effect.rc': 'etc/init/taku-camera-effect.rc',
}
CONFIG_KEYS = {
    'mode': ('lut',),
    'intensity': ('0',),
    **{key: ('0', '90', '180', '270') for key in (
        'model_rotation', 'camera_model_rotation.0', 'camera_model_rotation.1')},
}
RELAY_ROOT = '/data/misc/taku-meeting-camera-relay'
RELAY_DIRECTORIES = {
    '': ('dir', '0750 root system'),
    '/control': ('control', '0700 system system'),
    '/lease': ('lease', '0750 system system'),
    '/source': ('source', '2770 root system'),
    '/return': ('return', '2770 system system'),
}


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def regular(root, relative):
    path = root
    require(not root.is_symlink(), 'Unexpected camera input link')
    for part in Path(relative).parts:
        path = path / part
        require(not path.is_symlink(), 'Unexpected camera input link: ' + str(relative))
    require(path.is_file(), 'Missing camera input: ' + str(relative))
    return path


def sha(data):
    return hashlib.sha256(data).hexdigest()


def digest(path):
    return sha(path.read_bytes())


def config_bytes(config):
    require(len(config) <= 65536, 'Oversized Pixel camera configuration')
    values = {}
    for line in config.decode('utf-8').splitlines():
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        key, separator, value = line.partition('=')
        require(separator and key not in values and value in CONFIG_KEYS.get(key, ()),
                'Unexpected Pixel camera configuration entry')
        values[key] = value
    require(values.keys() == CONFIG_KEYS.keys(), 'Pixel camera requires an explicit two-camera rotation map')
    # Copy only the configuration values. Review comments, device identifiers and
    # local paths in the operator's calibration file are never staged.
    return ''.join(f'{key}={values[key]}\n' for key in CONFIG_KEYS).encode()


def source_hashes(tools):
    runtime_build = runpy.run_path(str(SERVICE / 'runtime-build.py'))
    files = runtime_build['source_inputs'](tools['lut_sources']())
    return {path.relative_to(ROOT).as_posix(): digest(regular(ROOT, path.relative_to(ROOT))) for path in files}


def package_files(directory):
    manifest = json.loads(regular(directory, MANIFEST).read_bytes())
    tools = runpy.run_path(str(SERVICE / 'build-service.py'))
    require(manifest.get('profile') == PROFILE and manifest.get('sources') == source_hashes(tools),
            'Pixel camera payload must match the current runtime source build')
    expected = {APK, *NATIVES, 'config.properties'}
    require(directory.is_dir() and {path.name for path in directory.iterdir()} == expected | {MANIFEST}
            and manifest.get('files', {}).keys() == expected, 'Unexpected Pixel camera runtime file set')
    contents = {name: regular(directory, name).read_bytes() for name in expected}
    require({name: sha(data) for name, data in contents.items()} == manifest['files'],
            'Pixel camera payload differs from its staging manifest')
    require(contents['config.properties'] == config_bytes(contents['config.properties']),
            'Pixel camera configuration must be canonical')
    with zipfile.ZipFile(directory / APK) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)) and {'classes.dex', 'AndroidManifest.xml', 'resources.arsc',
                'assets/segmentation_graph.binarypb',
                'assets/selfiesegmentation_mlkit-256x256-2021_01_19-v1215.f16.tflite'} <= set(names),
                'Incomplete Pixel camera effect APK')
        require({name for name in names if name.startswith('lib/') and name.endswith('.so')} ==
                {'lib/arm64-v8a/' + name for name in NATIVES}, 'Unexpected Pixel camera JNI closure')
        for name in NATIVES:
            tools['verify_arm64_elf'](contents[name], name)
            require(archive.read('lib/arm64-v8a/' + name) == contents[name],
                    'Pixel camera JNI differs from the APK: ' + name)
    return (*sorted(expected), MANIFEST)


def snapshot_paths(root):
    directory = root / INPUT
    if not directory.exists() and not directory.is_symlink():
        return []
    require(not directory.parent.is_symlink(), 'Unexpected camera input parent link')
    return [(INPUT / name).as_posix() for name in package_files(directory)]


def stage(build, config, destination):
    destination.parent.mkdir(exist_ok=True)
    require(not destination.parent.is_symlink() and not destination.exists() and not destination.is_symlink(),
            'Pixel runtime input already exists or has a linked parent')
    receipt = json.loads(regular(build, 'build-manifest.json').read_bytes())
    require(receipt.get('schemaVersion') == 1 and receipt.get('engine') == 'mlkit-selfie-stream'
            and receipt['output']['file'] == APK, 'Expected the MLKit camera source build receipt')
    libraries = {item['file']: item['sha256'] for item in receipt['nativeLibraries']}
    require(libraries.keys() == {'lib/' + name for name in NATIVES}, 'Unexpected runtime build libraries')
    outputs = {APK: receipt['output']['sha256'], **libraries}
    with tempfile.TemporaryDirectory(prefix='.pixel-camera-', dir=destination.parent) as temp:
        runtime = Path(temp) / 'runtime'
        runtime.mkdir()
        for relative, expected in outputs.items():
            data = regular(build, relative).read_bytes()
            require(sha(data) == expected, 'Runtime build artifact changed: ' + relative)
            (runtime / Path(relative).name).write_bytes(data)
        require(config.is_file() and not config.is_symlink(), 'Expected a reviewed camera configuration file')
        (runtime / 'config.properties').write_bytes(config_bytes(config.read_bytes()))
        sources = {item['path']: item['sha256'] for item in receipt['sources']}
        manifest = {'profile': PROFILE, 'sources': sources,
                    'files': {path.name: digest(path) for path in sorted(runtime.iterdir())}}
        (runtime / MANIFEST).write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n')
        package_files(runtime)
        runtime.rename(destination)


def vendor_files(snapshot, inputs):
    return {**{Path(name).name: snapshot / name for name in inputs if Path(name).name != MANIFEST},
            **{name: HERE / (name + '.fragment') for name in ('Android.bp', 'Android.mk', 'product.mk')},
            'taku-camera-effect.rc': HERE / 'taku-camera-effect.rc'}


def integrate(snapshot, build, verify_only):
    inputs = snapshot_paths(snapshot)
    framework = build / 'frameworks/av'
    adapter = runpy.run_path(str(HERE.parent / 'framework/apply.py'))
    vendor = build / VENDOR
    if not inputs:
        require(not vendor.exists() and not vendor.is_symlink() and not adapter['has_integration'](framework),
                'Camera-enabled checkout requires a clean source checkout for a default image')
        return {'profile': None, 'framework': {'state': 'disabled'}}
    files = vendor_files(snapshot, inputs)
    if verify_only:
        report = adapter['inspect'](framework)
        overlay_paths = [framework / item['destination'] for item in report['overlays']]
        require(report['state'] == 'patched' and all(path.is_file() for path in overlay_paths),
                'Pixel camera framework checkpoint is incomplete')
        for name, source in files.items():
            require(digest(regular(vendor, name)) == digest(source), 'Camera build overlay changed: ' + name)
    else:
        require(not vendor.exists() and not vendor.is_symlink(), 'Camera build overlay already exists before integration')
        # A fresh destination follows the builder's vendor snapshot sync.
        with tempfile.TemporaryDirectory(prefix='.pixel-camera-', dir=vendor.parent) as temp:
            stage = Path(temp) / 'runtime'
            stage.mkdir()
            for name, source in files.items():
                shutil.copyfile(source, stage / name)
            report = adapter['apply'](framework)
            stage.rename(vendor)
    return {'profile': PROFILE, 'framework': report}


def verify_image(snapshot, product):
    inputs = snapshot_paths(snapshot)
    if not inputs:
        return
    sources = vendor_files(snapshot, inputs)
    system_ext = product / 'system_ext'
    for name, relative in INSTALL.items():
        require(digest(regular(system_ext, relative)) == digest(sources[name]),
                'Incorrect installed Pixel camera artifact: ' + name)
    properties = regular(system_ext, 'etc/build.prop').read_text().splitlines()
    require([line for line in properties if line.startswith('ro.taku.camera.bridge=')] ==
            ['ro.taku.camera.bridge=' + PROFILE], 'Pixel camera boot profile is missing or ambiguous')
    cameraserver = regular(product, 'system/bin/cameraserver').read_bytes()
    require(cameraserver.startswith(b'\x7fELF') and b'taku-pixel\x00' in cameraserver,
            'The built cameraserver does not expose the Pixel camera bridge status command')
    cil = regular(system_ext, 'etc/selinux/system_ext_sepolicy.cil').read_bytes()
    for name in (b'taku_camera_effect', b'taku_camera_effect_data_file'):
        require(re.search(rb'\(type\s+' + name + rb'\s*\)', cil),
                'Missing dedicated Pixel camera SELinux type: ' + name.decode())
    require(re.search(rb'\(typetransition\s+init\s+system_data_file\s+dir\s+"taku-camera-effect"\s+'
                      rb'taku_camera_effect_data_file\s*\)', cil),
            'Missing Pixel camera data directory SELinux transition')
    contexts = regular(system_ext, 'etc/selinux/system_ext_file_contexts').read_bytes()
    require(re.search(rb'(?m)^/data/misc/taku-camera-effect\(/\.\*\)\?\s+'
                      rb'u:object_r:taku_camera_effect_data_file:s0(?:\s|$)', contexts),
            'Missing Pixel camera private file context')
    init = regular(system_ext, INSTALL['taku-camera-effect.rc']).read_text()
    for suffix, (role, ownership) in RELAY_DIRECTORIES.items():
        path = RELAY_ROOT + suffix
        policy_type = 'taku_meeting_relay_' + role
        require('mkdir ' + path + ' ' + ownership in {line.strip() for line in init.splitlines()},
                'Pixel meeting relay has invalid init ownership: ' + path)
        require(re.search(rb'\(type\s+' + policy_type.encode() + rb'\s*\)', cil),
                'Missing Pixel meeting relay SELinux type: ' + policy_type)
        parent = b'taku_meeting_relay_dir' if suffix else b'system_data_file'
        basename = Path(path).name.encode()
        require(re.search(rb'\(typetransition\s+init\s+' + parent + rb'\s+dir\s+"'
                          + basename + rb'"\s+' + policy_type.encode() + rb'\s*\)', cil),
                'Missing Pixel meeting relay SELinux transition: ' + path)
        path_context = (path + ('(/.*)?' if suffix else '')).encode()
        require(re.search(rb'(?m)^' + re.escape(path_context) + rb'\s+u:object_r:'
                          + policy_type.encode() + rb':s0(?:\s|$)', contexts),
                'Missing Pixel meeting relay file context: ' + path)
    print('Verified Pixel camera bridge, runtime payload, boot profile, and installed SELinux policy')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest='action', required=True)
    staging = actions.add_parser('stage')
    staging.add_argument('--build', type=Path, required=True)
    staging.add_argument('--config', type=Path, required=True)
    integration = actions.add_parser('integrate')
    integration.add_argument('--source-root', type=Path, required=True)
    integration.add_argument('--verify-only', action='store_true')
    verification = actions.add_parser('verify-image')
    verification.add_argument('--product', type=Path, required=True)
    args = parser.parse_args()
    if args.action == 'stage':
        stage(args.build, args.config, ROOT / INPUT)
    elif args.action == 'integrate':
        print(json.dumps(integrate(ROOT, args.source_root, args.verify_only), indent=2))
    else:
        verify_image(ROOT, args.product)


if __name__ == '__main__':
    main()
