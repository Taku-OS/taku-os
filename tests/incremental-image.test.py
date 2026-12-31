#!/usr/bin/env python3
"""Checkpoint failure gates with synthetic files; never a ROM or device acceptance."""
import hashlib
import importlib.util
import json
import pathlib
import runpy
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('incremental', ROOT / 'image/check-incremental.py')
incremental = importlib.util.module_from_spec(spec)
spec.loader.exec_module(incremental)


class Checkpoint(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.old, self.new, self.source, self.results = [self.root / x for x in ('old', 'new', 'source', 'results')]
        for path in (self.old, self.new, self.source, self.results):
            path.mkdir()
        pinned = ['image/source-lock.json', 'image/kernel-source-lock.json', 'image/manifests/platform.xml',
                  'image/manifests/devices.xml', 'image/manifests/kernel.xml', 'image/build-kernel.sh',
                  'image/install-kernel.py']
        for base in (self.old, self.new):
            records = []
            for name in pinned + ['system/assistant/source.java']:
                p = base / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text('locked fixture' if name in pinned else str(base))
                records.append({'path': name, 'sha256': incremental.digest(p)})
            (base / 'input-manifest.json').write_text(json.dumps({'digest': base.name, 'files': records}))
        graph = self.source / 'out/combined-lineage_tokay.ninja'
        graph.parent.mkdir(); graph.write_text('fixture graph')
        kernel = self.source / 'device/google/caimito-kernels/6.1/boot.img'
        kernel.parent.mkdir(parents=True); kernel.write_bytes(b'fixture boot')
        (self.results / 'kernel-artifacts.json').write_text(json.dumps({'artifacts': [{'name': 'boot.img', 'sha256': incremental.digest(kernel)}]}))
        for name in ('resolved-manifest.xml', 'resolved-kernel-manifest.xml'):
            (self.results / name).write_text('fixture manifest')

    def verify(self):
        return incremental.verify(self.old, self.new, self.source, self.results)

    def record(self, base, name, content):
        path = base / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        manifest_path = base / 'input-manifest.json'
        manifest = json.loads(manifest_path.read_text())
        manifest['files'] = [item for item in manifest['files'] if item['path'] != str(name)]
        manifest['files'].append({'path': str(name), 'sha256': incremental.digest(path)})
        manifest_path.write_text(json.dumps(manifest))

    def test_sidekick_checkpoint_requires_matching_framework_and_jelly(self):
        for path in ('image/home/manifest.json', 'image/home/framework-home.patch', 'image/apply-home-policy.py',
                     'image/jelly/manifest.json', 'image/jelly/selection.patch', 'image/apply-jelly-selection.py'):
            with self.subTest(path=path):
                self.record(self.new, path, b'v2')
                with self.assertRaisesRegex(ValueError, 'Sidekick.*cold build'):
                    self.verify()
                self.record(self.old, path, b'v1')
                with self.assertRaisesRegex(ValueError, 'Sidekick.*cold build'):
                    self.verify()
                self.record(self.old, path, b'v2')
                self.verify()

    def test_release_ime_overlay_keeps_snapshot_sealed(self):
        ime = runpy.run_path(str(ROOT / 'image/ime_signer.py'))
        resume = runpy.run_path(str(ROOT / 'image/resume-check.py'))['verify']
        self.old = self.source / 'vendor/taku'
        self.old.mkdir(parents=True)
        shutil.copytree(self.new, self.old, dirs_exist_ok=True)
        rel = 'system/assistant/res/values/ime_replies.xml'
        for tree in (self.old, self.new):
            self.record(tree, rel, (ROOT / rel).read_bytes())
        ime['apply_to_source'](self.source, 'a' * 64, self.results)
        resume(self.old, self.new, self.source, self.results)
        self.verify()
        (self.old / rel).write_text('unexpected edit')
        with self.assertRaisesRegex(SystemExit, 'Integrated input changed'):
            resume(self.old, self.new, self.source, self.results)
        with self.assertRaisesRegex(ValueError, 'Existing integrated input drifted'):
            self.verify()

    def camera_checkpoint(self, previously_enabled=True):
        adapter_path = incremental.CAMERA_ADAPTER
        adapter = runpy.run_path(str(ROOT / adapter_path))
        framework = self.source / 'frameworks/av'
        relative = adapter['CAMERA_SERVICE'] / 'CameraService.cpp'
        original = framework / relative
        original.parent.mkdir(parents=True)
        original.write_bytes(b'original\n')
        git = ['git', '-C', str(framework), '-c', 'core.hooksPath=/dev/null']
        subprocess.run(git + ['init', '-q', '--template='], check=True)
        subprocess.run(git + ['add', str(relative)], check=True)
        subprocess.run(git + ['-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
                              'commit', '-qm', 'baseline', '--no-gpg-sign'], check=True)
        head = subprocess.check_output(git + ['rev-parse', 'HEAD'], text=True).strip()
        patch_path = adapter_path.with_name('pixel-camera-framework.patch')
        patch = (f'diff --git a/{relative} b/{relative}\n'
                 f'--- a/{relative}\n+++ b/{relative}\n'
                 '@@ -1 +1 @@\n-original\n+patched\n').encode()
        patched = b'patched\n'
        overlays = {source.relative_to(ROOT): b'overlay fixture\n'
                    for source in adapter['overlays']().values()}
        lock = {'commit': head, 'patchSha256': hashlib.sha256(patch).hexdigest(),
                'files': [{'path': str(relative), 'beforeSha256': incremental.digest(original),
                           'afterSha256': hashlib.sha256(patched).hexdigest()}]}
        for base in (self.old, self.new):
            self.record(base, adapter_path, (ROOT / adapter_path).read_bytes())
            self.record(base, patch_path, patch)
            self.record(base, adapter_path.with_name('upstream-lock.json'), json.dumps(lock).encode())
            for name, content in overlays.items():
                self.record(base, name, content)
        self.record(self.new, incremental.CAMERA_MANIFEST, b'new runtime receipt')
        if previously_enabled:
            self.record(self.old, incremental.CAMERA_MANIFEST, b'previous runtime receipt')
            original.write_bytes(patched)
            for name, source in adapter['overlays']().items():
                destination = framework / adapter['DESTINATION'] / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(overlays[source.relative_to(ROOT)])
        return framework / adapter['DESTINATION'], patch_path

    def test_fingerprint_layer_can_be_added_and_reused_but_not_removed_or_changed_in_place(self):
        self.check_settings_layer('fingerprint-enrollment', 'fingerprint')

    def test_face_layer_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('face-enrollment', 'face')

    def test_credential_layer_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('credential-setup', 'credential')

    def test_seedvault_layer_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('seedvault-setup', 'Seedvault')

    def test_emergency_dialer_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('emergency-dialer', 'TeleService emergency dialer')

    def test_emergency_incall_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('emergency-incall', 'Dialer emergency in-call')

    def test_recovery_branding_requires_cold_build_on_change_or_removal(self):
        self.check_settings_layer('recovery', 'recovery branding')

    def check_settings_layer(self, layer, label):
        name = f'image/{layer}/manifest.json'
        self.record(self.new, name, b'first integration')
        self.verify()
        self.record(self.old, name, b'first integration')
        self.verify()
        self.record(self.new, name, b'changed integration')
        with self.assertRaisesRegex(ValueError, label + ' integration requires a cold build'):
            self.verify()
        index = self.new / 'input-manifest.json'
        manifest = json.loads(index.read_text())
        manifest['files'] = [item for item in manifest['files'] if item['path'] != name]
        index.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, label + ' integration requires a cold build'):
            self.verify()

    def test_taku_source_update_preserves_checkpoint(self):
        result = self.verify()
        self.assertTrue(result['compileCachePreserved'])
        self.assertFalse(result['kernelRebuilt'])
        self.assertEqual(result['changedInputs'], ['system/assistant/source.java'])

    def test_changed_platform_lock_rejected(self):
        manifest = self.new / 'input-manifest.json'
        data = json.loads(manifest.read_text())
        data['files'][0]['sha256'] = '0' * 64
        manifest.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, 'same platform/kernel lock'):
            self.verify()

    def test_integrated_source_drift_rejected(self):
        (self.old / 'system/assistant/source.java').write_text('unexpected update')
        with self.assertRaisesRegex(ValueError, 'input drifted'):
            self.verify()

    def test_new_snapshot_drift_rejected(self):
        (self.new / 'system/assistant/source.java').write_text('unexpected update')
        with self.assertRaisesRegex(ValueError, 'immutable snapshot differs'):
            self.verify()

    def test_missing_cache_rejected(self):
        (self.source / 'out/combined-lineage_tokay.ninja').unlink()
        with self.assertRaisesRegex(ValueError, 'build graph'):
            self.verify()

    def test_changed_kernel_rejected(self):
        (self.source / 'device/google/caimito-kernels/6.1/boot.img').write_bytes(b'unexpected kernel')
        with self.assertRaisesRegex(ValueError, 'Kernel checkpoint changed'):
            self.verify()

    def test_camera_runtime_update_preserves_checkpoint(self):
        self.camera_checkpoint()
        self.assertIn(incremental.CAMERA_MANIFEST, self.verify()['changedInputs'])

    def test_camera_enable_accepts_a_clean_checkpoint(self):
        self.camera_checkpoint(previously_enabled=False)
        self.assertTrue(self.verify()['compileCachePreserved'])

    def test_changed_camera_framework_inputs_require_cold_build(self):
        _, patch = self.camera_checkpoint()
        bridge = pathlib.Path('system/camera-pipeline/ai-effect/native/TakuAiBridge.cpp')
        for name in (patch, bridge):
            with self.subTest(name=name):
                original = (self.new / name).read_bytes()
                self.record(self.new, name, b'changed camera input')
                with self.assertRaisesRegex(ValueError, f'requires a cold build: {name}'):
                    self.verify()
                self.record(self.new, name, original)

    def test_dirty_camera_framework_overlay_is_preserved(self):
        destination, _ = self.camera_checkpoint()
        source = destination / 'TakuAiBridge.cpp'
        source.write_bytes(b'dirty framework overlay')
        with self.assertRaisesRegex(ValueError, 'requires a cold build: Existing integration input differs'):
            self.verify()
        self.assertEqual(source.read_bytes(), b'dirty framework overlay')

    def test_disabling_camera_bridge_requires_cold_build(self):
        self.record(self.old, incremental.CAMERA_MANIFEST, b'previous runtime receipt')
        with self.assertRaisesRegex(ValueError, 'Disabling the Pixel camera bridge requires a cold build'):
            self.verify()

    def test_default_build_accepts_camera_source_changes(self):
        path = incremental.CAMERA_ADAPTER.with_name('pixel-camera-framework.patch')
        self.record(self.old, path, b'previous patch')
        self.record(self.new, path, b'new patch')
        self.assertIn(str(path), self.verify()['changedInputs'])


if __name__ == '__main__':
    unittest.main()
