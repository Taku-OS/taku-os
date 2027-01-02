#!/usr/bin/env python3
"""Prepare a one-time ROM trust overlay or audit the fixed public runtime channel."""
import argparse
import base64
import datetime
import hashlib
import http.client
import json
from pathlib import Path
import subprocess
import tempfile
import time
import urllib.request

import runtime_release as release
import runtime_upstream as upstream

ROOT = release.ROOT
CONFIG = release.ACP['ADAPTER'] / 'runtime-channel.json'
URL = f'{release.DEFAULT_PUBLIC_URL}/{release.CHANNEL}'
LIMIT = 128 * 1024
WEEK = 7 * 86400
ERRORS = (ValueError, TypeError, LookupError, AttributeError, RecursionError, OverflowError, StopIteration, OSError,
          http.client.HTTPException, subprocess.SubprocessError)


class Blocked(ValueError):
    """Only locally authored diagnostics are safe to emit into a job summary."""


def require(condition, message):
    if not condition:
        raise Blocked(message)


def configuration(root):
    path = root / CONFIG
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= LIMIT,
            'Missing or invalid ROM channel configuration')

    def unique(pairs):
        obj = dict(pairs)
        require(len(obj) == len(pairs), 'Ambiguous ROM configuration')
        return obj

    data = json.loads(path.read_bytes(), object_pairs_hook=unique)
    require(isinstance(data, dict) and set(data) == {'publicKey', 'versions'}
            and isinstance(data['publicKey'], str) and isinstance(data['versions'], dict)
            and data['versions'].keys() == release.PROFILE_FILES.keys(), 'Invalid ROM configuration')
    for value in data['versions'].values():
        upstream.version(value)
    return data


def public_spki(raw):
    # Reject other encodings and private material before writing any bytes, even to scratch.
    der = release.openssl('rsa', '-pubin', '-inform', 'DER', '-pubout', '-outform', 'DER', data=raw)
    require(der == raw, 'Expected a canonical RSA public SPKI')
    return der


def config_bytes(config):
    return json.dumps(config, indent=2).encode() + b'\n'


def receipt(config, data):
    pin = base64.b64decode(config['publicKey'], validate=True)
    return dict(configured=bool(pin), configSha256=hashlib.sha256(data).hexdigest(),
                publicKeySha256=hashlib.sha256(pin).hexdigest() if pin else None)


def bind(key, fingerprint, overlay):
    # No private key, signing operation, repository write, key rotation or implicit trust.
    baseline = configuration(ROOT)
    require(not baseline['publicKey'], 'ROM trust is already configured')
    release.check_rom_versions(ROOT)
    # Compare existing parent inodes as well as paths on case-insensitive build hosts.
    parent = overlay.parent.resolve(strict=True)
    require(not overlay.exists() and not overlay.is_symlink()
            and not any(path.samefile(ROOT) for path in (parent, *parent.parents)),
            'Choose a new overlay directory outside the checkout')
    require(key.is_file() and not key.is_symlink() and 0 < key.stat().st_size <= 16384,
            'Expected an RSA public key in DER format')
    raw = key.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == fingerprint, 'Public key fingerprint mismatch')
    data = dict(publicKey=base64.b64encode(public_spki(raw)).decode(), versions=baseline['versions'])
    encoded = config_bytes(data)
    with tempfile.TemporaryDirectory() as scratch:
        temp = Path(scratch)
        (temp / CONFIG).parent.mkdir(parents=True)
        (temp / CONFIG).write_bytes(encoded)
        release.check_channel(temp, key)
    overlay.mkdir(mode=0o700)
    target = overlay / CONFIG
    target.parent.mkdir(parents=True)
    with target.open('xb') as output:
        output.write(encoded)
    return dict(status='prepared', fingerprint=fingerprint, romVersions=data['versions'], config=str(CONFIG))


def download_catalog():
    # Match the phone's Content-Length requirement before doing any signature work.
    request = urllib.request.Request(URL, headers={'Accept-Encoding': 'identity', 'Cache-Control': 'no-cache'})
    with urllib.request.build_opener(release.NoRedirect).open(request, timeout=30) as source:
        length = source.headers.get('Content-Length', '')
        require(source.status == 200 and length.isascii() and length.isdigit() and 0 < int(length) <= LIMIT
                and 'Transfer-Encoding' not in source.headers,
                'Unreadable catalog or invalid response length')
        size = int(length)
        raw = source.read(size + 1)
        if len(raw) < size:
            raise http.client.IncompleteRead(b'', size - len(raw))
        require(len(raw) == size, 'Oversized catalog')
        return raw


