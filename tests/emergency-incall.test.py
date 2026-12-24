# SPDX-License-Identifier: Apache-2.0
"""Setup-only Dialer in-call presentation. Host only: no phone, call or ROM build."""
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'apply-emergency-incall.py'
LAYER = runpy.run_path(str(ROOT / 'image' / SCRIPT))
FIXTURES = ROOT / 'tests/fixtures/emergency-incall'
JAVA = ROOT / 'system/emergency-incall/dialer/java/com/android/incallui'
ACTIVITY = 'java/com/android/incallui/InCallActivity.java'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def body(source, signature):
    """Body of the method or lambda opened by `signature` up to its matching brace."""
    start = source.index(signature) + len(signature)
    depth = 1
    for index in range(start, len(source)):
        depth += {'{': 1, '}': -1}.get(source[index], 0)
        if depth == 0:
            return source[start:index]
    raise AssertionError(signature)


class EmergencyInCallTest(unittest.TestCase):
    def setUp(self):
        _, _, files = LAYER['load_contract']()
        self.files = {name: data for name, data in files.items() if name.endswith('.java')}
        self.style = self.files[LAYER['SOURCE']].decode()
        self.receiver = self.files[LAYER['RECEIVER']].decode()

    def test_registered_after_the_dialer_layer_and_pinned(self):
        patches = runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES']
        self.assertEqual(patches.count(SCRIPT), 1)
        self.assertEqual(patches.index(SCRIPT), patches.index('apply-emergency-dialer.py') + 1)
        manifest, _, files = LAYER['load_contract']()
        project, = ET.parse(ROOT / 'image/manifests/platform.xml').findall('project[@path="packages/apps/Dialer"]')
        self.assertEqual(project.get('name'), 'LineageOS/android_packages_apps_Dialer')
        self.assertEqual(manifest['revision'], project.get('revision'))
        self.assertEqual([r['path'] for r in manifest['files']], ['AndroidManifest.xml', ACTIVITY])
        self.assertEqual(sorted(self.files), sorted([LAYER['SOURCE'], LAYER['MATCH'], LAYER['RECEIVER'],
                                                     LAYER['COLORS']]))
        self.assertEqual(len(files), 8)
        self.assertIn("'image/emergency-incall/manifest.json'", (ROOT / 'image/check-incremental.py').read_text())
        self.assertIn("'emergency-incall-integration.json'", (ROOT / 'scripts/pixel9-image.py').read_text())
        scripts = json.loads((ROOT / 'package.json').read_text())['scripts']['check:images']
        self.assertIn('python3 -B tests/emergency-incall.test.py', scripts)
        colors = runpy.run_path(str(ROOT / 'image/layer_colors.py'))
        self.assertIn('system/emergency-incall/dialer/java/com/android/incallui/TakuLayerColors.java',
                      colors['TARGETS'])
        self.assertEqual(colors['stale'](), [])

    def test_real_patch_round_trips_on_the_pinned_upstream_files(self):
        manifest, patch, _ = LAYER['load_contract']()
        for item in manifest['files']:
            self.assertEqual(sha((FIXTURES / item['path']).read_bytes()), item['beforeSha256'], item['path'])
        LAYER['adapter']['check_patch'](FIXTURES, manifest['files'], patch)
        with tempfile.TemporaryDirectory() as temp:
            for item in manifest['files']:
                (Path(temp) / item['path']).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(FIXTURES / item['path'], Path(temp) / item['path'])
            subprocess.run(['git', 'apply', '--no-index', '--whitespace=error'], cwd=temp, input=patch, check=True)
            texts = {item['path']: (Path(temp) / item['path']).read_text() for item in manifest['files']}
        for item in manifest['files']:
            self.assertEqual(sha(texts[item['path']].encode()), item['afterSha256'], item['path'])
        activity = texts[ACTIVITY]
        self.assertIn('    setContentView(R.layout.incall_screen);\n    TakuEmergencyInCall.attach(this);\n', activity)
        self.assertIn('    TakuEmergencyInCall.dialog(this, disconnectMessage.dialog);\n'
                      '    disconnectMessage.dialog.show();\n', activity)
        added = [line for line in patch.decode().splitlines()
                 if line.startswith(('+', '-')) and not line.startswith(('+++ ', '--- '))]
        self.assertFalse([line for line in added if line.startswith('-')])
        receivers = [node for node in ET.fromstring(texts['AndroidManifest.xml']).iter('receiver')
                     if node.get(ANDROID + 'name') == 'com.android.incallui.TakuSetupEmergencyReceiver']
        receiver, = receivers
        # Explicit only, and only for privileged senders; the class also checks the phone UID.
        self.assertEqual(receiver.get(ANDROID + 'permission'), 'android.permission.MODIFY_PHONE_STATE')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'true')
        self.assertEqual(list(receiver), [])

    def test_setup_call_matcher_on_the_host(self):
        with tempfile.TemporaryDirectory() as temp:
            subprocess.run(['javac', '--release', '17', '-d', temp, JAVA / 'TakuSetupCallMatch.java',
                            FIXTURES / 'TakuSetupCallMatchTest.java'], check=True)
            result = subprocess.run(['java', '-ea', '-cp', temp, 'com.android.incallui.TakuSetupCallMatchTest'],
                                    check=True, capture_output=True, text=True)
        self.assertIn('TakuSetupCallMatch ok', result.stdout)
        self.assertNotIn('import android', (JAVA / 'TakuSetupCallMatch.java').read_text())

    def test_only_a_phone_uid_announcement_and_setup_state_enable_it(self):
        receive = body(self.receiver, 'public void onReceive(Context context, Intent intent) {')
        for check in ('getSentFromUid() % PER_USER_RANGE != Process.PHONE_UID',
                      '"com.android.phone".equals(getSentFromPackage())', 'ACTION.equals(intent.getAction())'):
            self.assertIn(check, receive)
        self.assertLess(receive.index('getSentFromPackage'), receive.index('TakuEmergencyInCall.announced('))
        draw = body(self.style, 'public boolean onPreDraw() {')
        self.assertIn('if (!MATCH.pending()) return true;', draw)
        for part in ('call.isEmergencyCall()', '"user_setup_complete", 0) == 0'):
            self.assertIn(part, draw)
        self.assertLess(draw.index('MATCH.matches('), draw.index('mActive = true;'))
        self.assertLess(draw.index('mActive = true;'), draw.index('paint(activity);'))
        # announced() is package-private and only the verified receiver calls it.
        self.assertIn('    static void announced(String digits) {', self.style)
        self.assertEqual(sum(text.decode().count('TakuEmergencyInCall.announced(') for text in self.files.values()), 1)

    def test_every_entry_point_and_callback_falls_back_without_crashing(self):
        for signature in ('public static void attach(Activity activity) {',
                          'public static void dialog(Activity activity, Dialog dialog) {',
                          'dialog.setOnShowListener(shown -> {'):
            part = body(self.style, signature).strip()
            self.assertTrue(part.startswith('try {'), signature)
            self.assertIn('catch (RuntimeException | Error failure)', part, signature)
        draw = body(self.style, 'public boolean onPreDraw() {')
        self.assertIn('catch (RuntimeException | Error failure)', draw)
        self.assertIn('stop();', draw)
        # A presentation never holds back a frame.
        self.assertNotIn('return false', self.style)
        # Undo restores Dialer's own colors, fonts and backgrounds after a failure.
        stop = body(self.style, 'private void stop() {')
        for step in ('removeOnPreDrawListener(this)', 'lightBars(false)', 'mStyle.restore()'):
            self.assertIn(step, stop)
        for mutation in ('void background(View view, Drawable background) {',
                         'void text(View view, Typeface face, ColorStateList color) {',
                         'void tint(View view, ColorStateList color) {',
                         'void fill(View view, ColorStateList color) {'):
            self.assertIn('mUndo.add(', body(self.style, mutation), mutation)
        self.assertIn('catch (RuntimeException | Error failure)', self.receiver)
        # Logs carry failure classes only: no numbers or call details.
        for source in (self.style, self.receiver):
            for args in re.findall(r'Log\.\w\((.*?)\);', source, re.S):
                self.assertNotRegex(args, r'digits|number|getNumber|getId|intent\b', args)

    def test_presentation_only(self):
        for forbidden in ('setOnClickListener', 'performClick', 'setVisibility(', 'setEnabled(', 'setText(',
                          'setContentDescription', 'setImportantForAccessibility', 'requestFocus',
                          'disconnect', 'hangup', 'TelecomManager', 'setMuted', 'setAudioRoute',
                          'startActivity', 'setTextSize(TypedValue.COMPLEX_UNIT_PX', 'removeView', 'addView',
                          'dismiss(', 'setMessage(', 'setCancelable('):
            self.assertNotIn(forbidden, self.style)
        # Only the answer, video and RTT screens are left native: they aren't InCallFragment.
        self.assertIn('activity.findViewById(R.id.incall_ui_container)', self.style)
        for token in ('DESTRUCTIVE', 'ON_DESTRUCTIVE', 'ACTION_PRIMARY', 'SURFACE', 'MIST'):
            self.assertIn('TakuLayerColors.' + token, self.style)


if __name__ == '__main__':
    unittest.main()
