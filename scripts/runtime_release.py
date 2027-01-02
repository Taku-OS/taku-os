#!/usr/bin/env python3
"""Promote one tested ARM64 runtime, retaining the other signed release entries."""
import argparse
import base64
import gzip
import hashlib
import http.client
import json
from pathlib import Path
import re
import runpy
import shutil
import struct
import subprocess
import tarfile
import tempfile
import time
import urllib.request

import codex_prebuilt
import runtime_upstream as upstream
from nightly_pipeline import DEFAULT_PUBLIC_URL, NightlyError, R2Client, sha256_file

ROOT = Path(__file__).resolve().parents[1]
ACP = runpy.run_path(str(ROOT / 'adapters/multi-runtime/prepare-rom.py'))
SCHEMA = 2
CHANNEL = 'runtimes/stable-v2.json'
PROFILE_FILES = {
    'codex': {name for _, _, name in codex_prebuilt.EXECUTABLES},
    'claude': {'node', 'modules.tar.gz', 'claude'},
    'dsh': {'node', 'modules.tar.gz'},
    'opencode': {'opencode'},
    'agy': {'agy.tar.gz'},
}
RUNTIMES = tuple(PROFILE_FILES)
VENDOR_FILES = {'claude', 'agy.tar.gz'}
OPENCODE = upstream.OC_ARCHIVE
OC_URL = upstream.OC_SITE + '/download/v{}/' + OPENCODE
VENDOR = upstream.CLAUDE + '/{}/linux-arm64-musl/claude'
NODE = 'https://unofficial-builds.nodejs.org/download/release/v{0}/node-v{0}-linux-arm64-musl.tar.xz'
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


def catalog_fields(entries):
    # Older v2 clients reject an unknown runtime in their four-entry array.
    # Keep agy in a separately named field covered by the same catalog signature.
    base = {'releases': []}
    for entry in entries:
        if entry['id'] == 'agy':
            require('agy' not in base, 'Duplicate agy entry')
            base['agy'] = entry
        else:
            base['releases'].append(entry)
    return base


def catalog_entries(catalog):
    entries = catalog['releases']
    require(isinstance(entries, list) and all(isinstance(row, dict) and row.get('id') != 'agy' for row in entries),
            'Invalid v2 runtime array')
    if 'agy' not in catalog:
        return entries
    extra = catalog['agy']
    require(isinstance(extra, dict) and extra.get('id') == 'agy', 'Invalid agy catalog extension')
    return [*entries, extra]


def artifact_url(name, digest, tag):
    require(name != 'agy.tar.gz', 'Use the exact Google download URL for agy')
    if name == 'claude':
        return VENDOR.format(tag)
    return f'{DEFAULT_PUBLIC_URL}/runtimes/sha256/{digest}/{name}'


def codex_files(root, lock, *, local_codex=False):
    tag = lock['version']
    require(upstream.version(tag)[3], 'Expected a stable Codex build')
    pins = {a['path']: a for a in lock['assets']}
    main = pins[codex_prebuilt.DIRECTORY + 'codex.tar.gz']
    companion = pins[codex_prebuilt.DIRECTORY + 'code-mode-host.tar.gz']
    published = re.fullmatch(r'https://github\.com/Taku-OS/taku-os/releases/download/codex-runtime-'
                         + re.escape(tag) + r'(?:-[\w.-]+)?/codex-' + re.escape(tag)
                         + r'-panel-arm64\.tar\.gz', main['url'])
    # Only the local QA catalog accepts a source build before a GitHub release exists.
    local = local_codex and main['url'] == f'local-build:codex-{tag}-panel-arm64.tar.gz'
    require(published or local, 'Codex archive source mismatch')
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


