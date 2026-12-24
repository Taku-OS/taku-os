#!/usr/bin/env python3
"""Offline exercises for the read-only upstream job."""
import base64
import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import runtime_upstream as rt
import runtime_release as release


def archive(name, data):
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode='w:gz') as t:
        info = tarfile.TarInfo(name)
        info.size = len(data)
        t.addfile(info, io.BytesIO(data))
    return raw.getvalue()


class RuntimeUpstream(unittest.TestCase):
    def setUp(self):
        lock = json.loads((ROOT / 'image/runtime-assets.lock.json').read_bytes())
        urls = {Path(a['path']).name: a.get('url') for a in lock['assets']}
        packages = json.loads((ROOT / 'adapters/multi-runtime/package-lock.json').read_bytes())['packages']
        self.codex = lock['version']
        self.claude = urls['claude-bin'].split('/')[-3]
        self.node = next(name.split('-')[1] for name in urls if name.startswith('node-v'))
        self.index = ''.join(f'P:{name}\nV:{next(n for n in urls if n.startswith(name + "-"))[len(name)+1:-4]}\n'
                             for name in ('musl', 'libgcc', 'libstdc++'))
        self.pkgs = {name: dict(packages['node_modules/' + name], name=name)
                     for name in (rt.ACP, rt.DSH, rt.DSH_APP, rt.DSH_ACP, rt.WRAPPER)}
        self.pkgs['@openai/codex'] = dict(name='@openai/codex', version=self.codex)
        self.urls = []
        pin = next(a for a in lock['assets'] if Path(a['path']).name == rt.OC_ARCHIVE)
        tag = pin['githubRelease']['tag']
        self.asset = dict(id=18, url=rt.OC_API + '/assets/18', name=rt.OC_ARCHIVE, state='uploaded',
                          browser_download_url=pin['url'], size=pin['bytes'], digest='sha256:' + pin['sha256'])
        self.oc = dict(id=17, url=rt.OC_API + '/17', draft=False, prerelease=False, tag_name=tag,
                       html_url=f'{rt.OC_SITE}/tag/{tag}', assets=[self.asset])

    def audit_rom(self):
        # Keep offline fixtures independent of future production key rollout.
        with patch.object(rt, 'load_channel', return_value=({}, {'source': 'unconfigured'})):
            return rt.audit(ROOT)

    def fetch(self, url, **options):
        self.urls.append(url)
        if url == rt.OC_API + '/latest':
            self.assertTrue(options['direct'])
            return json.dumps(self.oc)
        if url == self.asset['browser_download_url']:
            self.assertEqual((self.asset['size'], self.asset['digest'][7:]), options['verify_asset'])
            return
        if options.get('head'):
            return 1234
        if url == rt.CLAUDE + '/latest':
            return self.claude.encode()
        if url.endswith('/manifest.json'):
            return json.dumps(dict(version=self.claude,
                                   sdkCompat=dict(testedWrapperVersions=[self.pkgs[rt.WRAPPER]['version']]),
                                   platforms={'linux-arm64-musl': dict(binary='claude', size=1234,
                                                                       checksum='a' * 64)}))
        if url.endswith('/index.json'):
            return json.dumps([dict(version='v99.0.0'), dict(version=self.node)])
        if url.endswith('/APKINDEX.tar.gz'):
            return archive('APKINDEX', self.index.encode())
        if url.startswith('https://registry.npmjs.org/'):
            name, pin = url.split('.org/')[1].replace('%2f', '/').rsplit('/', 1)
            if name == rt.SDK:
                return json.dumps(dict(name=name, version=pin))
            return json.dumps(self.pkgs[name])
        if url.startswith('https://codeload.github.com/'):
            return archive('unused', b'')
        self.fail(url)

    def test_no_drift_resolves_transitive_channels_and_stays_on_node_major(self):
        with patch.object(rt, 'fetch', self.fetch):
            report = self.audit_rom()
        self.assertEqual([], report['blockers'])
        self.assertFalse(report['changed'])
        for name in (rt.DSH_APP, rt.DSH_ACP, rt.WRAPPER):
            self.assertTrue(any(url.endswith(name.replace('/', '%2f') + '/' + self.pkgs[name]['version'])
                                for url in self.urls))
        self.assertEqual(14, len(report['components']))
        self.assertIn(self.asset['browser_download_url'], self.urls)
        self.assertEqual(self.asset['digest'][7:], report['evidence']['opencode']['sha256'])

    def test_drift_invokes_real_patch_preflight_and_matching_companion(self):
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        with patch.object(rt, 'fetch', self.fetch):
            report = self.audit_rom()
        self.assertTrue(report['changed'])
        self.assertTrue(any('/rust-v99.0.0/codex-code-mode-host-' in url for url in self.urls))
        self.assertEqual(2, sum('needs porting' in error for error in report['blockers']))

    def test_partial_failure_keeps_other_results_and_sanitizes_error(self):
        self.pkgs[rt.DSH]['dependencies'][rt.DSH_APP] = 'untrusted string'
        with patch.object(rt, 'fetch', self.fetch):
            report = self.audit_rom()
        self.assertEqual(['dsh preflight failed (unexpected version or release channel)'], report['blockers'])
        self.assertNotIn('untrusted string', str(report))
        self.assertIn('nodeMuslBytes', report['evidence'])

    def test_refuse_downgrade_and_new_prerelease_channel(self):
        self.pkgs['@openai/codex']['version'] = '0.0.1'
        self.claude = '99.1.1-rc.1'
        with patch.object(rt, 'fetch', self.fetch):
            report = self.audit_rom()
        self.assertFalse(report['changed'])
        self.assertEqual(2, len(report['blockers']))
        self.assertLess(rt.version('0.3.0-rc.2'), rt.version('0.3.0-rc.10'))
        self.assertLess(rt.version('0.3.0-rc.10'), rt.version('0.3.0'))

    def test_opencode_requires_stable_official_tag_and_single_immutable_asset(self):
        bad = [(self.oc, 'draft', True), (self.oc, 'prerelease', True), (self.oc, 'tag_name', 'v1.0.1-rc.1'),
               (self.oc, 'html_url', 'https://example.test/'), (self.oc, 'assets', [self.asset] * 2),
               (self.asset, 'url', 'https://example.test/'), (self.asset, 'browser_download_url', 'file:///bad'),
               (self.asset, 'size', 0), (self.asset, 'size', self.asset['size'] + 1),
               (self.asset, 'digest', 'sha256:' + 'e' * 64), (self.asset, 'digest', None)]
        for obj, field, value in bad:
            self.urls.clear()
            with self.subTest(field=field), patch.dict(obj, {field: value}), patch.object(rt, 'fetch', self.fetch):
                report = self.audit_rom()
                self.assertTrue(any(msg.startswith('opencode preflight failed') for msg in report['blockers']))
                self.assertNotIn(self.asset['browser_download_url'], self.urls)
                self.assertNotIn('example.test', str(report))
                self.assertIn('nodeMuslBytes', report['evidence'])

    def test_direct_fetch_rejects_redirects_before_following_location(self):
        url = f'{release.DEFAULT_PUBLIC_URL}/{release.CHANNEL}'
        response = io.BytesIO()
        response.code, response.msg = 302, 'redirect'
        response.info = lambda: {'location': 'https://other.test/'}
        with patch.object(rt.urllib.request.HTTPSHandler, 'https_open', return_value=response) as request:
            with self.assertRaisesRegex(ValueError, 'redirected'):
                rt.fetch(url, direct=True)
            request.assert_called_once()

    def test_opencode_archive_is_streamed_and_verified(self):
        url = self.asset['browser_download_url']
        expected = (3, hashlib.sha256(b'abc').hexdigest())
        for body, size in [(b'abc', '3'), (b'abc', '4'), (b'abc!', '3'), (b'ab', '3'), (b'abx', '3')]:
            response = io.BytesIO(body)
            response.url, response.status = url, 200
            response.headers = {'Content-Length': size}
            with self.subTest(body=body, size=size), patch.object(rt.urllib.request, 'urlopen', return_value=response):
                if body == b'abc' and size == '3':
                    rt.fetch(url, verify_asset=expected)
                else:
                    with self.assertRaises(rt.Rejected):
                        rt.fetch(url, verify_asset=expected)

    def catalog(self):
        files = [dict(name=name, bytes=3, sha256='a' * 64, url=release.artifact_url(name, 'a' * 64, '99.0.0'))
                 for name in release.PROFILE_FILES['codex']]
        entry = dict(id='codex', version='99.0.0', revision=1, minApi=1, dataSchema=1,
                     requiredRom='QA', abi='arm64-v8a', files=files)
        return dict(schema=release.SCHEMA, serial=1, expires=int(time.time()) + 3600, releases=[entry])

    def test_verified_channel_is_baseline_and_invalid_channel_is_blocking(self):
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        with tempfile.TemporaryDirectory() as tmp, patch.object(rt, 'fetch', self.fetch):
            key, pub, channel = (Path(tmp, name) for name in ['key', 'pub.der', 'catalog.json'])
            release.openssl('genrsa', '-out', key, '2048')
            release.openssl('rsa', '-in', key, '-pubout', '-outform', 'DER', '-out', pub)
            catalog = self.catalog()
            envelope = release.sign(catalog, key, pub)
            channel.write_bytes(envelope)
            report = rt.audit(ROOT, channel, pub)
            self.assertEqual([], report['blockers'])
            self.assertFalse(report['changed'])
            row = next(c for c in report['components'] if c['component'] == 'Codex')
            self.assertEqual((self.codex, '99.0.0', 'current'), (row['pinned'], row['published'], row['status']))
            self.assertFalse(any('codeload.github.com' in url for url in self.urls))

            config = Path(tmp, 'adapters/multi-runtime/runtime-channel.json')
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps(dict(publicKey='')))
            self.assertEqual(({}, {'source': 'unconfigured'}), rt.load_channel(Path(tmp)))
            config.write_text(json.dumps(dict(publicKey=base64.b64encode(pub.read_bytes()).decode())))
            with patch.object(rt, 'fetch', return_value=envelope) as probe:
                versions, meta = rt.load_channel(Path(tmp))
                probe.assert_called_once_with(f'{release.DEFAULT_PUBLIC_URL}/{release.CHANNEL}',
                                              direct=True, limit=128 * 1024)
                self.assertEqual('99.0.0', versions['codex']['Codex'])
                self.assertEqual(1, meta['serial'])

            with self.assertRaises(rt.Rejected):
                rt.load_channel(ROOT, channel)
            tampered = json.loads(envelope)
            tampered['payload'] = base64.b64encode(release.canonical(dict(catalog, serial=2))).decode()
            for raw in (release.canonical(tampered), release.sign(dict(catalog, expires=1), key, pub)):
                channel.write_bytes(raw)
                report = rt.audit(ROOT, channel, pub)
                self.assertEqual('rejected', report['channel']['source'])
                self.assertTrue(report['blockers'])
                self.assertTrue(report['changed'])
                self.assertTrue(all(row['published'] is None for row in report['components']))

    def test_reject_invalid_versions_artifacts_and_duplicates(self):
        catalog = self.catalog()
        item = catalog['releases'][0]
        for patch_value in [dict(id='foreign'), dict(version='9.9.9-rc.1'), dict(revision=True),
                            dict(components={'x': '1.2.3'}),
                            dict(files=[]), dict(files=[dict(f, url='https://example.test') for f in item['files']])]:
            with self.subTest(fields=list(patch_value)), patch.dict(item, patch_value), self.assertRaises(rt.Rejected):
                rt.signed_versions(catalog)
        with self.assertRaises(rt.Rejected):
            rt.signed_versions(dict(catalog, releases=[item, item]))

    def test_partial_rollout_compares_node_per_runtime(self):
        deps = {rt.NODE: self.node[1:], rt.ACP: '99.0.0', f'{rt.ACP} → {rt.WRAPPER}': self.pkgs[rt.WRAPPER]['version'],
                f'{rt.ACP} → {rt.SDK}': self.pkgs[rt.ACP]['dependencies'][rt.SDK]}
        self.pkgs[rt.ACP]['version'] = '99.0.0'
        cli = dict(id='claude', version=self.claude, components=deps, revision=1, minApi=1,
                   requiredRom='QA', abi='arm64-v8a', dataSchema=1, tree='b' * 64,
                   romFiles={name: 'a' * 64 for name in release.LIBS},
                   files=[dict(name=n, bytes=3, sha256='a' * 64, url=release.artifact_url(n, 'a' * 64, self.claude))
                          for n in release.PROFILE_FILES['claude']])
        cli['romFiles']['etc/taku-acp/native/node_modules/@pkg/lib.node'] = 'e' * 64
        cli['romFiles']['bin/taku-acp-native/node_modules/@pkg/executable'] = 'e' * 64
        for path in ('etc/taku-acp/native/../other', 'etc/taku-acp/native//file', 'etc/other'):
            with patch.dict(cli['romFiles'], {path: 'e' * 64}), self.assertRaises(rt.Rejected):
                rt.signed_versions(dict(self.catalog(), releases=[cli]))
        versions = rt.signed_versions(dict(self.catalog(), releases=[cli]))
        with patch.object(rt, 'fetch', self.fetch), patch.object(rt, 'load_channel', return_value=(versions, {})):
            report = rt.audit(ROOT)
        self.assertEqual([], report['blockers'])
        rows = {c['component']: c for c in report['components']}
        self.assertEqual('current', rows[rt.ACP]['status'])
        self.assertEqual('99.0.0', rows[rt.ACP]['published'])
        self.assertEqual(self.node[1:], rows['Claude Code → ' + rt.NODE]['published'])
        self.assertIsNone(rows[rt.DSH + ' → ' + rt.NODE]['published'])
        del deps[rt.ACP]
        with self.assertRaises(rt.Rejected):
            rt.signed_versions(dict(self.catalog(), releases=[cli]))

    def test_registry_package_requires_integrity_and_expected_entry(self):
        raw = archive('package/lib/bin.js', b'demo')
        digest = 'sha512-' + base64.b64encode(hashlib.sha512(raw).digest()).decode()
        info = dict(name=rt.DSH, version='1.0.0', dist=dict(integrity=digest))
        with patch.object(rt, 'fetch', return_value=raw):
            self.assertEqual(digest, rt.inspect_package(info, 'lib/bin.js'))
            with self.assertRaisesRegex(rt.Rejected, 'entry point'):
                rt.inspect_package(info, 'dist/index.js')
            info['dist']['integrity'] += 'corrupt'
            with self.assertRaisesRegex(rt.Rejected, 'integrity'):
                rt.inspect_package(info, 'lib/bin.js')

    def test_patches_are_applied_sequentially_outside_worktree(self):
        with tempfile.TemporaryDirectory() as tmp:
            patches = []
            for old, new in [('one', 'two'), ('two', 'three')]:
                part = Path(tmp, old + '.patch')
                part.write_text(f'--- a/codex-rs/a.rs\n+++ b/codex-rs/a.rs\n@@ -1 +1 @@\n-{old}\n+{new}\n')
                patches.append(part)
            raw = archive('codex-rust-v1.0.0/codex-rs/a.rs', b'one\n')
            self.assertEqual([], rt.compare_patches(raw, '1.0.0', patches))
            self.assertEqual(['two.patch needs porting'], rt.compare_patches(raw, '1.0.0', patches[::-1]))


if __name__ == '__main__':
    unittest.main()
