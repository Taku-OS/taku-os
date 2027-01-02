#!/usr/bin/env python3
"""Run the real signer and loopback server without a device, account, or external network."""
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts/runtime-qa'))
import qa
import codex_device
from qa_https import Server

# Just enough for the ARM64 ELF machine check. The fixture is never executed.
ELF = b'\x7fELF\x02\x01' + bytes(12) + b'\xb7\x00' + b'candidate'


def archive_asset(source, relative, name, url):
    archive = source / relative
    archive.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive, 'w:gz') as out:
        member = tarfile.TarInfo(name)
        member.size = len(ELF)
        out.addfile(member, io.BytesIO(ELF))
    return dict(path=str(relative), url=url, sha256=qa.release.sha256_file(archive), bytes=archive.stat().st_size)


def candidate(source):
    rel = qa.release.ACP['DOWNLOADS'] / qa.release.OPENCODE
    asset = archive_asset(source, rel, 'opencode', qa.release.OC_URL.format('2.6.7'))
    lock = dict(id='opencode', version='2.6.7', assets=[asset],
                romFiles={path: 'a' * 64 for path in qa.release.LIBS})
    (source / 'runtime.lock.json').write_text(json.dumps(lock))
    return source / rel


class CodexDeviceTest(unittest.TestCase):
    def test_probe_handles_multiple_frames_and_partial_frame_timeout(self):
        r, w = os.pipe()
        pending = bytearray()
        with os.fdopen(r, 'rb') as stream, os.fdopen(w, 'wb', buffering=0) as writer:
            writer.write(b'{"id":1}\n{"id":2}\n{"partial":')
            for expected in (1, 2):
                event = codex_device.response(stream, pending, time.monotonic() + 1)
                self.assertEqual(event['id'], expected)
            with self.assertRaisesRegex(ValueError, 'timeout'):
                codex_device.response(stream, pending, time.monotonic() + .05)

    def test_search_path_matches_system_wrapper(self):
        wrapper = (ROOT / 'adapters/codex-runtime/codex').read_text().splitlines()
        self.assertIn('export PATH=' + codex_device.DEVICE_PATH, wrapper)

    def test_unknown_kernel_features_are_not_assumed(self):
        self.assertEqual(set(codex_device.features('').values()), {'unknown'})
        result = codex_device.features(
            'CONFIG_NET_NS=y\n# CONFIG_USER_NS is not set\n# CONFIG_PID_NS is not set\n')
        self.assertEqual(result['NET_NS'], 'enabled')
        self.assertEqual(result['USER_NS'], 'disabled')
        self.assertEqual(result['PID_NS'], 'disabled')
        self.assertEqual(result['SECCOMP_FILTER'], 'unknown')

    def test_helper_failure_cannot_qualify_as_sandbox_isolation(self):
        read = dict(exitCode=0, stdout='42\n')
        write = dict(exitCode=1, stdout='started\n',
                     stderr='cannot create ./qa-write-test: Read-only file system')
        result = codex_device.classify(read, write, True)
        self.assertTrue(result['readSucceeded'] and result['writeDenied'])
        self.assertFalse(codex_device.classify(read, write, False)['writeDenied'])
        for failure in ({}, dict(exitCode=101), dict(write, stdout=''), dict(write, exitCode=0),
                        dict(write, exitCode=-1), dict(write, stderr='bwrap: Permission denied')):
            self.assertFalse(codex_device.classify(read, failure, True)['writeDenied'])
        self.assertFalse(codex_device.classify(dict(read, exitCode=1), write, True)['readSucceeded'])

    def test_unrecognized_candidate_never_uploads(self):
        with tempfile.TemporaryDirectory() as folder:
            candidate = Path(folder) / codex_device.BIN
            candidate.write_bytes(b'unreviewed')
            pins = {candidate.name: dict(bytes=10, sha256='0' * 64)}
            with self.assertRaisesRegex(ValueError, 'Unreviewed input'):
                codex_device.exercise(self.fail, 'unused', Path(folder), '0.1.0', pins)


class QaTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        scratch = tempfile.TemporaryDirectory()
        cls.addClassCleanup(scratch.cleanup)
        cls.root = Path(scratch.name).resolve()
        cls.source = cls.root / 'candidate'
        cls.archive = candidate(cls.source)
        cls.session = cls.root / 'session'
        cls.originals = {path: (ROOT / path).read_bytes() for path in (*qa.INJECTION, qa.CONFIG)}
        qa.prepare(cls.session, [cls.source], 7, 45297)
        cls.catalog = '/' + qa.release.CHANNEL
        cls.routes = qa.verified_routes(cls.session)
        cls.asset = '/runtimes/sha256/' + hashlib.sha256(ELF).hexdigest() + '/opencode'
        cls.tls = ssl.create_default_context(cafile=str(cls.session / 'tls.crt'))
        cls.server = Server(0, cls.routes, cls.session / 'tls.crt', cls.session / 'tls.key', 'normal')
        cls.addClassCleanup(cls.server.server_close)
        thread = threading.Thread(target=cls.server.serve_forever, args=(0.02,))
        thread.start()
        cls.addClassCleanup(thread.join)
        cls.addClassCleanup(cls.server.shutdown)

    def setUp(self):
        self.server.mode = 'normal'

    def request(self, path, method='GET', headers=None, trust=None):
        host, port = self.server.server_address
        conn = http.client.HTTPSConnection(host, port, context=trust or self.tls, timeout=5)
        try:
            conn.request(method, path, headers=headers or {})
            res = conn.getresponse()
            return res.status, res.headers, res.read()
        finally:
            conn.close()

    def test_private_session_and_only_generated_sources_are_changed(self):
        self.assertEqual(self.session.stat().st_mode & 0o777, 0o700)
        self.assertEqual((self.session / 'tls.key').stat().st_mode & 0o777, 0o600)
        self.assertFalse(list(self.session.rglob('signing')))
        self.assertFalse((self.archive.parent / 'opencode').exists())
        for rel, raw in self.originals.items():
            self.assertEqual((ROOT / rel).read_bytes(), raw)
        overlay = self.session / 'overlay'
        for rel in qa.INJECTION:
            self.assertEqual((overlay / rel).read_bytes(),
                             self.originals[rel].replace(b'CheckedTransport()', b'QaLoopbackTransport()'))
        transport = (overlay / qa.ACP / 'updates/QaLoopbackTransport.kt').read_text()
        self.assertIn('"127.0.0.1", 45297', transport)
        self.assertNotIn('PRIVATE KEY', transport)
        self.assertEqual(json.loads((overlay / qa.CONFIG).read_bytes())['versions'],
                         json.loads(self.originals[qa.CONFIG])['versions'])

    def test_untrusted_directory_or_mutated_candidate_is_rejected(self):
        with self.assertRaises(FileExistsError):
            qa.prepare(self.session, [self.source], 7, 45297)
        with self.assertRaises(ValueError):
            qa.prepare(ROOT / 'invalid-output', [self.source], 7, 45297)
        out = self.root / 'refused'
        archive = candidate(self.root / 'invalid')
        archive.write_bytes(b'changed')
        with self.assertRaises(ValueError):
            qa.prepare(out, [self.root / 'invalid'], 7, 45297)
        self.assertFalse(out.exists())
        archive.unlink()
        archive.symlink_to(self.archive)
        with self.assertRaises(ValueError):
            qa.prepare(out, [self.root / 'invalid'], 7, 45297)
        self.assertFalse(out.exists())

    def test_local_codex_provenance_is_qa_only(self):
        source = self.root / 'local-codex'
        assets = []
        for archive, member, _ in qa.release.codex_prebuilt.EXECUTABLES:
            url = ('local-build:codex-0.180.0-panel-arm64.tar.gz' if archive == 'codex.tar.gz' else
                   f'https://github.com/openai/codex/releases/download/rust-v0.180.0/{member}.tar.gz')
            row = archive_asset(source, qa.release.codex_prebuilt.DIRECTORY + archive, member, url)
            if archive == 'codex.tar.gz':
                row['executableSha256'] = hashlib.sha256(ELF).hexdigest()
                row['sourceInputs'] = {}
                for name in ('plugin-transaction/codex-0.180.0.patch', 'plugin-transaction/transaction.rs',
                             'retire-panel-tools.patch', 'build-source-experiment.sh'):
                    rel = 'adapters/codex-runtime/' + name
                    (source / rel).parent.mkdir(parents=True, exist_ok=True)
                    (source / rel).write_bytes(b'QA fixture')
                    row['sourceInputs'][rel] = qa.release.sha256_file(source / rel)
            assets.append(row)
        lock = dict(id='codex', version='0.180.0', assets=assets)
        (source / 'runtime.lock.json').write_text(json.dumps(lock))
        with self.assertRaisesRegex(ValueError, 'Codex archive source mismatch'):
            qa.release.candidate(ROOT, 'codex', 1, 'QA', candidate_dir=source)
        out = self.root / 'both'
        qa.prepare(out, [source, self.source], 1, 45297)
        catalog = qa.release.verify((out / qa.release.CHANNEL).read_bytes(), out / 'public.der')
        self.assertEqual({e['id'] for e in catalog['releases']}, {'codex', 'opencode'})
        self.assertNotIn('local-build:', json.dumps(catalog))

    def test_signed_catalog_over_pinned_tls(self):
        self.assertEqual(self.server.server_address[0], '127.0.0.1')
        with self.assertRaises(ssl.SSLCertVerificationError):
            self.request(self.catalog, trust=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT))
        status, _, data = self.request(self.catalog)
        self.assertEqual(status, 200)
        catalog = qa.release.verify(data, self.session / 'public.der')
        item, = catalog['releases']
        self.assertEqual(item['revision'], 7)
        self.assertEqual(item['files'][0]['url'], qa.release.DEFAULT_PUBLIC_URL + self.asset)
        for path in ['/tls.key', '/public.der', '/overlay/', '//runtimes/stable-v2.json',
                     self.catalog + '?extra', self.asset + '/../tls.key', '/%2e%2e/tls.key']:
            self.assertEqual(self.request(path)[0], 404, path)

    def test_only_signed_bytes_are_served_with_correct_ranges(self):
        self.assertEqual(self.request(self.asset)[2], ELF)
        status, headers, body = self.request(self.asset, 'HEAD')
        self.assertEqual((status, int(headers['Content-Length']), body), (200, len(ELF), b''))
        status, headers, body = self.request(self.asset, headers={'Range': 'bytes=9-'})
        self.assertEqual((status, body), (206, ELF[9:]))
        self.assertEqual(headers['Content-Range'], f'bytes 9-{len(ELF)-1}/{len(ELF)}')
        self.assertEqual(self.request(self.asset, headers={'Range': 'bytes=1-3'})[2], ELF[1:4])
        for invalid in ['bytes=9999-', 'bytes=1-2,7-8', 'bytes=9-6']:
            self.assertEqual(self.request(self.asset, headers={'Range': invalid})[0], 416)

    def test_readback_checks_served_assets_before_reporting_success(self):
        port = self.server.server_address[1]
        result = qa.readback(self.session, port)
        self.assertFalse(result['releaseAuthorized'])
        self.assertEqual(result['runtimes'], {'opencode': {'version': '2.6.7', 'revision': 7}})
        self.assertEqual((result['verifiedArtifacts'], result['verifiedBytes']), (1, len(ELF)))
        for mode in ['bad-signature', 'unavailable', 'corrupt', 'drop']:
            self.server.mode = mode
            with self.subTest(mode=mode), self.assertRaises((ValueError, http.client.IncompleteRead)):
                qa.readback(self.session, port)

    def test_agy_session_serves_only_catalog_and_requires_direct_google_readback(self):
        source = self.root / 'agy-source'
        source.mkdir()
        lock = json.loads((ROOT / qa.release.ACP['AGY_LOCK']).read_bytes())
        (source / 'runtime.lock.json').write_bytes(qa.release.canonical(lock))
        asset, = lock['assets']
        item = dict(name='agy.tar.gz', url=asset['url'], bytes=asset['bytes'], sha256=asset['sha256'])
        entry = dict(id='agy', version=lock['version'], revision=1, minApi=1, requiredRom='QA',
                     abi='arm64-v8a', dataSchema=1, tree=asset['executableSha256'], romFiles={}, files=[item])
        session = self.root / 'agy-session'
        # The release tests exercise extraction. This fixture has no copy of the vendor binary.
        with patch.object(qa.release, 'candidate', return_value=(entry, {})) as candidate_check:
            qa.prepare(session, [source], 1, 45297)
            candidate_check.assert_called_once_with(ROOT, 'agy', 1, 'QA', candidate_dir=source)
        routes = qa.verified_routes(session)
        self.assertEqual(set(routes), {self.catalog})
        self.assertEqual(list((session / 'objects').iterdir()), [])
        transport = (session / 'overlay' / qa.ACP / 'updates/QaLoopbackTransport.kt').read_text()
        self.assertIn('if (isAgyUrl(origin)) return CheckedTransport().get(url, offset)', transport)
        with Server(0, routes, session / 'tls.crt', session / 'tls.key', 'normal') as server:
            thread = threading.Thread(target=server.serve_forever, args=(0.02,))
            thread.start()
            try:
                with patch.object(qa.release, 'readback') as vendor:
                    result = qa.readback(session, server.server_address[1])
                    vendor.assert_called_once_with(item['url'], item['bytes'], item['sha256'])
                    self.assertFalse(result['releaseAuthorized'])
                    self.assertEqual(result['verifiedBytes'], item['bytes'])
                    self.assertEqual(result['runtimes']['agy']['version'], lock['version'])
                    vendor.side_effect = OSError('Google unreachable')
                    with self.assertRaisesRegex(OSError, 'Google unreachable'):
                        qa.readback(session, server.server_address[1])
            finally:
                server.shutdown()
                thread.join()

    def test_readback_requires_the_key_pinned_in_the_device_overlay(self):
        with tempfile.TemporaryDirectory() as scratch:
            session = Path(scratch).resolve()
            config = session / 'overlay' / qa.CONFIG
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps(dict(publicKey='AAAA')))
            (session / 'public.der').write_bytes((self.session / 'public.der').read_bytes())
            with self.assertRaisesRegex(ValueError, 'Unexpected QA pin'):
                qa.readback(session, self.server.server_address[1])

    def test_failures_leave_originals_intact(self):
        self.server.mode = 'bad-signature'
        with self.assertRaises(subprocess.CalledProcessError):
            qa.release.verify(self.request(self.catalog)[2], self.session / 'public.der')
        self.server.mode = 'corrupt'
        self.assertNotEqual(self.request(self.asset)[2], ELF)
        self.server.mode = 'drop'
        with self.assertRaises(http.client.IncompleteRead):
            self.request(self.asset)
        self.server.mode = 'unavailable'
        self.assertEqual(self.request(self.catalog)[0], 503)
        self.server.mode = 'normal'
        self.assertEqual(self.request(self.asset)[2], ELF)
        self.assertEqual(qa.verified_routes(self.session), self.routes)


if __name__ == '__main__':
    unittest.main()
