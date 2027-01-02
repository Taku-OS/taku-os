#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stage and verify locked NSH GenUI ROM inputs (nsh.aar and libtaku_nsh_compiler.so).

Shared by scripts/prepare-image-assets.py, scripts/pixel9-image.py,
image/emulator/prepare-input.py, and CI checks. Runs on Python 3.10+ without
requiring Rust, Cargo, or the Android NDK on ROM build hosts.
"""
from __future__ import annotations

import argparse
import hashlib
import importlib.util
import io
import json
import re
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[2]
LOCK_FILE = 'image/runtime-assets.lock.json'
ZIP_PATH = 'system/nsh-genui/downloads/nsh-embed-android.zip'
AAR_PATH = 'system/nsh-genui/downloads/nsh.aar'
COMPILER_PATH = 'system/nsh-genui/prebuilt/arm64-v8a/libtaku_nsh_compiler.so'
COMPILER_SOURCE_DIR = 'system/nsh-genui/compiler-jni'
TOOLCHAIN_PATH = 'system/agent-app/contract/genui/org/agentos/genui/GenUiToolchain.kt'
CARGO_TOML_PATH = 'system/nsh-genui/compiler-jni/Cargo.toml'
CARGO_LOCK_PATH = 'system/nsh-genui/compiler-jni/Cargo.lock'
REQUIRED_NSH_CRATES = frozenset({'nsh-bundler', 'nsh-core', 'nsh-base'})
COMPILER_SKIP_PARTS = frozenset({'target'})
COMPILER_SKIP_NAMES = frozenset({'.DS_Store'})


def sha256_bytes(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def _rom_formats(root: Path):
    spec = importlib.util.spec_from_file_location('taku_rom_formats', Path(root) / 'system/ai/rom_formats.py')
    if spec is None or spec.loader is None:
        raise ValueError('Missing system/ai/rom_formats.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_assets(root: Path, assets=None) -> list[dict]:
    if assets is not None:
        return list(assets)
    return list(json.loads((Path(root) / LOCK_FILE).read_text(encoding='utf-8'))['assets'])


def pinned_zip(assets: list[dict]) -> dict:
    matches = [item for item in assets if item.get('path') == ZIP_PATH]
    if len(matches) != 1:
        raise ValueError('Expected exactly one pinned NSH archive in runtime-assets.lock.json: ' + ZIP_PATH)
    return matches[0]


def pinned_compiler(assets: list[dict]) -> dict:
    matches = [item for item in assets if item.get('path') == COMPILER_PATH]
    if len(matches) != 1:
        raise ValueError('Expected exactly one pinned NSH compiler library in runtime-assets.lock.json: ' + COMPILER_PATH)
    return matches[0]


def _ordinary_file(path: Path, label: str) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f'Expected ordinary contained input: {label}')
    return path


def compiler_source_inputs(root: Path) -> dict[str, str]:
    root = Path(root)
    source_root = root / COMPILER_SOURCE_DIR
    if source_root.is_symlink() or not source_root.is_dir():
        raise ValueError('Missing NSH compiler source directory: ' + COMPILER_SOURCE_DIR)
    inputs: dict[str, str] = {}
    for path in sorted(source_root.rglob('*')):
        rel_parts = path.relative_to(source_root).parts
        if any(part in COMPILER_SKIP_PARTS for part in rel_parts):
            continue
        if path.name in COMPILER_SKIP_NAMES:
            continue
        if path.is_dir() and not path.is_symlink():
            continue
        rel = path.relative_to(root).as_posix()
        _ordinary_file(path, rel)
        inputs[rel] = sha256_file(path)
    if not inputs:
        raise ValueError('Empty NSH compiler source directory: ' + COMPILER_SOURCE_DIR)
    return inputs


def expected_nsh_version(root: Path) -> str:
    toolchain = Path(root) / TOOLCHAIN_PATH
    if not toolchain.is_file():
        return ''
    match = re.search(r'const val NSH_VERSION = "([^"]+)"', toolchain.read_text(encoding='utf-8'))
    if not match:
        raise ValueError('Missing NSH_VERSION constant in ' + TOOLCHAIN_PATH)
    return match.group(1)


def validate_cargo_lock(root: Path, expected_version: str = '') -> str:
    """Verify Cargo.lock pins every nsh-* crate to one immutable longbridge/nsh Git commit."""
    lock_path = _ordinary_file(Path(root) / CARGO_LOCK_PATH, CARGO_LOCK_PATH)
    text = lock_path.read_text(encoding='utf-8')
    nsh_packages: dict[str, tuple[str, str]] = {}
    for block in re.split(r'(?m)^\[\[package\]\]\s*$', text)[1:]:
        name_m = re.search(r'(?m)^name\s*=\s*"([^"]+)"\s*$', block)
        if not name_m or not name_m.group(1).startswith('nsh-'):
            continue
        pkg = name_m.group(1)
        ver_m = re.search(r'(?m)^version\s*=\s*"([^"]+)"\s*$', block)
        src_m = re.search(r'(?m)^source\s*=\s*"([^"]+)"\s*$', block)
        nsh_packages[pkg] = (ver_m.group(1) if ver_m else '', src_m.group(1) if src_m else '')
    missing = sorted(REQUIRED_NSH_CRATES - set(nsh_packages))
    if missing:
        raise ValueError(f'{CARGO_LOCK_PATH} missing pinned NSH crates: {", ".join(missing)}')
    revisions: set[str] = set()
    for pkg, (ver, src) in sorted(nsh_packages.items()):
        if expected_version and ver != expected_version:
            raise ValueError(f'{CARGO_LOCK_PATH} crate {pkg} version {ver!r} differs from expected {expected_version!r}')
        src_match = re.fullmatch(r'git\+https://github\.com/longbridge/nsh\?tag=v([^#]+)#([0-9a-f]{40})', src)
        if not src_match:
            raise ValueError(
                f'{CARGO_LOCK_PATH} crate {pkg} must pin an immutable longbridge/nsh Git revision, got {src!r}'
            )
        if expected_version and src_match.group(1) != expected_version:
            raise ValueError(
                f'{CARGO_LOCK_PATH} crate {pkg} tag v{src_match.group(1)} differs from expected v{expected_version}'
            )
        revisions.add(src_match.group(2))
    if len(revisions) != 1:
        raise ValueError(f'{CARGO_LOCK_PATH} nsh-* crates pin multiple revisions: {sorted(revisions)}')
    return next(iter(revisions))


def validate_compiler_source_inputs(root: Path, assets=None) -> dict:
    root = Path(root)
    asset_list = load_assets(root, assets)
    zip_item = pinned_zip(asset_list)
    comp_item = pinned_compiler(asset_list)

    aar_sha = str(zip_item.get('aarSha256') or '')
    aar_bytes = zip_item.get('aarBytes')
    if not re.fullmatch(r'[0-9a-f]{64}', aar_sha) or not isinstance(aar_bytes, int) or aar_bytes <= 0:
        raise ValueError('Pinned NSH archive entry must declare aarSha256 and aarBytes: ' + ZIP_PATH)

    locked_sources = comp_item.get('sourceInputs')
    if not isinstance(locked_sources, dict) or not locked_sources:
        raise ValueError('Pinned NSH compiler entry must declare sourceInputs: ' + COMPILER_PATH)
    actual_sources = compiler_source_inputs(root)
    if actual_sources != locked_sources:
        added = sorted(set(actual_sources) - set(locked_sources))
        removed = sorted(set(locked_sources) - set(actual_sources))
        changed = sorted(k for k in set(actual_sources) & set(locked_sources) if actual_sources[k] != locked_sources[k])
        details = []
        if changed:
            details.append('changed=' + ','.join(changed))
        if added:
            details.append('added=' + ','.join(added))
        if removed:
            details.append('removed=' + ','.join(removed))
        raise ValueError(
            'NSH compiler sources differ from pinned libtaku_nsh_compiler.so in runtime-assets.lock.json '
            f'({"; ".join(details)}); rebuild and republish via .github/workflows/build-nsh-compiler.yml'
        )

    toolchain_ver = expected_nsh_version(root)
    comp_ver = str(comp_item.get('nshVersion') or '')
    cargo_toml = root / CARGO_TOML_PATH
    if cargo_toml.is_file():
        cargo_tags = set(re.findall(r'longbridge/nsh", tag = "v([^"]+)"', cargo_toml.read_text(encoding='utf-8')))
        if not cargo_tags or (comp_ver and cargo_tags != {comp_ver}):
            raise ValueError(f'NSH compiler lock version ({comp_ver!r}) differs from Cargo.toml tags ({sorted(cargo_tags)})')
    if toolchain_ver and comp_ver != toolchain_ver:
        raise ValueError(f'NSH compiler lock version ({comp_ver!r}) differs from GenUiToolchain ({toolchain_ver!r})')
    nsh_git_rev = validate_cargo_lock(root, comp_ver or toolchain_ver)
    return {
        'compilerSources': len(actual_sources),
        'nshVersion': comp_ver or toolchain_ver,
        'nshGitRevision': nsh_git_rev,
    }


def _extract_aar_bytes(archive_path: Path) -> bytes:
    with zipfile.ZipFile(archive_path) as outer:
        bad = outer.testzip()
        if bad is not None:
            raise ValueError(f'NSH archive failed CRC on {bad}: {archive_path}')
        matches = [info for info in outer.infolist() if not info.is_dir() and info.filename.endswith('nsh.aar')]
        if len(matches) != 1:
            raise ValueError(f'Expected exactly one nsh.aar inside {archive_path}, found {[m.filename for m in matches]}')
        return outer.read(matches[0])


def _verify_aar_contents(raw: bytes, label: str) -> None:
    try:
        with zipfile.ZipFile(io.BytesIO(raw)) as aar:
            bad = aar.testzip()
            if bad is not None:
                raise ValueError(f'{label} failed CRC on {bad}')
            names = set(aar.namelist())
            for required in ('classes.jar', 'jni/arm64-v8a/libnsh.so'):
                if required not in names:
                    raise ValueError(f'{label} missing required entry: {required}')
    except zipfile.BadZipFile as error:
        raise ValueError(f'{label} is not a valid AAR archive: {error}') from error


def stage(root: Path, assets=None) -> list[str]:
    """Unpack verified system/nsh-genui/downloads/nsh.aar from the locked outer zip."""
    root = Path(root)
    asset_list = load_assets(root, assets)
    zip_item = pinned_zip(asset_list)
    archive_path = _ordinary_file(root / ZIP_PATH, ZIP_PATH)
    if archive_path.stat().st_size != zip_item['bytes'] or sha256_file(archive_path) != zip_item['sha256']:
        raise ValueError('Pinned NSH archive missing or changed (run scripts/prepare-image-assets.py): ' + ZIP_PATH)

    expected_sha = str(zip_item.get('aarSha256') or '')
    expected_bytes = zip_item.get('aarBytes')
    if not re.fullmatch(r'[0-9a-f]{64}', expected_sha) or not isinstance(expected_bytes, int) or expected_bytes <= 0:
        raise ValueError('Pinned NSH archive entry lacks valid aarSha256/aarBytes: ' + ZIP_PATH)

    dest = root / AAR_PATH
    if (dest.is_file() and not dest.is_symlink() and dest.stat().st_size == expected_bytes
            and sha256_file(dest) == expected_sha):
        dest.chmod(0o644)
        return []

    raw = _extract_aar_bytes(archive_path)
    actual_sha = sha256_bytes(raw)
    if len(raw) != expected_bytes or actual_sha != expected_sha:
        raise ValueError(
            f'Extracted nsh.aar differs from lock: got {len(raw)} bytes / {actual_sha}, '
            f'expected {expected_bytes} bytes / {expected_sha}'
        )
    _verify_aar_contents(raw, AAR_PATH)

    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + '.tmp')
    tmp.write_bytes(raw)
    tmp.chmod(0o644)
    tmp.replace(dest)
    return [AAR_PATH]


def validate_inputs(root: Path, assets=None) -> dict:
    """Verify source lock, unpacked nsh.aar, and locked ARM64 16KB-aligned libtaku_nsh_compiler.so."""
    root = Path(root)
    asset_list = load_assets(root, assets)
    meta = validate_compiler_source_inputs(root, asset_list)
    zip_item = pinned_zip(asset_list)
    comp_item = pinned_compiler(asset_list)

    archive_path = _ordinary_file(root / ZIP_PATH, ZIP_PATH)
    if archive_path.stat().st_size != zip_item['bytes'] or sha256_file(archive_path) != zip_item['sha256']:
        raise ValueError('Pinned NSH archive differs from lock: ' + ZIP_PATH)

    aar_path = _ordinary_file(root / AAR_PATH, AAR_PATH)
    aar_raw = aar_path.read_bytes()
    if len(aar_raw) != zip_item['aarBytes'] or sha256_bytes(aar_raw) != zip_item['aarSha256']:
        raise ValueError('Staged nsh.aar differs from lock (run scripts/prepare-image-assets.py): ' + AAR_PATH)
    _verify_aar_contents(aar_raw, AAR_PATH)

    comp_path = _ordinary_file(root / COMPILER_PATH, COMPILER_PATH)
    comp_raw = comp_path.read_bytes()
    if len(comp_raw) != comp_item['bytes'] or sha256_bytes(comp_raw) != comp_item['sha256']:
        raise ValueError('Pinned NSH compiler library differs from lock (run scripts/prepare-image-assets.py): ' + COMPILER_PATH)

    elf = _rom_formats(root).elf_info(comp_raw)
    if elf['elfClass'] != 64 or elf['machine'] != 183 or elf['executable'] or elf['loadAlignment'] < 16384:
        raise ValueError(f'NSH compiler library ELF metadata invalid: {elf}')
    if comp_item.get('loadAlignment') and elf['loadAlignment'] < int(comp_item['loadAlignment']):
        raise ValueError(f'NSH compiler library loadAlignment {elf["loadAlignment"]} < locked {comp_item["loadAlignment"]}')

    return {
        **meta,
        'aarPath': AAR_PATH,
        'aarBytes': len(aar_raw),
        'aarSha256': zip_item['aarSha256'],
        'compilerPath': COMPILER_PATH,
        'compilerBytes': len(comp_raw),
        'compilerSha256': comp_item['sha256'],
        'compilerElf': elf,
    }


def staged_paths(root: Path, assets=None) -> list[str]:
    """Validate all NSH GenUI ROM inputs and return derived paths beyond runtime-assets.lock.json."""
    validate_inputs(root, assets)
    return [AAR_PATH]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--verify-only', action='store_true', help='Verify staged nsh.aar and libtaku_nsh_compiler.so')
    mode.add_argument('--check-sources', action='store_true', help='Offline check that compiler-jni sources match lock')
    args = parser.parse_args()
    if args.check_sources:
        report = validate_compiler_source_inputs(ROOT)
        print(json.dumps(report, sort_keys=True))
        return
    if args.verify_only:
        report = validate_inputs(ROOT)
        print(json.dumps(report, sort_keys=True))
        return
    changed = stage(ROOT)
    if changed:
        print('Unpacked verified NSH runtime:', ', '.join(changed))
    else:
        print('Verified staged NSH runtime:', AAR_PATH)


if __name__ == '__main__':
    main()