def check_agy_binary(header, size):
    """Check the unmodified Bionic executable without loading or executing it."""
    require(len(header) >= 64 and header[:6] == b'\x7fELF\x02\x01' and
            struct.unpack_from('<HH', header, 16) == (3, 183), 'Expected Android ARM64 PIE')
    offset = struct.unpack_from('<Q', header, 32)[0]
    stride, count = struct.unpack_from('<HH', header, 54)
    require(stride == 56 and count and offset + count * stride <= len(header), 'Invalid ELF program table')
    interpreters, loads = [], []
    for i in range(count):
        kind, _, pos, _, _, n, _, align = struct.unpack_from('<IIQQQQQQ', header, offset + i * stride)
        require(pos + n <= size, 'Invalid ELF segment size')
        if kind == 3:
            require(pos + n <= len(header), 'Unexpected ELF interpreter position')
            interpreters.append(header[pos:pos + n])
        if kind == 1:
            loads.append(align)
    require(interpreters == [b'/system/bin/linker64\x00'] and loads and min(loads) >= 16384,
            'Expected Android linker64 and 16 KiB page support')


def agy_files(root, lock):
    asset = ACP['agy_asset'](lock)
    archive = root / ACP['AGY_ARCHIVE']
    require(archive.resolve() == archive and archive.is_file() and archive.stat().st_size == asset['bytes'],
            'Missing or unexpected agy archive')
    checksum = hashlib.sha512()
    with archive.open('rb') as stream:
        while chunk := stream.read(1 << 20):
            checksum.update(chunk)
    require(checksum.hexdigest() == asset['sha512'] and sha256_file(archive) == asset['sha256'],
            'Google agy archive digest mismatch')
    # The Android host accepts exactly one flat executable. Never extract paths.
    with gzip.open(archive, 'rb') as stream:
        member = tarfile.TarInfo.frombuf(stream.read(512), 'utf-8', 'strict')
        require(member.name == 'antigravity' and member.type in (b'0', b'\0')
                and member.size == asset['executableBytes'], 'Unexpected agy archive member')
        remaining = member.size
        prefix = stream.read(min(65536, remaining))
        check_agy_binary(prefix, remaining)
        digest = hashlib.sha256(prefix)
        remaining -= len(prefix)
        while remaining:
            block = stream.read(min(1 << 20, remaining))
            require(block, 'Truncated agy executable')
            digest.update(block)
            remaining -= len(block)
        tail = stream.read(65537)
        require(1024 + (-member.size % 512) <= len(tail) <= 65536 and not any(tail),
                'Unexpected agy archive trailing data')
        require(digest.hexdigest() == asset['executableSha256'], 'agy executable digest mismatch')
    return lock['version'], [archive], dict(tree=digest.hexdigest(), romFiles={})


def opencode_tag(asset):
    tag = asset['url'].split('/')[-2].removeprefix('v')
    require(upstream.version(tag)[3] and asset['url'] == OC_URL.format(tag), 'OpenCode vendor pin mismatch')
    return tag


def opencode_files(root, lock, rom):
    rel = ACP['DOWNLOADS'] / OPENCODE
    asset = next(a for a in lock['assets'] if a['path'] == str(rel))
    tag = opencode_tag(asset)
    archive = root / rel
    require(archive.is_file() and not archive.is_symlink() and archive.stat().st_size == asset['bytes']
            and sha256_file(archive) == asset['sha256'], 'OpenCode archive differs from lock')
    require(rom.keys() == LIBS.keys() and all(re.fullmatch('[0-9a-f]{64}', item) for item in rom.values()),
            'Expected three pinned OpenCode ROM dependencies')
    # Use the same regular-member-only extraction as Codex. Keep the upstream
    # musl ELF unmodified. The ROM loader opens it via the verified fd.
    binary = archive.parent / 'opencode'
    codex_prebuilt.extract(archive, 'opencode', binary)
    return tag, [binary], {'romFiles': rom}


def check_file(path, expected):
    require(path.is_file() and not path.is_symlink() and sha256_file(path) == expected,
            'File differs from reviewed candidate')


def node_asset(assets):
    asset = next(a for a in assets if Path(a['path']).name.startswith('node-v'))
    tag = Path(asset['path']).name.split('-')[1][1:]
    require(upstream.version(tag)[3] and asset['url'] == NODE.format(tag)
            and asset['path'] == str(ACP['DOWNLOADS'] / Path(asset['url']).name), 'Node source mismatch')
    return asset, tag


