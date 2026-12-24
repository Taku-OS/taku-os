#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Install the setup restore UI in Lineage's original, platform-signed Seedvault module."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
PREP = runpy.run_path(str(ROOT / 'system/seedvault/prepare.py'))
REVISION = PREP['REVISION']
REPOSITORY = 'packages/apps/Seedvault'
MANIFEST = ROOT / 'image/seedvault-setup/manifest.json'
PATCH = PREP['HERE'] / 'seedvault.patch'
PROTECTED = (
    'Android.bp', 'app/src/main/AndroidManifest.xml',
    'permissions_com.stevesoltys.seedvault.xml',
    'default-permissions_com.stevesoltys.seedvault.xml',
    'allowlist_com.stevesoltys.seedvault.xml',
    'app/build/generated/sources/proto/debug/kotlin/com/stevesoltys/seedvault/proto/SnapshotKt.kt',
)
HOOK = re.compile(str(PREP['PACKAGE']) + r'/(?:backend/webdav|restore(?:/install)?|transport/restore|ui(?:/storage|/recoverycode)?)/\w+\.kt')
SCHEMA = 'taku.seedvault-setup/1'


def require(ok, message):
    if not ok:
        raise ValueError('Seedvault: ' + message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def safe(root, name):
    path = root / name
    require(path.is_relative_to(root) and not path.is_symlink() and path.resolve() == path,
            f'symlink or escape: {path}')
    for parent in path.parents:
        if parent == root:
            break
        require(not parent.exists() or parent.is_dir(), f'not a directory: {parent}')
    return path


def additions():
    # Mirror the standalone build, but leave Gradle, Soong, manifest and signing untouched.
    java, package, res = PREP['JAVA'], PREP['PACKAGE'], PREP['RES']
    mappings = [
        ('design-system/android/src', java), ('design-system/android/glass', java),
        ('design-system/generated/android/src', java), ('design-system/res', res),
        ('design-system/generated/android/res', res), ('seedvault/src', package), ('seedvault/res', res),
    ]
    files = {(res / 'drawable-nodpi/taku_setup_sky.png').as_posix():
             safe(ROOT, PREP['SKY'].relative_to(ROOT)).read_bytes()}
    for source, destination in mappings:
        folder = safe(ROOT, 'system/' + source)
        for path in PREP['files'](folder):
            name = (destination / path.relative_to(folder)).as_posix()
            require(name not in files and path.suffix in (('.ttf', '.xml') if destination == res else ('.kt',)),
                    f'unexpected addition or source collision: {name}')
            files[name] = path.read_bytes()
    return files


def inputs():
    projects = ET.parse(ROOT / 'image/manifests/platform.xml').findall(f'project[@path="{REPOSITORY}"]')
    require(len(projects) == 1 and projects[0].get('revision') == REVISION, 'platform pin changed')
    patch = safe(ROOT, PATCH.relative_to(ROOT)).read_bytes()
    headers = [line for line in patch.decode().splitlines()
               if not line.startswith((' ', '-', '+', '@@ ')) or line.startswith(('--- ', '+++ '))]
    paths = [line[6:] for line in headers if line.startswith('--- a/')]
    require(paths and len(set(paths)) == len(paths) and all(HOOK.fullmatch(name) for name in paths)
            and headers == [line for name in paths for line in
                            (f'diff --git a/{name} b/{name}', f'--- a/{name}', f'+++ b/{name}')],
            'unexpected patch operation or target')
    files = additions()
    require(set(paths).isdisjoint(files), 'patch overlaps additions')
    return patch, paths, files


def metadata(patch, files):
    return {'schema': SCHEMA, 'repository': REPOSITORY, 'revision': REVISION,
            'patchSha256': sha(patch), 'additions': {name: sha(files[name]) for name in sorted(files)}}


def load_contract():
    patch, paths, files = inputs()
    manifest = json.loads(safe(ROOT, MANIFEST.relative_to(ROOT)).read_text())
    require(all(manifest[k] == value for k, value in metadata(patch, files).items()),
            'source, asset or patch drift')
    require([item['path'] for item in manifest['files']] == paths and set(manifest['protected']) == set(PROTECTED),
            'wrong hook or protected file list')
    for item in manifest['files']:
        require(item['beforeSha256'] != item['afterSha256'] and all(
            re.fullmatch('[a-f0-9]{64}', item[k]) for k in ('beforeSha256', 'afterSha256')), 'invalid hashes')
    return manifest, patch, files


def git(repo, *args, data=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
    env['GIT_CEILING_DIRECTORIES'] = str(repo.parent)
    return subprocess.check_output(['git', *args], cwd=repo, env=env, input=data)


def trial_records(repo, names, patch):
    """Check both directions on the targeted Kotlin files only, never a copy of the live app tree."""
    with tempfile.TemporaryDirectory() as temp:
        trial = Path(temp).resolve()
        records = []
        for name in names:
            raw = safe(repo, name).read_bytes()
            target = trial / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(raw)
            records.append({'path': name, 'beforeSha256': sha(raw)})
        git(trial, 'apply', '--no-index', '--whitespace=error-all', data=patch)
        for item in records:
            item['afterSha256'] = sha((trial / item['path']).read_bytes())
        git(trial, 'apply', '--no-index', '--reverse', '--whitespace=nowarn', data=patch)
        require(all(sha((trial / item['path']).read_bytes()) == item['beforeSha256'] for item in records),
                'patch did not round trip')
        return records


def generate(source):
    source = source.resolve(strict=True)
    digest = hashlib.sha256()
    for path in PREP['files'](source):
        digest.update(path.relative_to(source).as_posix().encode() + b'\0')
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    require(digest.hexdigest() == PREP['SOURCE_DIGEST'], 'expected clean upstream source archive')
    patch, paths, files = inputs()
    require(not any(safe(source, name).exists() for name in files), 'upstream filename collision')
    return dict(metadata(patch, files), files=trial_records(source, paths, patch),
                protected={name: sha(safe(source, name).read_bytes()) for name in PROTECTED})


def inspect(repo, manifest):
    require(repo.is_dir() and git(repo, 'rev-parse', 'HEAD').decode().strip() == REVISION,
            'HEAD differs from the platform pin')
    for name, expected in manifest['protected'].items():
        require(sha(safe(repo, name).read_bytes()) == expected, f'protected input changed: {name}')
    states = []
    for item in manifest['files']:
        name = item['path']
        current = sha(safe(repo, name).read_bytes())
        require(current in (item['beforeSha256'], item['afterSha256']), f'preserving local edit: {name}')
        states.append(current == item['afterSha256'])
    for name, expected in manifest['additions'].items():
        path = safe(repo, name)
        require(not path.exists() or (path.is_file() and sha(path.read_bytes()) == expected),
                f'preserving conflicting file: {name}')
        states.append(path.exists())
    require(all(states) or not any(states), 'partial integration, inspect before continuing')
    return all(states)


def apply(source_root, results_dir, verify_only=False):
    manifest, patch, files = load_contract()
    repo = safe(Path(source_root).resolve(), REPOSITORY)
    if not inspect(repo, manifest):
        require(not verify_only, 'not integrated')
        names = [item['path'] for item in manifest['files']]
        require(trial_records(repo, names, patch) == manifest['files'], 'patch output differs from manifest')
        git(repo, 'apply', '--no-index', '--whitespace=error-all', data=patch)
        for name, data in files.items():
            path = safe(repo, name)
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open('xb') as stream:
                stream.write(data)
        require(inspect(repo, manifest), 'integration failed')
    git(repo, 'apply', '--no-index', '--reverse', '--check', '--whitespace=nowarn', data=patch)
    report = safe(Path(results_dir).resolve(), 'seedvault-setup-integration.json')
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(json.dumps({
        'schema': 'taku.seedvault-setup-integration/1', 'revision': REVISION,
        'manifestSha256': sha(MANIFEST.read_bytes()), 'sourcePatchVerified': True,
        'seedvaultCompiled': False, 'deviceVerified': False,
    }, indent=2) + '\n')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check-inputs', action='store_true')
    parser.add_argument('--print-manifest', type=Path, metavar='CLEAN_SEEDVAULT')
    parser.add_argument('--source-root', type=Path)
    parser.add_argument('--results-dir', type=Path)
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    if args.print_manifest:
        print(json.dumps(generate(args.print_manifest), indent=2))
    elif args.check_inputs:
        load_contract()
        print('seedvault-setup inputs verified')
    elif not args.source_root or not args.results_dir:
        parser.error('supply --source-root and --results-dir')
    else:
        print(apply(args.source_root, args.results_dir, args.verify_only))
