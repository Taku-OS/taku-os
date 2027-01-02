#!/usr/bin/env python3
"""Exercise the real layout, RSA signatures and publication ordering without touching R2."""
import base64
from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import runtime_channel as channel
import runtime_release as r

ELF = b'\x7fELF\x02\x01' + bytes(12) + b'\xb7\x00'  # Header only. Nothing is executed.


def digest(data):
    return hashlib.sha256(data).hexdigest()


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def archive_asset(root, rel, member, content):
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(path, 'w:xz' if path.suffix == '.xz' else 'w:gz') as out:
        info = tarfile.TarInfo(member)
        info.size = len(content)
        out.addfile(info, io.BytesIO(content))
    return dict(path=str(rel), sha256=r.sha256_file(path), bytes=path.stat().st_size)


def inputs(root, newer=False):
    stage = root / r.ACP['ROM']
    stage.mkdir(parents=True)
    for name in (*r.ACP['PACKAGE_FILES'], 'prepare-rom.py', 'agy.lock.json'):
        shutil.copyfile(ROOT / r.ACP['ADAPTER'] / name, root / r.ACP['ADAPTER'] / name)
    for name in r.ACP['OPENCODE_FILES']:
        rel = r.ACP['OPENCODE'] / name
        write(root / rel, (ROOT / rel).read_bytes())
    up = r.upstream
    dsh = '0.3.0-rc.4' if newer else '0.3.0-rc.2'
    graph = {
        up.ACP: ('0.115.0', {up.SDK: '2.12.0', up.WRAPPER: '0.3.333'}),
        up.SDK: ('2.12.0', {}),
        up.WRAPPER: ('0.3.333', {}),
        up.DSH: (dsh, {up.DSH_APP: dsh}),
        up.DSH_APP: (dsh, {up.DSH_ACP: dsh}),
        up.DSH_ACP: (dsh, {up.SDK: '1.4.0'}),
        f'{up.DSH_ACP}/node_modules/{up.SDK}': ('1.4.0', {}),
    }
    packages = {}
    for name, (tag, deps) in graph.items():
        path = 'node_modules/' + name
        packages[path] = dict(version=tag, dependencies=deps)
        write(root / path / 'package.json', r.canonical(dict(name=name.split('node_modules/')[-1], version=tag)))
    write(root / r.ACP['ADAPTER'] / 'package-lock.json', r.canonical(dict(packages=packages)))
    for name in r.ACP['REQUIRED_NATIVE_RELATIVE_PATHS']:
        write(root / name, ELF + name.encode())
    for name in r.ACP['REQUIRED']:
        write(root / name, b'// entry')
    r.ACP['stage_nodes'](root, stage)
    for name in ('claude', *r.LIBS.values()):
        write(stage / name, ELF + name.encode())
    assets = [dict(path=str(r.ACP['DOWNLOADS'] / 'claude-bin'), sha256=r.sha256_file(stage / 'claude'),
                   bytes=(stage / 'claude').stat().st_size, url=r.VENDOR.format('2.1.346' if newer else '2.1.345'))]
    # A synthetic AArch64 ELF with one PT_INTERP entry exercises the real loader rewrite.
    node = '24.22.4' if newer else '24.22.3'
    interp = b'/lib/ld-musl-aarch64.so.1\0'
    raw = (struct.pack('<16sHHIQQQIHHHHHH', ELF[:16], 2, 183, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
           + struct.pack('<IIQQQQQQ', 3, 0, 120, 0, 0, len(interp), len(interp), 1)
           + interp + node.encode())
    name = f'node-v{node}-linux-arm64-musl'
    item = archive_asset(root, r.ACP['DOWNLOADS'] / (name + '.tar.xz'), name + '/bin/node', raw)
    assets.append(dict(item, url=r.NODE.format(node)))
    write(stage / 'node', raw)
    r.ACP['set_node_interpreter'](stage / 'node')
    oc = '2.6.7' if newer else '2.6.6'
    item = archive_asset(root, r.ACP['DOWNLOADS'] / r.OPENCODE, 'opencode', ELF + oc.encode())
    assets.append(dict(item, url=r.OC_URL.format(oc)))
    tag = '0.162.0' if newer else '0.161.0'
    for archive, member, name in r.codex_prebuilt.EXECUTABLES:
        rel = r.codex_prebuilt.DIRECTORY + archive
        content = ELF + name.encode() + tag.encode()
        item = archive_asset(root, rel, member, content)
        if archive == 'codex.tar.gz':
            item['url'] = (f'https://github.com/Taku-OS/taku-os/releases/download/codex-runtime-{tag}/'
                           f'codex-{tag}-panel-arm64.tar.gz')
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
    use_tls = True

    def __init__(self):
        self.objects = {}
        self.read = []
        self.google = {}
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
        if url in self.google:
            data = self.google[url]
        elif url.startswith('https://downloads.claude.ai/'):
            assert url in (r.VENDOR.format('2.1.345'), r.VENDOR.format('2.1.346'))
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
        cls.key.chmod(0o600)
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

    def new_inputs(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        inputs(root, newer=True)
        image = root / 'image/runtime-assets.lock.json'
        assets = json.loads(image.read_text())['assets']
        image.unlink()
        manifest = root / r.ACP['ROM'] / 'manifest.json'
        pins = json.loads(manifest.read_text())['files']
        manifest.unlink()
        package = root / r.ACP['ADAPTER'] / 'package-lock.json'
        node = next(a for a in assets if Path(a['path']).name.startswith('node-v'))
        cli = next(a for a in assets if Path(a['path']).name == 'claude-bin')
        common = dict(files=pins, packageLockSha256=r.sha256_file(package))
        locks = {
            'codex': dict(version='0.162.0', assets=[a for a in assets if a['path'].startswith(r.codex_prebuilt.DIRECTORY)]),
            'claude': dict(version='2.1.346', assets=[node, cli], **common),
            'dsh': dict(version='0.3.0-rc.4', assets=[node], **common),
            'opencode': dict(version='2.6.7', assets=[a for a in assets if a['path'].endswith(r.OPENCODE)],
                             romFiles={path: pins[name] for path, name in r.LIBS.items()}),
        }
        return root, {name: dict(lock, id=name) for name, lock in locks.items()}

    def agy_candidate(self, root):
        raw = bytearray(256)
        raw[:6] = b'\x7fELF\x02\x01'
        struct.pack_into('<HH', raw, 16, 3, 183)
        struct.pack_into('<Q', raw, 32, 64)
        struct.pack_into('<HH', raw, 54, 56, 2)
        interp = b'/system/bin/linker64\0'
        struct.pack_into('<8xQQQQQQ', raw, 64, 0, 0, 0, len(raw), len(raw), 16384)
        struct.pack_into('<I', raw, 64, 1)
        struct.pack_into('<IIQQQQQQ', raw, 120, 3, 0, 176, 0, 0, len(interp), len(interp), 1)
        raw[176:176 + len(interp)] = interp
        asset = archive_asset(root, r.ACP['AGY_ARCHIVE'], 'antigravity', raw)
        compressed = (root / asset['path']).read_bytes()
        asset.update(url=r.ACP['AGY_ORIGIN'] + '1.6.6-123/android-arm/cli_android_arm64.tar.gz',
                     sha512=hashlib.sha512(compressed).hexdigest(),
                     executableSha256=digest(raw), executableBytes=len(raw))
        self.store.google[asset['url']] = compressed
        return dict(id='agy', version='1.6.6', assets=[asset])

    def test_production_rejects_agy_only_first_release_and_renewal_before_upload(self):
        candidate, _ = self.new_inputs()
        lock = self.agy_candidate(candidate)
        write(candidate / 'runtime.lock.json', r.canonical(lock))
        offer, files = r.candidate(self.root, 'agy', 1, 'QA', candidate_dir=candidate)
        empty = dict(schema=2, serial=1, expires=2**31, releases=[], agy=offer)
        for existing in ({}, {r.CHANNEL: r.sign(empty, self.key, self.pub)}):
            self.store.objects = existing.copy()
            with patch.object(r, 'readback') as read, self.assertRaisesRegex(ValueError, 'No existing v2 releases.*before agy'):
                r.publish(self.store, offer, files, self.key, self.pub, 2)
            read.assert_not_called()
            self.assertEqual(self.store.objects, existing)

    def test_google_direct_preserves_signed_legacy_entries_bidirectionally(self):
        candidate, _ = self.new_inputs()
        lock = self.agy_candidate(candidate)
        write(candidate / 'runtime.lock.json', r.canonical(lock))
        offer, files = r.candidate(self.root, 'agy', 2, 'QA', candidate_dir=candidate)
        self.assertEqual(files, {})
        self.assertEqual(offer['romFiles'], {})
        self.assertEqual(offer['tree'], lock['assets'][0]['executableSha256'])
        self.assertIn('noCodex', r.required_checks(offer))
        self.send(1)
        before = r.verify(self.store.objects[r.CHANNEL], self.pub)
        with patch.object(r, 'readback', self.store.readback):
            r.publish(self.store, offer, files, self.key, self.pub, 2)
        current = r.verify(self.store.objects[r.CHANNEL], self.pub)
        self.assertEqual(current['releases'], before['releases'])
        self.assertEqual(current['agy'], offer)
        self.assertIn(offer['files'][0]['url'], self.store.read)
        self.assertFalse(any('agy' in key for key in self.store.objects))
        self.send(3, 'opencode')
        continued = r.verify(self.store.objects[r.CHANNEL], self.pub)
        self.assertEqual(continued['agy'], offer)
        self.assertEqual(len(continued['releases']), 2)
        for bad in (dict(current, releases=[offer]), dict(current, agy=before['releases'][0]),
                    dict(current, agy=dict(offer, tree='')), dict(current, agy=dict(offer, romFiles={'extra':'a'*64})),
                    dict(current, agy=dict(offer, files=[dict(offer['files'][0], url='https://example.org')])),
                    dict(current, agy=dict(offer, version='1.6.7'))):
            with self.assertRaises(ValueError):
                r.upstream.signed_versions(bad)
        preview = self.root / 'preview'
        r.preview(offer, files, preview)
        self.assertEqual(sorted(p.name for p in preview.rglob('*') if p.is_file()),
                         ['qa-public.der', 'stable-v2.json'])
        verified = r.verify((preview / r.CHANNEL).read_bytes(), preview / 'qa-public.der')
        self.assertEqual(r.catalog_entries(verified), [offer])

    def test_unauthorized_or_mismatched_google_candidate(self):
        candidate, _ = self.new_inputs()
        lock = self.agy_candidate(candidate)
        asset = lock['assets'][0]
        for bad in ({'url': asset['url'] + '?redirect'}, {'url': asset['url'].replace('android-arm','linux-arm')},
                    {'bytes': 9}, {'sha512': 'e'*128}, {'executableSha256': '1'*64}, {'executableBytes': 1}):
            with patch.dict(asset, bad), self.assertRaises(ValueError):
                write(candidate / 'runtime.lock.json', r.canonical(lock))
                r.candidate(self.root, 'agy', 2, 'QA', candidate_dir=candidate)
        with self.assertRaises(ValueError):
            r.check_agy_binary(ELF, len(ELF))

    def test_cli_promotes_one_at_a_time_without_changing_rom_or_legacy_channel(self):
        root, locks = self.new_inputs()
        legacy = 'runtimes/stable-v1.json'
        self.store.objects[legacy] = b'untouched'
        for serial, name in enumerate(('codex', 'claude', 'dsh', 'opencode'), 1):
            self.send(serial, name)
        entries = {name: self.plan(name)[0] for name in locks}
        config = self.root / r.ACP['ADAPTER'] / 'runtime-channel.json'
        write(config, r.canonical(dict(publicKey=base64.b64encode(self.pub.read_bytes()).decode(),
                                       versions=dict({name: e['version'] for name, e in entries.items()}, agy='1.6.5'))))
        baseline = {p: p.read_bytes() for p in (config, self.root / 'image/runtime-assets.lock.json',
                                                 self.root / r.ACP['ADAPTER'] / 'package-lock.json')}
        for serial, (name, lock) in enumerate(locks.items(), 5):
            with self.subTest(runtime=name):
                write(root / 'runtime.lock.json', r.canonical(lock))
                args = ['--candidate-dir', str(root), '--id', name, '--revision', '2',
                        '--required-rom', 'Taku OS 1.5']
                out = io.StringIO()
                with patch.object(r, 'ROOT', self.root), redirect_stdout(out), \
                        patch.object(sys, 'argv', ['publisher', 'plan', *args]):
                    r.main()
                plan = json.loads(out.getvalue())
                self.assertEqual(plan['release']['version'], lock['version'])
                evidence = root / 'qa.json'
                qa = dict(candidateSha256=plan['candidateSha256'], checks=dict.fromkeys(plan['requiredChecks'], True))
                write(evidence, r.canonical(qa))
                public = channel.configuration(self.root)
                proof = channel.receipt(public, config.read_bytes())
                argv = ['publisher', 'publish', *args, '--serial', str(serial), '--evidence', str(evidence),
                        '--private-key', str(self.key), '--public-key', str(self.pub)]
                if name == 'opencode':
                    overlay = root / 'overlay'
                    packed = channel.config_bytes(public)
                    write(overlay / channel.CONFIG, packed)
                    proof = channel.receipt(public, packed)
                    argv += ['--overlay', str(overlay), '--expected-sha256', proof['publicKeySha256']]
                with patch.object(r, 'ROOT', self.root), patch.object(sys, 'argv', argv), \
                        patch.object(r.R2Client, 'from_env', return_value=self.store), \
                        patch.object(r, 'readback', self.store.readback), redirect_stdout(io.StringIO()):
                    with patch.object(r.R2Client, 'from_env') as connect:
                        with self.assertRaisesRegex(ValueError, 'image runtime channel'):
                            r.main()
                        connect.assert_not_called()
                    write(evidence, r.canonical(dict(qa, runtimeChannel=proof)))
                    r.main()
                entries[name] = plan['release']
                current = r.verify(self.store.objects[r.CHANNEL], self.pub)
                self.assertEqual(current['serial'], serial)
                self.assertEqual(current['releases'], [entries[key] for key in sorted(entries)])
                self.assertEqual(self.store.objects[legacy], b'untouched')
                self.assertEqual({p: p.read_bytes() for p in baseline}, baseline)
                if name == 'claude':
                    self.assertEqual(entries['claude']['components']['Node (same major)'], '24.22.4')
                    self.assertEqual(entries['dsh']['components']['Node (same major)'], '24.22.3')
        sdk = '@agentclientprotocol/sdk'
        self.assertEqual(entries['dsh']['components'][f'@deepseek-ai/dsh-acp → {sdk}'], '1.4.0')
        self.assertEqual(entries['claude']['components'][f'@agentclientprotocol/claude-agent-acp → {sdk}'], '2.12.0')
        self.assertEqual(len(entries['dsh']['components']), 4)
        self.assertEqual(len(entries['claude']['components']), 4)

    def test_candidate_rejects_mismatched_sources_versions_archives_and_components(self):
        root, locks = self.new_inputs()

        def reject(name, reason):
            write(root / 'runtime.lock.json', r.canonical(locks[name]))
            with self.assertRaisesRegex(ValueError, reason):
                r.candidate(self.root, name, 2, 'QA', candidate_dir=root)

        oc = locks['opencode']
        oc['version'] = '2.6.8'
        reject('opencode', 'version differs')
        oc['version'] = '2.6.7'
        asset = oc['assets'][0]
        asset['url'] = asset['url'].replace('github.com', 'untrusted.example')
        reject('opencode', 'vendor pin')
        asset['url'] = r.OC_URL.format(oc['version'])
        (root / asset['path']).write_bytes(b'bad archive')
        reject('opencode', 'archive differs')
        asset.update(archive_asset(root, asset['path'], 'opencode', b'not ELF'))
        reject('opencode', 'ARM64 ELF')
        asset.update(archive_asset(root, asset['path'], 'opencode', ELF))
        oc['romFiles']['unauthorized'] = '0' * 64
        reject('opencode', 'three pinned')
        locks['codex']['assets'][0]['url'] = 'https://untrusted.example/foo.tar.gz'
        reject('codex', 'source mismatch')
        package = root / r.ACP['ADAPTER'] / 'package-lock.json'
        package.write_text(package.read_text().replace('0.3.0-rc.4', '0.3.0-rc.5'))
        reject('dsh', 'differs from reviewed')
        locks['dsh']['packageLockSha256'] = r.sha256_file(package)
        reject('dsh', 'Archive and package lock disagree')
        locks['claude']['assets'][0]['url'] = 'https://untrusted.example/node.tar.xz'
        reject('claude', 'Node source')
        with patch.object(sys, 'argv', ['publisher', 'publish', '--id', 'opencode', '--revision', '1',
                                       '--required-rom', 'QA']), self.assertRaisesRegex(ValueError, 'candidate-dir'):
            r.main()

    def test_channel_matches_rom_and_misconfigured_publish_is_rejected(self):
        r.check_channel(ROOT)
        r.check_rom_versions(ROOT)
        config = self.root / r.ACP['ADAPTER'] / 'runtime-channel.json'
        data = dict(publicKey='', versions=dict(codex='0.161.0', claude='2.1.345',
                    dsh=self.plan('dsh')[0]['version'], opencode='2.6.6', agy='1.6.5'))
        write(config, r.canonical(data))
        with self.assertRaisesRegex(ValueError, 'Release key'):
            r.check_channel(self.root, self.pub)
        data['publicKey'] = base64.b64encode(self.pub.read_bytes()).decode()
        write(config, r.canonical(data))
        r.check_channel(self.root, self.pub)
        r.check_rom_versions(self.root)
        data['versions']['codex'] = '1.0.0'
        write(config, r.canonical(data))
        with self.assertRaisesRegex(ValueError, 'versions'):
            r.check_rom_versions(self.root)

    def test_preview_keeps_test_key_private_and_never_mirrors_vendor_cli(self):
        out = self.root / 'preview'
        release, files = self.plan('claude')
        r.preview(release, files, out)
        actual = r.verify((out / r.CHANNEL).read_bytes(), out / 'qa-public.der')
        self.assertEqual(actual['releases'], [release])
        self.assertEqual(sorted(p.name for p in out.rglob('*') if p.is_file()),
                         ['modules.tar.gz', 'node', 'qa-public.der', 'stable-v2.json'])

    def test_independent_releases_reuse_shared_assets_and_preserve_other_entries(self):
        for serial, name in enumerate(('codex', 'claude', 'dsh', 'opencode'), 1):
            self.send(serial, name)
            current = r.verify(self.store.objects[r.CHANNEL], self.pub)
            self.assertEqual(current['serial'], serial)
            self.assertEqual(self.store.read[-1], f'{r.DEFAULT_PUBLIC_URL}/{r.CHANNEL}')
        self.assertEqual(len(self.store.objects), 6)  # 2 Codex, 2 ACP, 1 OpenCode, 1 catalog
        self.assertTrue(any(url.startswith('https://downloads.claude.ai/') for url in self.store.read))
        self.assertEqual(current['releases'], [self.plan(name)[0] for name in sorted(r.RUNTIMES) if name != 'agy'])
        self.assertEqual(current['schema'], 2)
        oc = current['releases'][-1]
        self.assertEqual([f['name'] for f in oc['files']], ['opencode'])
        self.assertEqual(oc['romFiles'].keys(), r.LIBS.keys())
        self.assertNotIn('tree', oc)
        self.assertNotIn('components', oc)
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

    def test_rejects_duplicate_or_malformed_retained_entries_before_upload(self):
        self.send()
        current = r.verify(self.store.objects[r.CHANNEL], self.pub)
        entry = current['releases'][0]
        for bad in ([entry, entry], [dict(entry, files=[dict(f, url='https://untrusted.example')
                                                        for f in entry['files']])]):
            self.store.objects[r.CHANNEL] = r.sign(dict(current, releases=bad), self.key, self.pub)
            before = self.store.objects.copy()
            with self.assertRaises(ValueError):
                self.send(2, 'opencode')
            self.assertEqual(self.store.objects, before)

    def test_signature_and_report_bind_exact_bytes(self):
        self.send()
        envelope = json.loads(self.store.objects[r.CHANNEL])
        envelope['payload'] = 'e30='
        self.store.objects[r.CHANNEL] = r.canonical(envelope)
        with self.assertRaises(subprocess.CalledProcessError):
            self.send(2, 'dsh')
        release, _ = self.plan()
        evidence = dict(candidateSha256=r.evidence_id(release), checks=dict.fromkeys(r.required_checks(release), True))
        r.check_evidence(release, evidence)
        for key in ('codeMode', 'sandboxRead', 'sandboxWriteDenied'):
            self.assertIn(key, evidence['checks'])
            with self.assertRaisesRegex(ValueError, key):
                r.check_evidence(release, dict(evidence, checks={**evidence['checks'], key: False}))
            self.assertNotIn(key, r.required_checks(self.plan('dsh')[0]))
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