def acp_components(root, runtime, assets):
    packages = json.loads((root / ACP['ADAPTER'] / 'package-lock.json').read_text())['packages']
    _, node = node_asset(assets)
    components = {upstream.NODE: node}
    if runtime == 'claude':
        edges = [(None, upstream.ACP), (upstream.ACP, upstream.WRAPPER), (upstream.ACP, upstream.SDK)]
    else:
        edges = [(None, upstream.DSH), (upstream.DSH, upstream.DSH_APP),
                 (upstream.DSH_APP, upstream.DSH_ACP), (upstream.DSH_ACP, upstream.SDK)]
    # Resolve the actual package graph. In particular, DSH may carry a nested
    # ACP SDK at a different version from the SDK used by Claude.
    with tarfile.open(root / ACP['ROM'] / 'modules.tar.gz', 'r:gz') as archive:
        for parent, name in edges:
            nested = f'node_modules/{parent}/node_modules/{name}'
            package = nested if parent and nested in packages else 'node_modules/' + name
            tag = packages[package]['version']
            upstream.version(tag)
            if parent:
                require(packages['node_modules/' + parent]['dependencies'][name] == tag,
                        'Unpinned ACP dependency')
            member = archive.getmember(package + '/package.json')
            require(member.isfile() and member.size <= 1 << 20, 'Invalid ACP package metadata')
            manifest = json.load(archive.extractfile(member))
            require((manifest['name'], manifest['version']) == (name, tag), 'Archive and package lock disagree')
            components[f'{parent} → {name}' if parent else name] = tag
    return components


def acp_files(root, runtime, candidate_lock=None):
    stage = root / ACP['ROM']
    if candidate_lock is None:
        assets = ACP['native_inputs'](root)
        ACP['staged_paths'](root, assets)
        pinned = json.loads((stage / 'manifest.json').read_text())['files']
    else:
        # Only the reviewed lock is authoritative. Ignore staging metadata.
        assets = candidate_lock['assets']
        pinned = candidate_lock['files']
        node, _ = node_asset(assets)
        with tempfile.TemporaryDirectory() as scratch:
            binary = Path(scratch) / 'node'
            member = Path(node['path']).name.removesuffix('.tar.xz') + '/bin/node'
            ACP['extract_member'](root / node['path'], member, binary)
            ACP['set_node_interpreter'](binary)
            check_file(binary, pinned['node'])
        check_file(root / ACP['ADAPTER'] / 'package-lock.json', candidate_lock['packageLockSha256'])
        for name in LIBS.values():
            check_file(stage / name, pinned[name])
            require(ACP['elf_machine'](stage / name) == 183, 'Expected an ARM64 system dependency')
    files = [stage / 'node', stage / 'modules.tar.gz']
    for path in files:
        check_file(path, pinned[path.name])
    components = acp_components(root, runtime, assets)
    if runtime == 'claude':
        cli = next(a for a in assets if Path(a['path']).name == 'claude-bin')
        tag = cli['url'].split('/')[-3]
        require(upstream.version(tag)[3] and cli['url'] == VENDOR.format(tag) and cli['sha256'] == pinned['claude'] and
                cli['bytes'] == (stage / 'claude').stat().st_size, 'Claude vendor pin mismatch')
        check_file(stage / 'claude', pinned['claude'])
        files.append(stage / 'claude')
    else:
        tag = components.pop(upstream.DSH)
    rom = {path: pinned[name] for path, name in LIBS.items()}
    links = {}
    for path in (stage / 'native').rglob('*'):
        if not path.is_file():
            continue
        name = path.relative_to(stage).as_posix()
        check_file(path, pinned[name])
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
    return tag, files, {'tree': tree_digest, 'romFiles': rom, 'components': components}


