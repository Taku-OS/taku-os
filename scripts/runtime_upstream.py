#!/usr/bin/env python3
"""Compare ROM pins and signed releases with upstream. Never install or sign."""
import argparse
import base64
import datetime
import hashlib
import http.client
import io
import json
import math
import os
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
CODEX_REPO = 'openai/codex'
CODEX_API = f'https://api.github.com/repos/{CODEX_REPO}/releases'
CODEX_COMPANION = 'codex-code-mode-host-aarch64-unknown-linux-musl.tar.gz'
OC_REPO = 'anomalyco/opencode'
OC_API = f'https://api.github.com/repos/{OC_REPO}/releases'
OC_SITE = f'https://github.com/{OC_REPO}/releases'
OC_ARCHIVE = 'opencode-linux-arm64-musl.tar.gz'
AGY_MANIFEST = 'https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json'
NODE = 'Node (same major)'
CLI = {'codex': 'Codex', 'claude': 'Claude Code', 'dsh': DSH, 'opencode': 'OpenCode', 'agy': 'Antigravity CLI'}
COMPONENTS = {
    'claude': {NODE, ACP, f'{ACP} → {WRAPPER}', f'{ACP} → {SDK}'},
    'dsh': {NODE, f'{DSH} → {DSH_APP}', f'{DSH_APP} → {DSH_ACP}', f'{DSH_ACP} → {SDK}'},
}
VERSION = r'(0|[1-9][0-9]{0,6})'


class Rejected(ValueError):
    """A locally authored diagnostic safe for the CI summary."""


class RetryLater(Rejected):
    """A transient transfer failure after this probe's immediate retry budget."""


def retryable(error):
    if isinstance(error, urllib.error.HTTPError):
        return error.code in (408, 429, 500, 502, 503, 504)
    return isinstance(error, (RetryLater, urllib.error.URLError, ConnectionError,
                              TimeoutError, http.client.IncompleteRead))


def version(text):
    # Only stable releases and the existing DSH release-candidate channel.
    if not isinstance(text, str):
        raise Rejected('expected string version')
    m = re.fullmatch(rf'{VERSION}\.{VERSION}\.{VERSION}(?:-rc\.{VERSION})?', text)
    if not m:
        raise Rejected('unexpected version or release channel')
    major, minor, patch, rc = m.groups()
    return int(major), int(minor), int(patch), rc is None, int(rc or 0)


def retry_delay(error, attempt):
    # Never retry before GitHub's advertised reset. Report longer outages instead
    # of exhausting the job budget or hammering a rate-limited endpoint.
    headers = error.headers or {}
    if error.code in (403, 429):
        retry = headers.get('Retry-After', '')
        reset = headers.get('X-RateLimit-Reset', '')
        if retry.isdigit():
            seconds = int(retry)
        elif headers.get('X-RateLimit-Remaining') == '0' and reset.isdigit():
            seconds = math.ceil(int(reset) - time.time())
        else:
            seconds = 60 * 2**attempt
        if seconds > 60 or attempt >= 2:
            raise RetryLater('release API rate limited or access denied; retry after the limit resets')
        return max(1, seconds)
    if error.code not in (408, 500, 502, 503, 504) or attempt >= 2:
        raise error
    return 2**attempt


