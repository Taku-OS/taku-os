#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Regenerate recovery.patch and manifest.json from pinned upstream files and edited copies.

`clean` is bootable/recovery at the pinned revision (at least the patched sources and the
replaced res-*/images files); `edited` holds the edited copies of the patched sources.
Run image/recovery/generate.py first so the manifest pins the committed images.
"""
import argparse
import difflib
import json
from pathlib import Path
import runpy

HERE = Path(__file__).resolve().parent
adapter = runpy.run_path(str(HERE.parent / 'apply-recovery-branding.py'))
require, sha, safe_path = adapter['require'], adapter['sha'], adapter['safe_path']


def generate(clean, edited, check=False):
    adapter['check_pin']()
    clean, edited = clean.resolve(), edited.resolve()
    require(clean != edited and clean.is_dir() and edited.is_dir(), 'expected two recovery directories')
    files, chunks = [], []
    for name in adapter['SOURCES']:
        original, modified = (safe_path(root, name).read_bytes() for root in (clean, edited))
        require(original != modified, f'source unchanged: {name}')
        require(original.endswith(b'\n') and modified.endswith(b'\n'), f'missing final newline: {name}')
        files.append({'path': name, 'beforeSha256': sha(original), 'afterSha256': sha(modified)})
        chunks.append(f'diff --git a/{name} b/{name}\n')
        chunks.extend(difflib.unified_diff(original.decode().splitlines(True), modified.decode().splitlines(True),
                                           fromfile='a/' + name, tofile='b/' + name))
    patch = ''.join(chunks).encode()
    adapter['check_patch'](clean, files, patch)
    res = HERE / 'res'
    images = [{'path': name, 'beforeSha256': sha(safe_path(clean, name).read_bytes()),
               'afterSha256': sha(safe_path(res, name).read_bytes())} for name in adapter['IMAGES']]
    manifest = {'schema': adapter['SCHEMA'], 'repository': adapter['REPOSITORY'], 'revision': adapter['REVISION'],
                'patchSha256': sha(patch), 'files': files, 'images': images}
    for name, data in [('recovery.patch', patch), ('manifest.json', (json.dumps(manifest, indent=2) + '\n').encode())]:
        dest = safe_path(HERE, name)
        if check:
            require(dest.read_bytes() == data, f'stale generated file: {name}')
        else:
            dest.write_bytes(data)
    adapter['load_contract']()
    return f'{len(files)} recovery sources and {len(images)} images verified'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('clean', type=Path)
    parser.add_argument('edited', type=Path)
    parser.add_argument('--check', action='store_true', help='check reproducibility without writing')
    args = parser.parse_args()
    print(generate(args.clean, args.edited, args.check))
