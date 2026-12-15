#!/usr/bin/env python3
"""FlClash JNI must ship read-only beside the upstream-signed system APK.

A clean Android 17 flash otherwise crashes FlClash on launch: the system app is
never extracted and Flutter's writable app_lib fallback is refused (W^X).
"""
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import stat
import struct
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('flclash_rom', ROOT / 'adapters/network-client/prepare-rom.py')
rom = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rom)
LOCK = json.loads((ROOT / 'adapters/network-client/rom-jni-lock.json').read_text())
APK_ENTRY = 'SYSTEM_EXT/app/TakuPersonalProxy/TakuPersonalProxy.apk'


def elf_fixture(executable=False, tag=b''):
    raw = bytearray(400)
    raw[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HH', raw, 16, 3, 183)
    struct.pack_into('<Q', raw, 32, 64)
    struct.pack_into('<HH', raw, 54, 56, 3 if executable else 2)
    struct.pack_into('<IIQQQQQQ', raw, 64, 1, 5, 0, 0, 0, 400, 400, 16384)
    struct.pack_into('<IIQQQQQQ', raw, 120, 2, 4, 256, 256, 0, 48, 48, 8)
    if executable:
        struct.pack_into('<IIQQQQQQ', raw, 176, 3, 4, 320, 320, 0, 1, 1, 1)
    struct.pack_into('<QQQQQQ', raw, 256, 5, 320, 10, 1, 0, 0)
    raw[380:380 + len(tag)] = tag
    return bytes(raw)


class CommittedLock(unittest.TestCase):
    def test_lock_matches_pinned_apk(self):
        asset = rom.pinned_apk(ROOT)
        self.assertEqual((asset['path'], asset['sha256'], asset['bytes']),
                         (LOCK['apk'], LOCK['apkSha256'], LOCK['apkBytes']))

    def test_blueprint_is_generated_from_lock(self):
        self.assertEqual((ROOT / 'adapters/network-client/Android.bp').read_text(), rom.blueprint(LOCK))

    def test_system_app_requires_every_native_module(self):
        text = (ROOT / 'Android.bp').read_text()
        module = re.search(r'android_app_import \{\n    name: "TakuPersonalProxy",.*?\n\}', text, re.S).group(0)
        required = re.search(r'required: \[(.*?)\]', module, re.S).group(1)
        self.assertEqual(sorted(re.findall(r'"([^"]+)"', required)), rom.required_modules(LOCK))

    def test_native_dir_points_at_read_only_libraries(self):
        links = {l['path']: l['target'] for l in LOCK['jniSymlinks']}
        self.assertEqual(links['SYSTEM_EXT/app/TakuPersonalProxy/lib/arm64'], '/system_ext/lib64/taku-flclash')
        names = {Path(i['apkEntry']).name for i in LOCK['jni']}
        self.assertTrue({'libflutter.so', 'libapp.so', 'libclash.so'} <= names)
        for item in LOCK['jni']:
            self.assertTrue(item['apkEntry'].startswith('lib/arm64-v8a/'))
            self.assertGreaterEqual(item['loadAlignment'], 16384)
            folder = 'bin' if item['executable'] else 'lib64'
            self.assertEqual(item['installPath'], f'SYSTEM_EXT/{folder}/taku-flclash/' + Path(item['path']).name)
            if item['executable']:
                self.assertEqual(links['SYSTEM_EXT/lib64/taku-flclash/' + Path(item['path']).name],
                                 '/' + item['installPath'].replace('SYSTEM_EXT/', 'system_ext/', 1))


class Fixture(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.natives = {'lib/arm64-v8a/libflutter.so': elf_fixture(tag=b'flutter'),
                        'lib/arm64-v8a/libapp.so': elf_fixture(tag=b'app'),
                        'lib/arm64-v8a/libtrampoline.so': elf_fixture(executable=True)}
        self.apk_path = 'adapters/network-client/downloads/FlClash-0.0.0-android-arm64-v8a.apk'
        apk = self.root / self.apk_path
        apk.parent.mkdir(parents=True)
        with zipfile.ZipFile(apk, 'w', zipfile.ZIP_DEFLATED) as archive:
            archive.writestr('AndroidManifest.xml', b'fixture')
            for name, raw in self.natives.items():
                archive.writestr(name, raw)
        self.apk = apk.read_bytes()
        (self.root / 'image').mkdir()
        (self.root / 'image/runtime-assets.lock.json').write_text(json.dumps({'assets': [
            {'path': self.apk_path, 'sha256': hashlib.sha256(self.apk).hexdigest(), 'bytes': len(self.apk)}]}))
        self.lock = rom.build_lock(self.root)

    def test_stage_extracts_verified_bytes_and_modes(self):
        rom.stage(self.root, self.lock)
        for item in self.lock['jni']:
            path = self.root / item['path']
            self.assertEqual(path.read_bytes(), self.natives[item['apkEntry']])
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o755 if item['executable'] else 0o644)
        rom.validate_inputs(self.root, self.lock)

    def test_validate_rejects_drift_extras_and_missing(self):
        rom.stage(self.root, self.lock)
        staged = self.root / rom.STAGE
        (staged / 'libflutter.so').write_bytes(elf_fixture(tag=b'changed'))
        with self.assertRaisesRegex(ValueError, 'bytes differ'):
            rom.validate_inputs(self.root, self.lock)
        rom.stage(self.root, self.lock)
        (staged / 'libextra.so').write_bytes(b'x')
        with self.assertRaisesRegex(ValueError, 'native set differs'):
            rom.validate_inputs(self.root, self.lock)
        rom.stage(self.root, self.lock)
        self.assertFalse((staged / 'libextra.so').exists())
        (staged / 'libapp.so').unlink()
        with self.assertRaisesRegex(ValueError, 'native set differs'):
            rom.validate_inputs(self.root, self.lock)

    def test_stage_refuses_unpinned_apk(self):
        (self.root / self.apk_path).write_bytes(b'other')
        with self.assertRaisesRegex(ValueError, 'missing or changed'):
            rom.stage(self.root, self.lock)

    def target_files(self, drop=(), links=None, modes=None, natives=None):
        out = self.root / 'target-files.zip'
        links = {l['path']: l['target'] for l in self.lock['jniSymlinks']} if links is None else links
        config = []
        with zipfile.ZipFile(out, 'w') as archive:
            archive.writestr(APK_ENTRY, self.apk)
            for item in self.lock['jni']:
                path = item['installPath']
                if path in drop:
                    continue
                archive.writestr(path, (natives or {}).get(path, self.natives[item['apkEntry']]))
                mode = (modes or {}).get(path, '0755' if item['executable'] else '0644')
                config.append(f"system_ext/{path.removeprefix('SYSTEM_EXT/')} 0 {'2000' if item['executable'] else '0'} {mode}")
            for path, target in links.items():
                if path in drop:
                    continue
                info = zipfile.ZipInfo(path)
                info.external_attr = (stat.S_IFLNK | 0o777) << 16
                archive.writestr(info, target)
            archive.writestr('META/system_ext_filesystem_config.txt', '\n'.join(config) + '\n')
        return zipfile.ZipFile(out)

    def test_target_files_accepts_read_only_install(self):
        with self.target_files() as archive:
            report = rom.verify_target_files(archive, self.lock)
        self.assertEqual(report['symlinks']['app/TakuPersonalProxy/lib/arm64'], '/system_ext/lib64/taku-flclash')
        self.assertIn('lib64/taku-flclash/libflutter.so', report['natives'])
        self.assertIn('bin/taku-flclash/libtrampoline.so', report['natives'])

    def test_target_files_rejects_the_reported_bug(self):
        # The broken image: only the APK, no lib/arm64 beside it.
        everything = [i['installPath'] for i in self.lock['jni']] + [l['path'] for l in self.lock['jniSymlinks']]
        with self.target_files(drop=everything) as archive, self.assertRaisesRegex(ValueError, 'native set differs'):
            rom.verify_target_files(archive, self.lock)
        with self.target_files(drop=['SYSTEM_EXT/app/TakuPersonalProxy/lib/arm64']) as archive, \
                self.assertRaisesRegex(ValueError, 'native set differs'):
            rom.verify_target_files(archive, self.lock)

    def test_target_files_rejects_wrong_link_bytes_or_mode(self):
        links = {l['path']: l['target'] for l in self.lock['jniSymlinks']}
        links['SYSTEM_EXT/app/TakuPersonalProxy/lib/arm64'] = '/data/local/tmp/override'
        with self.target_files(links=links) as archive, self.assertRaisesRegex(ValueError, 'symlink differs'):
            rom.verify_target_files(archive, self.lock)
        flutter = 'SYSTEM_EXT/lib64/taku-flclash/libflutter.so'
        with self.target_files(natives={flutter: elf_fixture(tag=b'other')}) as archive, \
                self.assertRaisesRegex(ValueError, 'bytes differ'):
            rom.verify_target_files(archive, self.lock)
        with self.target_files(modes={flutter: '0666'}) as archive, self.assertRaisesRegex(ValueError, 'mode differs'):
            rom.verify_target_files(archive, self.lock)


if __name__ == '__main__':
    unittest.main()
