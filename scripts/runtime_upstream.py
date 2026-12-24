#!/usr/bin/env python3
"""Compare ROM pins and signed releases with upstream. Never install or sign."""
import argparse
import base64
import datetime
import hashlib
import http.client
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
CLAUDE = 'https://downloads.claude.ai/claude-code-releases'
ACP = '@agentclientprotocol/claude-agent-acp'
SDK = '@agentclientprotocol/sdk'
WRAPPER = '@anthropic-ai/claude-agent-sdk'
DSH = '@deepseek-ai/dsh'
DSH_APP = DSH + '-acp-app'
DSH_ACP = DSH + '-acp'
OC_REPO = 'anomalyco/opencode'
OC_API = f'https://api.github.com/repos/{OC_REPO}/releases'
OC_SITE = f'https://github.com/{OC_REPO}/releases'
OC_ARCHIVE = 'opencode-linux-arm64-musl.tar.gz'
NODE = 'Node (same major)'
CLI = {'codex': 'Codex', 'claude': 'Claude Code', 'dsh': DSH, 'opencode': 'OpenCode'}
COMPONENTS = {
    'claude': {NODE, ACP, f'{ACP} → {WRAPPER}', f'{ACP} → {SDK}'},
    'dsh': {NODE, f'{DSH} → {DSH_APP}', f'{DSH_APP} → {DSH_ACP}', f'{DSH_ACP} → {SDK}'},
}
VERSION = r'(0|[1-9][0-9]{0,6})'


class Rejected(ValueError):
    """A locally authored diagnostic safe for the CI summary."""


def version(text):
    # Only stable releases and the existing DSH release-candidate channel.
    if not isinstance(text, str):
        raise Rejected('expected string version')
    m = re.fullmatch(rf'{VERSION}\.{VERSION}\.{VERSION}(?:-rc\.{VERSION})?', text)
    if not m:
        raise Rejected('unexpected version or release channel')
    major, minor, patch, rc = m.groups()
    return int(major), int(minor), int(patch), rc is None, int(rc or 0)


def fetch(url, *, head=False, limit=2 << 20, direct=False, verify_asset=None):
    open_url = urllib.request.urlopen
    if direct:
        from runtime_release import NoRedirect
        open_url = urllib.request.build_opener(NoRedirect()).open
    request = urllib.request.Request(url, method='HEAD' if head else 'GET')
    for attempt in range(3):
        try:
            with open_url(request, timeout=60 if verify_asset else 25) as response:
                if response.status != 200 or not response.url.startswith('https://'):
                    raise Rejected('bad upstream response')
                if verify_asset:
                    size, digest = verify_asset
                    if response.headers.get('Content-Length') != str(size):
                        raise Rejected('OpenCode asset length mismatch')
                    total, sha = 0, hashlib.sha256()
                    while chunk := response.read(1024 * 1024):
                        total += len(chunk)
                        if total > size:
                            raise Rejected('OpenCode asset too large')
                        sha.update(chunk)
                    if total != size or sha.hexdigest() != digest:
                        raise Rejected('OpenCode archive integrity mismatch')
                    return
                if head:
                    count = int(response.headers.get('Content-Length', '0'))
                    if count <= 0:
                        raise Rejected('missing remote length')
                    return count
                data = response.read(limit + 1)
                if not data or len(data) > limit:
                    raise Rejected('invalid response length')
                return data
        except (OSError, http.client.HTTPException):
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


def npm(name, pin=None):
    if pin is None:
        pin = 'latest'
    else:
        version(pin)  # A dependency must be exact, even if upstream specifies a tag.
    data = json.loads(fetch('https://registry.npmjs.org/' + name.replace('/', '%2f') + '/' + pin))
    version(data['version'])
    if data['name'] != name or (pin != 'latest' and data['version'] != pin):
        raise Rejected('npm identity mismatch')
    return data


def inspect_package(data, entry):
    name = data['name']
    url = f"https://registry.npmjs.org/{name}/-/{name.split('/')[-1]}-{data['version']}.tgz"
    raw = fetch(url, limit=24 << 20)
    digest = 'sha512-' + base64.b64encode(hashlib.sha512(raw).digest()).decode()
    if digest != data['dist']['integrity']:
        raise Rejected('npm integrity mismatch')
    with tarfile.open(fileobj=io.BytesIO(raw), mode='r|gz') as package:
        found = 0
        for member in package:
            if member.offset > 96 << 20:
                raise Rejected('oversize npm package')
            if member.name == 'package/' + entry and member.isfile() and member.size > 0:
                found += 1
        if found != 1:
            raise Rejected('missing or duplicated adapter entry point')
    return digest


