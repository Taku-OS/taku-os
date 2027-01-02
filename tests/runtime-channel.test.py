#!/usr/bin/env python3
"""Exercise the public trust boundary and real RSA signatures with offline delivery."""
import base64
from contextlib import redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import nightly_pipeline as nightly
import runtime_channel as channel

release = channel.release


def sha(data):
    return hashlib.sha256(data).hexdigest()


class ChannelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.key = Path(temp.name) / 'signing'
        cls.pub = Path(temp.name) / 'spki.der'
        release.openssl('genrsa', '-out', cls.key, '2048')
        release.openssl('rsa', '-in', cls.key, '-pubout', '-outform', 'DER', '-out', cls.pub)
        cls.digest = sha(cls.pub.read_bytes())

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)
        self.root, self.overlay = self.work / 'checkout', self.work / 'overlay'
        self.source = self.root / channel.CONFIG
        for path in ('image/runtime-assets.lock.json', 'adapters/multi-runtime/package-lock.json',
                     'adapters/multi-runtime/agy.lock.json'):
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.root / path).write_bytes((ROOT / path).read_bytes())
        self.baseline = dict(publicKey='', versions=channel.configuration(ROOT)['versions'])
        self.source.write_bytes(release.canonical(self.baseline))
        self.calls, self.objects, self.headers = [], {}, {}
        self.catalog = dict(schema=2, serial=5, expires=int(time.time()) + 20 * 86400,
                            **release.catalog_fields(self.entry(name) for name in release.RUNTIMES))
        for mock in (patch.object(channel, 'ROOT', self.root),
                     patch.object(channel.urllib.request, 'build_opener', self.opener)):
            mock.start()
            self.addCleanup(mock.stop)

    def entry(self, name):
        tag = '0.3.0-rc.5' if name == 'dsh' else '3.0.1'
        files = []
        for item in sorted(release.PROFILE_FILES[name]):
            data = b'fixture-' + item.encode()
            url = (release.ACP['AGY_ORIGIN'] + tag + '-123/android-arm/cli_android_arm64.tar.gz'
                   if name == 'agy' else release.artifact_url(item, sha(data), tag))
            self.objects[url] = data
            files.append(dict(name=item, url=url, bytes=len(data), sha256=sha(data)))
        entry = dict(id=name, version=tag, revision=2, abi='arm64-v8a', minApi=1,
                     requiredRom='Taku OS 1.5', dataSchema=1, files=files)
        if name == 'agy':
            entry.update(tree='2' * 64, romFiles={})
        elif name != 'codex':
            entry['romFiles'] = dict.fromkeys(release.LIBS, '0' * 64)
        if name in channel.upstream.COMPONENTS:
            entry['tree'] = '1' * 64
            entry['components'] = dict.fromkeys(channel.upstream.COMPONENTS[name], '1.0.0')
        return entry

    def opener(self, handler):
        self.assertIs(handler, release.NoRedirect)
        return self

    def open(self, request, timeout):
        self.assertEqual(request.get_method(), 'GET')
        self.assertNotIn('Authorization', request.headers)
        url = request.full_url
        self.calls.append(url)
        raw = self.objects[url]
        if isinstance(raw, Exception):
            raise raw
        response = io.BytesIO(raw)
        response.status = 200
        response.headers = self.headers.get(url, {'Content-Length': str(len(raw))})
        return response

    def sign(self):
        self.objects[channel.URL] = release.sign(self.catalog, self.key, self.pub)

    def cli(self, status, *args):
        with redirect_stdout(io.StringIO()) as out:
            result = channel.main(list(map(str, args)))
        report = json.loads(out.getvalue())
        self.assertEqual(result, status, report)
        self.assertFalse(report['releaseAuthorized'])
        return report

    def bind(self, status=0, *, key=None, overlay=None, fingerprint=None):
        return self.cli(status, 'bind', '--public-key', key or self.pub, '--overlay', overlay or self.overlay,
                        '--expected-sha256', fingerprint or self.digest)

    def configured(self):
        self.bind()
        self.source.write_bytes((self.overlay / channel.CONFIG).read_bytes())
        self.sign()

    def test_detached_channel_survives_freeze_and_signing_without_mutating_overlay(self):
        self.bind()
        raw = (self.overlay / channel.CONFIG).read_bytes()
        env = dict(PATH=os.environ['PATH'], HOME=str(self.work), GIT_CONFIG_NOSYSTEM='1',
                   TAKU_RUNTIME_CHANNEL_OVERLAY=str(self.overlay), TAKU_RUNTIME_SPKI_SHA256=self.digest)
        verifier = Path('image/core/verify-core-artifacts.py')
        (self.root / verifier).parent.mkdir(parents=True)
        shutil.copyfile(ROOT / verifier, self.root / verifier)
        subprocess.run(['git', 'init', '--quiet'], cwd=self.root, env=env, check=True)
        with nightly.python310_subprocess_env(env) as clean:
            approved = nightly._stage_runtime_channel(self.root, clean)
            self.assertEqual(nightly._stage_runtime_channel(self.root, clean), approved)
        self.assertEqual(subprocess.check_output(['git', 'show', 'HEAD:' + str(channel.CONFIG)],
                                                 cwd=self.root, env=env), raw)
        self.assertEqual((self.overlay / channel.CONFIG).read_bytes(), raw)
        self.assertEqual(approved, dict(configured=True, publicKeySha256=self.digest, configSha256=sha(raw)))
        manifest = dict(files=[dict(path=str(channel.CONFIG), sha256=sha(raw))])
        (self.root / 'input-manifest.json').write_bytes(release.canonical(manifest))
        package = self.work / 'signed-target_files.zip'
        for packed in (raw, raw + b' '):
            with zipfile.ZipFile(package, 'w') as archive:
                archive.writestr('SYSTEM_EXT/etc/taku-acp/runtime-channel.json', packed)
            if packed != raw:
                with self.assertRaises(nightly.NightlyError):
                    nightly._signed_runtime_channel(package, self.root)
                continue
            actual = nightly._signed_runtime_channel(package, self.root)
            self.assertEqual(actual, approved)
            release.publication_trust(self.root, self.pub, None, None, dict(runtimeChannel=actual))
            self.source.write_bytes(release.canonical(self.baseline))
            release.publication_trust(self.root, self.pub, self.overlay, self.digest, dict(runtimeChannel=actual))
            for bad in (None, {}, dict(actual, configured=1), dict(actual, configSha256='f' * 64),
                        dict(actual, publicKeySha256='0' * 64)):
                with self.assertRaisesRegex(ValueError, 'image runtime channel'):
                    release.publication_trust(self.root, self.pub, self.overlay, self.digest, dict(runtimeChannel=bad))
            self.source.write_bytes(raw)
        self.assertFalse(self.calls)

    def test_incomplete_or_mismatched_build_inputs_do_not_change_checkout(self):
        self.bind()
        before = self.source.read_bytes()
        self.assertEqual(nightly._stage_runtime_channel(self.root, {}),
                         dict(configured=False, configSha256=sha(before), publicKeySha256=None))
        path = dict(TAKU_RUNTIME_CHANNEL_OVERLAY=str(self.overlay))
        pin = dict(TAKU_RUNTIME_SPKI_SHA256=self.digest)
        for env in (path, pin, dict(path, TAKU_RUNTIME_SPKI_SHA256='0' * 64),
                    dict(pin, TAKU_RUNTIME_CHANNEL_OVERLAY='relative'), dict(pin, TAKU_RUNTIME_CHANNEL_OVERLAY='')):
            with self.assertRaises(nightly.NightlyError):
                nightly._stage_runtime_channel(self.root, env)
        overlay = self.overlay / channel.CONFIG
        original = overlay.read_bytes()
        for invalid in (b'{"publicKey":"",' + original[1:], original.replace(b'"codex": "', b'"codex": "2')):
            overlay.write_bytes(invalid)
            with self.assertRaises(nightly.NightlyError):
                nightly._stage_runtime_channel(self.root, {**path, **pin})
        self.assertEqual(self.source.read_bytes(), before)
        self.assertFalse(self.calls)

    def test_bind_preserves_source_and_never_overwrites(self):
        self.assertEqual(self.cli(2, 'check')['status'], 'unconfigured')
        self.assertEqual(self.bind()['fingerprint'], self.digest)
        data = channel.configuration(self.overlay)
        self.assertEqual(base64.b64decode(data['publicKey']), self.pub.read_bytes())
        self.assertEqual(data['versions'], self.baseline['versions'])
        self.assertEqual([p for p in self.overlay.rglob('*') if p.is_file()], [self.overlay / channel.CONFIG])
        self.bind(1)
        self.assertEqual(channel.configuration(self.overlay), data)
        self.assertEqual(self.source.read_bytes(), release.canonical(self.baseline))
        self.assertFalse(self.calls)

    def test_reject_unapproved_or_ineligible_keys_and_unsafe_paths(self):
        self.bind(1, fingerprint='0' * 64)
        self.bind(1, key=self.key, fingerprint=sha(self.key.read_bytes()))
        weak = self.work / 'weak.der'
        private = self.work / 'weak'
        release.openssl('genrsa', '-out', private, '1024')
        release.openssl('rsa', '-in', private, '-pubout', '-outform', 'DER', '-out', weak)
        self.bind(1, key=weak, fingerprint=sha(weak.read_bytes()))
        link = self.work / 'alias'
        link.symlink_to(self.root, target_is_directory=True)
        self.bind(1, overlay=link / 'outputs')
        self.assertFalse((self.root / 'outputs').exists())
        self.baseline['versions']['codex'] = '0.0.0'
        self.source.write_bytes(release.canonical(self.baseline))
        self.bind(1)
        self.assertFalse(self.overlay.exists())
        self.assertFalse(self.calls)

    def test_approved_overlay_checks_all_five_and_shared_bytes_once(self):
        self.bind()
        self.sign()
        args = ('check', '--overlay', self.overlay)
        self.cli(1, *args)
        self.cli(1, *args, '--expected-sha256', '0' * 64)
        self.assertFalse(self.calls)
        result = self.cli(0, *args, '--expected-sha256', self.digest, '--min-serial', 5)
        self.assertEqual(result['status'], 'ok')
        self.assertEqual(result['serial'], 5)
        self.assertEqual(result['expires'], self.catalog['expires'])
        self.assertEqual(result['verifiedArtifacts'], 7)
        self.assertEqual(result['runtimes']['agy']['published'], '3.0.1')
        self.assertEqual(result['romVersions'], self.baseline['versions'])
        self.assertEqual(set(result['runtimes']), set(release.RUNTIMES))
        self.assertEqual(result['runtimes']['opencode']['published'], '3.0.1')
        self.assertEqual(result['runtimes']['claude']['versions'][channel.upstream.NODE], '1.0.0')
        self.assertCountEqual(self.calls, self.objects.keys())

    def test_pinned_key_cannot_be_rotated_or_replaced(self):
        self.configured()
        self.bind(1, overlay=self.work / 'second')
        self.source.write_bytes(release.canonical(dict(self.baseline, publicKey='AAAA')))
        self.cli(1, 'check', '--overlay', self.overlay, '--expected-sha256', self.digest)
        self.cli(1, 'check')
        self.assertFalse(self.calls)

    def test_wrong_overlay_baseline_rejected_before_network_access(self):
        self.bind()
        config = channel.configuration(self.overlay)
        config['versions']['opencode'] = '99.0.0'
        (self.overlay / channel.CONFIG).write_bytes(release.canonical(config))
        self.cli(1, 'check', '--overlay', self.overlay, '--expected-sha256', self.digest)
        self.assertFalse(self.calls)

    def test_partial_catalog_expiry_warning_expiration_and_serial_floor(self):
        self.configured()
        del self.catalog['agy']  # A legacy four-profile publisher has no extension.
        self.catalog.update(expires=int(time.time()) + 3600, releases=[self.entry('opencode')])
        self.sign()
        result = self.cli(3, 'check')
        self.assertEqual(result['status'], 'expiring')
        self.assertIsNone(result['runtimes']['codex']['published'])
        self.assertIsNone(result['runtimes']['agy']['published'])
        self.assertEqual(result['verifiedArtifacts'], 1)
        self.calls.clear()
        self.assertIn('serial', self.cli(1, 'check', '--min-serial', 6)['message'])
        self.catalog.update(expires=int(time.time()) - 1)
        self.sign()
        self.assertIn('expired', self.cli(1, 'check')['message'])
        self.assertEqual(self.calls, [channel.URL] * 2)

    def test_readback_must_finish_before_expiry(self):
        self.configured()
        now = int(time.time())
        readback = release.readback

        def delayed(*args):
            nonlocal now
            readback(*args)
            now = self.catalog['expires']

        with patch.object(channel.time, 'time', lambda: now), patch.object(release, 'readback', delayed):
            report = self.cli(1, 'check')
        self.assertEqual(report['stage'], 'expiry')
        self.assertNotIn('runtimes', report)

    def test_reject_bad_signature_and_even_signed_bad_urls_before_download(self):
        self.configured()
        envelope = json.loads(self.objects[channel.URL])
        envelope['signature'] = base64.b64encode(bytes(256)).decode()
        self.objects[channel.URL] = release.canonical(envelope)
        self.assertEqual(self.cli(1, 'check')['stage'], 'signature')
        self.catalog['releases'][0]['files'][0]['url'] = 'https://example.invalid/replacement'
        self.sign()
        self.assertEqual(self.cli(1, 'check')['stage'], 'manifest')
        self.assertEqual(self.calls, [channel.URL] * 2)

    def test_transport_failures_and_tampered_bytes(self):
        self.configured()
        for headers in ({}, {'Content-Length': '999999'}, {'Content-Length': '1'},
                        {'Content-Length': str(len(self.objects[channel.URL])), 'Transfer-Encoding': 'chunked'}):
            self.headers[channel.URL] = headers
            self.assertEqual(self.cli(1, 'check')['stage'], 'catalog')
        self.headers.clear()
        target = self.catalog['releases'][0]['files'][0]
        self.objects[target['url']] = bytes(target['bytes'])
        report = self.cli(1, 'check')
        self.assertEqual(report['stage'], 'artifacts')
        self.assertEqual(report['artifact'], 'codex/' + target['name'])
        self.assertNotIn('runtimes', report)
        self.objects[channel.URL] = OSError('must not echo exception data')
        self.assertNotIn('must not echo', str(self.cli(1, 'check')))

    def test_only_premature_eof_is_retryable_among_invalid_bodies(self):
        self.configured()
        asset = self.catalog['releases'][0]['files'][0]['url']
        for url, stage in ((channel.URL, 'catalog'), (asset, 'artifacts')):
            raw = self.objects[url]
            self.headers[url] = {'Content-Length': str(len(raw))}
            if stage == 'catalog':
                envelope = json.loads(raw)
                envelope['signature'] = base64.b64encode(bytes(256)).decode()
                corrupt = release.canonical(envelope)
            else:
                corrupt = bytes(len(raw))
            for body, failed_at, retry in ((raw[:-1], stage, True), (raw + b'x', stage, False),
                                           (corrupt, 'signature' if stage == 'catalog' else stage, False)):
                with self.subTest(stage=stage, size=len(body)):
                    self.objects[url] = body
                    published, info, errors, again = channel.upstream.audited_channel(None, None, 1)
                    self.assertEqual(published, {})
                    self.assertEqual(info, dict(source='rejected', stage=failed_at))
                    self.assertTrue(errors)
                    self.assertEqual(again, retry)
            self.objects[url] = raw
        self.assertEqual(self.cli(0, 'check')['verifiedArtifacts'], 7)


if __name__ == '__main__':
    unittest.main()