def fetch(url, *, head=False, limit=2 << 20, direct=False, verify_asset=None):
    open_url = urllib.request.urlopen
    request = urllib.request.Request(url, method='HEAD' if head else 'GET')
    if direct:
        from runtime_release import NoRedirect
        open_url = urllib.request.build_opener(NoRedirect()).open
        # Opt in only for these two fixed API routes in Actions. The token
        # must never travel to the catalog, CDNs, redirects or other probes.
        if url == f'{OC_API}/latest' or re.fullmatch(re.escape(CODEX_API) + r'/tags/rust-v\d+\.\d+\.\d+', url):
            if os.environ.get('GITHUB_ACTIONS') == 'true' and (token := os.environ.get('TAKU_RUNTIME_RELEASES_TOKEN')):
                request.add_unredirected_header('Authorization', f'Bearer {token}')
    for attempt in range(3):
        try:
            with open_url(request, timeout=60 if verify_asset else 25) as response:
                if response.status != 200 or not response.url.startswith('https://'):
                    raise Rejected('bad upstream response')
                length = response.headers.get('Content-Length')
                if verify_asset:
                    size, digest = verify_asset
                    if length != str(size):
                        raise Rejected('release asset length mismatch')
                    total, sha = 0, hashlib.sha256()
                    vendor = hashlib.sha512() if len(digest) == 128 else None
                    while chunk := response.read(1024 * 1024):
                        total += len(chunk)
                        if total > size:
                            raise Rejected('release asset too large')
                        sha.update(chunk)
                        if vendor:
                            vendor.update(chunk)
                    if total < size:
                        raise http.client.IncompleteRead(b'', size - total)
                    if (vendor or sha).hexdigest() != digest:
                        raise Rejected('release archive integrity mismatch')
                    return sha.hexdigest()
                if head:
                    count = int(length or '0')
                    if count <= 0:
                        raise Rejected('missing remote length')
                    return count
                data = response.read(limit + 1)
                if len(data) > limit:
                    raise Rejected('invalid response length')
                if length and len(data) < int(length):
                    raise http.client.IncompleteRead(b'', int(length) - len(data))
                if not data:
                    raise Rejected('empty upstream response')
                return data
        except urllib.error.HTTPError as error:
            error.close()
            delay = retry_delay(error, attempt)
        except (OSError, http.client.HTTPException) as error:
            if attempt == 2:
                if isinstance(error, http.client.IncompleteRead):
                    raise RetryLater('transfer incomplete after retries') from None
                raise
            delay = 2**attempt
        time.sleep(delay)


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


def github_asset(release, repo, tag, name):
    api = f'https://api.github.com/repos/{repo}/releases'
    site = f'https://github.com/{repo}/releases'
    if (release['tag_name'] != tag or release['draft'] is not False or release['prerelease'] is not False
            or not positive(release['id']) or release['url'] != f"{api}/{release['id']}"
            or release['html_url'] != f'{site}/tag/{tag}'):
        raise Rejected('unexpected GitHub release')
    matches = [asset for asset in release['assets'] if asset['name'] == name]
    if len(matches) != 1:
        raise Rejected('missing or ambiguous GitHub asset')
    asset = matches[0]
    url, size = f'{site}/download/{tag}/{name}', asset['size']
    if (asset['state'] != 'uploaded' or not positive(asset['id'])
            or asset['url'] != f"{api}/assets/{asset['id']}" or asset['browser_download_url'] != url
            or not positive(size) or size > 512 << 20 or not re.fullmatch('sha256:[a-f0-9]{64}', asset['digest'])):
        raise Rejected('invalid GitHub asset metadata')
    return dict(url=url, sha256=asset['digest'][7:], bytes=size)


def opencode_latest(pin):
    tag = pin['url'].split('/')[-2]
    pinned = tag.removeprefix('v')
    if (not tag.startswith('v') or not version(pinned)[3] or pin['url'] != f'{OC_SITE}/download/{tag}/{OC_ARCHIVE}'
            or pin['githubRelease'] != dict(repo=OC_REPO, tag=tag, asset=OC_ARCHIVE)):
        raise Rejected('OpenCode source pin mismatch')
    release = json.loads(fetch(f'{OC_API}/latest', direct=True))
    tag = release['tag_name']
    latest = tag.removeprefix('v')
    if not tag.startswith('v') or not version(latest)[3]:
        raise Rejected('unexpected OpenCode release')
    archive = github_asset(release, OC_REPO, tag, OC_ARCHIVE)
    if pinned == latest and (archive['bytes'] != pin['bytes'] or archive['sha256'] != pin['sha256']):
        raise Rejected('OpenCode release changed without a version bump')
    return pinned, latest, archive


