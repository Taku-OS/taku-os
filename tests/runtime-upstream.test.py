#!/usr/bin/env python3
"""Offline exercises for the read-only upstream job."""
import base64
from contextlib import redirect_stdout
import hashlib
import io
import json
import shutil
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


def response(data=b'abc', length='3'):
    result = io.BytesIO(data)
    result.url, result.status = 'https://example.test/', 200
    result.headers = {'Content-Length': length}
    return result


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
        self.agy = json.loads((ROOT / release.ACP['AGY_LOCK']).read_bytes())
        self.urls = []
        pin = next(a for a in lock['assets'] if Path(a['path']).name == rt.OC_ARCHIVE)
        tag = pin['githubRelease']['tag']
        self.asset = dict(id=18, url=rt.OC_API + '/assets/18', name=rt.OC_ARCHIVE, state='uploaded',
                          browser_download_url=pin['url'], size=pin['bytes'], digest='sha256:' + pin['sha256'])
        self.oc = dict(id=17, url=rt.OC_API + '/17', draft=False, prerelease=False, tag_name=tag,
                       html_url=f'{rt.OC_SITE}/tag/{tag}', assets=[self.asset])

    def audit_rom(self):
        # Keep offline fixtures independent of future production key rollout.
        with patch.object(rt, 'audited_channel', return_value=({}, {'source': 'unconfigured'}, [], False)):
            return rt.audit(ROOT)

    def fetch(self, url, **options):
        self.urls.append(url)
        agy = self.agy['assets'][0]
        if url == rt.AGY_MANIFEST:
            self.assertTrue(options['direct'])
            return json.dumps(dict(version=self.agy['version'], url=agy['url'], sha512=agy['sha512']))
        if url == agy['url']:
            self.assertTrue(options['direct'])
            if options.get('head'):
                return agy['bytes']
            self.assertEqual(options['verify_asset'], (agy['bytes'], agy['sha512']))
            return agy['sha256']
        tag = 'rust-v' + self.pkgs['@openai/codex']['version']
        site = 'https://github.com/openai/codex/releases'
        companion = f'{site}/download/{tag}/{rt.CODEX_COMPANION}'
        if url == f'{rt.CODEX_API}/tags/{tag}':
            self.assertTrue(options['direct'])
            asset = dict(id=20, name=rt.CODEX_COMPANION, state='uploaded', size=2345, digest='sha256:' + 'd' * 64,
                         url=rt.CODEX_API + '/assets/20', browser_download_url=companion)
            return json.dumps(dict(id=19, url=rt.CODEX_API + '/19', tag_name=tag, html_url=f'{site}/tag/{tag}',
                                   draft=False, prerelease=False, assets=[asset]))
        if url == companion:
            self.assertEqual((2345, 'd' * 64), options['verify_asset'])
            return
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
        self.assertEqual(15, len(report['components']))
        self.assertTrue(report['evidence']['agy']['verified'])
        self.assertIn(self.asset['browser_download_url'], self.urls)
        self.assertEqual(self.asset['digest'][7:], report['evidence']['opencode']['sha256'])

    def test_google_direct_and_vendor_digest_guard(self):
        official = self.agy['assets'][0]
        with patch.object(rt, 'fetch', self.fetch):
            for invalid in ({'url': official['url'].replace('android-arm', 'linux-arm')},
                            {'sha512': 'f' * 128}, {'bytes': official['bytes'] + 1}):
                with patch.dict(official, invalid):
                    report = self.audit_rom()
                    self.assertFalse(report['preflightComplete'])
                    self.assertTrue(any(msg.startswith('agy preflight failed') for msg in report['blockers']))
            official['url'] = official['url'].replace(self.agy['version'], '98.0.0')
            self.agy['version'] = '98.0.0'
            next_release = self.audit_rom()
            self.assertTrue(next_release['changed'])
            self.assertEqual(next_release['evidence']['agy']['version'], '98.0.0')
            self.assertFalse(next_release['releaseAuthorized'])
        with patch.object(rt.urllib.request, 'urlopen', return_value=response(b'abc')):
            self.assertEqual(rt.fetch('https://example.test', verify_asset=(3, hashlib.sha512(b'abc').hexdigest())),
                             hashlib.sha256(b'abc').hexdigest())
        with patch.object(rt.urllib.request, 'urlopen', return_value=response(b'abc')), self.assertRaises(rt.Rejected):
            rt.fetch('https://example.test', verify_asset=(3, '0' * 128))

    def test_drift_invokes_real_patch_preflight_and_matching_companion(self):
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        with patch.object(rt, 'fetch', self.fetch):
            report = self.audit_rom()
        self.assertTrue(report['changed'])
        self.assertTrue(any('/rust-v99.0.0/codex-code-mode-host-' in url for url in self.urls))
        self.assertEqual(2, sum('needs porting' in error for error in report['blockers']))

    def test_candidate_uses_only_matching_patch_pair_and_cannot_greenlight_a_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime = Path(tmp)
            candidate = runtime / 'candidates/99.0.0'
            (candidate / 'plugin-transaction').mkdir(parents=True)
            plugin = candidate / 'plugin-transaction/codex-99.0.0.patch'
            plugin.touch()
            with self.assertRaisesRegex(rt.Rejected, 'incomplete'):
                rt.codex_patches(runtime, self.codex, '99.0.0')
            panel = candidate / 'retire-panel-tools.patch'
            panel.touch()
            tag, patches = rt.codex_patches(runtime, self.codex, '99.0.0')
            self.assertEqual((tag, patches), ('99.0.0', [plugin, panel]))
            self.pkgs['@openai/codex']['version'] = tag
            with patch.object(rt, 'fetch', self.fetch), patch.object(rt, 'compare_patches', return_value=[]), \
                    patch.object(rt, 'codex_patches', return_value=(tag, patches)):
                report = self.audit_rom()
        self.assertEqual(dict(version=tag, patchVersion=tag, patchesApplied=True, buildVerified=False,
                              deviceVerified=False, signedReleaseVerified=False), report['evidence']['codexCandidate'])
        self.assertTrue(report['evidence']['codeModeHost']['verified'])
        self.assertFalse(report['preflightComplete'])
        self.assertFalse(report['releaseAuthorized'])
        self.assertIn('build', report['blockers'][0])

    def test_local_build_is_bound_to_inputs_and_verified_host_without_release_authority(self):
        directory = Path('adapters/codex-runtime/candidates/0.180.0')
        public = json.loads((ROOT / directory / 'build-record.json').read_bytes())
        source = io.BytesIO()
        with tarfile.open(fileobj=source, mode='w:gz', pax_headers={'comment': public['upstreamCommit']}) as tar:
            tar.addfile(tarfile.TarInfo('fixture'))
        source = source.getvalue()
        host = dict(public['files']['code-mode-host.tar.gz'], verified=True)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            for name in public['sourceInputs']:
                self.assertTrue(name.startswith('adapters/codex-runtime/') and '..' not in Path(name).parts)
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / name, root / name)
            path = root / directory / 'build-record.json'
            # Stand in only for the large upstream source archive.
            data = dict(public, sourceSha256=hashlib.sha256(source).hexdigest())

            def check():
                path.write_text(json.dumps(data))
                return rt.reviewed_codex_build(root, '0.180.0', source, host)

            result = check()
            self.assertEqual('local-build-only', result['scope'])
            self.assertEqual(public['files'], result['files'])
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), result['recordSha256'])
            for obj, key, value in (
                    (data, 'version', '99.0.0'), (data, 'upstreamCommit', 'a' * 40),
                    (data, 'sourceSha256', 'b' * 64), (data, 'releaseAuthorized', True),
                    (data, 'sourceInputs', {}), (data, 'target', 'x86_64-unknown-linux-musl'),
                    (data['files']['codex.tar.gz'], 'bytes', False),
                    (host, 'sha256', 'e' * 64), (host, 'verified', False)):
                with self.subTest(key=key), patch.dict(obj, {key: value}), self.assertRaises(rt.Rejected):
                    check()
            for name in public['sourceInputs']:
                with self.subTest(name=name), self.assertRaises(rt.Rejected):
                    (root / name).write_bytes(b'changed')
                    check()
                shutil.copyfile(ROOT / name, root / name)

    def test_build_record_never_unblocks_an_unpublished_candidate(self):
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        build = dict(scope='local-build-only', upstreamCommit='a' * 40)
        with patch.object(rt, 'fetch', self.fetch), patch.object(rt, 'compare_patches', return_value=[]), \
                patch.object(rt, 'reviewed_codex_build', return_value=build):
            report = self.audit_rom()
        candidate = report['evidence']['codexCandidate']
        self.assertEqual(build, candidate['reviewedBuild'])
        for field in ('buildVerified', 'deviceVerified', 'signedReleaseVerified'):
            self.assertFalse(candidate[field])
        self.assertFalse(report['releaseAuthorized'])
        self.assertFalse(report['preflightComplete'])
        self.assertIn('signing', report['blockers'][0])

    def test_companion_from_another_release_is_rejected(self):
        tag = 'rust-v99.0.0'
        self.pkgs['@openai/codex']['version'] = '99.0.0'
        release_info = json.loads(self.fetch(rt.CODEX_API + '/tags/' + tag, direct=True))
        asset = release_info['assets'][0]
        asset['browser_download_url'] = asset['browser_download_url'].replace(tag, 'rust-v98.0.0')
        with self.assertRaisesRegex(rt.Rejected, 'metadata'):
            rt.github_asset(release_info, rt.CODEX_REPO, tag, rt.CODEX_COMPANION)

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
            with self.subTest(body=body, size=size), patch.object(rt.time, 'sleep'), \
                    patch.object(rt.urllib.request, 'urlopen', side_effect=lambda *_a, **_kw: response(body, size)):
                if body == b'abc' and size == '3':
                    rt.fetch(url, verify_asset=expected)
                else:
                    with self.assertRaises(rt.Rejected):
                        rt.fetch(url, verify_asset=expected)

    def test_disconnected_archive_and_truncated_metadata_restart_from_zero(self):
        url = self.asset['browser_download_url']
        with patch.object(rt.time, 'sleep') as sleep, patch.object(rt.urllib.request, 'urlopen',
                side_effect=[response(b'ab'), ConnectionResetError(), response(), response(b'a'), response()]):
            rt.fetch(url, verify_asset=(3, hashlib.sha256(b'abc').hexdigest()))
            self.assertEqual(b'abc', rt.fetch(url))
            self.assertEqual(3, sleep.call_count)

    def test_github_rate_limits_honor_retry_after_and_reset_without_unbounded_waits(self):
        url = rt.OC_API + '/latest'
        def limited(code, headers):
            return rt.urllib.error.HTTPError(url, code, 'rate limit', headers, io.BytesIO())
        with patch.object(rt.time, 'time', return_value=1000), patch.object(rt.time, 'sleep') as sleep, \
                patch.object(rt.urllib.request, 'build_opener') as opener:
            opener.return_value.open.side_effect = [
                limited(429, {'Retry-After': '4'}),
                limited(403, {'X-RateLimit-Remaining': '0', 'X-RateLimit-Reset': '1011'}),
                response(), limited(429, {'Retry-After': '4800'}),
            ]
            self.assertEqual(b'abc', rt.fetch(url, direct=True))
            self.assertEqual([4, 11], [call.args[0] for call in sleep.call_args_list])
            with self.assertRaisesRegex(rt.Rejected, 'rate limited'):
                rt.fetch(url, direct=True)
            self.assertEqual(sleep.call_count, 2)

    def test_job_token_only_reaches_exact_release_endpoints_without_redirects(self):
        routes = [rt.OC_API + '/latest', rt.CODEX_API + '/tags/rust-v1.2.3',
                  rt.OC_API + '/latest/foo', f'{release.DEFAULT_PUBLIC_URL}/{release.CHANNEL}']
        job = dict(GITHUB_ACTIONS='true', TAKU_RUNTIME_RELEASES_TOKEN='test-only')
        with patch.object(rt.os, 'environ', job), patch.object(rt.urllib.request, 'build_opener') as opener, \
                patch.object(rt.urllib.request, 'urlopen', return_value=response()) as download:
            opener.return_value.open.side_effect = [response() for _ in routes]
            for url in routes:
                rt.fetch(url, direct=True)
            rt.fetch(self.asset['browser_download_url'])
            self.assertEqual([True, True, False, False], [
                call.args[0].has_header('Authorization') for call in opener.return_value.open.call_args_list])
            self.assertFalse(download.call_args.args[0].has_header('Authorization'))

    def test_archive_failure_preserves_drift_but_is_never_a_verified_result(self):
        self.oc.update(tag_name='v99.0.0', html_url=f'{rt.OC_SITE}/tag/v99.0.0')
        self.asset['browser_download_url'] = f'{rt.OC_SITE}/download/v99.0.0/{rt.OC_ARCHIVE}'
        def fail_download(url, **options):
            if options.get('verify_asset'):
                raise ConnectionResetError()
            return self.fetch(url, **options)
        with patch.object(rt, 'fetch', fail_download):
            report = self.audit_rom()
        self.assertTrue(report['changed'])
        self.assertFalse(report['preflightComplete'])
        self.assertFalse(report['evidence']['opencode']['verified'])
        row = next(c for c in report['components'] if c['component'] == 'OpenCode')
        self.assertEqual('metadata only', row['verification'])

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
            original = json.loads((ROOT / 'adapters/multi-runtime/runtime-channel.json').read_bytes())
            config.write_text(json.dumps(dict(original, publicKey='')))
            with patch('runtime_channel.ROOT', Path(tmp)), patch('runtime_channel.download_catalog') as get:
                self.assertEqual('unconfigured', rt.audit(ROOT)['channel']['source'])
                get.assert_not_called()
            config.write_text(json.dumps(dict(original, publicKey=base64.b64encode(pub.read_bytes()).decode())))
            with patch('runtime_channel.ROOT', Path(tmp)), patch('runtime_channel.download_catalog', return_value=envelope) as get, \
                    patch.object(release, 'readback') as readback:
                report = rt.audit(ROOT)
                get.assert_called_once()
                self.assertEqual(2, readback.call_count)
                self.assertEqual('99.0.0', report['components'][0]['published'])
                self.assertEqual(1, report['channel']['serial'])
                self.assertEqual(2, report['channel']['verifiedArtifacts'])
                self.assertIn('renew', report['blockers'][0])

            with self.assertRaises(rt.Rejected):
                rt.local_channel(channel, None)
            tampered = json.loads(envelope)
            tampered['payload'] = base64.b64encode(release.canonical(dict(catalog, serial=2))).decode()
            for raw in (release.canonical(tampered), release.sign(dict(catalog, expires=1), key, pub)):
                channel.write_bytes(raw)
                report = rt.audit(ROOT, channel, pub)
                self.assertEqual('rejected', report['channel']['source'])
                self.assertTrue(report['blockers'])
                self.assertTrue(report['changed'])
                self.assertTrue(all(row['published'] is None for row in report['components']))

    def test_default_workflow_invocation_discloses_missing_rom_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp, 'report.json')
            summary = io.StringIO()
            with patch.object(sys, 'argv', ['runtime_upstream.py', '--output', str(out)]), \
                    patch('runtime_channel.check', side_effect=lambda *args: args[-1].update(status='unconfigured')) as check, \
                    patch.object(rt, 'fetch', self.fetch), redirect_stdout(summary):
                self.assertEqual(0, rt.main())
            check.assert_called_once()
            self.assertEqual((None, None, 1), check.call_args.args[:3])
            self.assertIn('Signed updates are disabled', summary.getvalue())
            self.assertFalse(json.loads(out.read_text())['releaseAuthorized'])

    def test_checked_live_channel_supplies_the_signed_baseline_once(self):
        approved = (Path('/etc/approved'), 'f' * 64, 7)
        def checked(overlay, fingerprint, minimum, info):
            self.assertEqual((overlay, fingerprint, minimum), approved)
            info.update(status='expiring', serial=7, verifiedArtifacts=1,
                        runtimes={'codex': dict(published=self.codex, versions={'Codex': self.codex})})
        with patch('runtime_channel.check', side_effect=checked) as check, patch.object(rt, 'fetch', self.fetch):
            report = rt.audit(ROOT, check_channel=approved)
        check.assert_called_once()
        self.assertEqual('stable-v2', report['channel']['source'])
        self.assertEqual(self.codex, report['components'][0]['published'])
        self.assertIn('renew', report['blockers'][0])
        self.assertFalse(report['retryable'])

    def test_failed_live_readback_cannot_supply_a_baseline_or_bypass_approval(self):
        def failed(overlay, fingerprint, minimum, info):
            info.update(stage='artifacts', runtimes={'codex': dict(published='99.0.0')})
            raise TimeoutError('never print this diagnostic')
        with patch('runtime_channel.check', side_effect=failed), patch.object(rt, 'fetch', self.fetch):
            report = rt.audit(ROOT)
        self.assertEqual({'source': 'rejected', 'stage': 'artifacts'}, report['channel'])
        self.assertTrue(all(row['published'] is None for row in report['components']))
        self.assertTrue(report['retryable'])
        self.assertNotIn('never print', str(report))
        with patch('runtime_channel.check', side_effect=lambda *args: args[-1].update(status='unconfigured')):
            self.assertEqual('unconfigured', rt.audited_channel(None, None, 1)[1]['source'])
            self.assertEqual('rejected', rt.audited_channel(Path('/overlay'), 'f' * 64, 1)[1]['source'])
            self.assertEqual('rejected', rt.audited_channel(None, None, 8)[1]['source'])

    def test_outage_keeps_all_managed_runtimes_visible_without_claiming_currency(self):
        with patch.object(rt, 'fetch', side_effect=rt.RetryLater('rate limited')):
            report = self.audit_rom()
        self.assertEqual(set(rt.CLI.values()), {row['component'] for row in report['components']})
        for row in report['components']:
            self.assertIsNone(row['upstream'])
            self.assertEqual('unavailable', row['status'])
            self.assertTrue(row['pinned'])
        self.assertTrue(report['retryable'])
        self.assertFalse(report['preflightComplete'])

    def test_only_transient_failures_request_another_attempt(self):
        for code in (408, 429, 503, 404):
            error = rt.urllib.error.HTTPError('https://example.test', code, '', {}, None)
            with patch.object(rt, 'fetch', side_effect=error):
                self.assertEqual(code != 404, self.audit_rom()['retryable'])
        with patch.object(rt, 'fetch', side_effect=rt.Rejected('integrity mismatch')):
            self.assertFalse(self.audit_rom()['retryable'])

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
        with patch.object(rt, 'fetch', self.fetch), patch.object(rt, 'audited_channel', return_value=(versions, {}, [], False)):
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
