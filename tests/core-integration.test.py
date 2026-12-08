#!/usr/bin/env python3
"""Exercise all Core patches together on their pinned upstream bytes, without a ROM build."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
from urllib.request import urlopen
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('integrate', ROOT / 'image/core/integrate.py')
core = importlib.util.module_from_spec(spec)
spec.loader.exec_module(core)


class CoreIntegration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        projects = {p.attrib['path']: p.attrib for p in
                    ET.parse(ROOT / 'image/manifests/platform.xml').iter('project')}
        cls.revisions = {path: p['revision'] for path, p in projects.items()}
        entries = {}
        for name, repository in (
            ('home', None), ('launcher', 'packages/apps/Launcher3'),
            ('recents', 'packages/apps/Launcher3'), ('display-audio', 'frameworks/base'),
            ('display-power', 'frameworks/base'), ('system-uid-cli', 'frameworks/base'),
            ('island', 'frameworks/base'), ('lockscreen', 'frameworks/base'),
        ):
            contract = json.loads((ROOT / f'image/{name}/manifest.json').read_text())
            repos = contract['repositories'] if name == 'home' else [dict(contract, path=repository)]
            for repo in repos:
                for entry in repo['files']:
                    if entry['beforeSha256'] is not None and not entry.get('layeredOn'):
                        key = (repo['path'], entry['path'])
                        if key in entries:
                            assert entries[key] == entry['beforeSha256'], key
                        entries[key] = entry['beforeSha256']

        def fetch(item):
            (repository, name), expected = item
            local = os.environ.get('TAKU_PLATFORM_SOURCE')
            if local:
                raw = (Path(local) / repository / name).read_bytes()
            else:
                project = projects[repository]
                url = f'https://raw.githubusercontent.com/{project["name"]}/{project["revision"]}/{name}'
                with urlopen(url, timeout=30) as response:
                    raw = response.read()
            if hashlib.sha256(raw).hexdigest() != expected:
                raise ValueError(f'Pinned upstream fixture differs: {repository}/{name}')
            return f'{repository}/{name}', raw

        # Network failures fail this test: they are never counted as patch acceptance.
        with ThreadPoolExecutor(max_workers=8) as pool:
            cls.files = dict(pool.map(fetch, entries.items()))

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name).resolve() / 'src'
        self.results = Path(tmp.name).resolve() / 'results'
        for name, raw in self.files.items():
            p = self.source / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(raw)
        real = subprocess.check_output

        def revision(command, *args, **kwargs):
            # Only Git metadata is simulated. All patch bytes, git apply and hash
            # checks execute unchanged, including the layered SystemUI manifest.
            if command[-2:] == ['rev-parse', 'HEAD']:
                repository = str(Path(command[2]).relative_to(self.source))
                return self.revisions[repository] + '\n'
            return real(command, *args, **kwargs)

        patcher = mock.patch.object(subprocess, 'check_output', side_effect=revision)
        patcher.start()
        self.addCleanup(patcher.stop)

    def snapshot(self):
        return {str(p.relative_to(self.source)): p.read_bytes()
                for p in self.source.rglob('*') if p.is_file()}

    def test_apply_reapply_and_verify_complete_core(self):
        core.integrate(self.source, self.results)
        applied = self.snapshot()
        core.integrate(self.source, self.results)
        self.assertEqual(applied, self.snapshot())
        core.integrate(self.source, self.results, verify_only=True)
        self.assertEqual(applied, self.snapshot())
        self.assertEqual(len(list(self.results.glob('*integration.json'))), 8)
        manifest = (self.source / 'frameworks/base/packages/SystemUI/AndroidManifest.xml').read_text()
        self.assertIn('IslandProvider', manifest)
        self.assertIn('TakuShortcutAppActivity', manifest)

    def test_verify_only_refuses_pristine_source_without_applying(self):
        before = self.snapshot()
        with self.assertRaisesRegex(ValueError, 'not applied'):
            core.integrate(self.source, self.results, verify_only=True)
        self.assertEqual(before, self.snapshot())

    def test_verify_only_preserves_unknown_source(self):
        core.integrate(self.source, self.results)
        target = self.source / 'frameworks/base/services/core/java/com/android/server/display/LogicalDisplayMapper.java'
        target.write_bytes(target.read_bytes() + b'\n// unrelated local work\n')
        before = self.snapshot()
        with self.assertRaises(ValueError):
            core.integrate(self.source, self.results, verify_only=True)
        self.assertEqual(before, self.snapshot())


class DeviceDispatch(unittest.TestCase):
    def test_default_override_and_invalid_device_pack(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            image = root / 'image'
            for pack in ('tokay', 'emu64a'):
                script = image / 'devices' / pack / 'build.sh'
                script.parent.mkdir(parents=True)
                script.write_text(f'printf "%s\\n" {pack} "$@"\n')
            (image / 'build-config.json').write_text(json.dumps({'devicePack': 'tokay'}))
            dispatcher = (ROOT / 'image/build.sh').read_text().replace('/taku', str(root))
            for selected, expected in (('', 'tokay'), ('emu64a', 'emu64a'), ('../tokay', None), ('missing', None)):
                env = dict(os.environ, TAKU_DEVICE_PACK=selected)
                result = subprocess.run(['bash', '-c', dispatcher, 'build.sh', '--verify-only'],
                                        env=env, text=True, capture_output=True)
                if expected:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(result.stdout.splitlines(), [expected, '--verify-only'])
                else:
                    self.assertEqual(result.returncode, 2)
                    self.assertEqual(result.stdout, '')

    def test_missing_required_script_fails_before_any_patch(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(core, 'IMAGE', Path(directory)):
            with mock.patch.object(core.runpy, 'run_path') as loader:
                with self.assertRaisesRegex(ValueError, 'Missing required Core patch'):
                    core.integrate(Path(directory), Path(directory))
                loader.assert_not_called()


if __name__ == '__main__':
    unittest.main()
