# SPDX-License-Identifier: Apache-2.0
"""Setup-only TeleService patch scope. Does not access any phone or place calls."""
from pathlib import Path
import runpy
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'apply-emergency-dialer.py'
LAYER = runpy.run_path(str(ROOT / 'image' / SCRIPT))


class EmergencyDialerTest(unittest.TestCase):
    def test_only_add_a_skin_after_the_native_shortcut_branch(self):
        patches = runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES']
        self.assertEqual(patches.count(SCRIPT), 1)
        manifest, patch, files = LAYER['load_contract']()
        self.assertEqual(manifest['repository'], 'packages/services/Telephony')
        self.assertEqual([r['path'] for r in manifest['files']], ['src/com/android/phone/EmergencyDialer.java'])
        self.assertEqual(sorted(name for name in files if not name.startswith('res/')),
                         sorted([LAYER['SOURCE'], LAYER['COLORS']]))
        edits = [line for line in patch.decode().splitlines()
                 if line.startswith(('+', '-')) and not line.startswith(('+++ ', '--- '))]
        self.assertEqual(edits, ['+        } else {', '+            TakuEmergencyStyle.apply(this, DIALER_KEYS);'])
        self.assertIn(b'if (mShortcutViewConfig.isEnabled()) {\n             setupEmergencyShortcutsView();\n+        } else {', patch)

    def test_system_still_owns_dialing_and_emergency_information(self):
        _, _, files = LAYER['load_contract']()
        style = files[LAYER['SOURCE']].decode()
        wizard = ROOT / 'system/setup-wizard/src/org/agentos/setupwizard'
        action = '"com.android.phone.EmergencyDialer.DIAL"'
        self.assertIn(action, (wizard / 'WelcomePages.kt').read_text())
        self.assertIn('startActivityForResult(explicit,', (wizard / 'SetupWizardActivity.kt').read_text())
        for guard in (action, 'WELCOME.equals(host.getCallingActivity())', 'checkSignatures("android", WIZARD)',
                      'getData() != null', '"user_setup_complete", 0) == 0', 'isTouchExplorationEnabled()'):
            self.assertIn(guard, style)
        self.assertEqual([line.strip() for line in style.splitlines() if 'setOnClickListener' in line],
                         ['back.setOnClickListener(v -> mHost.onBackPressed());'])
        for forbidden in ('startActivity', 'setOnLongClickListener', 'setOnTouchListener', 'setOnKeyListener',
                          'setVisibility(', 'setEnabled(', 'digits.getText', 'digits.setText(', 'setHint(',
                          'TelecomManager', 'TelephonyManager', 'placeCall(', 'clearFlags(', 'removeView('):
            self.assertNotIn(forbidden, style)


if __name__ == '__main__':
    unittest.main()