def agy_latest(lock):
    from runtime_release import ACP
    pin = ACP['agy_asset'](lock)
    source = json.loads(fetch(AGY_MANIFEST, direct=True, limit=16384))
    tag, url, vendor_digest = source['version'], source['url'], source['sha512']
    if not ACP['agy_url'](url, tag) or not re.fullmatch('[a-f0-9]{128}', vendor_digest):
        raise Rejected('unexpected Antigravity Android release')
    size = fetch(url, direct=True, head=True)
    if not positive(size) or size > 1 << 30:
        raise Rejected('invalid Antigravity archive size')
    if tag == lock['version'] and (url, size, vendor_digest) != (pin['url'], pin['bytes'], pin['sha512']):
        raise Rejected('Antigravity package changed without a version bump')
    return dict(version=tag, url=url, bytes=size, sha512=vendor_digest)


def codex_patches(directory, pinned, target):
    candidate = directory / 'candidates' / target
    use_candidate = candidate.is_dir()
    base, tag = (candidate, target) if use_candidate else (directory, pinned)
    patches = [base / f'plugin-transaction/codex-{tag}.patch', base / 'retire-panel-tools.patch']
    if not all(patch.is_file() for patch in patches):
        raise Rejected('incomplete Codex patch set')
    return tag, patches


def reviewed_codex_build(root, tag, source, companion):
    """Match a recorded QA build to this exact candidate. No build or release authorization."""
    base = Path('adapters/codex-runtime')
    candidate = base / 'candidates' / tag
    record = root / candidate / 'build-record.json'
    if not record.exists():
        return None
    if record.resolve() != record or not record.is_file() or record.stat().st_size > 16 * 1024:
        raise Rejected('invalid Codex build record')
    raw = record.read_bytes()
    data = json.loads(raw)
    # Only hash known local paths. Never use filenames supplied by the record.
    inputs = [candidate / name for name in (
        f'plugin-transaction/codex-{tag}.patch', 'retire-panel-tools.patch',
        'build-source-experiment.sh', 'source-build-container-experiment.sh', 'prepare.py', 'smoke.py',
    )] + [base / 'plugin-transaction/transaction.rs']
    if any((root / name).resolve() != root / name for name in inputs):
        raise Rejected('unexpected Codex build input path')
    pins = {str(name): hashlib.sha256((root / name).read_bytes()).hexdigest() for name in inputs}
    with tarfile.open(fileobj=io.BytesIO(source), mode='r|gz') as archive:
        revision = archive.pax_headers.get('comment', '')
    target = 'aarch64-unknown-linux-musl'
    files = data.get('files')
    if (not re.fullmatch('[0-9a-f]{40}', revision)
            or data != dict(scope='local-build-only', version=tag, target=target, upstreamCommit=revision,
                            sourceSha256=hashlib.sha256(source).hexdigest(), sourceInputs=pins, files=files)):
        raise Rejected('Codex build record differs from candidate inputs')
    outputs = {'codex.tar.gz', f'codex-{target}', 'code-mode-host.tar.gz', 'codex-code-mode-host'}
    if not isinstance(files, dict) or set(files) != outputs:
        raise Rejected('incomplete Codex build record')
    for item in files.values():
        if (not isinstance(item, dict) or set(item) != {'bytes', 'sha256'}
                or not positive(item['bytes']) or not re.fullmatch('[a-f0-9]{64}', item['sha256'])):
            raise Rejected('invalid Codex output pin')
    if (companion['verified'] is not True
            or files['code-mode-host.tar.gz'] != {key: companion[key] for key in ('sha256', 'bytes')}):
        raise Rejected('Codex build record differs from verified companion')
    return dict(scope=data['scope'], recordSha256=hashlib.sha256(raw).hexdigest(),
                upstreamCommit=revision, files=files)