def candidate(root, runtime, revision, required_rom, min_api=1, candidate_dir=None, *, local_codex=False):
    require(runtime in RUNTIMES, 'Unknown runtime')
    require(0 < revision < 2**31 and 0 < min_api < 2**31, 'Invalid revision or runtime API')
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9 ._+-]{0,47}', required_rom), 'Invalid ROM label')
    external = candidate_dir is not None
    if external:
        root = candidate_dir.resolve()
        require(not root.is_relative_to(ROOT), 'Use a separate candidate directory outside the repository')
        lock = json.loads((root / 'runtime.lock.json').read_text())
        require(lock['id'] == runtime, 'Wrong runtime candidate')
        upstream.version(lock['version'])
        expected = {
            'codex': {codex_prebuilt.DIRECTORY + archive for archive, _, _ in codex_prebuilt.EXECUTABLES},
            'opencode': {str(ACP['DOWNLOADS'] / OPENCODE)},
            'agy': {str(ACP['AGY_ARCHIVE'])},
            'claude': {str(ACP['DOWNLOADS'] / 'claude-bin')},
            'dsh': set(),
        }[runtime]
        if runtime in ('claude', 'dsh'):
            expected.add(node_asset(lock['assets'])[0]['path'])
        names = [a['path'] for a in lock['assets']]
        require(set(names) == expected and len(names) == len(expected), 'Unexpected candidate assets')
        # The shared extractor writes beside the archives. Keep those writes
        # inside the isolated workspace even if a staging directory is a link.
        if runtime in ('codex', 'opencode'):
            folder = root / (codex_prebuilt.DIRECTORY if runtime == 'codex' else ACP['DOWNLOADS'])
            require(folder.resolve() == folder and
                    all(not (folder / (name + '.tmp')).is_symlink() for name in PROFILE_FILES[runtime]),
                    'Unsafe extraction directory')
        for asset in lock['assets']:
            if Path(asset['path']).name in ('claude-bin', OPENCODE, 'agy.tar.gz'):
                continue  # Verified against the staged binary / upstream archive below.
            path = root / asset['path']
            require(path.stat().st_size == asset['bytes'], 'Candidate archive size mismatch')
            check_file(path, asset['sha256'])
    else:
        lock = json.loads((root / 'image/runtime-assets.lock.json').read_text())
    if runtime == 'codex':
        tag, files, metadata = codex_files(root, lock, local_codex=external and local_codex)
    elif runtime == 'agy':
        if not external:
            lock = json.loads((root / ACP['AGY_LOCK']).read_bytes())
        tag, files, metadata = agy_files(root, lock)
    elif runtime == 'opencode':
        if external:
            rom = lock['romFiles']
        else:
            ACP['staged_paths'](root, ACP['native_inputs'](root))
            pinned = json.loads((root / ACP['ROM'] / 'manifest.json').read_text())['files']
            rom = {path: pinned[name] for path, name in LIBS.items()}
        tag, files, metadata = opencode_files(root, lock, rom)
    else:
        tag, files, metadata = acp_files(root, runtime, lock if external else None)
    if external:
        require(tag == lock['version'], 'Runtime version differs from candidate lock')
    entries = []
    for path in files:
        size = path.stat().st_size
        require(path.is_file() and not path.is_symlink() and 0 < size <= 1 << 30, 'Invalid artifact')
        if path.name not in ('modules.tar.gz', 'agy.tar.gz'):
            require(ACP['elf_machine'](path) == 183, 'Expected ARM64 ELF')
        digest = sha256_file(path)
        url = lock['assets'][0]['url'] if runtime == 'agy' else artifact_url(path.name, digest, tag)
        if runtime == 'agy':
            require(digest == lock['assets'][0]['sha256'], 'agy archive changed during review')
        entries.append(dict(name=path.name, bytes=size, sha256=digest, url=url))
    release = dict(id=runtime, version=tag, revision=revision, minApi=min_api, requiredRom=required_rom,
                   dataSchema=1, abi='arm64-v8a', files=entries, **metadata)
    return release, {path.name: path for path in files if path.name not in VENDOR_FILES}


def evidence_id(release):
    return hashlib.sha256(canonical(release)).hexdigest()


