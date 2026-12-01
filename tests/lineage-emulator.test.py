#!/usr/bin/env python3
"""Image identity and AVD isolation checks; these never run adb or an emulator."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import tempfile
import unittest
import zipfile

CODE = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'image/emulator/start.py'))
FILES = ('system-qemu.img', 'vendor-qemu.img', 'ramdisk-qemu.img', 'kernel-ranchu',
         'userdata.img', 'encryptionkey.img', 'advancedFeatures.ini', 'kernel_cmdline.txt', 'build.prop')


class EmulatorIsolation(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / 'images').mkdir()
        records = []
        for name in FILES:
            raw = name.encode()
            (self.root / 'images' / name).write_bytes(raw)
            records.append({'path': name, 'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()})
        (self.root / 'images.json').write_text(json.dumps({
            'schema': 'taku.emulator-images/1', 'abi': 'arm64-v8a', 'files': records}))

    def test_tampered_image_rejected(self):
        CODE['verify_images'](self.root)
        (self.root / 'images/system-qemu.img').write_text('another platform')
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_missing_image_rejected(self):
        (self.root / 'images/kernel-ranchu').unlink()
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_sdk_aliases_resolve_verified_images(self):
        CODE['sdk_names'](self.root / 'images')
        self.assertEqual((self.root / 'images/system.img').resolve(), (self.root / 'images/system-qemu.img').resolve())
        CODE['verify_images'](self.root)

    def test_foreign_sdk_alias_untouched(self):
        alias = self.root / 'images/system.img'
        alias.write_text('another image')
        with self.assertRaises(ValueError):
            CODE['sdk_names'](self.root / 'images')
        self.assertEqual(alias.read_text(), 'another image')

    def test_existing_foreign_avd_untouched(self):
        home = self.root / 'avds'
        home.mkdir()
        old = home / 'Existing.ini'
        old.write_text('foreign configuration')
        with self.assertRaises(ValueError):
            CODE['prepare_avd'](home, 'Existing', self.root, 'hash')
        self.assertEqual(old.read_text(), 'foreign configuration')
        self.assertFalse((home / 'Existing.avd').exists())

    def test_restart_keeps_data_but_image_change_rejected(self):
        home = self.root / 'avds'
        avd = CODE['prepare_avd'](home, 'New', self.root, 'hash')
        data = avd / 'userdata-qemu.img'
        data.write_text('user data')
        CODE['prepare_avd'](home, 'New', self.root, 'hash')
        with self.assertRaises(ValueError):
            CODE['prepare_avd'](home, 'New', self.root, 'new hash')
        self.assertEqual(data.read_text(), 'user data')
        self.assertIn('hw.gpu.mode=host', (avd / 'config.ini').read_text())
        self.assertIn('hw.cpu.arch=arm64', (avd / 'config.ini').read_text())

    def write_receipt(self, abi):
        receipt = json.loads((self.root / 'images.json').read_text())
        receipt['abi'] = abi
        (self.root / 'images.json').write_text(json.dumps(receipt))

    def test_x86_64_receipt_creates_x86_64_avd(self):
        self.write_receipt('x86_64')
        digest, abi = CODE['verify_images'](self.root)
        self.assertEqual(abi, 'x86_64')
        avd = CODE['prepare_avd'](self.root / 'avds', 'X86', self.root, digest, abi)
        config = (avd / 'config.ini').read_text()
        self.assertIn('abi.type=x86_64\n', config)
        self.assertIn('hw.cpu.arch=x86_64\n', config)

    def test_unknown_abi_rejected(self):
        self.write_receipt('riscv64')
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_hard_link_alias_accepted(self):
        images = self.root / 'images'
        for alias, original in (('system.img', 'system-qemu.img'), ('vendor.img', 'vendor-qemu.img'),
                                ('ramdisk.img', 'ramdisk-qemu.img')):
            os.link(images / original, images / alias)
        CODE['sdk_names'](images)
        CODE['verify_images'](self.root)


class EmulatorAbi(unittest.TestCase):
    ABI = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'image/emulator/verify-abi.py'))

    def product(self, libraries, installed=()):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        apk = root / self.ABI['AGENT']
        apk.parent.mkdir(parents=True)
        with zipfile.ZipFile(apk, 'w') as archive:
            for name, machine in libraries.items():
                archive.writestr(name, b'\x7fELF\x02\x01\x01' + bytes(11) + machine.to_bytes(2, 'little'))
        for name in installed:
            target = root / self.ABI['ARM64_ONLY'][name]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b'arm64')
        return root

    def test_x86_64_agent_and_omissions_accepted(self):
        root = self.product({'lib/x86_64/libhermes.so': 0x3E, 'lib/arm64-v8a/libhermes.so': 0xB7})
        result = self.ABI['verify'](root, 'x86_64', list(self.ABI['ARM64_ONLY']))
        self.assertEqual(result['agentLibraries'], 1)

    def test_arm64_only_agent_rejected_on_x86_64(self):
        root = self.product({'lib/arm64-v8a/libhermes.so': 0xB7})
        with self.assertRaisesRegex(ValueError, 'lacks x86_64'):
            self.ABI['verify'](root, 'x86_64', [])

    def test_mislabelled_library_rejected(self):
        root = self.product({'lib/x86_64/libhermes.so': 0xB7})
        with self.assertRaisesRegex(ValueError, 'wrong machine'):
            self.ABI['verify'](root, 'x86_64', [])

    def test_installed_arm64_module_rejected(self):
        root = self.product({'lib/x86_64/libhermes.so': 0x3E}, installed=('taku-magpie-runtime',))
        with self.assertRaisesRegex(ValueError, 'taku-magpie-runtime'):
            self.ABI['verify'](root, 'x86_64', ['taku-magpie-runtime'])


if __name__ == '__main__':
    unittest.main()
