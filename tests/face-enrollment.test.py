# SPDX-License-Identifier: Apache-2.0
"""Setup-only face screens D.8 to D.11 in Settings. No camera, device or ROM build."""
from pathlib import Path
import re
import runpy
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'apply-face-enrollment.py'
LAYER = runpy.run_path(str(ROOT / 'image' / SCRIPT))
PACKAGE = 'src/com/android/settings/biometrics/face/'
SOURCES = ROOT / 'system/face-enrollment/settings'


def added(patch, name):
    """Added lines of one file in the generated patch."""
    lines, current = [], None
    for line in patch.decode().splitlines():
        if line.startswith('diff --git '):
            current = line.split(' b/')[-1]
        elif current == PACKAGE + name and line.startswith('+') and not line.startswith('+++ '):
            lines.append(line[1:])
    return '\n'.join(lines)


class FaceEnrollmentTest(unittest.TestCase):
    def test_registered_after_the_fingerprint_layer_and_pinned(self):
        patches = runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES']
        self.assertEqual(patches.count(SCRIPT), 1)
        self.assertLess(patches.index('apply-fingerprint-enrollment.py'), patches.index(SCRIPT))
        manifest, _, files = LAYER['load_contract']()
        other, _, fp_files = runpy.run_path(str(ROOT / 'image/apply-fingerprint-enrollment.py'))['load_contract']()
        self.assertEqual(manifest['revision'], other['revision'])
        self.assertEqual({x['path'] for x in manifest['files']}, {
            PACKAGE + 'FaceEnroll' + name + '.java'
            for name in ('Introduction', 'Education', 'Enrolling', 'Finish')})
        self.assertTrue(set(files).isdisjoint(fp_files))
        # Shared inputs come from the fingerprint layer: fonts, sky, colors and the caller gate.
        for name in ('res/drawable-nodpi/taku_fp_sky.png', 'res/font/taku_fp_space.ttf',
                     'src/com/android/settings/biometrics/fingerprint/TakuLayerColors.java',
                     'src/com/android/settings/biometrics/fingerprint/TakuFingerprintGate.java'):
            self.assertIn(name, fp_files)

    def test_language_keys(self):
        def keys(path):
            return {item.attrib['name'] for item in ET.parse(path).findall('string')}
        en = keys(SOURCES / 'res/values/taku_face.xml')
        for locale in ('de-rDE', 'fr-rFR', 'it-rIT', 'es-rUS', 'pt-rBR', 'zh-rCN'):
            self.assertEqual(en, keys(SOURCES / 'res' / ('values-' + locale) / 'taku_face.xml'), locale)
        source = (SOURCES / PACKAGE / 'TakuFaceUi.java').read_text()
        self.assertEqual(en, set(re.findall(r'R\.string\.(taku_face_\w+)', source)))

    def test_renderer_never_drives_enrollment(self):
        source = (SOURCES / PACKAGE / 'TakuFaceUi.java').read_text()
        for forbidden in ('android.hardware', 'FaceManager.', 'enroll(', 'generateChallenge', 'GatekeeperPassword',
                          'requestGatekeeperHat', 'setResult(', 'startActivity', 'Camera',
                          'android.util.Log', 'getSharedPreferences('):
            self.assertNotIn(forbidden, source)
        self.assertIn('TakuFingerprintGate.enabled(host)', source)

    def test_large_fonts_talkback_and_short_screens_keep_the_setup_layout(self):
        source = (SOURCES / PACKAGE / 'TakuFaceUi.java').read_text()
        attach = source[source.index('static TakuFaceUi attach('):source.index('TakuFaceUi existing')]
        # One rule across the setup layers: only split screen and landscape keep the stock page.
        for gone in ('fontScale', 'isTouchExplorationEnabled', 'screenHeightDp', 'screenWidthDp',
                     'LAYOUT_DIRECTION'):
            self.assertNotIn(gone, attach)
        self.assertIn('isInMultiWindowMode()', attach)
        self.assertIn('ORIENTATION_PORTRAIT', attach)
        self.assertIn('new ScrollView(host)', source)
        self.assertIn('mScale = .5f;', source)
        self.assertIn('setAccessibilityHeading(true)', source)
        self.assertIn('TakuFingerprintUi.accessibleButton(mBack)', source)

    def test_hooks_keep_native_session_challenge_and_consent_rules(self):
        _, patch, _ = LAYER['load_contract']()
        intro = added(patch, 'FaceEnrollIntroduction.java')
        # Consent can only be deferred by the verified wizard marker, never by a plain extra.
        self.assertIn('TakuFingerprintGate.consented(this, true)', intro)
        for rule in ('!mConfirmingCredentials', 'BiometricUtils.containsGatekeeperPasswordHandle(getIntent())',
                     'EXTRA_REQUIRE_PARENTAL_CONSENT', 'ParentalControlsUtils.parentConsentRequired(',
                     '!isDisabledByAdmin()', 'checkMaxEnrolled() == 0', '!shouldShowSplitScreenDialog()'):
            self.assertIn(rule, intro)
        # Only the native token gates the automatic Next. Nothing here creates or removes it.
        self.assertIn('mToken != null && !mTakuAdvanced', intro)
        for forbidden in ('removeGatekeeperPasswordHandle', 'requestGatekeeperHat', 'generateChallenge'):
            self.assertNotIn(forbidden, intro)
        enrolling = added(patch, 'FaceEnrollEnrolling.java')
        self.assertNotIn('enroll(', enrolling)
        self.assertIn('cancelEnrollment();', enrolling)
        education = added(patch, 'FaceEnrollEducation.java')
        # TalkBack users keep the native accessibility-setup option, drawn in the setup style.
        self.assertIn('mTakuUi != null && mAccessibilityEnabled', education)
        self.assertIn('mSwitchDiversity::isChecked, mSwitchDiversity::performClick', education)
        self.assertIn('getPostureGuidanceIntent() == null', education)
        # Markers are forwarded only to Settings' own activities.
        self.assertIn('getPackageName().equals(intent.getComponent().getPackageName())', education)


if __name__ == '__main__':
    unittest.main()