def trusted_configuration(root, overlay, fingerprint):
    # The builder, publisher and monitor must agree on the exact same public
    # input. A detached configuration never supplies its own approval digest.
    baseline = configuration(root)
    config = baseline
    if overlay is not None:
        require(fingerprint, 'A detached overlay requires its independently approved fingerprint')
        parent = overlay.resolve(strict=True)
        require(not any(path.samefile(root) for path in (parent, *parent.parents))
                and (overlay / CONFIG).resolve() == parent / CONFIG,
                'Use an approved overlay outside the checkout')
        config = configuration(overlay)
        require(config['versions'] == baseline['versions'], 'Overlay targets a different ROM baseline')
        require(not baseline['publicKey'] or baseline['publicKey'] == config['publicKey'],
                'Overlay cannot replace the pinned ROM key')
    if overlay is not None or fingerprint is not None:
        require(config['publicKey'], 'Expected a configured ROM channel')
    if config['publicKey']:
        pin = base64.b64decode(config['publicKey'], validate=True)
        require(fingerprint is None or hashlib.sha256(pin).hexdigest() == fingerprint,
                'ROM key fingerprint mismatch')
        release.validate_channel_key(pin)
    return config


def check(overlay, fingerprint, min_serial, report):
    report['stage'] = 'configuration'
    config = trusted_configuration(ROOT, overlay, fingerprint)
    report['romVersions'] = config['versions']
    if not config['publicKey']:
        report.update(status='unconfigured', message='No ROM public key. Signed updates are disabled.')
        return
    pin = base64.b64decode(config['publicKey'], validate=True)
    digest = hashlib.sha256(pin).hexdigest()
    require(upstream.positive(min_serial), 'Expected a positive serial floor')
    with tempfile.TemporaryDirectory() as scratch:
        public = Path(scratch) / 'public.der'
        public.write_bytes(pin)
        report.update(fingerprint=digest, stage='catalog')
        envelope = download_catalog()
        report['stage'] = 'signature'
        catalog = release.verify(envelope, public)
    report['stage'] = 'manifest'
    expires = catalog['expires']
    require(upstream.positive(expires), 'Invalid catalog expiry')
    report['expires'] = expires
    report['expiresUtc'] = datetime.datetime.fromtimestamp(expires, datetime.timezone.utc).isoformat()
    require(expires > time.time(), 'Signed catalog has expired')
    versions = upstream.signed_versions(catalog)
    report['serial'] = catalog['serial']
    require(catalog['serial'] >= min_serial, 'Catalog serial is below the approved floor')
    rows = {entry['id']: entry for entry in release.catalog_entries(catalog)}
    report.update(stage='artifacts', verifiedArtifacts=0)
    checked = {}
    for runtime, entry in rows.items():
        for asset in entry['files']:
            url, expected = asset['url'], (asset['bytes'], asset['sha256'])
            report['artifact'] = runtime + '/' + asset['name']
            if url in checked:
                require(checked[url] == expected, 'Conflicting pins for a shared artifact')
                continue
            release.readback(url, *expected)
            checked[url] = expected
            report['verifiedArtifacts'] += 1
    report.pop('artifact', None)
    report['stage'] = 'expiry'
    remaining = expires - time.time()
    require(remaining > 0, 'Signed catalog expired during readback')
    report['runtimes'] = {
        name: dict(rom=config['versions'][name], published=rows[name]['version'] if name in rows else None,
                   revision=rows[name]['revision'] if name in rows else None, versions=versions.get(name))
        for name in release.RUNTIMES
    }
    report.update(status='ok', stage='complete')
    if remaining <= WEEK:
        report.update(status='expiring', message='Renew the signed catalog within seven days')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    provision = commands.add_parser('bind', help='Create an isolated, public-only ROM overlay')
    provision.add_argument('--public-key', type=Path, required=True)
    provision.add_argument('--expected-sha256', required=True)
    provision.add_argument('--overlay', type=Path, required=True)
    audit = commands.add_parser('check', help='Verify the live catalog and every referenced artifact')
    audit.add_argument('--overlay', type=Path)
    audit.add_argument('--expected-sha256')
    audit.add_argument('--min-serial', type=int, default=1)
    args = parser.parse_args(argv)
    report = dict(status='failed', stage=args.command, releaseAuthorized=False, channel=URL)
    try:
        if args.command == 'bind':
            report.update(bind(args.public_key, args.expected_sha256, args.overlay))
        else:
            check(args.overlay, args.expected_sha256, args.min_serial, report)
    except Blocked as exc:
        report['message'] = str(exc)
    except ERRORS:
        report['message'] = f"Runtime channel {report['stage']} verification failed"
    print(json.dumps(report, indent=2, sort_keys=True))
    return {'prepared': 0, 'ok': 0, 'unconfigured': 2, 'expiring': 3}.get(report['status'], 1)


if __name__ == '__main__':
    raise SystemExit(main())