def compare_patches(raw, target, patches):
    # Read only local patch targets into an isolated tree. Never extract upstream
    # paths, follow links, use its .git config or execute downloaded code.
    expected = {path for patch in patches for path in
                re.findall(r'^--- a/(codex-rs/[\w./-]+)$', patch.read_text(), re.MULTILINE)}
    prefix = f'codex-rust-v{target}/'
    errors = []
    with tempfile.TemporaryDirectory() as work:
        with tarfile.open(fileobj=io.BytesIO(raw), mode='r|gz') as source:
            for member in source:
                if member.offset > 512 << 20:
                    raise Rejected('oversize source tree')
                path = member.name.removeprefix(prefix)
                if path not in expected or not member.name.startswith(prefix):
                    continue
                if '..' in Path(path).parts or not member.isfile() or member.size > 4 << 20:
                    raise Rejected('invalid upstream patch input')
                dst = Path(work, path)
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(source.extractfile(member).read())
                expected.remove(path)
        for patch in patches:
            # Apply in build order so a later patch sees previous changes.
            result = subprocess.run(['git', 'apply', str(patch)], cwd=work,
                                    capture_output=True, timeout=20)
            if result.returncode:
                errors.append(f'{patch.name} needs porting')
    return errors


def positive(value):
    return type(value) is int and 0 < value < 2**53


def opencode_latest(pin):
    tag = pin['url'].split('/')[-2]
    pinned = tag.removeprefix('v')
    if (not tag.startswith('v') or not version(pinned)[3] or pin['url'] != f'{OC_SITE}/download/{tag}/{OC_ARCHIVE}'
            or pin['githubRelease'] != dict(repo=OC_REPO, tag=tag, asset=OC_ARCHIVE)):
        raise Rejected('OpenCode source pin mismatch')
    release = json.loads(fetch(f'{OC_API}/latest', direct=True))
    tag = release['tag_name']
    latest = tag.removeprefix('v')
    if (release['draft'] is not False or release['prerelease'] is not False or not tag.startswith('v')
            or not version(latest)[3] or not positive(release['id']) or release['url'] != f"{OC_API}/{release['id']}"
            or release['html_url'] != f'{OC_SITE}/tag/{tag}'):
        raise Rejected('unexpected OpenCode release')
    matches = [asset for asset in release['assets'] if asset['name'] == OC_ARCHIVE]
    if len(matches) != 1:
        raise Rejected('missing or ambiguous OpenCode asset')
    asset = matches[0]
    url, size = f'{OC_SITE}/download/{tag}/{OC_ARCHIVE}', asset['size']
    if (asset['state'] != 'uploaded' or not positive(asset['id'])
            or asset['url'] != f"{OC_API}/assets/{asset['id']}" or asset['browser_download_url'] != url
            or not positive(size) or size > 512 << 20 or not re.fullmatch('sha256:[a-f0-9]{64}', asset['digest'])):
        raise Rejected('invalid OpenCode asset metadata')
    digest = asset['digest'][7:]
    if pinned == latest and (size != pin['bytes'] or digest != pin['sha256']):
        raise Rejected('OpenCode release changed without a version bump')
    return pinned, latest, dict(url=url, sha256=digest, bytes=size)


