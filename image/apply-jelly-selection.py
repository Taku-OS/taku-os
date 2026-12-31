#!/usr/bin/env python3
"""Forward read-only web selections from the pinned system browser to Sidekick."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess

UPSTREAM = '25e3c9a1e8f697f1658a216dfb6999f4ea279cd8'
REPOSITORY = 'packages/apps/Jelly'
TARGET = 'app/src/main/java/org/lineageos/jelly/webview/WebViewExt.kt'
PATCH = Path(__file__).resolve().parent / 'jelly' / 'selection.patch'


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def apply(source_root, results_dir, verify_only=False):
    manifest = json.loads(PATCH.with_name('manifest.json').read_text())
    entry, = manifest['files']
    if (manifest['schema'] != 'taku.jelly-selection-patch/1' or manifest['upstreamCommit'] != UPSTREAM
            or manifest['repository'] != REPOSITORY or manifest['patch'] != PATCH.name
            or entry['path'] != TARGET or digest(PATCH) != manifest['patchSha256']):
        raise ValueError('Unexpected Jelly patch contract')
    repo = Path(source_root) / REPOSITORY
    target = repo / TARGET
    git = ['git', '-C', str(repo)]
    if subprocess.check_output([*git, 'rev-parse', 'HEAD'], text=True).strip() != UPSTREAM:
        raise ValueError('Jelly source revision differs from platform.xml')
    if target.resolve() != repo.resolve() / TARGET:
        raise ValueError('Unexpected Jelly target path')
    command = [*git, 'apply', '--whitespace=error']
    if not verify_only and digest(target) == entry['beforeSha256']:
        subprocess.run([*command, '--check', str(PATCH)], check=True)
        subprocess.run([*command, str(PATCH)], check=True)
    if digest(target) != entry['afterSha256']:
        raise ValueError('Unexpected Jelly selection source. Preserve and inspect ' + str(target))
    subprocess.run([*command, '--reverse', '--check', str(PATCH)], check=True)
    record = {'schema': 'taku.jelly-selection/1', 'upstreamCommit': UPSTREAM,
              'patchSha256': manifest['patchSha256'], 'sourcePatchVerified': True}
    out = Path(results_dir)
    out.mkdir(parents=True, exist_ok=True)
    (out / 'jelly-selection.json').write_text(json.dumps(record, indent=2) + '\n')
    return record


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', required=True)
    parser.add_argument('--results-dir', required=True)
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    print(json.dumps(apply(args.source_root, args.results_dir, args.verify_only)))