def required_checks(release):
    if release['id'] == 'agy':
        return CHECKS + ('googleLogin', 'modelDiscovery', 'noCodex', 'cancellation', 'approval', 'incrementalBytes')
    if release['id'] == 'codex':
        return CHECKS + ('codeMode', 'sandboxRead', 'sandboxWriteDenied')
    return CHECKS


def check_evidence(release, report):
    require(report.get('candidateSha256') == evidence_id(release), 'QA report belongs to another candidate')
    for key in required_checks(release):
        require(report.get('checks', {}).get(key) is True, f'Missing or failed QA check: {key}')


def openssl(*args, data=b''):
    return subprocess.run(['openssl', *args], input=data, capture_output=True, check=True, timeout=60).stdout


def check_rom_versions(root):
    config = json.loads((root / ACP['ADAPTER'] / 'runtime-channel.json').read_text())
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_text())
    packages = json.loads((root / ACP['ADAPTER'] / 'package-lock.json').read_text())['packages']
    cli = next(a for a in lock['assets'] if Path(a['path']).name == 'claude-bin')
    expected = dict(codex=lock['version'], claude=cli['url'].split('/')[-3],
                    dsh=packages['node_modules/@deepseek-ai/dsh']['version'],
                    opencode=opencode_tag(next(a for a in lock['assets'] if Path(a['path']).name == OPENCODE)))
    agy = json.loads((root / ACP['AGY_LOCK']).read_bytes())
    ACP['agy_asset'](agy)
    expected['agy'] = agy['version']
    require(config['versions'] == expected, 'ROM runtime versions differ from locked inputs')


def validate_channel_key(pin):
    normalized = openssl('rsa', '-pubin', '-inform', 'DER', '-pubout', '-outform', 'DER', data=pin)
    description = openssl('rsa', '-pubin', '-inform', 'DER', '-noout', '-text', data=pin)
    bits = re.search(rb'\(([0-9]+) bit\)', description)
    require(normalized == pin and bits and int(bits[1]) >= 2048, 'Expected an RSA SPKI (2048 bits or larger)')


def check_channel(root, public_der=None):
    # Only the release trust anchor is shared with the target system. The
    # publisher deliberately does not need an image checkout or its asset locks.
    config = json.loads((root / ACP['ADAPTER'] / 'runtime-channel.json').read_text())
    pin = base64.b64decode(config['publicKey'], validate=True)
    if pin:
        validate_channel_key(pin)
    if public_der is not None:
        require(pin and pin == public_der.read_bytes(), 'Release key does not match the ROM channel')


