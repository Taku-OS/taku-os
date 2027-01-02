#!/usr/bin/env python3
"""Build an isolated, short-lived runtime catalog and serve it only on IPv4 loopback."""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import ssl
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
from urllib.parse import urlsplit

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import runtime_release as release
from runtime_release import require
from qa_https import serve

ROOT = release.ROOT
ACP = release.ACP['ADAPTER']
CONFIG = ACP / 'runtime-channel.json'
INJECTION = (ACP / 'updates/RuntimeSlots.kt', ACP / 'host/RuntimeDownloads.kt',
             Path('system/assistant/broker/org/agentos/lab/RuntimeUpdates.kt'))
CERTIFICATE = """[req]
prompt=no
distinguished_name=subject
x509_extensions=tls
[subject]
CN=127.0.0.1
[tls]
subjectAltName=IP:127.0.0.1
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
"""


def external(path):
    require(not path.is_symlink() and not path.resolve().is_relative_to(ROOT),
            'Use an independent directory outside this checkout')
    return path.resolve()


def regular(base, relative):
    path = base / relative
    require(path.is_relative_to(base) and path.resolve() == path and path.is_file(),
            'Expected a regular file inside its directory, without links')
    return path


def copy_candidate(source, scratch):
    # The release extractor writes binaries beside the input archives. Give it
    # a private copy of only the locked inputs, never the original directory.
    lock = json.loads(regular(source, 'runtime.lock.json').read_bytes())
    runtime = lock['id']
    require(runtime in release.PROFILE_FILES, 'Unknown runtime')
    inputs = set()
    for asset in lock['assets']:
        if asset['path'] != str(release.ACP['DOWNLOADS'] / 'claude-bin'):
            inputs.add(asset['path'])
        inputs.update(asset.get('sourceInputs', {}))
    if runtime in ('claude', 'dsh'):
        inputs.add(str(ACP / 'package-lock.json'))
        for name in lock['files']:
            if name != 'modules.tree':
                inputs.add(str(release.ACP['ROM'] / name))
    prefix = 'adapters/codex-runtime/' if runtime == 'codex' else 'adapters/multi-runtime/'
    for name in inputs:
        require(name.startswith(prefix) and '..' not in Path(name).parts, 'Invalid candidate input path')
        src = regular(source, name)
        dest = scratch / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dest)
    (scratch / 'runtime.lock.json').write_bytes(release.canonical(lock))
    return runtime


def stage(source, session, revision):
    # Keep Google bytes at the vendor even in QA. Validate the local candidate
    # in-place and expose only its signed metadata through the loopback server.
    if json.loads(regular(source, 'runtime.lock.json').read_bytes())['id'] == 'agy':
        return release.candidate(ROOT, 'agy', revision, 'QA', candidate_dir=source)[0]
    with tempfile.TemporaryDirectory(dir=session) as tmp:
        work = Path(tmp)
        runtime = copy_candidate(source, work)
        options = {'local_codex': True} if runtime == 'codex' else {}
        entry, files = release.candidate(ROOT, runtime, revision, 'QA', candidate_dir=work, **options)
        # The publisher normally points Claude at its vendor. The loopback
        # copy has to serve that exact verified ELF as well.
        files['claude'] = work / release.ACP['ROM'] / 'claude'
        for item in entry['files']:
            dest = session / 'objects' / item['sha256']
            if not dest.exists():
                shutil.copyfile(files[item['name']], dest)
                dest.chmod(0o400)
        return entry


