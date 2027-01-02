#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline checks for NSH GenUI ROM inputs (nsh.aar staging and locked libtaku_nsh_compiler.so)."""
from __future__ import annotations

import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import shutil
import stat
import struct
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
_spec = importlib.util.spec_from_file_location('nsh_genui_prepare_rom', ROOT / 'system/nsh-genui/prepare-rom.py')
rom = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(rom)


def elf_fixture(*, machine: int = 183, align: int = 16384, executable: bool = False, tag: bytes = b'nsh') -> bytes:
    raw = bytearray(400)
    raw[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HH', raw, 16, 3, machine)
    struct.pack_into('<Q', raw, 32, 64)
    struct.pack_into('<HH', raw, 54, 56, 3 if executable else 2)
    struct.pack_into('<IIQQQQQQ', raw, 64, 1, 5, 0, 0, 0, 400, 400, align)
    struct.pack_into('<IIQQQQQQ', raw, 120, 2, 4, 256, 256, 0, 48, 48, 8)
    if executable:
        struct.pack_into('<IIQQQQQQ', raw, 176, 3, 4, 320, 320, 0, 1, 1, 1)
    struct.pack_into('<QQQQQQ', raw, 256, 5, 320, 10, 1, 0, 0)
    raw[380:380 + len(tag)] = tag
    return bytes(raw)


def aar_fixture() -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as aar:
        aar.writestr('classes.jar', b'PK\x05\x06' + b'\x00' * 18)
        aar.writestr('jni/arm64-v8a/libnsh.so', elf_fixture(tag=b'rt'))
    return buf.getvalue()


def outer_zip_fixture(aar_bytes: bytes, entry_name: str = 'nsh-embed-android/nsh.aar') -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as outer:
        outer.writestr(entry_name, aar_bytes)
    return buf.getvalue()


class CommittedNshLockTest(unittest.TestCase):
    def test_compiler_sources_and_versions_match_runtime_assets_lock(self):
        report = rom.validate_compiler_source_inputs(ROOT)
        self.assertGreaterEqual(report['compilerSources'], 4)
        self.assertEqual(report['nshVersion'], rom.expected_nsh_version(ROOT))
        self.assertRegex(report['nshGitRevision'], r'^[0-9a-f]{40}$')

    def test_runtime_assets_lock_pins_both_nsh_archive_and_compiler(self):
        assets = rom.load_assets(ROOT)
        z = rom.pinned_zip(assets)
        c = rom.pinned_compiler(assets)
        self.assertRegex(z['aarSha256'], r'^[0-9a-f]{64}$')
        self.assertGreater(z['aarBytes'], 0)
        self.assertRegex(c['sha256'], r'^[0-9a-f]{64}$')
        self.assertGreater(c['bytes'], 0)
        self.assertEqual(c['abi'], 'arm64-v8a')
        self.assertGreaterEqual(c['loadAlignment'], 16384)
        self.assertTrue(c['url'].startswith('https://github.com/Taku-OS/taku-os/releases/download/'))
        self.assertEqual(c['githubRelease']['repo'], 'Taku-OS/taku-os')

    def test_soong_manifest_jni_embedding_and_x86_64_exclusion_contract(self):
        bp = (ROOT / 'system/nsh-genui/Android.bp').read_text(encoding='utf-8')
        app_match = re.search(r'android_app\s*\{(.*?)\n\}', bp, re.S)
        self.assertIsNotNone(app_match)
        app_block = app_match.group(1)
        self.assertRegex(app_block, r'(?m)^\s*dont_merge_manifests:\s*true\s*,')
        self.assertRegex(app_block, r'(?m)^\s*use_embedded_native_libs:\s*true\s*,')
        aar_match = re.search(r'android_library_import\s*\{(.*?)\n\}', bp, re.S)
        self.assertIsNotNone(aar_match)
        self.assertRegex(aar_match.group(1), r'(?m)^\s*extract_jni:\s*true\s*,')

        manifest = (ROOT / 'system/nsh-genui/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertNotRegex(manifest, r'extractNativeLibs\s*=\s*"true"')

        emu_x86 = (ROOT / 'image/emulator/lineage_taku_emu_x86_64.mk').read_text(encoding='utf-8')
        self.assertRegex(emu_x86, r'(?m)^\s*PRODUCT_SOURCE_ROOT_DIRS\s*\+=.*-vendor/taku/system/nsh-genui\b')

        build_sh = (ROOT / 'system/nsh-genui/compiler-jni/build-compiler.sh').read_text(encoding='utf-8')
        self.assertIn('--locked', build_sh)

        workflow = (ROOT / '.github/workflows/build-nsh-compiler.yml').read_text(encoding='utf-8')
        self.assertIn('git diff --exit-code -- system/nsh-genui/compiler-jni', workflow)
        self.assertIn('--latest=false', workflow)


class SyntheticNshStagingTest(unittest.TestCase):
    LOCK_REV = 'b799cb02bf7b01ffec81b2d2df6b42fee56f9b74'

    def _cargo_lock(self, *, pinned: bool = True) -> str:
        src = f'source = "git+https://github.com/longbridge/nsh?tag=v0.10.1#{self.LOCK_REV}"\n' if pinned else ''
        blocks = ['version = 4\n']
        for name in ('nsh-base', 'nsh-bundler', 'nsh-core'):
            blocks.append(f'[[package]]\nname = "{name}"\nversion = "0.10.1"\n{src}')
        return '\n'.join(blocks)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        shutil.copy2(ROOT / 'system/ai/rom_formats.py', self._prep('system/ai/rom_formats.py'))
        self._write(rom.TOOLCHAIN_PATH, 'const val NSH_VERSION = "0.10.1"\n')
        self._write(rom.CARGO_TOML_PATH, 'nsh-bundler = { git = "https://github.com/longbridge/nsh", tag = "v0.10.1" }\n')
        self._write('system/nsh-genui/compiler-jni/Cargo.lock', self._cargo_lock(pinned=True))
        self._write('system/nsh-genui/compiler-jni/build-compiler.sh', '#!/bin/bash\n')
        self._write('system/nsh-genui/compiler-jni/src/lib.rs', 'pub fn stub() {}\n')

        self.aar_raw = aar_fixture()
        self.zip_raw = outer_zip_fixture(self.aar_raw)
        self.so_raw = elf_fixture(tag=b'cmp')
        self._write_bytes(rom.ZIP_PATH, self.zip_raw)
        self._write_bytes(rom.COMPILER_PATH, self.so_raw)

        self.assets = [
            {
                'path': rom.ZIP_PATH,
                'url': 'https://example.invalid/nsh-embed-android.zip',
                'sha256': hashlib.sha256(self.zip_raw).hexdigest(),
                'bytes': len(self.zip_raw),
                'aarSha256': hashlib.sha256(self.aar_raw).hexdigest(),
                'aarBytes': len(self.aar_raw),
            },
            {
                'path': rom.COMPILER_PATH,
                'url': 'https://example.invalid/libtaku_nsh_compiler.so',
                'sha256': hashlib.sha256(self.so_raw).hexdigest(),
                'bytes': len(self.so_raw),
                'nshVersion': '0.10.1',
                'abi': 'arm64-v8a',
                'loadAlignment': 16384,
                'sourceInputs': rom.compiler_source_inputs(self.root),
            },
        ]
        self._write(rom.LOCK_FILE, json.dumps({'assets': self.assets}, indent=2))

    def _prep(self, rel: str) -> Path:
        target = self.root / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        return target

    def _write(self, rel: str, text: str) -> Path:
        p = self._prep(rel)
        p.write_text(text, encoding='utf-8')
        return p

    def _write_bytes(self, rel: str, data: bytes) -> Path:
        p = self._prep(rel)
        p.write_bytes(data)
        return p

    def test_stage_and_validate_extract_nsh_aar_idempotently(self):
        self.assertEqual(rom.stage(self.root), [rom.AAR_PATH])
        self.assertEqual((self.root / rom.AAR_PATH).read_bytes(), self.aar_raw)
        self.assertEqual(stat.S_IMODE((self.root / rom.AAR_PATH).stat().st_mode), 0o644)
        self.assertEqual(rom.stage(self.root), [])
        self.assertEqual(rom.staged_paths(self.root), [rom.AAR_PATH])

    def test_validate_rejects_source_drift_bad_elf_and_missing_aar(self):
        # Missing unpacked nsh.aar fails validation
        with self.assertRaisesRegex(ValueError, 'Expected ordinary contained input'):
            rom.validate_inputs(self.root)

        rom.stage(self.root)
        # Source drift in compiler-jni fails closed
        self._write('system/nsh-genui/compiler-jni/src/lib.rs', 'pub fn drifted() {}\n')
        with self.assertRaisesRegex(ValueError, 'compiler sources differ'):
            rom.validate_inputs(self.root)
        self._write('system/nsh-genui/compiler-jni/src/lib.rs', 'pub fn stub() {}\n')

        # 4KB-aligned ELF is rejected (Android 15+/17 requires 16KB page alignment)
        bad_so = elf_fixture(align=4096)
        self._write_bytes(rom.COMPILER_PATH, bad_so)
        self.assets[1]['sha256'] = hashlib.sha256(bad_so).hexdigest()
        self.assets[1]['bytes'] = len(bad_so)
        self._write(rom.LOCK_FILE, json.dumps({'assets': self.assets}, indent=2))
        with self.assertRaisesRegex(ValueError, '16KB aligned'):
            rom.validate_inputs(self.root)

        # Executable ELF is rejected
        exec_so = elf_fixture(executable=True)
        self._write_bytes(rom.COMPILER_PATH, exec_so)
        self.assets[1]['sha256'] = hashlib.sha256(exec_so).hexdigest()
        self.assets[1]['bytes'] = len(exec_so)
        self._write(rom.LOCK_FILE, json.dumps({'assets': self.assets}, indent=2))
        with self.assertRaisesRegex(ValueError, 'ELF metadata invalid'):
            rom.validate_inputs(self.root)

        # Symlinked nsh.aar is rejected
        aar = self.root / rom.AAR_PATH
        aar.unlink()
        aar.symlink_to(self.root / rom.ZIP_PATH)
        with self.assertRaisesRegex(ValueError, 'Expected ordinary contained input'):
            rom.validate_inputs(self.root)

    def test_validate_rejects_unpinned_cargo_lock_nsh_crate(self):
        self._write('system/nsh-genui/compiler-jni/Cargo.lock', self._cargo_lock(pinned=False))
        self.assets[1]['sourceInputs'] = rom.compiler_source_inputs(self.root)
        self._write(rom.LOCK_FILE, json.dumps({'assets': self.assets}, indent=2))
        with self.assertRaisesRegex(ValueError, 'immutable longbridge/nsh Git revision'):
            rom.validate_compiler_source_inputs(self.root)


if __name__ == '__main__':
    unittest.main()
