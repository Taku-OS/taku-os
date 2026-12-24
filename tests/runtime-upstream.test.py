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
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
import runtime_upstream as rt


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

    def fetch(self, url, **options):
        self.urls.append(url)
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
            report = rt.audit(ROOT)
        self.assertEqual([], report['blockers'])
        self.assertFalse(report['changed'])
        for name in (rt.DSH_APP, rt.DSH_ACP, rt.WRAPPER):
            self.assertTrue(any(url.endswith(name.replace('/', '%2f') + '/' + self.pkgs[name]['version'])
                                for url in self.urls))
        self.assertEqual(13, len(report['components']))

    def test_drift_invokes_real_patch_preflight_and_matching_companion(self):
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        with patch.object(rt, 'fetch', self.fetch):
            report = rt.audit(ROOT)
        self.assertTrue(report['changed'])
        self.assertTrue(any('/rust-v99.0.0/codex-code-mode-host-' in url for url in self.urls))
        self.assertEqual(2, sum('needs porting' in error for error in report['blockers']))

    def test_partial_failure_keeps_other_results_and_sanitizes_error(self):
        self.pkgs[rt.DSH]['dependencies'][rt.DSH_APP] = 'untrusted string'
        with patch.object(rt, 'fetch', self.fetch):
            report = rt.audit(ROOT)
        self.assertEqual(['dsh preflight failed (unexpected version or release channel)'], report['blockers'])
        self.assertNotIn('untrusted string', str(report))
        self.assertIn('nodeMuslBytes', report['evidence'])

    def test_refuse_downgrade_and_new_prerelease_channel(self):
        self.pkgs['@openai/codex']['version'] = '0.0.1'
        self.claude = '99.1.1-rc.1'
        with patch.object(rt, 'fetch', self.fetch):
            report = rt.audit(ROOT)
        self.assertFalse(report['changed'])
        self.assertEqual(2, len(report['blockers']))
        self.assertLess(rt.version('0.3.0-rc.2'), rt.version('0.3.0-rc.10'))
        self.assertLess(rt.version('0.3.0-rc.10'), rt.version('0.3.0'))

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