def signed_versions(catalog):
    """Trust only bounded, current v2 release versions and known component names."""
    from runtime_release import ACP as adapter, LIBS, PROFILE_FILES, SCHEMA, artifact_url, catalog_entries
    entries = catalog_entries(catalog)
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
                    or not (adapter['agy_url'](item['url'], release['version']) if runtime == 'agy' else
                            item['url'] == artifact_url(item['name'], item['sha256'], release['version']))):
                raise Rejected('invalid release artifact')
        if runtime == 'agy' and release.get('romFiles') != {}:
            raise Rejected('unexpected Antigravity ROM dependencies')
        rom = release.get('romFiles', {})
        common = set() if runtime in ('codex', 'agy') else LIBS.keys()
        if (not isinstance(rom, dict) or not common <= rom.keys()
                or not all(re.fullmatch('[0-9a-f]{64}', digest) for digest in rom.values())):
            raise Rejected('invalid release ROM dependencies')
        for path in rom.keys() - common:
            if (runtime not in COMPONENTS or not path.startswith(('etc/taku-acp/native/', 'bin/taku-acp-native/'))
                    or any(part in ('', '.', '..') for part in path.split('/'))):
                raise Rejected('invalid release native file')
        if runtime in COMPONENTS or runtime == 'agy':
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


def local_channel(channel, public_key):
    from runtime_release import verify
    if channel is None or public_key is None:
        raise Rejected('local QA requires both a catalog and public key')
    with channel.open('rb') as stream:
        envelope = stream.read(128 * 1024 + 1)
    catalog = verify(envelope, public_key)
    return signed_versions(catalog), dict(source='local QA', serial=catalog['serial'], expires=catalog['expires'])


def audited_channel(overlay, fingerprint, min_serial):
    """Only consume versions after one live read, signature check and full artifact readback."""
    import runtime_channel as live
    info = dict(status='failed', stage='configuration')
    try:
        live.check(overlay, fingerprint, min_serial, info)
        if info['status'] == 'unconfigured' and overlay is None and fingerprint is None and min_serial == 1:
            return {}, dict(source='unconfigured'), [], False
        if info['status'] not in ('ok', 'expiring'):
            raise Rejected('missing trusted channel')
        published = {name: row['versions'] for name, row in info.pop('runtimes').items()
                     if row['published'] is not None}
        errors = ['renew signed catalog within seven days'] if info['status'] == 'expiring' else []
        return published, dict(source='stable-v2', **info), errors, False
    except (live.Blocked, *live.ERRORS, AttributeError, RecursionError) as exc:
        # The audit may have populated versions before an artifact failed. Drop them all.
        stage = info['stage']
        return {}, dict(source='rejected', stage=stage), [f'channel {stage} failed; comparisons use ROM pins only'], retryable(exc)


