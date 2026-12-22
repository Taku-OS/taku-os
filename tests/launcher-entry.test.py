#!/usr/bin/env python3
"""Apply real pinned Quickstep patches, including upgrades; no APK/device claims."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('launcher_policy', ROOT / 'image/apply-launcher-patches.py')
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)


class LauncherEntry(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.source = Path(temp.name)
        self.repository = self.source / policy.REPOSITORY
        self.manifest, self.diff = policy.load_contract(ROOT / 'image/launcher/manifest.json')
        for entry in self.manifest['files']:
            if entry['beforeSha256']:
                target = self.repository / entry['path']
                target.parent.mkdir(parents=True, exist_ok=True)
                folder = 'home-policy' if target.name == 'OverviewComponentObserver.java' else 'launcher-entry'
                shutil.copyfile(ROOT / 'tests/fixtures' / folder / target.name, target)
        original = subprocess.check_output

        def revision(command, **kwargs):
            if command[-2:] == ['rev-parse', 'HEAD']:
                return policy.UPSTREAM + '\n'
            return original(command, **kwargs)
        mock = patch.object(policy.subprocess, 'check_output', side_effect=revision)
        mock.start()
        self.addCleanup(mock.stop)

    def test_verify_only_never_applies(self):
        target = self.repository / 'quickstep/src/com/android/quickstep/OverviewComponentObserver.java'
        before = target.read_bytes()
        with self.assertRaisesRegex(ValueError, 'not applied'):
            policy.apply(self.source, self.source / 'results', verify_only=True)
        self.assertEqual(before, target.read_bytes())
        self.apply()
        policy.apply(self.source, self.source / 'results', verify_only=True)

    def apply(self):
        return policy.apply(self.source, self.source / 'results')

    def test_clean_and_idempotent(self):
        report = self.apply()
        before = report.read_bytes()
        self.apply()
        self.assertEqual(before, report.read_bytes())
        self.assertTrue(policy.inspect_sources(self.source, self.manifest)[1])
        self.assertFalse(json.loads(before)['apkBuiltVerified'])

    def test_quickstep_recognizes_temporary_setup_home(self):
        overlay = ROOT / 'image/launcher/overlay' / policy.REPOSITORY
        config = ET.parse(overlay / 'quickstep/res/values/config.xml')
        resource = config.find("./string[@name='setup_wizard_pkg']")
        self.assertIsNotNone(resource)
        self.assertEqual(resource.get('translatable'), 'false')
        wizard = ET.parse(ROOT / 'system/setup-wizard/AndroidManifest.xml').getroot()
        self.assertEqual(resource.text, wizard.attrib['package'])

    def test_home_role_repair_waits_for_both_setup_flags(self):
        self.apply()
        base = self.repository / 'quickstep/src/com/android/quickstep'
        observer = (base / 'OverviewComponentObserver.java').read_text()
        bridge = (base / 'TakuNavHandleBridge.java').read_text()
        # Execute the exact guard before the explicit Agent lookup, with Android services stubbed.
        start = observer.index('if ("org.agentos.agent".equals(android.os.SystemProperties.get(')
        guard = observer[start:observer.index('ResolveInfo takuHome =', start)]
        start = bridge.index('static boolean isSetupComplete(')
        check = bridge[start:bridge.index('\n    }', start) + len('\n    }')]
        harness = self.source / 'android/os/HomeCheck.java'
        harness.parent.mkdir(parents=True)
        harness.write_text("""
package android.os;
class HomeCheck {
    static final String mSetupWizardPkg = "org.agentos.setupwizard";
    record ComponentName(String getPackageName) {}
    record Context(int device, int user) {
        Context getContentResolver() {
            if (device < 0) throw new SecurityException();
            return this;
        }
    }
    static class Settings {
        static class Global {
            static final String DEVICE_PROVISIONED = "device_provisioned";
            static int getInt(Context c, String key, int fallback) { return c.device(); }
        }
        static class Secure {
            static int getInt(Context c, String key, int fallback) { return c.user(); }
        }
    }
    static class TakuNavHandleBridge { """ + check + """ }
    static boolean resolvesAgent(Context mContext, ComponentName defaultHome) {
        """ + guard + """ return true; }
        return false;
    }
    public static void main(String[] args) {
        for (ComponentName home : new ComponentName[]{null, new ComponentName("com.android.launcher3")}) {
            assert !resolvesAgent(new Context(0, 0), home);
            assert !resolvesAgent(new Context(1, 0), home);
            assert !resolvesAgent(new Context(0, 1), home);
            assert !resolvesAgent(new Context(-1, 1), home);
            assert resolvesAgent(new Context(1, 1), home);
        }
        assert !resolvesAgent(new Context(1, 1), new ComponentName(mSetupWizardPkg));
    }
}
class SystemProperties {
    static String get(String key, String fallback) { return "org.agentos.agent"; }
}
""")
        jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
        java = str(jdk / 'bin/java') if (jdk / 'bin/java').is_file() else 'java'
        subprocess.run([java, '-ea', str(harness)], check=True)

    def test_quickstep_checks_setup_before_both_assistant_gestures(self):
        self.apply()
        base = self.repository / 'quickstep/src/com/android/quickstep'
        bridge = (base / 'TakuNavHandleBridge.java').read_text()
        self.assertEqual(bridge, (ROOT / 'image/launcher/TakuNavHandleBridge.java').read_text())
        taps = (base / 'TouchInteractionHandler.java').read_text()
        hold = (base / 'inputconsumers/NavHandleLongPressInputConsumer.java').read_text()
        self.assertLess(taps.index('TakuNavHandleBridge.canStart(this)'),
                        taps.index('startAssistant(NavHandleDoubleTap.assistantArgs())'))
        self.assertLess(hold.index('!TakuNavHandleBridge.canStart(mTakuContext)'),
                        hold.index('mTakuBridge::begin'))
        for guard in ('locked(context)', 'users.isUserUnlocked()', 'Settings.Global.DEVICE_PROVISIONED, 0) == 1',
                      '"user_setup_complete", 0) == 1', '&& isSetupComplete(context)'):
            self.assertIn(guard, bridge)
        self.assertIn('"PHONE_NOT_READY"', bridge)

    def test_upgrade_reviewed_predecessors(self):
        for name in ['previous-setup-manifest.json', 'previous-home-manifest.json', 'legacy-manifest.json']:
            with self.subTest(name=name):
                old = json.loads((ROOT / 'image/launcher' / name).read_text())
                subprocess.run(['git', '-C', str(self.repository), 'apply',
                                str(ROOT / 'image/launcher' / old['patch'])], check=True)
                self.apply()
                self.assertTrue(policy.inspect_sources(self.source, self.manifest)[1])
                subprocess.run(['git', '-C', str(self.repository), 'apply', '--reverse',
                                str(self.diff)], check=True)

    def test_unknown_source_is_preserved(self):
        target = self.repository / next(e['path'] for e in self.manifest['files'] if e['beforeSha256'])
        target.write_text(target.read_text() + '\n// local modification\n')
        before = target.read_bytes()
        with self.assertRaisesRegex(ValueError, 'Unexpected bytes'):
            self.apply()
        self.assertEqual(before, target.read_bytes())
        self.assertFalse((self.repository / self.manifest['files'][0]['path']).exists())


if __name__ == '__main__':
    unittest.main()
