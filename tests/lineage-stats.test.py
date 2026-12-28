# SPDX-License-Identifier: Apache-2.0
"""Exercise the pinned LineageParts patches, boot migration and job isolation offline."""
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / 'tests/fixtures/lineage-stats'
SCRIPT = 'apply-lineage-stats.py'
LAYER = runpy.run_path(str(ROOT / 'image' / SCRIPT))
ANDROID = '{http://schemas.android.com/apk/res/android}'


class LineageStatsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        manifest, _, _ = LAYER['load_contract']()
        self.repo = self.root / manifest['repository']
        self.java = self.repo / LAYER['PACKAGE']
        for entry in manifest['files']:
            dest = self.repo / entry['path']
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(FIXTURES / entry['path'], dest)
        self.overlay = self.root / LAYER['OVERLAY']
        self.overlay.parent.mkdir(parents=True)
        shutil.copyfile(FIXTURES / 'defaults.xml', self.overlay)

        # Only supply git's HEAD from the exact upstream fixtures. The adapter
        # verifies the hashes and applies/reverses the actual patch with git.
        def git(repo, *args):
            self.assertEqual(repo, self.repo)
            if args == ('rev-parse', 'HEAD'):
                return manifest['revision'].encode()
            self.assertEqual(args[:2], ('cat-file', 'blob'))
            return (FIXTURES / args[2].removeprefix('HEAD:')).read_bytes()

        mock = patch.dict(LAYER['adapter']['inspect'].__globals__, git=git)
        mock.start()
        self.addCleanup(mock.stop)

    def apply(self, verify=False):
        return LAYER['apply'](self.root, self.root / 'results', verify_only=verify)

    def defaults(self):
        base = ET.parse(self.overlay).find("bool[@name='def_stats_collection']")
        pref, = [node for node in ET.parse(self.repo / 'res/xml/anonymous_stats.xml').getroot()
                 if node.get(ANDROID + 'key') == 'stats_collection']
        return base.text, pref.get(ANDROID + 'defaultValue')

    def test_defaults_and_verify_only(self):
        self.assertEqual(self.defaults(), ('true', 'true'))
        with self.assertRaisesRegex(ValueError, 'still enabled'):
            self.apply(verify=True)
        self.assertEqual(self.defaults(), ('true', 'true'))
        report = self.apply().read_bytes()
        self.assertEqual(self.defaults(), ('false', 'false'))
        self.assertEqual(self.apply().read_bytes(), report)
        self.assertEqual(self.apply(verify=True).read_bytes(), report)
        self.assertFalse(json.loads(report)['deviceVerified'])
        self.assertEqual(self.defaults(), ('false', 'false'))

    def test_drift_in_either_checkout_is_preserved(self):
        before = self.overlay.read_bytes()
        self.overlay.write_bytes(before + b'<!-- unknown -->')
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            self.apply()
        self.assertFalse((self.java / 'TakuStats.java').exists())
        self.overlay.write_bytes(before)
        path = self.java / 'ReportingService.java'
        dirty = path.read_bytes() + b'// changed'
        path.write_bytes(dirty)
        with self.assertRaisesRegex(ValueError, 'preserving local edit'):
            self.apply()
        self.assertEqual(path.read_bytes(), dirty)
        self.assertEqual(self.overlay.read_bytes(), before)

    def test_receiver_and_service_entry_points(self):
        self.apply()
        app = ET.parse(self.repo / 'AndroidManifest.xml').find('application')
        self.assertEqual(app.get(ANDROID + 'directBootAware'), 'true')
        self.assertEqual(app.get(ANDROID + 'defaultToDeviceProtectedStorage'), 'true')
        receiver, = [r for r in app.findall('receiver')
                     if r.get(ANDROID + 'name') == '.lineagestats.ReportingServiceManager']
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'false')
        self.assertEqual({a.get(ANDROID + 'name') for a in receiver.iter('action')}, {
            'android.intent.action.LOCKED_BOOT_COMPLETED', 'android.intent.action.BOOT_COMPLETED',
            'org.lineageos.lineageparts.action.TRIGGER_REPORT_METRICS'})
        service = (self.java / 'ReportingService.java').read_text()
        self.assertLess(service.index('if (!Utilities.isStatsCollectionEnabled(this)) return;'),
                        service.index('Utilities.getUniqueID'))
        self.assertIn('getSystemService(JobScheduler.class).forNamespace(TakuStats.NAMESPACE)', service)

    def test_upstream_dispatches_a_persisted_job_before_boot(self):
        self.run_boot('upstream')

    def test_migration_and_alarms(self):
        self.apply()
        self.run_boot('patched')

    def run_boot(self, mode):
        # Use package-local host doubles for Android types. Only the stats
        # methods from Utilities are needed, excluding telephony/device IDs.
        sources = [FIXTURES / 'StatsTest.java']
        names = ['ReportingServiceManager.java', 'Utilities.java', 'StatsUploadJobService.java']
        if mode == 'patched':
            names.append('TakuStats.java')
        for name in names:
            source = (self.java / name).read_text()
            source = re.sub(r'^import (android|lineageos)\..*?;\n', '', source, flags=re.M)
            if name == 'Utilities.java':
                start = source.index('    public static boolean isStatsCollectionEnabled')
                end = source.index('    private static boolean isCdmaPhone')
                source = source[:source.index('    public static String getUniqueID')] + source[start:end] + '}\n'
            if name == 'StatsUploadJobService.java':
                start = source.index('    public boolean onStartJob')
                end = source.index('    @Override', start)
                source = (source[:source.index('import ')] +
                          'class StatsUploadJobService extends JobService {\n' + source[start:end] + '}\n')
            target = self.root / name
            target.write_text(source)
            sources.append(target)
        subprocess.run(['javac', '--release', '17', '-d', self.root, *sources], check=True)
        subprocess.run(['java', '-ea', '-cp', self.root,
                        'org.lineageos.lineageparts.lineagestats.StatsTest', mode], check=True)

    def test_shared_build_paths(self):
        image = ROOT / 'image'
        self.assertEqual(runpy.run_path(str(image / 'core/integrate.py'))['PATCHES'].count(SCRIPT), 1)
        for path in ('devices/tokay', 'devices/emu64a', 'gsi'):
            lines = [line.strip() for line in (image / path / 'build.sh').read_text().splitlines()]
            command = 'python3 /taku/image/core/integrate.py --source-root /src --results-dir /results'
            self.assertIn(command, lines)
            self.assertIn(command + ' --verify-only', lines)
        emulator = (image / 'devices/emu64a/build.sh').read_text()
        for arch in ('arm64', 'x86_64'):
            self.assertIn('target_product=lineage_taku_emu_' + arch, emulator)
        self.assertIn('TakuSetupWizard', (image / 'core/taku-core.mk').read_text())
        self.assertIn('overrides: ["LineageSetupWizard"', (ROOT / 'system/setup-wizard/Android.bp').read_text())
        self.assertIn('LineageSetupWizard.apk', json.loads(
            (image / 'core/core-artifacts.json').read_text())['overriddenApks'])


if __name__ == '__main__':
    unittest.main()
