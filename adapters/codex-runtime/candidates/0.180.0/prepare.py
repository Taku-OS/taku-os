#!/usr/bin/env python3
"""Rebuild the reviewed Codex source tree and verify all binary inputs outside the ROM checkout."""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tarfile

HERE = Path(__file__).resolve().parent
RUNTIME = HERE.parents[1]
SOURCE = 'https://codeload.github.com/openai/codex/tar.gz/refs/tags/rust-v0.180.0'
RELEASE = 'https://github.com/openai/codex/releases/download/'
REVISION = 'cc8ab2ea5654c15673ca3095fee461c88429a0c3'
COMPANION = 'codex-code-mode-host-aarch64-unknown-linux-musl'
PREFIX = 'ptrcomp_sandbox_release_aarch64-unknown-linux-musl'
ZIG = {
    'aarch64': 'ab64e3ea277f6fc5f3d723dcd95d9ce1ab282c8ed0f431b4de880d30df891e4f',
    'x86_64': '473ec26806133cf4d1918caf1a410f8403a13d979726a9045b421b685031a982',
}


def check(path, digest):
    if path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f'Unexpected bytes in {path.name}')


def prepare(work, host, cache):
    if work.is_relative_to(RUNTIME.parents[1]) or not work.is_absolute() or ',' in str(work):
        raise ValueError('Use a fresh absolute directory outside the checkout without commas')
    work.mkdir(parents=True, exist_ok=False)
    artifacts = work / 'artifacts'
    artifacts.mkdir()

    def stage(name, url, digest):
        target = artifacts / name
        if cache:
            check(cache / name, digest)
            shutil.copyfile(cache / name, target)
        else:
            subprocess.run(['curl', '--proto', '=https', '-fsSL', '--retry', '2', url, '-o', target], check=True)
        check(target, digest)
        return target

    archive = stage('codex-source.tar.gz', SOURCE, 'fe7c2c5b7f594c902a23098c88529020372ad0f48227b2a01c16a15c7a6d115d')
    with tarfile.open(archive) as source:
        if source.pax_headers.get('comment') != REVISION:
            raise ValueError('Unexpected upstream revision')
        source.extractall(work, filter='data')
    tree = work / 'source'
    (work / 'codex-rust-v0.180.0').rename(tree)
    plugin = HERE / 'plugin-transaction/codex-0.180.0.patch'
    panel = HERE / 'retire-panel-tools.patch'
    transaction = RUNTIME / 'plugin-transaction/transaction.rs'
    check(plugin, '48dc2667e78e1c39f79acb5f2dd79cc8aee752a97b1eb5b49c5a73230c8fa7fe')
    check(panel, '98a1c7169dd4876aa9a06793816c4f3e98b381b1570e6d83de7706af7832a038')
    check(transaction, '2fed31d8a2834b58b5a5306c185689c43cb2f180e86cb6597763338b50eb1468')
    for patch in (plugin, panel):
        subprocess.run(['git', 'apply', '--whitespace=error', patch], cwd=tree, check=True)
    shutil.copyfile(transaction, tree / 'codex-rs/config/src/plugin_transaction.rs')
    for patch in (panel, plugin):
        subprocess.run(['git', 'apply', '--reverse', '--check', patch], cwd=tree, check=True)

    # Upstream tags bump workspace.version but retain 0.0.0 in Cargo.lock.
    lock = tree / 'codex-rs/Cargo.lock'
    check(lock, '169a68a2814a9c7a7c19991fc332e6d9aecb7bcaf1ebfe19eb201b1506940c62')
    lock.write_bytes(lock.read_bytes().replace(b'version = "0.0.0"\n', b'version = "0.180.0"\n'))
    check(lock, '7c5ca6be121cd2e6001b89aa8dcdd4d49ff589f340ac97823bbf0f8e33a8eb60')

    manifest = 'rusty_v8_' + PREFIX + '.sha256'
    pins = tree / 'third_party/v8/rusty_v8_152_2_0_release_manifests.sha256'
    digest = next(row.split()[0] for row in pins.read_text().splitlines() if row.endswith('  ' + manifest))
    base = RELEASE + 'rusty-v8-v152.2.0/'
    rows = stage(manifest, base + manifest, digest).read_text().splitlines()
    expected = {'librusty_v8_' + PREFIX + '.a.gz', 'src_binding_' + PREFIX + '.rs'}
    if len(rows) != 2 or {row.split()[1] for row in rows} != expected:
        raise ValueError('Unexpected V8 manifest')
    for row in rows:
        digest, name = row.split()
        stage(name, base + name, digest)
    stage('zig.tar.xz', f'https://ziglang.org/download/0.14.0/zig-linux-{host}-0.14.0.tar.xz', ZIG[host])
    companion = stage('code-mode-host.tar.gz', RELEASE + 'rust-v0.180.0/' + COMPANION + '.tar.gz',
                      'e8bf862489d767f387807ddfd3b1c2c5fd51ecfba38d9fc432a35c83b92590e8')
    with tarfile.open(companion) as tar:
        members = [m for m in tar if m.name == COMPANION]
        if len(members) != 1 or not members[0].isfile():
            raise ValueError('Expected a single code-mode host executable')
        host_binary = artifacts / 'codex-code-mode-host'
        host_binary.write_bytes(tar.extractfile(members[0]).read())
        check(host_binary, '5b04ca9d454276596cfe9eae0b86122f6ce48cf999162dd72de374df59745773')
        host_binary.chmod(0o755)
    print('Verified source, both patches, transaction module, lock, V8, Zig and companion.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('host', choices=ZIG)
    parser.add_argument('--cache', type=Path, help='Use only the exact, previously downloaded input files')
    args = parser.parse_args()
    prepare(args.work.resolve(), args.host, args.cache)
