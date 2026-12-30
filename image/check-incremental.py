#!/usr/bin/env python3
"""Validate an existing tokay checkpoint before replacing only vendor/taku inputs."""
import datetime
import hashlib
import json
import pathlib
import runpy
import subprocess


CAMERA_MANIFEST = 'out/pixel-camera-runtime/runtime-manifest.json'
CAMERA_ADAPTER = pathlib.Path('system/camera-pipeline/pixel/framework/apply.py')


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(8 * 1024 * 1024), b''):
            value.update(chunk)
    return value.hexdigest()


def verify_camera_checkpoint(previous, current, new_root, source_root):
    previously_enabled = CAMERA_MANIFEST in previous
    enabled = CAMERA_MANIFEST in current
    if not enabled:
        if previously_enabled:
            raise ValueError('Disabling the Pixel camera bridge requires a cold build')
        return

    adapter_name = CAMERA_ADAPTER.as_posix()
    if adapter_name not in current or (previously_enabled and previous.get(adapter_name) != current[adapter_name]):
        raise ValueError('Pixel camera framework inputs require a cold build: ' + adapter_name)
    adapter = runpy.run_path(str(new_root / CAMERA_ADAPTER))
    if previously_enabled:
        sources = [CAMERA_ADAPTER.with_name(name) for name in ('pixel-camera-framework.patch', 'upstream-lock.json')]
        sources += [path.relative_to(new_root.resolve()) for path in adapter['overlays']().values()]
        for path in sources:
            name = path.as_posix()
            if not previous.get(name) or previous[name] != current.get(name):
                raise ValueError('Changed Pixel camera framework input requires a cold build: ' + name)

    framework = source_root / 'frameworks/av'
    try:
        report = adapter['inspect'](framework)
        if previously_enabled:
            if report['state'] != 'patched' or any(
                    not (framework / entry['destination']).is_file() for entry in report['overlays']):
                raise ValueError('Pixel camera framework checkpoint is incomplete')
        elif report['state'] != 'original' or adapter['has_integration'](framework):
            raise ValueError('Unexpected Pixel camera framework integration')
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        raise ValueError('Pixel camera framework checkpoint requires a cold build: ' + str(error)) from error


def verify(old_root, new_root, source_root, results):
    old = json.loads((old_root / 'input-manifest.json').read_text())
    new = json.loads((new_root / 'input-manifest.json').read_text())
    previous = {item['path']: item['sha256'] for item in old['files']}
    current = {item['path']: item['sha256'] for item in new['files']}
    pinned = ['image/source-lock.json', 'image/kernel-source-lock.json', 'image/manifests/platform.xml',
              'image/manifests/devices.xml', 'image/manifests/kernel.xml',
              'image/build-kernel.sh', 'image/install-kernel.py']
    if 'image/kernel_cache.py' in previous or 'image/kernel_cache.py' in current:
        pinned.append('image/kernel_cache.py')
    for name in pinned:
        if not previous.get(name) or previous[name] != current.get(name):
            raise ValueError('Incremental build requires the same platform/kernel lock: ' + name)
    # Earlier resume controllers were allowed to change these files without reintegration.
    controllers = {'image/build.sh', 'image/README.md', 'image/resume-check.py', 'image/verify-artifacts.py',
                   'image/core/verify-core-artifacts.py', 'image/core/core-artifacts.json', 'image/devices/tokay/verify-device-artifacts.py'}
    for name, expected in previous.items():
        if name not in controllers and digest(old_root / name) != expected:
            raise ValueError('Existing integrated input drifted: ' + name)
    for item in new['files']:
        if digest(new_root / item['path']) != item['sha256']:
            raise ValueError('New immutable snapshot differs: ' + item['path'])
    # These hooks share signed interfaces across system_server, SystemUI, Jelly and Assistant.
    # A built source tree cannot shed an old hook by swapping vendor inputs alone.
    for name in ('image/home/manifest.json', 'image/home/framework-home.patch', 'image/apply-home-policy.py',
                 'image/jelly/manifest.json', 'image/jelly/selection.patch', 'image/apply-jelly-selection.py'):
        if previous.get(name) != current.get(name):
            raise ValueError('Changed Sidekick platform integration requires a cold build: ' + name)
    verify_camera_checkpoint(previous, current, new_root, source_root)
    # A first install can patch stock Settings. Once installed, don't strand
    # deleted hooks or assets by swapping snapshots under a patched checkout.
    for layer, label in [('fingerprint-enrollment', 'fingerprint'), ('face-enrollment', 'face'),
                         ('credential-setup', 'credential')]:
        manifest = f'image/{layer}/manifest.json'
        if manifest in previous and previous[manifest] != current.get(manifest):
            raise ValueError(f'Changed Settings {label} integration requires a cold build')
    seedvault = 'image/seedvault-setup/manifest.json'
    if seedvault in previous and previous[seedvault] != current.get(seedvault):
        raise ValueError('Changed Seedvault integration requires a cold build')
    emergency = 'image/emergency-dialer/manifest.json'
    if emergency in previous and previous[emergency] != current.get(emergency):
        raise ValueError('Changed TeleService emergency dialer integration requires a cold build')
    incall = 'image/emergency-incall/manifest.json'
    if incall in previous and previous[incall] != current.get(incall):
        raise ValueError('Changed Dialer emergency in-call integration requires a cold build')
    recovery = 'image/recovery/manifest.json'
    if recovery in previous and previous[recovery] != current.get(recovery):
        raise ValueError('Changed recovery branding integration requires a cold build')
    for name in ['resolved-manifest.xml', 'resolved-kernel-manifest.xml', 'kernel-artifacts.json']:
        if not (results / name).is_file():
            raise ValueError('Missing source/kernel checkpoint: ' + name)
    if not (source_root / 'out/combined-lineage_tokay.ninja').is_file():
        raise ValueError('Missing existing tokay build graph')
    kernel = json.loads((results / 'kernel-artifacts.json').read_text())
    checked = 0
    for item in kernel['artifacts']:
        if item['name'] == 'boot.img' or item['name'].endswith('.ko'):
            path = source_root / 'device/google/caimito-kernels/6.1' / item['name']
            if digest(path) != item['sha256']:
                raise ValueError('Kernel checkpoint changed: ' + item['name'])
            checked += 1
    if not checked:
        raise ValueError('Kernel checkpoint has no boot/module artifacts')
    return {
        'checkedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
        'previousSnapshotDigest': old['digest'], 'newSnapshotDigest': new['digest'],
        'sourceAndKernelLocksUnchanged': True, 'kernelArtifactsChecked': checked,
        'compileCachePreserved': True, 'sourceSyncedAgain': False, 'kernelRebuilt': False,
        'changedInputs': sorted(name for name in set(previous) | set(current)
                                if previous.get(name) != current.get(name)),
    }


if __name__ == '__main__':
    results = pathlib.Path('/results')
    report = verify(pathlib.Path('/src/vendor/taku'), pathlib.Path('/taku'), pathlib.Path('/src'), results)
    (results / 'incremental-check.json').write_text(json.dumps(report, indent=2) + '\n')
    print('Locked source/kernel checkpoint verified; updating Taku inputs while preserving compile cache.')