def audit(root, channel=None, public_key=None, *, check_channel=None):
    lock = json.loads((root / 'image/runtime-assets.lock.json').read_bytes())
    assets = {Path(a['path']).name: a for a in lock['assets'] if a['path'].startswith('adapters/')}
    base = root / 'adapters/multi-runtime'
    packages = json.loads((base / 'package-lock.json').read_bytes())['packages']
    pins = json.loads((base / 'package.json').read_bytes())['dependencies']
    rows, errors, evidence = [], [], {}

    if channel is None and public_key is None:
        published, channel_info, errors, retry = audited_channel(*(check_channel or (None, None, 1)))
    else:
        retry = False
        try:
            published, channel_info = local_channel(channel, public_key)
        except (OSError, ValueError, LookupError, TypeError, AttributeError, RecursionError,
                http.client.HTTPException, subprocess.SubprocessError) as exc:
            # A rejected catalog is never reported as absent or up to date.
            published, channel_info = {}, {'source': 'rejected'}
            retry = retryable(exc)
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

    def verify_archive(name, archive):
        evidence[name] = dict(archive, verified=False)
        rows[-1]['verification'] = 'metadata only'
        fetch(archive['url'], verify_asset=(archive['bytes'], archive['sha256']))
        evidence[name]['verified'] = True
        rows[-1]['verification'] = 'archive verified'

    def codex():
        pinned = lock['version']
        latest = npm('@openai/codex')['version']
        changed = add('codex', CLI['codex'], pinned, latest)
        artifact = assets['codex.tar.gz']
        for path, sha in artifact['sourceInputs'].items():
            if hashlib.sha256((root / path).read_bytes()).hexdigest() != sha:
                raise Rejected('Codex source input drift')
        host = assets['code-mode-host.tar.gz']['url']
        if host != f'https://github.com/{CODEX_REPO}/releases/download/rust-v{pinned}/{CODEX_COMPANION}':
            raise Rejected('code-mode-host pin mismatch')
        if not changed:
            return
        directory = root / 'adapters/codex-runtime'
        patch_tag, patches = codex_patches(directory, pinned, latest)
        candidate = dict(version=latest, patchVersion=patch_tag, patchesApplied=False,
                         buildVerified=False, deviceVerified=False, signedReleaseVerified=False)
        evidence['codexCandidate'] = candidate
        source = fetch('https://codeload.github.com/openai/codex/tar.gz/refs/tags/rust-v' + latest,
                       limit=64 << 20)
        evidence['codexSourceSha256'] = hashlib.sha256(source).hexdigest()
        failures = compare_patches(source, latest, patches)
        candidate['patchesApplied'] = not failures
        errors.extend(failures)
        tag = 'rust-v' + latest
        release = json.loads(fetch(f'{CODEX_API}/tags/{tag}', direct=True))
        companion = github_asset(release, CODEX_REPO, tag, CODEX_COMPANION)
        verify_archive('codeModeHost', companion)
        evidence['codeModeHostBytes'] = companion['bytes']
        if not failures:
            record = reviewed_codex_build(root, latest, source, evidence['codeModeHost'])
            if record:
                candidate['reviewedBuild'] = record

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

    def agy():
        lock = json.loads((base / 'agy.lock.json').read_bytes())
        latest = agy_latest(lock)
        add('agy', CLI['agy'], lock['version'], latest['version'])
        rows[-1]['verification'] = 'metadata only'
        evidence['agy'] = dict(latest, verified=False)
        digest = fetch(latest['url'], direct=True, verify_asset=(latest['bytes'], latest['sha512']))
        if lock['version'] == latest['version'] and digest != lock['assets'][0]['sha256']:
            raise Rejected('Antigravity archive differs from the approved pin')
        evidence['agy'].update(sha256=digest, verified=True)
        rows[-1]['verification'] = 'archive verified'

    def opencode():
        pin, latest, archive = opencode_latest(assets[OC_ARCHIVE])
        add('opencode', CLI['opencode'], pin, latest)
        verify_archive('opencode', archive)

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

    for probe in (codex, claude, dsh, opencode, agy, node, alpine):
        try:
            probe()
        except urllib.error.HTTPError as exc:
            retry |= retryable(exc)
            errors.append(f'{probe.__name__} HTTP {exc.code}')
        except (OSError, ValueError, LookupError, TypeError, AttributeError, StopIteration, RecursionError,
                http.client.HTTPException, subprocess.SubprocessError, tarfile.TarError) as exc:
            # Never copy upstream-controlled text, URLs or credentials into workflow output.
            retry |= retryable(exc)
            reason = str(exc) if isinstance(exc, Rejected) else type(exc).__name__
            errors.append(f'{probe.__name__} preflight failed ({reason})')
    # A partial probe must not hide the remaining qualification gates.
    candidate = evidence.get('codexCandidate')
    if candidate and candidate['patchesApplied']:
        if 'reviewedBuild' in candidate:
            errors.append('Codex local build inputs match. Production artifacts, device qualification and signing remain pending')
        else:
            errors.append('Codex patches apply. ARM64 build verification, device tests and signed release still required')
    # A network failure before version discovery must not hide a managed runtime.
    # Display its local baseline, never an unchecked value from the remote response.
    missing = set(CLI.values()) - {row['component'] for row in rows}
    if missing:
        factory = json.loads((base / 'runtime-channel.json').read_bytes())['versions']
        for rid, label in CLI.items():
            if label in missing:
                version(factory[rid])
                rows.append(dict(component=label, pinned=factory[rid], published=published.get(rid, {}).get(label),
                                 upstream=None, status='unavailable'))
    changed = any(row['status'] in ('new', 'ROM review') for row in rows)
    return dict(checkedAt=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                channel=channel_info, changed=changed, components=rows, evidence=evidence, blockers=errors,
                preflightComplete=not errors, retryable=retry, releaseAuthorized=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--channel', type=Path, help='local QA signed v2 catalog')
    parser.add_argument('--public-key', type=Path, help='matching QA DER public key')
    parser.add_argument('--check-channel', action='store_true',
                        help='explicit live audit (default), required for overlay and serial options')
    parser.add_argument('--overlay', type=Path, help='approved public channel configuration outside the checkout')
    parser.add_argument('--expected-sha256', help='independently approved public key fingerprint')
    parser.add_argument('--min-serial', type=int, default=1)
    args = parser.parse_args()
    if (args.channel is None) != (args.public_key is None):
        parser.error('--channel and --public-key must be provided together')
    if args.check_channel:
        if args.channel or (args.overlay and not args.expected_sha256) or not positive(args.min_serial):
            parser.error('live audit requires a positive serial, an approved overlay fingerprint and no QA inputs')
    elif args.overlay or args.expected_sha256 or args.min_serial != 1:
        parser.error('live channel options require --check-channel')
    check = (args.overlay, args.expected_sha256, args.min_serial) if args.check_channel else None
    report = audit(ROOT, args.channel, args.public_key, check_channel=check)
    args.output.write_text(json.dumps(report, indent=2) + '\n')
    print('## Runtime upstream preflight\n')
    channel = report['channel']
    channel_label = channel['source']
    if 'serial' in channel:
        channel_label += f" (serial {channel['serial']})"
    print(f'Signed channel **{channel_label}**\n')
    if channel['source'] == 'unconfigured':
        print('No trusted ROM key. Signed updates are disabled. Comparing against ROM pins only.\n')
    elif channel['source'] == 'stable-v2':
        print(f"Read back {channel['verifiedArtifacts']} distinct artifacts over HTTPS.\n")
    elif channel['source'] == 'local QA':
        print('Local catalog signature verified. Public delivery was not tested.\n')
    print('Compare upstream with the signed version where available, otherwise the ROM pin.\n')
    print('| Component | ROM pin | Signed | Upstream | Status |\n|---|---|---|---|---|')
    for row in report['components']:
        status = row['status']
        if 'verification' in row:
            asset = 'code-mode-host' if row['component'] == CLI['codex'] else row['component']
            status += f" · {asset} {row['verification']}"
        print('| {component} | {pinned} | {signed} | {observed} | {result} |'.format(
            **row, result=status, signed=row['published'] or '—', observed=row['upstream'] or '—'))
    print('\nNo release authorized. Review the candidate, build, test and verify immutable assets before promotion.')
    build = report['evidence'].get('codexCandidate', {}).get('reviewedBuild')
    if build:
        print(f"- Local ARM64 build record matched upstream `{build['upstreamCommit']}`, "
              "the Taku patches, build inputs and companion. The job did not rebuild or execute it.")
    for reason in report['blockers']:
        print('- Blocked:', reason)
    if report['changed']:
        print('- [Adaptation and regression checklist](https://github.com/Taku-OS/taku-os/blob/main/docs/runtime/upstream.md)')
    return 1 if report['blockers'] else 0


if __name__ == '__main__':
    raise SystemExit(main())
