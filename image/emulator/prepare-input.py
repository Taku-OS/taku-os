#!/usr/bin/env python3
"""Seal a development image input without publishing or rewriting release locks."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tarfile
import tempfile

sys.dont_write_bytecode = True


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def git(root, *args):
    return subprocess.check_output(['git', *args], cwd=root, text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--arch', choices=('arm64', 'x86_64'),
                        default=os.environ.get('TAKU_EMULATOR_ARCH', 'arm64'), help='Target image architecture')
    parser.add_argument('--source', type=Path, required=True, help='Clean committed project checkout')
    parser.add_argument('--agent-build', type=Path, required=True, help='Checkout where npm run build:android completed')
    parser.add_argument('--cache', type=Path, action='append', default=[], help='Additional roots with locked dependencies')
    parser.add_argument('--tools', type=Path, required=True, help='Android build-tools directory')
    parser.add_argument('--include-tryon', action='store_true',
                        help='Seal verified TryOn Soong archives (also enabled by TAKU_PREINSTALL_TRYON=true)')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    include_tryon = args.include_tryon or os.environ.get('TAKU_PREINSTALL_TRYON') == 'true'
    source, agent, output = args.source.resolve(), args.agent_build.resolve(), args.output.resolve()
    if git(source, 'status', '--porcelain', '--untracked-files=no'):
        raise ValueError('Use a clean source worktree to avoid concurrent edits')
    source_commit = git(source, 'rev-parse', 'HEAD')
    if output.exists():
        raise ValueError('Output already exists; use a new snapshot directory')
    agent_code = runpy.run_path(str(source / 'image/agent_ui.py'))
    expected = agent_code['source_inputs'](source)
    if expected != agent_code['source_inputs'](agent):
        raise ValueError('Agent build sources differ from the image sources')
    apk = agent / 'system/agent-app/out/TakuAgent.apk'
    identity = agent_code['apk_identity'](apk, args.tools / 'aapt2', args.tools / 'apksigner')
    identity.update(sha256=sha(apk), sourceInputs=expected, sourceCommit=git(agent, 'rev-parse', 'HEAD'))
    assets = []
    for name in ('image/runtime-assets.lock.json', 'system/assistant/markdown-dependencies.json',
                 'system/audio-engine/rom-input-lock.json', 'system/memory/vector-dependencies.json'):
        assets += json.loads((source / name).read_text())['assets']
    ime = json.loads((source / 'system/inputmethod/rom-input-lock.json').read_text())
    assets += [{'path': ime['path'], 'sha256': ime['sha256']}, *ime['jni']]
    # Android.bp references the staged FlClash JNI, so Soong needs it in every snapshot.
    flclash = source / 'adapters/network-client/rom-jni-lock.json'
    if flclash.is_file():
        assets += json.loads(flclash.read_text())['jni']
    if include_tryon:
        tryon_lock = json.loads((source / 'system/tryon/app/dependencies.lock.json').read_text())['artifacts']
        assets += [{'path': 'system/tryon/app/downloads/' + a['file'], 'sha256': a['sha256']} for a in tryon_lock]
    assets = [a for a in assets if a['path'] != 'system/agent-app/out/TakuAgent.apk']
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=output.name + '.', dir=output.parent) as temp:
        root = Path(temp) / 'snapshot'
        root.mkdir()
        app_kit_files = {'tooling/app-kit/' + name for name in (source / 'image/app-kit-files.txt').read_text().splitlines()}
        for name in git(source, 'ls-files', '-z').split('\0'):
            if not name:
                continue
            if not (name == 'Android.bp' or name.split('/')[0] in ('system', 'image', 'adapters', 'core', 'spec', 'scripts')
                    or name in app_kit_files or name == 'tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java'):
                continue
            p = source / name
            if p.is_symlink() or not p.is_file():
                raise ValueError('Expected ordinary source: ' + name)
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(p, target)
        runpy.run_path(str(source / 'image/app-kit-native.py'))['stage'](source, root, arch=args.arch, cache_roots=args.cache)
        for item in assets:
            name = item['path']
            if Path(name).is_absolute() or '..' in Path(name).parts:
                raise ValueError('Unsafe asset path')
            candidates = [r / name for r in (source, *args.cache)]
            p = next((p for p in candidates if p.is_file() and not p.is_symlink() and sha(p) == item['sha256']), None)
            if p is None:
                raise ValueError('Missing locked dependency: ' + name)
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(p, target)
        # Unpack immutable Codex binaries required by Android.bp (taku-codex-runtime, taku-code-mode-host).
        codex_lock = json.loads((source / 'image/runtime-assets.lock.json').read_text())['assets']
        codex_item = next((i for i in codex_lock if i['path'] == 'adapters/codex-runtime/downloads/codex.tar.gz'), None)
        if codex_item is not None:
            for archive_rel, member_name, dest_rel, expected_sha in (
                ('adapters/codex-runtime/downloads/codex.tar.gz', 'codex-aarch64-unknown-linux-musl',
                 'adapters/codex-runtime/downloads/codex-aarch64-unknown-linux-musl', codex_item.get('executableSha256')),
                ('adapters/codex-runtime/downloads/code-mode-host.tar.gz', 'codex-code-mode-host-aarch64-unknown-linux-musl',
                 'adapters/codex-runtime/downloads/codex-code-mode-host', None),
            ):
                with tarfile.open(root / archive_rel, 'r:gz') as tar:
                    data = tar.extractfile(tar.getmember(member_name)).read()
                actual_sha = hashlib.sha256(data).hexdigest()
                if expected_sha and actual_sha != expected_sha:
                    raise ValueError(f'Extracted {member_name} SHA mismatch: {actual_sha} != {expected_sha}')
                dest = root / dest_rel
                dest.write_bytes(data)
                dest.chmod(0o755)
        target = root / 'system/agent-app/out/TakuAgent.apk'
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(apk, target)
        # The verified build checkout has npm dependencies; snapshots deliberately do not.
        subprocess.run(['node', str(agent / 'system/agent-app/scripts/export-reply-contract.ts'),
                        str(root / 'system/assistant/out/reply-assets/native/reply-contract.json')], check=True)
        subprocess.run(['python3', str(root / 'scripts/prepare-memory-vectors.py')], check=True)
        subprocess.run(['python3', str(root / 'system/inputmethod/prepare-rom.py'), '--verify-only'], check=True)
        audio = runpy.run_path(str(root / 'system/audio-engine/prepare-rom.py'))
        model_manifest = json.loads((root / 'system/audio-engine/prebuilt/models/manifest.json').read_text())
        names = sorted([a['path'] for a in model_manifest['files']] + ['manifest.json'])
        (root / 'system/audio-engine/models/rom-files.mk').write_text(audio['model_makefile'](names))
        (root / 'system/audio-engine/prebuilt/Android.bp').write_text(audio['voice_blueprint'](names))
        audio['validate_inputs'](root, json.loads((root / 'system/audio-engine/rom-input-lock.json').read_text()))
        files = [{'path': str(p.relative_to(root)), 'sha256': sha(p)} for p in sorted(root.rglob('*')) if p.is_file()]
        value = {'schema': 'taku.emulator-input/1', 'source': {'commit': source_commit,
                 'credentialsIncluded': False}, 'agent': identity, 'files': files,
                 'digest': hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest()}
        if include_tryon:
            value['tryonPreinstall'] = True
        (root / 'emulator-input.json').write_text(json.dumps(value, indent=2) + '\n')
        # Catch source changes during input preparation, including edits in the build checkout.
        if (git(source, 'rev-parse', 'HEAD') != source_commit
                or git(source, 'status', '--porcelain', '--untracked-files=no')
                or expected != agent_code['source_inputs'](agent)):
            raise ValueError('Sources changed during snapshot preparation')
        root.rename(output)
    print(output)


if __name__ == '__main__':
    main()
