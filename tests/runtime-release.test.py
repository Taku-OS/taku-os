#!/usr/bin/env python3
"""Exercise the real layout, RSA signatures and publication ordering without touching R2."""
import base64
import hashlib
import io
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import runtime_release as r

ELF = b'\x7fELF\x02\x01' + bytes(12) + b'\xb7\x00'  # Header only. Nothing is executed.


def digest(data):
    return hashlib.sha256(data).hexdigest()


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def inputs(root):
    stage = root / r.ACP['ROM']
    stage.mkdir(parents=True)
    for name in (*r.ACP['PACKAGE_FILES'], 'prepare-rom.py'):
        shutil.copyfile(ROOT / r.ACP['ADAPTER'] / name, root / r.ACP['ADAPTER'] / name)
    for name in r.ACP['REQUIRED_NATIVE_RELATIVE_PATHS']:
        write(root / name, ELF + name.encode())
    for name in r.ACP['REQUIRED']:
        write(root / name, b'// entry')
    r.ACP['stage_nodes'](root, stage)
    for name in ('node', 'claude', *r.LIBS.values()):
        write(stage / name, ELF + name.encode())
    assets = [dict(path=str(r.ACP['DOWNLOADS'] / 'claude-bin'), sha256=r.sha256_file(stage / 'claude'),
                   bytes=(stage / 'claude').stat().st_size, url=r.VENDOR.format('2.1.345'))]
    tag = '0.161.0'
    for archive, member, name in r.codex_prebuilt.EXECUTABLES:
        rel = r.codex_prebuilt.DIRECTORY + archive
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        content = ELF + name.encode()
        with tarfile.open(path, 'w:gz') as out:
            info = tarfile.TarInfo(member)
            info.size = len(content)
            out.addfile(info, io.BytesIO(content))
        item = dict(path=rel, sha256=r.sha256_file(path))
        if archive == 'codex.tar.gz':
            item['executableSha256'] = digest(content)
            item['sourceInputs'] = {}
            for source in ('retire-panel-tools.patch', 'build-source-experiment.sh',
                           f'plugin-transaction/codex-{tag}.patch', 'plugin-transaction/transaction.rs'):
                key = 'adapters/codex-runtime/' + source
                write(root / key, b'fixture')
                item['sourceInputs'][key] = digest(b'fixture')
        else:
            item['url'] = f'https://github.com/openai/codex/releases/download/rust-v{tag}/{member}.tar.gz'
        assets.append(item)
    write(root / 'image/runtime-assets.lock.json', r.canonical(dict(version=tag, assets=assets)))
    pins = {p.relative_to(stage).as_posix(): r.sha256_file(p) for p in stage.rglob('*') if p.is_file()}
    manifest = dict(files=pins, inputSha256=r.ACP['input_digest'](root, r.ACP['native_inputs'](root)))
    write(stage / 'manifest.json', r.canonical(manifest))


class Store:
    def __init__(self):
        self.objects = {}
        self.read = []
        self.raced = False

    def _request(self, method, key, **kwargs):
        assert key == r.CHANNEL
        old = self.objects.get(key)
        if method == 'GET':
            return (200, {'etag': digest(old)}, old) if old else (404, {}, b'')
        headers = kwargs['extra_headers']
        if self.raced or (headers.get('If-Match') != digest(old) if old else headers.get('If-None-Match') != '*'):
            return 412, {}, b''
        assert method == 'PUT'
        self.objects[key] = kwargs['body']
        return 200, {}, b''

    def object_sha256(self, key):
        if key in self.objects:
            data = self.objects[key]
            return len(data), digest(data)

    def put_file(self, key, path, **kwargs):
        assert key not in self.objects and 'immutable' in kwargs['cache_control']
        self.objects[key] = path.read_bytes()

    def readback(self, url, size, sha):
        self.read.append(url)
        if url.startswith('https://downloads.claude.ai/'):
            assert url == r.VENDOR.format('2.1.345')
            data = ELF + b'claude'
        else:
            data = self.objects[url.removeprefix(r.DEFAULT_PUBLIC_URL + '/')]
        assert (len(data), digest(data)) == (size, sha)


class RuntimeReleaseTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.key = Path(temp.name) / 'signing'
        cls.pub = Path(temp.name) / 'spki'
        r.openssl('genrsa', '-out', cls.key, '2048')
        r.openssl('rsa', '-in', cls.key, '-pubout', '-outform', 'DER', '-out', cls.pub)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        inputs(self.root)
        self.store = Store()

    def plan(self, runtime='codex', revision=1):
        return r.candidate(self.root, runtime, revision, 'Taku OS 1.5')

    def send(self, serial=1, runtime='codex', revision=1):
        with patch.object(r, 'readback', self.store.readback):
            r.publish(self.store, *self.plan(runtime, revision), self.key, self.pub, serial)

    def test_channel_matches_rom_and_misconfigured_publish_is_rejected(self):
        r.check_channel(ROOT)
        config = self.root / r.ACP['ADAPTER'] / 'runtime-channel.json'
        data = dict(publicKey='', versions=dict(codex='0.161.0', claude='2.1.345',
                    dsh=self.plan('dsh')[0]['version']))
        write(config, r.canonical(data))
        with self.assertRaisesRegex(ValueError, 'Release key'):
            r.check_channel(self.root, self.pub)
        data['publicKey'] = base64.b64encode(self.pub.read_bytes()).decode()
        write(config, r.canonical(data))
        r.check_channel(self.root, self.pub)
        data['versions']['codex'] = '1.0.0'
        write(config, r.canonical(data))
        with self.assertRaisesRegex(ValueError, 'versions'):
            r.check_channel(self.root, self.pub)

    def test_preview_keeps_test_key_private_and_never_mirrors_vendor_cli(self):
        out = self.root / 'preview'
        release, files = self.plan('claude')
        r.preview(release, files, out)
        actual = r.verify((out / r.CHANNEL).read_bytes(), out / 'qa-public.der')
        self.assertEqual(actual['releases'], [release])
        self.assertEqual(sorted(p.name for p in out.rglob('*') if p.is_file()),
                         ['modules.tar.gz', 'node', 'qa-public.der', 'stable-v1.json'])

    def test_independent_releases_reuse_shared_assets_and_preserve_other_entries(self):
        for serial, name in enumerate(('claude', 'dsh', 'codex'), 1):
            self.send(serial, name)
            current = r.verify(self.store.objects[r.CHANNEL], self.pub)
            self.assertEqual(current['serial'], serial)
            self.assertEqual(self.store.read[-1], f'{r.DEFAULT_PUBLIC_URL}/{r.CHANNEL}')
        self.assertEqual(len(self.store.objects), 5)  # 2 Codex, 2 ACP, 1 catalog
        self.assertTrue(any(url.startswith('https://downloads.claude.ai/') for url in self.store.read))
        self.assertEqual(current['releases'], [self.plan(name)[0] for name in ('claude', 'codex', 'dsh')])
        rom = current['releases'][0]['romFiles']
        self.assertTrue(r.LIBS.keys() <= rom.keys())
        self.assertTrue(any(p.startswith('bin/taku-acp-native/') for p in rom))
        self.assertTrue(any(p.startswith('etc/taku-acp/native/') for p in rom))

    def test_failed_delivery_race_replay_or_bad_revision_cannot_advance_channel(self):
        self.send(3, revision=2)
        before = self.store.objects[r.CHANNEL]
        for serial, revision in ((3, 3), (4, 1)):
            with self.assertRaises(ValueError):
                self.send(serial, revision=revision)
        self.store.raced = True
        with self.assertRaisesRegex(ValueError, 'raced'):
            self.send(4, revision=3)
        self.store.raced = False
        with patch.object(self.store, 'readback', side_effect=OSError('vendor down')):
            with self.assertRaises(OSError):
                self.send(4, 'claude')
        key = next(k for k in self.store.objects if k.endswith('/codex-code-mode-host'))
        self.store.objects[key] = b'broken'
        with self.assertRaisesRegex(ValueError, 'Immutable'):
            self.send(4, revision=3)
        self.assertEqual(self.store.objects[r.CHANNEL], before)
        self.assertEqual(self.store.objects[key], b'broken')

    def test_signature_and_report_bind_exact_bytes(self):
        self.send()
        envelope = json.loads(self.store.objects[r.CHANNEL])
        envelope['payload'] = 'e30='
        self.store.objects[r.CHANNEL] = r.canonical(envelope)
        with self.assertRaises(subprocess.CalledProcessError):
            self.send(2, 'dsh')
        release, _ = self.plan()
        evidence = dict(candidateSha256=r.evidence_id(release), checks=dict.fromkeys(r.CHECKS, True))
        r.check_evidence(release, evidence)
        with self.assertRaises(ValueError):
            r.check_evidence(self.plan('dsh')[0], evidence)
        evidence['checks']['rollback'] = 'pending'
        with self.assertRaisesRegex(ValueError, 'rollback'):
            r.check_evidence(release, evidence)

    def test_stale_patched_sources_companion_and_acp_inputs_rejected(self):
        (self.root / 'adapters/codex-runtime/retire-panel-tools.patch').write_text('modified')
        with self.assertRaisesRegex(ValueError, 'sources'):
            self.plan()
        lock = self.root / 'image/runtime-assets.lock.json'
        lock.write_text(lock.read_text().replace('rust-v0.161.0', 'rust-v0.162.0'))
        with self.assertRaisesRegex(ValueError, 'companion'):
            self.plan()
        (self.root / r.ACP['ROM'] / 'node').write_bytes(ELF)
        with self.assertRaisesRegex(ValueError, 'Unverified'):
            self.plan('dsh')


if __name__ == '__main__':
    unittest.main()