def signed_versions(catalog):
    """Trust only bounded, current v2 release versions and known component names."""
    from runtime_release import LIBS, PROFILE_FILES, SCHEMA, artifact_url
    entries = catalog['releases']
    if (not positive(catalog['schema']) or catalog['schema'] != SCHEMA or not positive(catalog['serial'])
            or not positive(catalog['expires']) or catalog['expires'] <= time.time()
            or not isinstance(entries, list) or not 1 <= len(entries) <= len(CLI)):
        raise Rejected('expired or invalid release catalog')
    published = {}
    for release in entries:
        runtime = release['id']
        if (runtime not in CLI or runtime in published or not positive(release['revision'])
                or not positive(release['minApi']) or max(release['revision'], release['minApi']) >= 2**31
                or not positive(release['dataSchema']) or release['dataSchema'] != 1
                or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9 ._+-]{0,47}', release['requiredRom'])
                or release['abi'] != 'arm64-v8a'):
            raise Rejected('invalid release entry')
        files = release['files']
        if (not isinstance(files, list) or len(files) != len(PROFILE_FILES[runtime])
                or {f['name'] for f in files} != PROFILE_FILES[runtime]):
            raise Rejected('invalid release file set')
        for item in files:
            if (not positive(item['bytes']) or item['bytes'] > 1 << 30
                    or not re.fullmatch('[0-9a-f]{64}', item['sha256'])
                    or item['url'] != artifact_url(item['name'], item['sha256'], release['version'])):
                raise Rejected('invalid release artifact')
        rom = release.get('romFiles', {})
        common = set() if runtime == 'codex' else LIBS.keys()
        if (not isinstance(rom, dict) or not common <= rom.keys()
                or not all(re.fullmatch('[0-9a-f]{64}', digest) for digest in rom.values())):
            raise Rejected('invalid release ROM dependencies')
        for path in rom.keys() - common:
            if (runtime not in COMPONENTS or not path.startswith(('etc/taku-acp/native/', 'bin/taku-acp-native/'))
                    or any(part in ('', '.', '..') for part in path.split('/'))):
                raise Rejected('invalid release native file')
        if runtime in COMPONENTS:
            if not re.fullmatch('[0-9a-f]{64}', release['tree']):
                raise Rejected('invalid release dependency tree')
        elif release.get('tree', '') != '':
            raise Rejected('unexpected dependency tree')
        dependencies = release.get('components', {})
        if not isinstance(dependencies, dict) or dependencies.keys() != COMPONENTS.get(runtime, set()):
            raise Rejected('invalid release components')
        versions = {CLI[runtime]: release['version'], **dependencies}
        for tag in versions.values():
            if not version(tag)[3] and runtime != 'dsh':
                raise Rejected('unexpected release channel')
        published[runtime] = versions
    return published


def load_channel(root, channel=None, public_key=None):
    # The release module imports version helpers from this file. Import its
    # verifier lazily and never touch the publisher's credentials.
    from runtime_release import CHANNEL, DEFAULT_PUBLIC_URL, verify
    if (channel is None) != (public_key is None):
        raise Rejected('local QA requires both a catalog and public key')
    if channel is not None:
        with channel.open('rb') as stream:
            envelope = stream.read(128 * 1024 + 1)
        catalog = verify(envelope, public_key)
        source = 'local QA'
    else:
        config = json.loads((root / 'adapters/multi-runtime/runtime-channel.json').read_bytes())
        if config['publicKey'] == '':
            return {}, {'source': 'unconfigured'}
        key = base64.b64decode(config['publicKey'], validate=True)
        envelope = fetch(f'{DEFAULT_PUBLIC_URL}/{CHANNEL}', direct=True, limit=128 * 1024)
        with tempfile.TemporaryDirectory() as temp:
            key_path = Path(temp, 'public.der')
            key_path.write_bytes(key)
            catalog = verify(envelope, key_path)
        source = 'stable-v2'
    return signed_versions(catalog), dict(source=source, serial=catalog['serial'], expires=catalog['expires'])


