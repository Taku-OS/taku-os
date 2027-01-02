#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every non-tracked prebuilt file referenced in any Android.bp must be backed by a ROM lock or staging helper.

PR #408 added system/nsh-genui/Android.bp referencing two gitignored files
(downloads/nsh.aar and prebuilt/arm64-v8a/libtaku_nsh_compiler.so) that were not
staged into ROM snapshots; PR CI passed and the Nightly broke in Soong analysis.
This offline gate inspects every prebuilt/import module across all Android.bp
files and fails whenever a referenced file is neither tracked in Git nor covered
by the committed ROM asset locks and snapshot staging helpers.
"""
from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]

_deps_spec = importlib.util.spec_from_file_location('check_soong_deps', ROOT / 'scripts/check_soong_deps.py')
_deps = importlib.util.module_from_spec(_deps_spec)
sys.modules['check_soong_deps'] = _deps
_deps_spec.loader.exec_module(_deps)

PREBUILT_KINDS = frozenset({
    'cc_prebuilt_library_shared',
    'cc_prebuilt_library_static',
    'cc_prebuilt_binary',
    'android_library_import',
    'android_app_import',
    'java_import',
    'prebuilt_etc',
    'prebuilt_etc_xml',
})


def _extract_prebuilt_paths(props: dict) -> list[tuple[str, str]]:
    found: list[tuple[str, str]] = []
    for key in ('src', 'apk'):
        val = props.get(key)
        if isinstance(val, str):
            found.append((key, val))
    for key in ('srcs', 'aars', 'jars'):
        val = props.get(key)
        if isinstance(val, list):
            for entry in val:
                if isinstance(entry, str):
                    found.append((key, entry))
    arch = props.get('arch')
    if isinstance(arch, dict):
        for arch_name, arch_props in arch.items():
            if isinstance(arch_props, dict):
                for field, rel in _extract_prebuilt_paths(arch_props):
                    found.append((f'arch.{arch_name}.{field}', rel))
    return found


def _tracked_files(root: Path) -> set[str]:
    out = subprocess.check_output(['git', 'ls-files', '--cached', '-z'], cwd=root).decode('utf-8')
    return {name for name in out.split('\0') if name}


def _declared_rom_prebuilt_paths(root: Path) -> tuple[set[str], set[str]]:
    """Return (exact_paths, owned_staged_prefixes) declared by committed ROM locks & staging helpers."""
    exact: set[str] = set()
    for rel in (
        'image/runtime-assets.lock.json',
        'system/assistant/markdown-dependencies.json',
        'system/memory/vector-dependencies.json',
        'system/audio-engine/rom-input-lock.json',
    ):
        lock_file = root / rel
        if lock_file.is_file():
            for item in json.loads(lock_file.read_text(encoding='utf-8')).get('assets', []):
                if isinstance(item.get('path'), str):
                    exact.add(item['path'])

    ime_lock = root / 'system/inputmethod/rom-input-lock.json'
    if ime_lock.is_file():
        ime = json.loads(ime_lock.read_text(encoding='utf-8'))
        exact.add(ime['path'])
        exact.update(item['path'] for item in ime.get('jni', []) if isinstance(item.get('path'), str))

    flclash_lock = root / 'adapters/network-client/rom-jni-lock.json'
    if flclash_lock.is_file():
        fl = json.loads(flclash_lock.read_text(encoding='utf-8'))
        exact.update(item['path'] for item in fl.get('jni', []) if isinstance(item.get('path'), str))

    tryon_lock = root / 'system/tryon/app/dependencies.lock.json'
    if tryon_lock.is_file():
        tryon = json.loads(tryon_lock.read_text(encoding='utf-8'))
        exact.update(
            'system/tryon/app/downloads/' + item['file']
            for item in tryon.get('artifacts', [])
            if isinstance(item.get('file'), str)
        )

    codex_spec = importlib.util.spec_from_file_location('codex_prebuilt_gate', root / 'scripts/codex_prebuilt.py')
    codex_mod = importlib.util.module_from_spec(codex_spec)
    codex_spec.loader.exec_module(codex_mod)
    for _, _, output_name in codex_mod.EXECUTABLES:
        exact.add(codex_mod.DIRECTORY + output_name)

    nsh_prepare = root / 'system/nsh-genui/prepare-rom.py'
    if nsh_prepare.is_file():
        nsh_spec = importlib.util.spec_from_file_location('nsh_rom_gate', nsh_prepare)
        nsh_mod = importlib.util.module_from_spec(nsh_spec)
        nsh_spec.loader.exec_module(nsh_mod)
        exact.add(nsh_mod.AAR_PATH)

    acp_prepare = root / 'adapters/multi-runtime/prepare-rom.py'
    prefixes: set[str] = set()
    if acp_prepare.is_file():
        acp_spec = importlib.util.spec_from_file_location('acp_rom_gate', acp_prepare)
        acp_mod = importlib.util.module_from_spec(acp_spec)
        acp_spec.loader.exec_module(acp_mod)
        prefixes.add(acp_mod.ROM.as_posix().rstrip('/') + '/')

    return exact, prefixes


class SoongPrebuiltInputsTest(unittest.TestCase):
    def test_every_non_tracked_android_bp_prebuilt_is_backed_by_rom_locks_or_staging(self):
        tracked = _tracked_files(ROOT)
        declared_exact, declared_prefixes = _declared_rom_prebuilt_paths(ROOT)
        modules = _deps.load_modules(ROOT)
        uncovered: list[str] = []
        for module in sorted(modules.values(), key=lambda m: (m.path.as_posix(), m.line)):
            if module.kind not in PREBUILT_KINDS:
                continue
            base = module.path.parent
            for field, rel in _extract_prebuilt_paths(module.properties):
                if rel.startswith(':') or any(ch in rel for ch in '*?['):
                    continue
                full = (base / rel).as_posix()
                if full in tracked:
                    continue
                if full in declared_exact or any(full.startswith(p) for p in declared_prefixes):
                    continue
                uncovered.append(f'{module.name} ({module.where}) {field} -> {full}')
        self.assertEqual(
            uncovered,
            [],
            'Android.bp references untracked/gitignored prebuilt inputs missing from ROM locks/staging:\n  '
            + '\n  '.join(uncovered),
        )

    def test_rom_snapshot_builders_wire_nsh_genui_staging(self):
        for rel in (
            'scripts/prepare-image-assets.py',
            'scripts/pixel9-image.py',
            'image/emulator/prepare-input.py',
        ):
            text = (ROOT / rel).read_text(encoding='utf-8')
            self.assertIn('system/nsh-genui/prepare-rom.py', text, f'{rel} must wire NSH GenUI ROM input staging')


if __name__ == '__main__':
    unittest.main()