def overlay(session, port):
    target = session / 'overlay'
    config = json.loads((ROOT / CONFIG).read_bytes())
    config['publicKey'] = base64.b64encode((session / 'public.der').read_bytes()).decode()
    (target / ACP).mkdir(parents=True)
    (target / CONFIG).write_bytes(release.canonical(config))
    for rel in INJECTION:
        original = (ROOT / rel).read_text()
        require(original.count('CheckedTransport()') == 1, 'Review changed transport call sites')
        (target / rel).parent.mkdir(parents=True, exist_ok=True)
        (target / rel).write_text(original.replace('CheckedTransport()', 'QaLoopbackTransport()'))
    cert = release.openssl('x509', '-in', session / 'tls.crt', '-outform', 'DER')
    template = (HERE / 'LoopbackTransport.kt.in').read_text()
    code = template.replace('@CERTIFICATE@', base64.b64encode(cert).decode()).replace('@PORT@', str(port))
    (target / ACP / 'updates/QaLoopbackTransport.kt').write_text(code)


def prepare(out, candidates, revision, port):
    session = external(out)
    sources = [external(folder) for folder in candidates]
    require(1024 <= port <= 65535 and 1 <= len(sources) <= len(release.PROFILE_FILES),
            'Use a nonprivileged port and one candidate per runtime')
    require(all(not session.is_relative_to(src) for src in sources), 'Create the session outside the candidates')
    session.mkdir(mode=0o700, exist_ok=False)
    try:
        (session / 'objects').mkdir(mode=0o700)
        entries = [stage(src, session, revision) for src in sources]
        now = int(time.time())
        catalog = dict(schema=release.SCHEMA, serial=now, expires=now + 86400, **release.catalog_fields(entries))
        release.upstream.signed_versions(catalog)
        with tempfile.TemporaryDirectory(dir=session) as scratch:
            tls_config = Path(scratch) / 'openssl.cnf'
            tls_config.write_text(CERTIFICATE)
            release.openssl('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2', '-sha256',
                            '-config', tls_config, '-keyout', session / 'tls.key', '-out', session / 'tls.crt')
            (session / 'tls.key').chmod(0o600)
            signing = Path(scratch) / 'signing'
            release.openssl('genrsa', '-out', signing, '2048')
            signing.chmod(0o600)
            public = session / 'public.der'
            release.openssl('rsa', '-in', signing, '-pubout', '-outform', 'DER', '-out', public)
            (session / release.CHANNEL).parent.mkdir()
            (session / release.CHANNEL).write_bytes(release.sign(catalog, signing, public))
        overlay(session, port)
        (session / 'port').write_text(str(port))
        verified_routes(session)
    except BaseException:
        shutil.rmtree(session)
        raise


def pinned_public_key(session):
    public = regular(session, 'public.der')
    config = json.loads(regular(session, Path('overlay') / CONFIG).read_bytes())
    require(base64.b64decode(config['publicKey'], validate=True) == public.read_bytes(), 'Unexpected QA pin')
    return public


def verified_routes(session):
    require(session.stat().st_mode & 0o077 == 0, 'Expected a private QA directory')
    key = regular(session, 'tls.key')
    require(stat.S_IMODE(key.stat().st_mode) == 0o600, 'Expected a private TLS key (0600)')
    public = pinned_public_key(session)
    envelope = regular(session, release.CHANNEL)
    require(envelope.stat().st_size <= 128 * 1024, 'Oversized catalog')
    catalog = release.verify(envelope.read_bytes(), public)
    release.upstream.signed_versions(catalog)
    # Only legacy entries are mirrored. The agy extension references Google directly.
    routes = {'/' + release.CHANNEL: envelope}
    for entry in catalog['releases']:
        for item in entry['files']:
            path = urlsplit(item['url']).path
            obj = regular(session, Path('objects') / item['sha256'])
            require(obj.stat().st_size == item['bytes'] and release.sha256_file(obj) == item['sha256'],
                    'QA artifact changed')
            require(routes.setdefault(path, obj) == obj, 'Ambiguous artifact path')
    return routes


