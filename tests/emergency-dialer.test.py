# SPDX-License-Identifier: Apache-2.0
"""Setup-only TeleService patch scope. Does not access any phone or place calls."""
import hashlib
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'apply-emergency-dialer.py'
LAYER = runpy.run_path(str(ROOT / 'image' / SCRIPT))
FIXTURES = ROOT / 'tests/fixtures/emergency-dialer'
HOOK = 'src/com/android/phone/EmergencyDialer.java'
ENTRY_POINTS = ('hideInformation', 'allowsInformation', 'announce', 'dialog', 'apply')


def sha(data):
    return hashlib.sha256(data).hexdigest()


def edits(patch):
    return [line for line in patch.decode().splitlines()
            if line.startswith(('+', '-')) and not line.startswith(('+++ ', '--- '))]


def method(source, name):
    """Body of `static ... name(...) {` up to its matching brace."""
    start = re.search(r'static \w+ ' + name + r'\([^)]*\) \{', source)
    depth, index = 0, start.end() - 1
    for index in range(start.end() - 1, len(source)):
        depth += {'{': 1, '}': -1}.get(source[index], 0)
        if depth == 0:
            break
    return source[start.end():index]


class EmergencyDialerTest(unittest.TestCase):
    def setUp(self):
        _, _, files = LAYER['load_contract']()
        self.style = files[LAYER['SOURCE']].decode()

    def test_registered_with_a_single_teleservice_hook(self):
        patches = runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES']
        self.assertEqual(patches.count(SCRIPT), 1)
        manifest, _, files = LAYER['load_contract']()
        self.assertEqual(manifest['repository'], 'packages/services/Telephony')
        self.assertEqual([r['path'] for r in manifest['files']], [HOOK])
        self.assertEqual(sorted(name for name in files if not name.startswith('res/')),
                         sorted([LAYER['SOURCE'], LAYER['COLORS']]))

    def test_real_patch_round_trips_on_the_pinned_upstream_dialer(self):
        manifest, patch, _ = LAYER['load_contract']()
        record, = manifest['files']
        self.assertEqual(sha((FIXTURES / HOOK).read_bytes()), record['beforeSha256'])
        LAYER['adapter']['check_patch'](FIXTURES, manifest['files'], patch)
        with tempfile.TemporaryDirectory() as temp:
            target = Path(temp) / HOOK
            target.parent.mkdir(parents=True)
            shutil.copyfile(FIXTURES / HOOK, target)
            subprocess.run(['git', 'apply', '--no-index', '--whitespace=error'], cwd=temp, input=patch, check=True)
            patched = target.read_text()
        self.assertEqual(sha(patched.encode()), record['afterSha256'])
        # Each hook sits where the native flow already decided: views exist, Telecom accepted the call.
        for before, hook in (
                ('        setupEmergencyDialpadViews();\n',
                 '        TakuEmergencyStyle.hideInformation(this, mEmergencyInfoInDialpad, mEmergencyInfoInShortcut);\n'),
                ('            setupEmergencyShortcutsView();\n        } else {\n',
                 '            TakuEmergencyStyle.apply(this, DIALER_KEYS);\n'),
                ('        tm.placeCall(Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null), extras);\n',
                 '        TakuEmergencyStyle.announce(this, number);\n'),
                ('            setShowWhenLocked(true);\n',
                 '            TakuEmergencyStyle.dialog(this, dialog);\n')):
            self.assertIn(before + hook, patched)
        self.assertIn('    public void onConfirmClick(EmergencyInfoGroup button) {\n'
                      '        if (button == null || !TakuEmergencyStyle.allowsInformation(this)) return;\n', patched)

    def test_patch_only_adds_calls_and_one_information_guard(self):
        _, patch, _ = LAYER['load_contract']()
        self.assertEqual(edits(patch), [
            '+        TakuEmergencyStyle.hideInformation(this, mEmergencyInfoInDialpad, mEmergencyInfoInShortcut);',
            '+        } else {',
            '+            TakuEmergencyStyle.apply(this, DIALER_KEYS);',
            '-        if (button == null) return;',
            '+        if (button == null || !TakuEmergencyStyle.allowsInformation(this)) return;',
            '+        TakuEmergencyStyle.announce(this, number);',
            '+            TakuEmergencyStyle.dialog(this, dialog);',
        ])

    def test_setup_gate_is_unforgeable_and_no_longer_drops_large_fonts_or_talkback(self):
        wizard = ROOT / 'system/setup-wizard/src/org/agentos/setupwizard'
        action = '"com.android.phone.EmergencyDialer.DIAL"'
        self.assertIn(action, (wizard / 'WelcomePages.kt').read_text())
        self.assertIn('startActivityForResult(explicit,', (wizard / 'SetupWizardActivity.kt').read_text())
        caller = method(self.style, 'setupCaller')
        for guard in (action, 'WELCOME.equals(host.getCallingActivity())', 'checkSignatures("android", WIZARD)',
                      'getData() == null', 'setupIncomplete(host)'):
            self.assertIn(guard, caller)
        self.assertIn('"user_setup_complete", 0) == 0', self.style)
        self.assertIn('setupCaller(host)', method(self.style, 'fromSetup'))
        for dropped in ('fontScale', 'isTouchExplorationEnabled', 'AccessibilityManager'):
            self.assertNotIn(dropped, self.style)
        for entry in ('announce', 'dialog'):
            self.assertIn('setupCaller(host)', method(self.style, entry))

    def test_emergency_information_cannot_leave_setup(self):
        hide = method(self.style, 'hideInformation')
        self.assertIn('if (!setupIncomplete(host)) return;', hide)
        self.assertIn('removeView(entry)', hide)
        allows = method(self.style, 'allowsInformation')
        self.assertIn('return !setupIncomplete(host);', allows)
        # A failed check blocks the optional entry rather than opening the Emergency Info app.
        self.assertIn('return false;', allows.split('catch')[1])
        # The restyled keypad refuses to lay out around a still attached entry.
        self.assertIn('panel.findViewById(R.id.emergency_info_button) != null', self.style)

    def test_every_entry_point_falls_back_without_crashing(self):
        for name in ENTRY_POINTS:
            body = method(self.style, name).strip()
            self.assertTrue(body.startswith('try {'), name)
            self.assertIn('} catch (RuntimeException | Error ', body, name)
        # Callbacks run later, outside the entry points, and catch on their own.
        self.assertEqual(self.style.count('catch (RuntimeException | Error '), len(ENTRY_POINTS) + 2)
        self.assertIn('return !style.decorate(panel, keyIds);', self.style)
        # Logs carry the failure class only: never digits or numbers.
        logs = re.findall(r'Log\.\w\((.*)\);', self.style)
        self.assertEqual(logs, ['TAG, what + "; native UI kept: " + failure.getClass().getSimpleName()'])

    def test_announcement_is_explicit_identity_bearing_and_after_the_call(self):
        announce = method(self.style, 'announce')
        for part in ('setComponent(IN_CALL)', 'setShareIdentityEnabled(true)', 'sendBroadcast(intent, null,'):
            self.assertIn(part, announce)
        self.assertIn('"com.android.dialer", "com.android.incallui.TakuSetupEmergencyReceiver"', self.style)
        receiver = (ROOT / 'system/emergency-incall/dialer/java/com/android/incallui/'
                    'TakuSetupEmergencyReceiver.java').read_text()
        for name in ('ANNOUNCE', 'EXTRA_DIGITS'):
            value = re.search(name + r' = ("[^"]+")', self.style).group(1)
            self.assertIn(value, receiver)

    def test_transparent_number_row_and_native_delete_beside_call(self):
        _, _, files = LAYER['load_contract']()
        icon = ET.fromstring(files[LAYER['DELETE_ICON']])
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual([icon.get(android + d) for d in ('width', 'height')], ['24dp', '24dp'])
        self.assertIn('field.setBackground(null)', self.style)
        self.assertIn('digits.setDefaultFocusHighlightEnabled(false)', self.style)
        self.assertIn('delete.setImageResource(R.drawable.taku_emergency_delete)', self.style)
        self.assertIn('Gravity.BOTTOM | Gravity.RIGHT', self.style)
        self.assertIn('field.removeView(delete)', self.style)
        self.assertIn('panel.addView(delete, action)', self.style)
        # Upstream keeps one reference for both gestures and the empty-number state.
        source = (FIXTURES / HOOK).read_text()
        for binding in ('mDelete = findViewById(R.id.deleteButton)', 'mDelete.setOnClickListener(this)',
                        'mDelete.setOnLongClickListener(this)', 'mDelete.setEnabled(notEmpty)'):
            self.assertIn(binding, source)

    def test_system_still_owns_dialing_and_dialogs(self):
        self.assertEqual([line.strip() for line in self.style.splitlines() if 'setOnClickListener' in line],
                         ['back.setOnClickListener(v -> mHost.onBackPressed());'])
        for forbidden in ('startActivity', 'setOnLongClickListener', 'setOnTouchListener', 'setOnKeyListener',
                          'setVisibility(', 'setEnabled(', 'digits.getText', 'digits.setText(', 'setHint(',
                          'TelecomManager', 'TelephonyManager', 'placeCall(', 'clearFlags(', 'dismiss(',
                          'setMessage(', 'setButton(', 'setCancelable('):
            self.assertNotIn(forbidden, self.style)
        # Keys keep DialpadView's spoken labels; sizes follow the font scale up to what fits a row.
        self.assertEqual(self.style.count('setContentDescription('), 1)
        self.assertIn('sp(26, row * 0.4f)', self.style)
        self.assertIn('setAccessibilityHeading(true)', self.style)


if __name__ == '__main__':
    unittest.main()
