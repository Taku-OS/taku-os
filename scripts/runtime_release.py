#!/usr/bin/env python3
"""Promote one tested ARM64 runtime, retaining the other signed release entries."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import time
import urllib.request

import codex_prebuilt
from nightly_pipeline import DEFAULT_PUBLIC_URL, NightlyError, R2Client, sha256_file
from runtime_upstream import version

ROOT = Path(__file__).resolve().parents[1]
ACP = runpy.run_path(str(ROOT / 'adapters/multi-runtime/prepare-rom.py'))
CHANNEL = 'runtimes/stable-v1.json'
VENDOR = 'https://downloads.claude.ai/claude-code-releases/{}/linux-arm64-musl/claude'
LIBS = {'bin/ld-musl': 'ld-musl-aarch64.so.1',
        'etc/taku-acp/lib/libgcc_s.so.1': 'libgcc_s.so.1',
        'etc/taku-acp/lib/libstdc++.so.6': 'libstdc++.so.6'}
CHECKS = ('preinstalled', 'onDemand', 'idleSwitch', 'handshake', 'restoreSession',
          'tools', 'rollback', 'dataCompatible', 'licenses')


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':')).encode()


def artifact_url(name, digest, tag):
    if name == 'claude':
        return VENDOR.format(tag)
    return f'{DEFAULT_PUBLIC_URL}/runtimes/sha256/{digest}/{name}'


def codex_files(root, lock):
    tag = lock['version']
    version(tag)
    pins = {a['path']: a for a in lock['assets']}
    main = pins[codex_prebuilt.DIRECTORY + 'codex.tar.gz']
    companion = pins[codex_prebuilt.DIRECTORY + 'code-mode-host.tar.gz']
    require(companion['url'] == f'https://github.com/openai/codex/releases/download/rust-v{tag}/'
            'codex-code-mode-host-aarch64-unknown-linux-musl.tar.gz', 'Codex companion version mismatch')
    sources = main['sourceInputs']
    prefix = 'adapters/codex-runtime/'
    for path in (f'plugin-transaction/codex-{tag}.patch', 'plugin-transaction/transaction.rs',
                 'retire-panel-tools.patch', 'build-source-experiment.sh'):
        require(prefix + path in sources, 'Missing Codex build inputs')
    for path, expected in sources.items():
        require(path.startswith(prefix) and '..' not in Path(path).parts and
                sha256_file(root / path) == expected, 'Codex sources differ from build lock')
    require(re.fullmatch('[0-9a-f]{64}', main['executableSha256']), 'Missing patched Codex hash')
    codex_prebuilt.stage(root, lock['assets'])
    return tag, [root / codex_prebuilt.DIRECTORY / name for _, _, name in codex_prebuilt.EXECUTABLES], {}


def acp_files(root, runtime):
    assets = ACP['native_inputs'](root)
    ACP['staged_paths'](root, assets)
    stage = root / ACP['ROM']
    pinned = json.loads((stage / 'manifest.json').read_text())['files']
    files = [stage / 'node', stage / 'modules.tar.gz']
    if runtime == 'claude':
        cli = next(a for a in assets if Path(a['path']).name == 'claude-bin')
        tag = cli['url'].split('/')[-3]
        require(cli['url'] == VENDOR.format(tag) and cli['sha256'] == pinned['claude'] and
                cli['bytes'] == (stage / 'claude').stat().st_size, 'Claude vendor pin mismatch')
        files.append(stage / 'claude')
    else:
        packages = json.loads((root / ACP['ADAPTER'] / 'package-lock.json').read_text())['packages']
        tag = packages['node_modules/@deepseek-ai/dsh']['version']
    version(tag)
    rom = {path: pinned[name] for path, name in LIBS.items()}
    links = {}
    for path in (stage / 'native').rglob('*'):
        if not path.is_file():
            continue
        name = path.relative_to(stage).as_posix()
        prefix = 'etc/taku-acp/' if path.suffix == '.node' or '.so' in path.name else 'bin/taku-acp-'
        rom[prefix + name] = pinned[name]
        links[path.relative_to(stage / 'native').as_posix()] = '/system_ext/' + prefix + name
    # Repeat the ROM's path, symlink, ABI and entry-point checks. Recompute the
    # extracted tree pin instead of trusting a sidecar copied from another build.
    with tempfile.TemporaryDirectory() as scratch:
        verify_dir = Path(scratch)
        for name in ('modules.tar.gz', 'native'):
            (verify_dir / name).symlink_to((stage / name).resolve())
        ACP['verify_staged_archive'](verify_dir, links)
        tree = verify_dir / 'modules.tree'
        require(sha256_file(tree) == pinned['modules.tree'], 'ACP tree mismatch')
        tree_digest = tree.read_text().strip()
    for path in files:
        require(sha256_file(path) == pinned[path.name], 'Incomplete ACP staging manifest')
    return tag, files, {'tree': tree_digest, 'romFiles': rom}


def candidate(root, runtime, revision, required_rom, min_api=1):
    require(0 < revision < 2**31 and 0 < min_api < 2**31, 'Invalid revision or runtime API')
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9 ._+-]{0,47}', required_rom), 'Invalid ROM label')
    if runtime == 'codex':
        tag, files, metadata = codex_files(root, json.loads((root / 'image/runtime-assets.lock.json').read_text()))
    else:
        tag, files, metadata = acp_files(root, runtime)
    entries = []
    for path in files:
        size = path.stat().st_size
        require(path.is_file() and not path.is_symlink() and 0 < size <= 1 << 30, 'Invalid artifact')
        if path.name != 'modules.tar.gz':
            require(ACP['elf_machine'](path) == 183, 'Expected ARM64 ELF')
        digest = sha256_file(path)
        entries.append(dict(name=path.name, bytes=size, sha256=digest, url=artifact_url(path.name, digest, tag)))
    release = dict(id=runtime, version=tag, revision=revision, minApi=min_api, requiredRom=required_rom,
                   dataSchema=1, abi='arm64-v8a', files=entries, **metadata)
    return release, {path.name: path for path in files if path.name != 'claude'}


def evidence_id(release):
    return hashlib.sha256(canonical(release)).hexdigest()


def check_evidence(release, report):
    require(report.get('candidateSha256') == evidence_id(release), 'QA report belongs to another candidate')
    for key in CHECKS:
        require(report.get('checks', {}).get(key) is True, f'Missing or failed QA check: {key}')


def openssl(*args, data=b''):
    return subprocess.run(['openssl', *args], input=data, capture_output=True, check=True, timeout=60).stdout


def check_channel(root, public_der=None):
    config = json.loads((root / ACP['ADAPTER'] / 'runtime-channel.json').read_text())
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_text())
    packages = json.loads((root / ACP['ADAPTER'] / 'package-lock.json').read_text())['packages']
    cli = next(a for a in lock['assets'] if Path(a['path']).name == 'claude-bin')
    expected = dict(codex=lock['version'], claude=cli['url'].split('/')[-3],
                    dsh=packages['node_modules/@deepseek-ai/dsh']['version'])
    require(config['versions'] == expected, 'ROM runtime versions differ from locked inputs')
    pin = base64.b64decode(config['publicKey'], validate=True)
    if pin:
        normalized = openssl('rsa', '-pubin', '-inform', 'DER', '-pubout', '-outform', 'DER', data=pin)
        description = openssl('rsa', '-pubin', '-inform', 'DER', '-noout', '-text', data=pin)
        bits = re.search(rb'\(([0-9]+) bit\)', description)
        require(normalized == pin and bits and int(bits[1]) >= 2048, 'Expected an RSA SPKI (2048 bits or larger)')
    if public_der is not None:
        require(pin and pin == public_der.read_bytes(), 'Release key does not match the ROM channel')


def verify(envelope, public_der):
    require(len(envelope) <= 128 * 1024, 'Catalog too large')
    parsed = json.loads(envelope)
    payload = base64.b64decode(parsed['payload'], validate=True)
    signature = base64.b64decode(parsed['signature'], validate=True)
    require(len(signature) >= 256, 'RSA key too small')
    with tempfile.TemporaryDirectory() as directory:
        sig = Path(directory) / 'sig'
        sig.write_bytes(signature)
        pem = Path(directory) / 'pub'
        pem.write_bytes(openssl('rsa', '-pubin', '-inform', 'DER', '-in', public_der, '-pubout'))
        openssl('dgst', '-sha256', '-verify', pem, '-signature', sig, data=payload)
    value = json.loads(payload)
    require(value['schema'] == 1, 'Unexpected channel schema')
    return value


def sign(catalog, private, public_der):
    payload = canonical(catalog)
    signature = openssl('dgst', '-sha256', '-sign', private, data=payload)
    envelope = canonical(dict(payload=base64.b64encode(payload).decode(), signature=base64.b64encode(signature).decode()))
    require(verify(envelope, public_der) == catalog, 'Signing key mismatch')
    return envelope


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise ValueError('Delivery URL redirected')


def readback(url, size, digest):
    request = urllib.request.Request(url, headers={'Accept-Encoding': 'identity', 'Cache-Control': 'no-cache'})
    with urllib.request.build_opener(NoRedirect).open(request, timeout=90) as src:
        require(src.status == 200 and src.headers.get('Content-Length') == str(size) and
                not src.headers.get('Transfer-Encoding'), 'Unreadable public asset')
        actual = hashlib.sha256()
        count = 0
        while chunk := src.read(1024 * 1024):
            count += len(chunk)
            require(count <= size, 'Oversized public asset')
            actual.update(chunk)
        require((count, actual.hexdigest()) == (size, digest), 'Public readback failed')


def publish(store, release, files, private, public_der, serial):
    # Use the origin ETag for CAS. Two concurrent publishers must never lose
    # one another's independent updates, even when the public edge is stale.
    status, headers, previous = store._request('GET', CHANNEL)
    if status == 404:
        entries = {}
        condition = {'If-None-Match': '*'}
    else:
        require(status == 200, 'Could not read channel')
        current = verify(previous, public_der)
        require(serial > current['serial'], 'Stale serial')
        entries = {entry['id']: entry for entry in current['releases']}
        condition = {'If-Match': headers['etag']}
    old = entries.get(release['id'])
    if old and old != release:
        require(release['revision'] > old['revision'] and version(release['version']) >= version(old['version']),
                'Runtime downgrade or revision reuse')
    entries[release['id']] = release
    checked = set()
    for item in entries.values():
        for asset in item['files']:
            name, digest, size = asset['name'], asset['sha256'], asset['bytes']
            url = artifact_url(name, digest, item['version'])
            require(url == asset['url'], 'Unexpected delivery URL')
            if url in checked:
                continue
            if item is release and name != 'claude':
                path = files[name]
                key = url.removeprefix(DEFAULT_PUBLIC_URL + '/')
                stored = store.object_sha256(key)
                if stored is None:
                    require(sha256_file(path) == digest, 'Artifact changed since QA')
                    store.put_file(key, path, cache_control='public, max-age=31536000, immutable')
                    stored = store.object_sha256(key)
                require(stored == (size, digest), 'Immutable object mismatch')
            readback(url, size, digest)
            checked.add(url)
    catalog = dict(schema=1, serial=serial, expires=int(time.time()) + 30 * 86400,
                   releases=sorted(entries.values(), key=lambda entry: entry['id']))
    envelope = sign(catalog, private, public_der)
    headers = {'Content-Type': 'application/json', 'Cache-Control': 'no-store', **condition}
    status, _, _ = store._request('PUT', CHANNEL, body=envelope, extra_headers=headers, max_attempts=1)
    require(status in (200, 204), 'Channel write failed or raced another publisher. Check origin before retrying')
    readback(f'{DEFAULT_PUBLIC_URL}/{CHANNEL}', len(envelope), hashlib.sha256(envelope).hexdigest())


def preview(release, files, directory):
    """Sign a one-day, QA-only feed. No production inputs, network or saved private key."""
    require(directory and not directory.resolve().is_relative_to(ROOT), 'Choose --directory outside the repository')
    directory.mkdir(mode=0o700)
    with tempfile.TemporaryDirectory() as scratch:
        key = Path(scratch) / 'qa'
        pub = directory / 'qa-public.der'
        openssl('genrsa', '-out', key, '2048')
        openssl('rsa', '-in', key, '-pubout', '-outform', 'DER', '-out', pub)
        for entry in release['files']:
            if entry['name'] == 'claude':
                continue
            dest = directory / entry['url'].removeprefix(DEFAULT_PUBLIC_URL + '/')
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(files[entry['name']], dest)
            require(sha256_file(dest) == entry['sha256'], 'QA copy differs from tested release')
        payload = dict(schema=1, serial=1, expires=int(time.time()) + 86400, releases=[release])
        (directory / CHANNEL).write_bytes(sign(payload, key, pub))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['plan', 'preview', 'publish'])
    parser.add_argument('--id', required=True, choices=['codex', 'claude', 'dsh'])
    parser.add_argument('--revision', type=int, required=True)
    parser.add_argument('--required-rom', required=True)
    parser.add_argument('--min-api', type=int, default=1)
    parser.add_argument('--directory', type=Path, help='New directory for an offline QA preview')
    parser.add_argument('--evidence', type=Path)
    parser.add_argument('--private-key', type=Path)
    parser.add_argument('--public-key', type=Path)
    parser.add_argument('--serial', type=int)
    args = parser.parse_args()
    release, files = candidate(ROOT, args.id, args.revision, args.required_rom, args.min_api)
    if args.command != 'publish':
        if args.command == 'preview':
            preview(release, files, args.directory)
        print(json.dumps(dict(release=release, candidateSha256=evidence_id(release), requiredChecks=CHECKS), indent=2))
        return
    require(args.serial and 0 < args.serial < 2**53, 'A positive --serial is required')
    require(args.evidence and args.private_key and args.public_key, 'QA evidence and signing keys required')
    key = args.private_key
    require(key.is_file() and not key.is_symlink() and not key.resolve().is_relative_to(ROOT) and
            key.stat().st_mode & 0o077 == 0, 'Use a private signing file outside the repository (mode 0600)')
    check_channel(ROOT, args.public_key)
    require(openssl('rsa', '-in', key, '-pubout', '-outform', 'DER') == args.public_key.read_bytes(),
            'Private key does not match the ROM channel')
    check_evidence(release, json.loads(args.evidence.read_text()))
    store = R2Client.from_env()
    require(store.use_tls, 'R2 requires HTTPS')
    publish(store, release, files, key, args.public_key, args.serial)
    print(f'Published and verified {CHANNEL} serial {args.serial}')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, OSError, NightlyError, subprocess.SubprocessError) as exc:
        raise SystemExit(str(exc) if isinstance(exc, ValueError) else
                         f'{type(exc).__name__}: check verified inputs, signing keys and delivery status') from None