def readback(session, port):
    """Read the exact prepared release through the pinned loopback transport."""
    public = pinned_public_key(session)
    cert = regular(session, 'tls.crt')
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.load_verify_locations(cafile=str(cert))
    der = ssl.PEM_cert_to_DER_cert(cert.read_text())

    def fetch(path, size, digest=None):
        connection = http.client.HTTPSConnection('127.0.0.1', port, context=ctx, timeout=30)
        try:
            connection.connect()
            require(connection.sock.getpeercert(binary_form=True) == der, 'Unexpected QA certificate')
            connection.request('GET', path, headers={'Accept-Encoding': 'identity'})
            response = connection.getresponse()
            require(response.status == 200 and not response.getheader('Transfer-Encoding')
                    and response.getheader('Content-Length') == str(size), 'Invalid QA response')
            if digest is None:
                return response.read()
            actual = hashlib.sha256()
            count = 0
            while block := response.read(1 << 20):
                actual.update(block)
                count += len(block)
            require(count == size and actual.hexdigest() == digest, 'QA artifact readback failed')
        finally:
            connection.close()

    prepared = regular(session, release.CHANNEL)
    size = prepared.stat().st_size
    require(0 < size <= 128 * 1024, 'Invalid catalog size')
    raw = fetch('/' + release.CHANNEL, size)
    require(raw == prepared.read_bytes(), 'Served catalog differs from the prepared release')
    catalog = release.verify(raw, public)
    release.upstream.signed_versions(catalog)
    checked = {}
    for entry in release.catalog_entries(catalog):
        for item in entry['files']:
            if entry['id'] == 'agy':
                release.readback(item['url'], item['bytes'], item['sha256'])
                checked[item['url']] = (item['bytes'], item['sha256'])
                continue
            path = urlsplit(item['url']).path
            pin = item['bytes'], item['sha256']
            if path in checked:
                require(checked[path] == pin, 'Conflicting QA asset pins')
                continue
            fetch(path, *pin)
            checked[path] = pin
    require(catalog['expires'] > time.time(), 'Catalog expired during readback')
    return dict(scope='loopback-qa', releaseAuthorized=False, serial=catalog['serial'],
                catalogSha256=hashlib.sha256(raw).hexdigest(), checkedAt=int(time.time()),
                runtimes={r['id']: dict(version=r['version'], revision=r['revision']) for r in release.catalog_entries(catalog)},
                verifiedArtifacts=len(checked), verifiedBytes=sum(size for size, _ in checked.values()))


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='action', required=True)
    build = sub.add_parser('prepare')
    build.add_argument('--out', type=Path, required=True)
    build.add_argument('--candidate', type=Path, action='append', required=True)
    build.add_argument('--revision', type=int, default=1)
    build.add_argument('--port', type=int, default=45297)
    start = sub.add_parser('serve')
    start.add_argument('session', type=Path)
    start.add_argument('--mode', choices=['normal', 'slow', 'drop', 'corrupt', 'bad-signature', 'unavailable'],
                       default='normal')
    verify = sub.add_parser('readback', help='verify the served catalog and all artifacts over local HTTPS')
    verify.add_argument('session', type=Path)
    args = parser.parse_args()
    if args.action == 'prepare':
        prepare(args.out, args.candidate, args.revision, args.port)
        print('QA session ready. Build from the isolated source overlay only.')
    else:
        session = external(args.session)
        port = int(regular(session, 'port').read_text())
        require(1024 <= port <= 65535, 'Invalid QA port')
        if args.action == 'readback':
            print(json.dumps(readback(session, port), indent=2, sort_keys=True))
            return
        serve(port, verified_routes(session), regular(session, 'tls.crt'), regular(session, 'tls.key'), args.mode)


if __name__ == '__main__':
    try:
        main()
    except FileExistsError:
        raise SystemExit('Use a new directory outside the checkout and candidate inputs.') from None
    except (ValueError, KeyError, IndexError, TypeError, StopIteration, OSError,
            http.client.HTTPException, tarfile.TarError, subprocess.SubprocessError) as error:
        raise SystemExit(f'{type(error).__name__}: check locked inputs, QA session, expiry and port.') from None
