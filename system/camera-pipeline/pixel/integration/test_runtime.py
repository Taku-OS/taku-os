#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Host fixtures for the Pixel camera's opt-in image payload."""
import json
from pathlib import Path
import runpy
import shutil
import struct
import tempfile
import unittest
from unittest import mock
import zipfile

import runtime


class PixelRuntimeTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.build = self.root / 'build'
        (self.build / 'lib').mkdir(parents=True)
        self.input = self.root / runtime.INPUT
        self.config = self.root / 'calibration.properties'
        self.config.write_text(
            '# operator review note\nmode=lut\nintensity=0\nmodel_rotation=90\n'
            'camera_model_rotation.0=270\ncamera_model_rotation.1=90\n')
        tools = runpy.run_path(str(runtime.SERVICE / 'build-service.py'))
        self.sources = runtime.source_hashes(tools)
        self.write_build()

    def write_build(self):
        elf = struct.pack('<16sHHIQQQIHHHHHH', b'\x7fELF\x02\x01', 3, 183, 1, 0, 0, 0, 0, 64, 0, 0, 0, 0, 0)
        apk = self.build / runtime.APK
        libraries = []
        with zipfile.ZipFile(apk, 'w') as archive:
            for name in ('classes.dex', 'AndroidManifest.xml', 'resources.arsc',
                         'assets/segmentation_graph.binarypb',
                         'assets/selfiesegmentation_mlkit-256x256-2021_01_19-v1215.f16.tflite'):
                archive.writestr(name, b'fixture')
            for name in runtime.NATIVES:
                data = elf + name.encode()
                relative = 'lib/' + name
                (self.build / relative).write_bytes(data)
                archive.writestr('lib/arm64-v8a/' + name, data)
                libraries.append({'file': relative, 'sha256': runtime.sha(data)})
        self.receipt = {'schemaVersion': 1, 'engine': 'mlkit-selfie-stream',
                        'output': {'file': runtime.APK, 'sha256': runtime.digest(apk)},
                        'nativeLibraries': libraries,
                        'sources': [{'path': name, 'sha256': sha} for name, sha in self.sources.items()]}
        self.save_receipt()

    def save_receipt(self):
        (self.build / 'build-manifest.json').write_text(json.dumps(self.receipt))

    def stage(self):
        runtime.stage(self.build, self.config, self.input)

    def test_default_image_has_no_optional_inputs(self):
        self.assertEqual(runtime.snapshot_paths(self.root), [])
        self.assertIsNone(runtime.verify_image(self.root, self.root / 'product'))

    def test_mlkit_hashes_ignore_only_generated_paths_inside_the_project(self):
        checkout = (self.build / '.gradle' / 'checkout').resolve()
        service = checkout / runtime.SERVICE.relative_to(runtime.ROOT)
        service.mkdir(parents=True)
        for name in ('build-service.py', 'runtime-build.py', 'fetch-dependencies.py', 'mlkit-dependencies.lock.json'):
            shutil.copyfile(runtime.SERVICE / name, service / name)
        for name in ('settings.gradle', 'src/main/Tracked.java', 'build/output.apk', '.gradle/cache'):
            path = service / 'mlkit-runtime' / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(name)
        with mock.patch.multiple(runtime, ROOT=checkout, SERVICE=service):
            hashes = runtime.source_hashes({'lut_sources': lambda: []})
        mlkit = (service / 'mlkit-runtime').relative_to(checkout).as_posix() + '/'
        self.assertEqual({name for name in hashes if name.startswith(mlkit)},
                         {mlkit + 'settings.gradle', mlkit + 'src/main/Tracked.java'})

    def test_default_integration_accepts_unrelated_framework_changes(self):
        framework = self.build / 'frameworks/av/services/camera/libcameraservice'
        framework.mkdir(parents=True)
        (framework / 'CameraService.cpp').write_text('// A different camera baseline\n')
        for verify_only in (False, True):
            with self.subTest(verify_only=verify_only):
                report = runtime.integrate(self.root, self.build, verify_only=verify_only)
                self.assertIsNone(report['profile'])
                self.assertEqual(report['framework']['state'], 'disabled')

    def test_default_integration_rejects_camera_residue(self):
        framework = Path('frameworks/av/services/camera/libcameraservice')
        for relative, content in (
            (runtime.VENDOR / 'Android.bp', 'camera vendor overlay'),
            (framework / 'utils/TakuPixelCamera.cpp', 'stale camera source'),
            (framework / 'CameraService.cpp', 'taku_pixel::attachBridge(cameraService);'),
        ):
            with self.subTest(path=relative), tempfile.TemporaryDirectory(dir=self.build) as temporary:
                build = Path(temporary)
                path = build / relative
                path.parent.mkdir(parents=True)
                path.write_text(content)
                with self.assertRaisesRegex(SystemExit, 'requires a clean source checkout'):
                    runtime.integrate(self.root, build, verify_only=False)

    def test_staging_and_image_verify_exact_payload_files(self):
        self.stage()
        inputs = runtime.snapshot_paths(self.root)
        self.assertEqual({Path(name).name for name in inputs},
                         {runtime.APK, *runtime.NATIVES, 'config.properties', runtime.MANIFEST})
        self.assertNotIn('operator', (self.input / 'config.properties').read_text())
        product = self.root / 'product'
        system_ext = product / 'system_ext'
        sources = runtime.vendor_files(self.root, inputs)
        for name, relative in runtime.INSTALL.items():
            installed = system_ext / relative
            installed.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(sources[name], installed)
        properties = system_ext / 'etc/build.prop'
        properties.write_text('ro.taku.camera.bridge=' + runtime.PROFILE + '\n')
        cameraserver = product / 'system/bin/cameraserver'
        cameraserver.parent.mkdir(parents=True)
        cameraserver.write_bytes(b'\x7fELFtaku-pixel\x00')
        policy = system_ext / 'etc/selinux/system_ext_sepolicy.cil'
        policy.parent.mkdir(parents=True)
        declarations = [
            '(type taku_camera_effect)',
            '(type taku_camera_effect_data_file)',
            '(typetransition init system_data_file dir "taku-camera-effect" taku_camera_effect_data_file)',
        ]
        for suffix, (role, _) in runtime.RELAY_DIRECTORIES.items():
            label = 'taku_meeting_relay_' + role
            parent = 'taku_meeting_relay_dir' if suffix else 'system_data_file'
            name = Path(runtime.RELAY_ROOT + suffix).name
            declarations += [f'(type {label})', f'(typetransition init {parent} dir "{name}" {label})']
        policy.write_text('\n'.join(declarations) + '\n')
        shutil.copyfile(runtime.HERE.parent / 'policy/file_contexts',
                        policy.with_name('system_ext_file_contexts'))
        runtime.verify_image(self.root, product)
        policy.write_text('\n'.join(declarations[:-1]) + '\n')
        with self.assertRaisesRegex(SystemExit, 'Missing Pixel meeting relay SELinux transition'):
            runtime.verify_image(self.root, product)
        policy.write_text('(type taku_camera_effect)\n')
        with self.assertRaisesRegex(SystemExit, 'SELinux type'):
            runtime.verify_image(self.root, product)
        properties.write_text('ro.taku.camera.bridge=unexpected\n')
        with self.assertRaisesRegex(SystemExit, 'boot profile'):
            runtime.verify_image(self.root, product)
        with self.assertRaisesRegex(SystemExit, 'already exists'):
            self.stage()

    def test_changed_source_and_artifact_are_refused_before_staging(self):
        self.receipt['sources'][0]['sha256'] = '0' * 64
        self.save_receipt()
        with self.assertRaisesRegex(SystemExit, 'current runtime source'):
            self.stage()
        self.assertFalse(self.input.exists())
        self.write_build()
        (self.build / 'lib' / runtime.NATIVES[0]).write_bytes(b'other')
        with self.assertRaisesRegex(SystemExit, 'artifact changed'):
            self.stage()
        self.assertFalse(self.input.exists())

    def test_missing_camera_rotation_and_unexpected_values_are_refused(self):
        self.config.write_text(self.config.read_text().replace('camera_model_rotation.1=90\n', ''))
        with self.assertRaisesRegex(SystemExit, 'two-camera rotation'):
            self.stage()
        self.assertFalse(self.input.exists())
        self.config.write_text(self.config.read_text() + 'outside_file=/fake/input\n')
        with self.assertRaisesRegex(SystemExit, 'Unexpected Pixel camera configuration'):
            self.stage()
        self.assertFalse(self.input.exists())

    def test_snapshot_rejects_links_undeclared_files_and_changed_payload(self):
        self.stage()
        extra = self.input / 'extra'
        extra.touch()
        with self.assertRaisesRegex(SystemExit, 'file set'):
            runtime.snapshot_paths(self.root)
        extra.unlink()
        payload = self.input / runtime.NATIVES[0]
        payload.unlink()
        payload.symlink_to(self.build / 'lib' / payload.name)
        with self.assertRaisesRegex(SystemExit, 'input link'):
            runtime.snapshot_paths(self.root)
        payload.unlink()
        payload.write_bytes(b'changed')
        with self.assertRaisesRegex(SystemExit, 'payload differs'):
            runtime.snapshot_paths(self.root)


if __name__ == '__main__':
    unittest.main()
