#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Restyle the pinned LineageOS Recovery and fastbootd UI for Taku.

One exact-version patch changes the UI palette and the title line; the Lineage images in
res-*/images are replaced by Taku's (image/recovery/generate.py). Both the upstream and the
Taku bytes of every file are pinned. Install, OTA verification, wipe, menu actions, key
handling and the OTA trust store (otacerts) are outside this layer and never written.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
LAYER = 'recovery-branding'
OUTPUT = 'image/recovery'
SCHEMA = 'taku.recovery-branding/1'
REPOSITORY = 'bootable/recovery'
REVISION = 'c0d862b4094df9890755dee23f05617d5bd37132'
SOURCES = ('recovery.cpp', 'recovery_ui/include/recovery_ui/screen_ui.h', 'recovery_ui/screen_ui.cpp')
DENSITIES = ('mdpi', 'hdpi', 'xhdpi', 'xxhdpi', 'xxxhdpi')
NAMES = ('fastbootd', 'ic_back', 'ic_back_sel', 'icon_error', 'logo_image', 'logo_image_switch',
         *(f'loop{frame:05d}' for frame in range(30)),
         'progress_empty', 'progress_fill', 'stage_empty', 'stage_fill')
IMAGES = tuple(f'res-{density}/images/{name}.png' for density in DENSITIES for name in NAMES)


def require(ok, detail):
    if not ok:
        raise ValueError(LAYER + ': ' + detail)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def safe_path(root, name):
    path = root / name
    require(path.is_relative_to(root) and path.resolve() == path and not path.is_symlink(),
            f'symlink or escape: {path}')
    for parent in path.parents:
        if parent == root:
            break
        require(not parent.exists() or (parent.is_dir() and not parent.is_symlink()), f'not a directory: {parent}')
    return path


def check_pin():
    projects = ET.parse(ROOT / 'image/manifests/platform.xml').findall(f'project[@path="{REPOSITORY}"]')
    require(len(projects) == 1 and projects[0].get('revision') == REVISION, 'platform pin changed')


def hashes(records):
    for item in records:
        require(item['beforeSha256'] != item['afterSha256'] and all(
            re.fullmatch('[a-f0-9]{64}', item[k]) for k in ('beforeSha256', 'afterSha256')),
            'bad hashes: ' + item['path'])


def load_contract():
    """(manifest, patch, images) after checking every pin. Images map upstream path -> Taku bytes."""
    check_pin()
    folder = safe_path(ROOT, OUTPUT)
    manifest = json.loads(safe_path(folder, 'manifest.json').read_text())
    patch = safe_path(folder, 'recovery.patch').read_bytes()
    require(manifest['schema'] == SCHEMA and manifest['repository'] == REPOSITORY
            and manifest['revision'] == REVISION, 'wrong recovery manifest')
    require(sha(patch) == manifest['patchSha256'], 'recovery patch changed')
    require(tuple(item['path'] for item in manifest['files']) == SOURCES, 'unexpected patch targets')
    require(tuple(item['path'] for item in manifest['images']) == IMAGES, 'unexpected image set')
    hashes(manifest['files'])
    hashes(manifest['images'])
    headers = []
    for name in SOURCES:
        headers.extend([f'diff --git a/{name} b/{name}', f'--- a/{name}', f'+++ b/{name}'])
    actual = [line for line in patch.decode().splitlines()
              if not line.startswith((' ', '-', '+', '@@ ')) or line.startswith(('--- ', '+++ '))]
    require(actual == headers, 'unexpected patch operation or target')
    res = safe_path(folder, 'res')
    found = sorted(p.relative_to(res).as_posix() for p in res.rglob('*') if p.is_file() or p.is_symlink())
    require(found == sorted(IMAGES), 'generated image set differs; run image/recovery/generate.py')
    images = {}
    for item in manifest['images']:
        data = safe_path(res, item['path']).read_bytes()
        require(sha(data) == item['afterSha256'], 'generated image drift; regenerate the manifest: ' + item['path'])
        images[item['path']] = data
    return manifest, patch, images