def publication_trust(root, public_der, overlay, fingerprint, report):
    # Only the approved public config goes to the build. An independent
    # publisher can use the same overlay without editing its checkout.
    import runtime_channel as channel
    require((overlay is None) == (fingerprint is None), 'Provide both the approved overlay and fingerprint')
    config = channel.trusted_configuration(root, overlay, fingerprint)
    pin = base64.b64decode(config['publicKey'], validate=True)
    require(pin and pin == public_der.read_bytes(), 'Release key does not match the ROM channel')
    raw = channel.config_bytes(config) if overlay is not None else (root / channel.CONFIG).read_bytes()
    image = report.get('runtimeChannel', {})
    require(isinstance(image, dict) and image.get('configured') is True
            and image == channel.receipt(config, raw),
            'Missing or mismatched image runtime channel verification')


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
    require(value['schema'] == SCHEMA, 'Unexpected channel schema')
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
        if count < size:
            raise http.client.IncompleteRead(b'', size - count)
        require(actual.hexdigest() == digest, 'Public readback failed')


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
        previous_entries = catalog_entries(current)
        entries = {entry['id']: entry for entry in previous_entries}
        require(len(entries) == len(previous_entries) and entries.keys() <= PROFILE_FILES.keys(),
                'Unknown or duplicate channel entry')
        condition = {'If-Match': headers['etag']}
    old = entries.get(release['id'])
    if old and old != release:
        require(release['revision'] > old['revision'] and
                upstream.version(release['version']) >= upstream.version(old['version']),
                'Runtime downgrade or revision reuse')
    entries[release['id']] = release
    catalog = dict(schema=SCHEMA, serial=serial, expires=int(time.time()) + 30 * 86400,
                   **catalog_fields(sorted(entries.values(), key=lambda entry: entry['id'])))
    # Only isolated QA channels can start with an agy-only catalog.
    require(catalog['releases'],
            'No existing v2 releases. Publish Codex, Claude, DSH or OpenCode before agy so older clients can read the catalog.')
    upstream.signed_versions(catalog)
    checked = set()
    for item in entries.values():
        for asset in item['files']:
            name, digest, size, url = asset['name'], asset['sha256'], asset['bytes'], asset['url']
            if url in checked:
                continue
            if item is release and name not in VENDOR_FILES:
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
            if entry['name'] in VENDOR_FILES:
                continue
            dest = directory / entry['url'].removeprefix(DEFAULT_PUBLIC_URL + '/')
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(files[entry['name']], dest)
            require(sha256_file(dest) == entry['sha256'], 'QA copy differs from tested release')
        payload = dict(schema=SCHEMA, serial=1, expires=int(time.time()) + 86400, **catalog_fields([release]))
        upstream.signed_versions(payload)
        (directory / CHANNEL).parent.mkdir(exist_ok=True)
        (directory / CHANNEL).write_bytes(sign(payload, key, pub))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['plan', 'preview', 'publish'])
    parser.add_argument('--id', required=True, choices=RUNTIMES)
    parser.add_argument('--candidate-dir', type=Path, help='Independent reviewed inputs with runtime.lock.json')
    parser.add_argument('--revision', type=int, required=True)
    parser.add_argument('--required-rom', required=True)
    parser.add_argument('--min-api', type=int, default=1)
    parser.add_argument('--directory', type=Path, help='New directory for an offline QA preview')
    parser.add_argument('--evidence', type=Path)
    parser.add_argument('--private-key', type=Path)
    parser.add_argument('--public-key', type=Path)
    parser.add_argument('--overlay', type=Path, help='Approved public channel overlay used by the image builder')
    parser.add_argument('--expected-sha256', help='Independently approved public key fingerprint')
    parser.add_argument('--serial', type=int)
    args = parser.parse_args()
    if args.command != 'publish' and (args.overlay is not None or args.expected_sha256 is not None):
        parser.error('Channel configuration is only used for publication')
    if args.command == 'publish':
        require(args.candidate_dir, 'Publish requires a reviewed --candidate-dir')
    release, files = candidate(ROOT, args.id, args.revision, args.required_rom, args.min_api, args.candidate_dir)
    if args.command != 'publish':
        if args.command == 'preview':
            preview(release, files, args.directory)
        print(json.dumps(dict(release=release, candidateSha256=evidence_id(release), requiredChecks=required_checks(release)), indent=2))
        return
    require(args.serial and 0 < args.serial < 2**53, 'A positive --serial is required')
    require(args.evidence and args.private_key and args.public_key, 'QA evidence and signing keys required')
    key = args.private_key
    require(key.is_file() and not key.is_symlink() and not key.resolve().is_relative_to(ROOT) and
            key.stat().st_mode & 0o077 == 0, 'Use a private signing file outside the repository (mode 0600)')
    evidence = json.loads(args.evidence.read_text())
    publication_trust(ROOT, args.public_key, args.overlay, args.expected_sha256, evidence)
    require(openssl('rsa', '-in', key, '-pubout', '-outform', 'DER') == args.public_key.read_bytes(),
            'Private key does not match the ROM channel')
    check_evidence(release, evidence)
    store = R2Client.from_env()
    require(store.use_tls, 'R2 requires HTTPS')
    publish(store, release, files, key, args.public_key, args.serial)
    print(f'Published and verified {CHANNEL} serial {args.serial}')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, TypeError, IndexError, StopIteration, OSError, EOFError, NightlyError,
            http.client.HTTPException, tarfile.TarError, struct.error, subprocess.SubprocessError) as exc:
        raise SystemExit(str(exc) if isinstance(exc, ValueError) else
                         f'{type(exc).__name__}: check verified inputs, signing keys and delivery status') from None
