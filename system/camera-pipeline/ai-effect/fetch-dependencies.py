#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Fetch only exact official artifacts in dependencies.lock.json; verify every cache hit."""
import argparse
import concurrent.futures
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
DEFAULT_OUTPUT = ROOT / 'out/camera-pipeline-p0/ai-effect/deps'

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def verify(path, artifact):
    return (path.is_file() and path.stat().st_size == artifact['bytes']
            and digest(path) == artifact['sha256'])

def fetch(artifact, output, offline):
    name = artifact['file']
    if Path(name).name != name:
        raise ValueError('lock artifact must be a plain file name')
    target = output / name
    if verify(target, artifact):
        return name + ' verified'
    if target.exists():
        raise SystemExit(f'{target}: cached bytes do not match lock; preserve and inspect manually')
    if offline:
        raise SystemExit(f'{name}: absent from offline cache')
    temporary = target.with_suffix(target.suffix + '.download')
    subprocess.run(['curl', '--fail', '--silent', '--show-error', '--location', '--retry', '2',
                    '--max-time', '120', artifact['url'], '--output', str(temporary)], check=True)
    if not verify(temporary, artifact):
        raise SystemExit(f'{name}: downloaded bytes do not match pinned SHA/size: {temporary}')
    temporary.replace(target)
    return name + ' downloaded and verified'

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--engine', choices=['mlkit', 'mediapipe'], default='mlkit')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--gradle-cache', type=Path, help='Read-only Gradle modules-2/files-2.1 cache')
    parser.add_argument('--file-cache', action='append', type=Path, default=[], help='Read-only flat cache, e.g. Gradle distribution ZIP')
    args = parser.parse_args()
    if args.output is None:
        args.output = DEFAULT_OUTPUT if args.engine == 'mediapipe' else DEFAULT_OUTPUT.with_name('deps-mlkit')
    args.output.mkdir(parents=True, exist_ok=True)
    lock = json.loads((HERE / ('mlkit-dependencies.lock.json' if args.engine == 'mlkit' else 'dependencies.lock.json')).read_text())
    artifacts = lock['artifacts'] + lock.get('toolchainArtifacts', [])
    for artifact in artifacts:
        target = args.output / artifact['file']
        if target.exists(): continue  # fetch() verifies it and refuses different bytes.
        candidates = [directory / artifact['file'] for directory in args.file_cache]
        if args.gradle_cache and artifact['role'] == 'runtime':
            group, name, version = artifact['coordinate'].split(':')[:3]
            candidates.extend((args.gradle_cache / group / name / version).glob('*/' + artifact['file']))
        for source in candidates:
            if not source.is_file(): continue
            if not verify(source, artifact):
                raise SystemExit(f'{source}: local cache bytes do not match independent lock')
            temporary = target.with_suffix(target.suffix + '.cache-copy')
            shutil.copyfile(source, temporary)
            if not verify(temporary, artifact): raise SystemExit('Local cache copy changed')
            temporary.replace(target)
            break
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as executor:
        futures = [executor.submit(fetch, a, args.output, args.offline) for a in artifacts]
        for future in futures:
            print(future.result())
    print(f'{len(artifacts)} pinned artifacts verified')

if __name__ == '__main__':
    main()