def git(repo, *args, input=None):
    return subprocess.run(['git', '-C', str(repo), *args], input=input, check=True,
                          stdout=subprocess.PIPE).stdout


def head_blobs(repo, names):
    """Bytes of each path at HEAD, read through one git cat-file process."""
    output = git(repo, 'cat-file', '--batch', input=''.join(f'HEAD:{n}\n' for n in names).encode())
    blobs, pos = {}, 0
    for name in names:
        end = output.index(b'\n', pos)
        fields = output[pos:end].split()
        require(len(fields) == 3 and fields[1] == b'blob', f'missing upstream file: {name}')
        size = int(fields[2])
        blobs[name] = output[end + 1:end + 1 + size]
        pos = end + 2 + size
    return blobs


def inspect(repo, manifest):
    """True when integrated, False when pristine; anything else is preserved and rejected."""
    require(repo.is_dir() and git(repo, 'rev-parse', 'HEAD').decode().strip() == REVISION,
            'recovery HEAD differs from platform pin')
    records = manifest['files'] + manifest['images']
    upstream = head_blobs(repo, [item['path'] for item in records])
    applied = []
    for item in records:
        name = item['path']
        path = safe_path(repo, name)
        require(path.is_file() and sha(upstream[name]) == item['beforeSha256'], f'wrong upstream bytes: {name}')
        current = sha(path.read_bytes())
        require(current in (item['beforeSha256'], item['afterSha256']), f'preserving local edit: {name}')
        applied.append(current == item['afterSha256'])
    require(all(applied) or not any(applied), 'partial integration; preserve and inspect the checkout')
    return all(applied)


def check_patch(baseline, records, patch):
    """Prove both directions and hashes in isolation before touching any platform source."""
    with tempfile.TemporaryDirectory() as temp:
        trial = Path(temp)
        for item in records:
            path = trial / item['path']
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes((baseline / item['path']).read_bytes())
        for args, expected in [(['--whitespace=error'], 'afterSha256'),
                               (['--whitespace=nowarn', '--reverse'], 'beforeSha256')]:
            subprocess.run(['git', 'apply', '--no-index', *args], cwd=trial, input=patch, check=True)
            for item in records:
                require(sha((trial / item['path']).read_bytes()) == item[expected],
                        f"patch round trip failed: {item['path']}")


def replace(path, data):
    temp = path.with_name('.' + path.name + '.taku')
    with temp.open('xb') as stream:
        stream.write(data)
    os.replace(temp, path)


def apply(source_root, results_dir, verify_only=False):
    manifest, patch, images = load_contract()
    repo = safe_path(Path(source_root).resolve(), REPOSITORY)
    if not inspect(repo, manifest):
        require(not verify_only, 'not integrated')
        check_patch(repo, manifest['files'], patch)
        subprocess.run(['git', 'apply', '--no-index', '--whitespace=error'], cwd=repo, input=patch, check=True)
        for name, data in images.items():
            replace(safe_path(repo, name), data)
        require(inspect(repo, manifest), 'integration failed')
    subprocess.run(['git', 'apply', '--no-index', '--reverse', '--check', '--whitespace=nowarn'],
                   cwd=repo, input=patch, check=True)
    report = Path(results_dir).resolve() / (LAYER + '-integration.json')
    report.parent.mkdir(parents=True, exist_ok=True)
    require(not report.is_symlink(), 'symlink in output')
    report.write_text(json.dumps({
        'schema': 'taku.' + LAYER + '-integration/1', 'revision': REVISION,
        'manifestSha256': sha((ROOT / OUTPUT / 'manifest.json').read_bytes()),
        'sourcePatchVerified': True, 'imagesVerified': len(images),
        'recoveryCompiled': False, 'deviceVerified': False,
    }, indent=2) + '\n')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--check-inputs', action='store_true')
    parser.add_argument('--source-root', type=Path)
    parser.add_argument('--results-dir', type=Path)
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    if args.check_inputs:
        load_contract()
        print(LAYER + ' inputs verified')
    elif not args.source_root or not args.results_dir:
        parser.error('supply --source-root and --results-dir')
    else:
        print(apply(args.source_root, args.results_dir, args.verify_only))