def audit(root, channel=None, public_key=None):
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_bytes())
    assets = {Path(a['path']).name: a for a in lock['assets'] if a['path'].startswith('adapters/')}
    base = root / 'adapters/multi-runtime'
    packages = json.loads((base / 'package-lock.json').read_bytes())['packages']
    pins = json.loads((base / 'package.json').read_bytes())['dependencies']
    rows, errors, evidence = [], [], {}

    try:
        published, channel_info = load_channel(root, channel, public_key)
    except (OSError, ValueError, LookupError, TypeError, AttributeError, RecursionError,
            http.client.HTTPException, subprocess.SubprocessError):
        # A rejected catalog is never reported as absent or up to date.
        published, channel_info = {}, {'source': 'rejected'}
        errors.append('channel read or verification failed; comparisons use ROM pins only')

    def add(runtime, name, before, after, *, label=None):
        deployed = published.get(runtime, {}).get(name)
        old, new = version(deployed or before), version(after)
        version(before)
        if old[3] and not new[3]:
            raise Rejected('stable to prerelease requires review')
        status = 'new' if old < new else 'current' if old == new else 'older'
        rows.append(dict(component=label or name, pinned=before, published=deployed, upstream=after, status=status))
        if old > new:
            errors.append((label or name) + ' upstream older than baseline; never downgrade')
        return old < new

    def codex():
        pinned = lock['version']
        latest = npm('@openai/codex')['version']
        changed = add('codex', CLI['codex'], pinned, latest)
        artifact = assets['codex.tar.gz']
        for path, sha in artifact['sourceInputs'].items():
            if hashlib.sha256((root / path).read_bytes()).hexdigest() != sha:
                raise Rejected('Codex source input drift')
        host = assets['code-mode-host.tar.gz']['url']
        if f'/rust-v{pinned}/' not in host:
            raise Rejected('code-mode-host pin mismatch')
        if not changed:
            return
        directory = root / 'adapters/codex-runtime'
        patches = [directory / f'plugin-transaction/codex-{pinned}.patch',
                   directory / 'retire-panel-tools.patch']
        source = fetch('https://codeload.github.com/openai/codex/tar.gz/refs/tags/rust-v' + latest,
                       limit=64 << 20)
        evidence['codexSourceSha256'] = hashlib.sha256(source).hexdigest()
        errors.extend(compare_patches(source, latest, patches))
        evidence['codeModeHostBytes'] = fetch(host.replace('/rust-v' + pinned + '/', '/rust-v' + latest + '/'),
                                               head=True)

    def claude():
        pinned = assets['claude-bin']['url'].split('/')[-3]
        latest = fetch(CLAUDE + '/latest').decode().strip()
        add('claude', CLI['claude'], pinned, latest)
        manifest = json.loads(fetch(f'{CLAUDE}/{latest}/manifest.json'))
        binary = manifest['platforms']['linux-arm64-musl']
        if (manifest['version'] != latest or binary['binary'] != 'claude'
                or not re.fullmatch('[0-9a-f]{64}', binary['checksum'])
                or fetch(f'{CLAUDE}/{latest}/linux-arm64-musl/claude', head=True) != binary['size']):
            raise Rejected('Claude vendor manifest or length mismatch')
        evidence['claudeVendorSha256'] = binary['checksum']
        adapter = npm(ACP)
        check_package(ACP, adapter)
        if adapter['bin']['claude-agent-acp'] != 'dist/index.js':
            errors.append('Claude ACP entry point changed')
        wrapper = adapter['dependencies'][WRAPPER]
        check_package(WRAPPER, npm(WRAPPER, wrapper), ACP)
        tested = manifest.get('sdkCompat', {}).get('testedWrapperVersions', [])
        if wrapper not in tested:
            errors.append('Claude SDK compatibility needs verification')
        check_package(SDK, npm(SDK, adapter['dependencies'][SDK]), ACP)

    def check_package(name, data, parent=None):
        nested = f'node_modules/{parent}/node_modules/{name}'
        pin = packages[nested if parent and nested in packages else 'node_modules/' + name]['version']
        if parent is None and pin != pins[name]:
            raise Rejected('package-lock and package.json disagree')
        if parent and packages['node_modules/' + parent]['dependencies'][name] != pin:
            raise Rejected('inconsistent transitive pin')
        runtime = 'claude' if name == ACP or parent == ACP else 'dsh'
        changed = add(runtime, name if not parent else f'{parent} → {name}', pin, data['version'])
        entry = {ACP: 'dist/index.js', DSH: 'lib/bin.js', DSH_APP: 'lib/index.js', DSH_ACP: 'lib/index.js'}
        if name in entry and changed:
            evidence[name] = inspect_package(data, entry[name])

    def dsh():
        # Child packages can have stale latest tags. Follow the exact graph.
        data = npm(DSH)
        check_package(DSH, data)
        if data['bin']['dsh'] != 'lib/bin.js':
            errors.append('DSH entry point changed')
        for parent, child in [(DSH, DSH_APP), (DSH_APP, DSH_ACP), (DSH_ACP, SDK)]:
            data = npm(child, data['dependencies'][child])
            check_package(child, data, parent)

    def opencode():
        pin, latest, archive = opencode_latest(assets[OC_ARCHIVE])
        add('opencode', CLI['opencode'], pin, latest)
        fetch(archive['url'], verify_asset=(archive['bytes'], archive['sha256']))
        evidence['opencode'] = archive

    def node():
        name = next(n for n in assets if n.startswith('node-v'))
        pinned = name.split('-')[1][1:]
        index = json.loads(fetch('https://nodejs.org/dist/index.json'))
        # A partial ACP rollout can leave Claude and DSH on different Node builds.
        versions = {rid: published.get(rid, {}).get(NODE) for rid in COMPONENTS}
        split = len(set(versions.values())) > 1
        for rid, active in versions.items():
            major = version(active or pinned)[0]
            latest = max((x['version'][1:] for x in index if x['version'].startswith(f'v{major}.')), key=version)
            add(rid, NODE, pinned, latest, label=f'{CLI[rid]} → {NODE}' if split else NODE)
            target = assets[name]['url'].replace('v' + pinned, 'v' + latest)
            evidence[f'{rid}NodeMuslBytes' if split else 'nodeMuslBytes'] = fetch(target, head=True)
            if not split:
                break

    def alpine():
        members = ['musl', 'libgcc', 'libstdc++']
        urls = {p: next(a['url'] for n, a in assets.items() if n.startswith(p + '-')) for p in members}
        sources = {url.rsplit('/', 1)[0] for url in urls.values()}
        if len(sources) != 1:
            raise Rejected('mixed Alpine releases')
        raw = fetch(sources.pop() + '/APKINDEX.tar.gz')
        with tarfile.open(fileobj=io.BytesIO(raw), mode='r:gz', ignore_zeros=True) as archive:
            index = archive.extractfile('APKINDEX').read(16 << 20).decode()
        for name, url in urls.items():
            pin = url.rsplit('/', 1)[1].removeprefix(name + '-').removesuffix('.apk')
            latest = re.search(rf'^P:{re.escape(name)}\nV:([^\n]+)', index, re.MULTILINE)[1]
            for value in (pin, latest):
                if not re.fullmatch(r'[0-9.]{1,20}-r[0-9]{1,5}', value):
                    raise Rejected('unknown Alpine version format')
            rows.append(dict(component=name, pinned=pin, published=None, upstream=latest,
                             status='current' if pin == latest else 'ROM review'))

    for probe in (codex, claude, dsh, opencode, node, alpine):
        try:
            probe()
        except urllib.error.HTTPError as exc:
            errors.append(f'{probe.__name__} HTTP {exc.code}')
        except (OSError, ValueError, LookupError, TypeError, AttributeError, StopIteration,
                http.client.HTTPException, subprocess.SubprocessError, tarfile.TarError) as exc:
            # Never copy upstream-controlled text, URLs or credentials into workflow output.
            reason = str(exc) if isinstance(exc, Rejected) else type(exc).__name__
            errors.append(f'{probe.__name__} preflight failed ({reason})')
    changed = any(row['status'] in ('new', 'ROM review') for row in rows)
    return dict(checkedAt=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                channel=channel_info, changed=changed, components=rows, evidence=evidence, blockers=errors)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--channel', type=Path, help='local QA signed v2 catalog')
    parser.add_argument('--public-key', type=Path, help='matching QA DER public key')
    args = parser.parse_args()
    if (args.channel is None) != (args.public_key is None):
        parser.error('--channel and --public-key must be provided together')
    report = audit(ROOT, args.channel, args.public_key)
    args.output.write_text(json.dumps(report, indent=2) + '\n')
    print('## Runtime upstream preflight\n')
    channel = report['channel']
    channel_label = channel['source']
    if 'serial' in channel:
        channel_label += f" (serial {channel['serial']})"
    print(f'Signed channel **{channel_label}**\n')
    print('Compare upstream with the signed version where available, otherwise the ROM pin.\n')
    print('| Component | ROM pin | Signed | Upstream | Status |\n|---|---|---|---|---|')
    for row in report['components']:
        print('| {component} | {pinned} | {signed} | {upstream} | {status} |'.format(
            **row, signed=row['published'] or '—'))
    print('\nNo release authorized. Review the candidate, build, test and verify immutable assets before promotion.')
    for reason in report['blockers']:
        print('- Blocked:', reason)
    if report['changed']:
        print('- [Adaptation and regression checklist](https://github.com/Taku-OS/taku-os/blob/main/docs/runtime/upstream.md)')
    return 1 if report['blockers'] else 0


if __name__ == '__main__':
    raise SystemExit(main())
