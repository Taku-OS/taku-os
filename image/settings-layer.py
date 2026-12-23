#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Integrate a scoped Taku presentation layer into the pinned Lineage checkout."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = PROFILE.get('repository', 'packages/apps/Settings')
REVISION = PROFILE.get('revision', 'b9b9d68135714d9a84741620e9386e1d43931139')
MODULE = PROFILE.get('module', 'settings')
# Each wrapper supplies a closed allow-list. Neither CLI accepts arbitrary patch profiles.
LAYER = PROFILE['layer']
OUTPUT = 'image/' + LAYER
SOURCES = 'system/' + LAYER + '/' + MODULE
SCHEMA = 'taku.' + LAYER + '/1'
HOOK = PROFILE['hook']
ADDITION = PROFILE['addition']
ASSETS = PROFILE['assets']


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
        require(not parent.exists() or parent.is_dir(), f'not a directory: {parent}')
    return path


def check_pin():
    projects = ET.parse(ROOT / 'image/manifests/platform.xml').findall(f'project[@path="{REPOSITORY}"]')
    require(len(projects) == 1 and projects[0].get('revision') == REVISION, 'platform pin changed')


def additions():
    folder = safe_path(ROOT, SOURCES)
    files = {}
    for source in folder.rglob('*'):
        require(not source.is_symlink(), f'symlink in additions: {source}')
        if source.is_dir():
            continue
        name = source.relative_to(folder).as_posix()
        require(source.is_file() and ADDITION.fullmatch(name), f'unexpected addition: {name}')
        files[name] = source.read_bytes()
    require(any(name.endswith('.java') for name in files)
            and PROFILE['required'].issubset(files), 'incomplete UI sources')
    for name, asset in ASSETS.items():
        files[name] = safe_path(ROOT, asset).read_bytes()
    return files


def addition_hashes(files):
    return {name: sha(files[name]) for name in sorted(files)}


def load_contract():
    check_pin()
    manifest = json.loads(safe_path(ROOT, OUTPUT + '/manifest.json').read_text())
    patch = safe_path(ROOT, OUTPUT + '/' + MODULE + '.patch').read_bytes()
    require(manifest['schema'] == SCHEMA and manifest['repository'] == REPOSITORY
            and manifest['revision'] == REVISION, 'wrong module manifest')
    require(sha(patch) == manifest['patchSha256'], 'module patch changed')
    files = additions()
    require(addition_hashes(files) == manifest['additions'], 'UI source or asset drift; regenerate the patch')
    headers = []
    paths = set()
    for item in manifest['files']:
        name = item['path']
        require(HOOK.fullmatch(name) and name not in paths, f'bad or duplicate hook: {name}')
        paths.add(name)
        require(item['beforeSha256'] != item['afterSha256'] and all(
            re.fullmatch('[a-f0-9]{64}', item[k]) for k in ('beforeSha256', 'afterSha256')), 'bad hook hashes')
        headers.extend([f'diff --git a/{name} b/{name}', f'--- a/{name}', f'+++ b/{name}'])
    actual = [line for line in patch.decode().splitlines()
              if not line.startswith((' ', '-', '+', '@@ ')) or line.startswith(('--- ', '+++ '))]
    require(paths and actual == headers, 'unexpected patch operation or target')
    return manifest, patch, files


def git(repo, *args):
    return subprocess.check_output(['git', '-C', str(repo), *args])


def inspect(repo, manifest):
    require(repo.is_dir() and git(repo, 'rev-parse', 'HEAD').decode().strip() == REVISION,
            'module HEAD differs from platform pin')
    applied = []
    # Other layers own unrelated files in the same checkout. Restrict checks and writes to this layer.
    for item in manifest['files']:
        name = item['path']
        path = safe_path(repo, name)
        require(path.is_file() and sha(git(repo, 'cat-file', 'blob', 'HEAD:' + name)) == item['beforeSha256'],
                f'wrong upstream bytes: {name}')
        current = sha(path.read_bytes())
        require(current in (item['beforeSha256'], item['afterSha256']), f'preserving local edit: {name}')
        applied.append(current == item['afterSha256'])
    for name, expected in manifest['additions'].items():
        path = safe_path(repo, name)
        require(not path.exists() or (path.is_file() and sha(path.read_bytes()) == expected),
                f'preserving conflicting file: {name}')
        applied.append(path.exists())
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


def apply(source_root, results_dir, verify_only=False):
    manifest, patch, files = load_contract()
    repo = safe_path(Path(source_root).resolve(), REPOSITORY)
    if not inspect(repo, manifest):
        require(not verify_only, 'not integrated')
        check_patch(repo, manifest['files'], patch)
        subprocess.run(['git', 'apply', '--no-index', '--whitespace=error'], cwd=repo, input=patch, check=True)
        for name, data in files.items():
            path = safe_path(repo, name)
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open('xb') as stream:
                stream.write(data)
        require(inspect(repo, manifest), 'integration failed')
    subprocess.run(['git', 'apply', '--no-index', '--reverse', '--check', '--whitespace=nowarn'],
                   cwd=repo, input=patch, check=True)
    report = Path(results_dir).resolve() / (LAYER + '-integration.json')
    report.parent.mkdir(parents=True, exist_ok=True)
    require(not report.is_symlink(), 'symlink in output')
    report.write_text(json.dumps({
        'schema': 'taku.' + LAYER + '-integration/1', 'revision': REVISION,
        'manifestSha256': sha((ROOT / OUTPUT / 'manifest.json').read_bytes()),
        'sourcePatchVerified': True, MODULE + 'Compiled': False, 'deviceVerified': False,
    }, indent=2) + '\n')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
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
