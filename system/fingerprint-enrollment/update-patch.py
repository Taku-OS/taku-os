#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Generate Settings hooks from clean and edited copies of the same Settings source subset."""
import argparse
import difflib
import json
from pathlib import Path
import runpy

ROOT = Path(__file__).resolve().parents[2]
layer = globals().get('LAYER', 'fingerprint-enrollment')
adapter = runpy.run_path(str(ROOT / f'image/apply-{layer}.py'))['adapter']
require, sha = adapter['require'], adapter['sha']


def generate(clean, edited, check=False):
    adapter['check_pin']()
    clean, edited = clean.resolve(), edited.resolve()
    require(clean != edited and clean.is_dir() and edited.is_dir(), 'expected two Settings directories')
    records, chunks = [], []
    # Compare the entire supplied subset. Newly authored sources belong in settings/ only.
    def paths(root):
        return {p.relative_to(root).as_posix() for p in root.rglob('*')
                if '.git' not in p.relative_to(root).parts and (p.is_symlink() or p.is_file())}

    names = paths(clean)
    require(names == paths(edited), 'the Settings subsets differ; do not add or delete upstream files')
    for name in sorted(names):
        original, modified = (adapter['safe_path'](root, name).read_bytes() for root in (clean, edited))
        if original == modified:
            continue
        require(adapter['HOOK'].fullmatch(name), f'out-of-scope Settings edit: {name}')
        require(original.endswith(b'\n') and modified.endswith(b'\n'), f'missing final newline: {name}')
        records.append({'path': name, 'beforeSha256': sha(original), 'afterSha256': sha(modified)})
        chunks.append(f'diff --git a/{name} b/{name}\n')
        chunks.extend(difflib.unified_diff(original.decode().splitlines(True), modified.decode().splitlines(True),
                                           fromfile='a/' + name, tofile='b/' + name))
    require(records, 'no existing Settings hooks changed')
    patch = ''.join(chunks).encode()
    adapter['check_patch'](clean, records, patch)
    files = adapter['additions']()
    manifest = {
        'schema': adapter['SCHEMA'], 'repository': adapter['REPOSITORY'], 'revision': adapter['REVISION'],
        'patchSha256': sha(patch), 'files': records, 'additions': adapter['addition_hashes'](files),
    }
    folder = adapter['safe_path'](ROOT, adapter['OUTPUT'])
    if not check:
        folder.mkdir(parents=True, exist_ok=True)
    for name, data in [(adapter['MODULE'] + '.patch', patch),
                       ('manifest.json', (json.dumps(manifest, indent=2) + '\n').encode())]:
        dest = adapter['safe_path'](folder, name)
        if check:
            require(dest.read_bytes() == data, f'stale generated file: {name}')
        else:
            dest.write_bytes(data)
    adapter['load_contract']()
    return f'{len(records)} Settings hooks, {len(files)} new files verified'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('clean', type=Path)
    parser.add_argument('edited', type=Path)
    parser.add_argument('--check', action='store_true', help='Check reproducibility without changing generated files')
    args = parser.parse_args()
    print(generate(args.clean, args.edited, args.check))
