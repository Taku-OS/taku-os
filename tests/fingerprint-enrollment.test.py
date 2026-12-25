# SPDX-License-Identifier: Apache-2.0
"""Isolated Settings patch integration. No Android build, hardware or live source checkout."""
import json
from pathlib import Path
import runpy
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'image/apply-fingerprint-enrollment.py'
GENERATOR = 'system/fingerprint-enrollment/update-patch.py'
JAVA = 'src/com/android/settings/biometrics/fingerprint/'
HOOK = JAVA + 'SetupFingerprintEnrollFindSensor.java'
EXTRA = JAVA + 'TakuFingerprintFixture.java'
BRANDING = 'res/values/taku_brand.xml'
BEFORE = b'class SetupFingerprintEnrollFindSensor {\n}\n'
AFTER = BEFORE.replace(b'}', b'    int changed;\n}')


def write(path, data):
    path.parent.mkdir(exist_ok=True, parents=True)
    path.write_bytes(data)


class FingerprintEnrollmentTest(unittest.TestCase):
    def test_core_registration_and_pinned_repository_inputs(self):
        self.assertEqual(runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES'].count(
            Path(SCRIPT).name), 1)
        manifest, _, extras = runpy.run_path(str(ROOT / SCRIPT))['load_contract']()
        branding = json.loads((ROOT / 'image/branding/manifest.json').read_text())
        settings = next(r for r in branding['repositories'] if r['repository'] == manifest['repository'])
        self.assertEqual(manifest['revision'], settings['upstreamCommit'])
        self.assertTrue({record['path'] for record in settings['files']}.isdisjoint(
            {*extras, *(item['path'] for item in manifest['files'])}))

    def test_layer_colors_come_from_design_tokens(self):
        # Settings and TeleService layers can't link the design system. Their colors are
        # generated from its tokens, and no renderer may repeat a token value as a literal.
        colors = runpy.run_path(str(ROOT / 'image/layer_colors.py'))
        self.assertEqual(colors['stale'](), [])
        self.assertEqual(colors['duplicates'](), [])
        generated = colors['java']('com.android.settings.biometrics.fingerprint').decode()
        self.assertIn('/** color.accents.brand */\n    public static final int BRAND = 0xffff5a1f;', generated)

    def test_wizard_consent_defers_the_intro_only_with_the_native_handle(self):
        _, patch, files = runpy.run_path(str(ROOT / SCRIPT))['load_contract']()
        gate = files[JAVA + 'TakuFingerprintGate.java'].decode()
        # The wizard's request becomes a marker only after the caller checks, as a process-local
        # Binder. forward() never copies it, so only the introduction can read it.
        begin = gate[gate.index('public static void begin(BiometricEnrollActivity source, Intent intro, int userId, boolean face)'):]
        begin = begin[:begin.index('\n    }\n')]
        self.assertLess(begin.index('if (!verified(source, userId)) return;'), begin.index('EXTRA_CONSENT'))
        verified = gate[gate.index('private static boolean verified('):]
        verified = verified[:verified.index('\n    }\n')]
        for check in ('BiometricEnrollActivity.InternalActivity', 'ACTION_BIOMETRIC_ENROLL',
                      'getCallingActivity()', 'getLaunchedFromPackage()', 'initialSetup(source)',
                      'EXTRA_REQUIRE_PARENTAL_CONSENT', 'MATCH_SYSTEM_ONLY', 'checkSignatures("android", WIZARD)'):
            self.assertIn(check, verified)
        # A confirm-lock request is styled only for the same verified dispatcher or marker.
        caller = gate[gate.index('public static boolean setupCaller('):]
        caller = caller[:caller.index('\n    }\n')]
        self.assertIn('if (enabled(source)) return true;', caller)
        self.assertIn('verified((BiometricEnrollActivity) source, UserHandle.myUserId())', caller)
        forward = gate[gate.index('public static void forward('):]
        self.assertNotIn('CONSENT', forward[:forward.index('\n    }\n')])
        text = patch.decode()
        intro = text[text.index('b/' + JAVA + 'SetupFingerprintEnrollIntroduction.java'):]
        for rule in ('TakuFingerprintGate.consented(this, false)',
                     'BiometricUtils.containsGatekeeperPasswordHandle(getIntent())', '!mConfirmingCredentials',
                     'ParentalControlsUtils.parentConsentRequired(this, getModality()) == null',
                     '!isDisabledByAdmin()', 'checkMaxEnrolled() == 0'):
            self.assertIn(rule, intro)
        # Settings keeps creating the token itself and still removes the handle after use.
        self.assertNotIn('removeGatekeeperPasswordHandle', text)
        self.assertIn('+            TakuFingerprintGate.begin(this, intent, mUserId, true /* face */);', text)
        self.assertIn('GatekeeperCredentialNotMatchException expired', text)

    def test_large_fonts_talkback_and_short_screens_keep_the_setup_layout(self):
        _, patch, files = runpy.run_path(str(ROOT / SCRIPT))['load_contract']()
        ui = files[JAVA + 'TakuFingerprintUi.java'].decode()
        supported = ui[ui.index('static boolean supported('):ui.index('static TakuFingerprintUi attach(')]
        # Same rule as the credential and face layers: wrap and scroll, never hand back the page
        # for font scale, display size, layout direction or an accessibility service.
        for gone in ('fontScale', 'isTouchExplorationEnabled', 'screenHeightDp', 'screenWidthDp',
                     'LAYOUT_DIRECTION'):
            self.assertNotIn(gone, supported)
        # Split screen (Settings asks to leave it) and rotation-dependent sensor guidance stay native.
        for kept in ('TakuFingerprintGate.enabled(host)', 'isInMultiWindowMode()', 'ORIENTATION_PORTRAIT',
                     'ROTATION_0'):
            self.assertIn(kept, supported)
        self.assertIn('new ScrollView(host)', ui)
        self.assertIn('mHeader = new ScrollView(host)', ui)
        self.assertIn('mScale = .5f;', ui)
        self.assertIn('mTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE)', ui)
        self.assertIn('mCount.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE)', ui)
        self.assertIn('accessibleButton(mBack)', ui)
        self.assertIn('view.setDefaultFocusHighlightEnabled(false)', ui)
        self.assertIn('android.R.attr.state_focused', ui)
        self.assertIn('view.setForeground(focus)', ui)
        self.assertIn('public static final class Actions', ui)
        self.assertIn('new TakuFingerprintUi.Actions(', '\n'.join(
            p.read_text() for p in (ROOT / 'system/credential-setup/settings/src').rglob('*.java')))
        self.assertIn('new TakuFingerprintUi.Actions(host, cancel, again)', files[JAVA + 'TakuFingerprintPrompt.java'].decode())
        text = patch.decode()
        # Settings announces UDFPS and side-sensor progress itself; the visible count stays silent.
        self.assertIn('mTakuUi.nativeProgressAnnouncements(mCanAssumeUdfps || mCanAssumeSfps);', text)
        self.assertIn('+        TakuFingerprintUi.backdrop(this);', text)
        self.assertIn('TakuFingerprintGate.setupCaller(host)', ui)
        # Every enrollment error dialog over a setup page keeps Settings' results in the setup style.
        errors = text[text.index('b/' + JAVA + 'FingerprintErrorDialog.java'):]
        errors = errors[:errors.index('diff --git')]
        self.assertIn('wasTimeout ? RESULT_TIMEOUT : RESULT_FINISHED', errors)
        self.assertIn('security_settings_fingerprint_enroll_dialog_try_again', errors)
        self.assertIn('if (mTakuStyled) {', errors)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        for name in (SCRIPT, GENERATOR, 'image/settings-layer.py', 'image/manifests/platform.xml'):
            write(self.root / name, (ROOT / name).read_bytes())
        generator = runpy.run_path(str(self.root / GENERATOR))
        self.generate = generator['generate']
        self.adapter = generator['adapter']
        self.source = self.root / 'src'
        self.repo = self.source / self.adapter['REPOSITORY']
        self.results = self.root / 'results'
        self.pristine = self.root / 'pristine'
        self.edited = self.root / 'edited'
        self.output = self.root / self.adapter['OUTPUT']
        self.extras = self.root / self.adapter['SOURCES']
        for tree, text in ((self.pristine, BEFORE), (self.edited, AFTER), (self.repo, BEFORE)):
            write(tree / HOOK, text)
        write(self.repo / BRANDING, b'<resources/>')
        for path in (EXTRA, 'res/raw/taku_fp_dots.json', 'res/values/taku_fp.xml'):
            write(self.extras / path, path.encode())
        for path in self.adapter['ASSETS'].values():
            write(self.root / path, path.encode())
        self.generate(self.pristine, self.edited)
        self.apply = self.adapter['apply']
        # Substitute just the Git metadata of this tiny checkout. All forward
        # and reverse git apply commands run on disk against real patch bytes.
        self.revision = self.adapter['REVISION']

        def metadata(repo, *args):
            self.assertEqual(repo, self.repo)
            if args == ('rev-parse', 'HEAD'):
                return self.revision.encode()
            self.assertEqual(args, ('cat-file', 'blob', 'HEAD:' + HOOK))
            return BEFORE

        self.apply.__globals__['git'] = metadata

    def test_idempotent_coexists_with_branding_and_verifies_without_writing_sources(self):
        self.generate(self.pristine, self.edited, check=True)
        with self.assertRaisesRegex(ValueError, 'not integrated'):
            self.apply(self.source, self.results, verify_only=True)
        self.assertFalse((self.repo / EXTRA).exists())
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        report = self.apply(self.source, self.results)
        self.assertFalse(json.loads(report.read_text())['deviceVerified'])
        times = {p: p.stat().st_mtime_ns for p in self.repo.rglob('*') if p.is_file()}
        self.apply(self.source, self.results)
        self.apply(self.source, self.results, verify_only=True)
        self.assertEqual(times, {p: p.stat().st_mtime_ns for p in self.repo.rglob('*') if p.is_file()})
        self.assertEqual((self.repo / BRANDING).read_bytes(), b'<resources/>')
        self.assertEqual((self.repo / HOOK).read_bytes(), AFTER)
        for path, data in self.adapter['additions']().items():
            self.assertEqual((self.repo / path).read_bytes(), data)

    def test_wrong_revision_or_platform_pin_is_rejected(self):
        self.revision = '0' * 40
        with self.assertRaisesRegex(ValueError, 'HEAD'):
            self.apply(self.source, self.results)
        write(self.root / 'image/manifests/platform.xml', b'<manifest/>')
        with self.assertRaisesRegex(ValueError, 'platform pin'):
            self.apply(self.source, self.results)

    def test_no_overwrite_on_drift_partial_or_destination_symlink(self):
        write(self.repo / EXTRA, b'local')
        with self.assertRaisesRegex(ValueError, 'conflicting'):
            self.apply(self.source, self.results)
        write(self.repo / EXTRA, (self.extras / EXTRA).read_bytes())
        with self.assertRaisesRegex(ValueError, 'partial'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        (self.repo / EXTRA).unlink()
        write(self.repo / 'res/font', b'blocked')
        with self.assertRaisesRegex(ValueError, 'not a directory'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        (self.repo / 'res/font').unlink()
        (self.repo / 'res/font').symlink_to(self.edited, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, 'symlink'):
            self.apply(self.source, self.results)
        self.assertFalse((self.edited / 'taku_fp_space.ttf').exists())
        write(self.repo / HOOK, b'local')
        with self.assertRaisesRegex(ValueError, 'local edit'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), b'local')

    def test_rejects_source_asset_or_patch_drift(self):
        for path in [self.extras / EXTRA, self.output / 'settings.patch',
                     *(self.root / name for name in self.adapter['ASSETS'].values())]:
            old = path.read_bytes()
            path.write_bytes(old + b'changed')
            with self.assertRaises(ValueError):
                self.apply(self.source, self.results)
            path.write_bytes(old)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)

    def test_round_trip_preflight_before_any_write(self):
        path = self.output / 'manifest.json'
        manifest = json.loads(path.read_text())
        manifest['files'][0]['afterSha256'] = '0' * 64
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, 'round trip'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        self.assertFalse((self.repo / EXTRA).exists())

    def test_rejects_unrelated_edits_and_unexpected_patch_operations(self):
        write(self.pristine / BRANDING, b'<resources/>')
        write(self.edited / BRANDING, b'<resources>\n</resources>\n')
        with self.assertRaisesRegex(ValueError, 'out-of-scope'):
            self.generate(self.pristine, self.edited)
        path = self.output / 'manifest.json'
        manifest = json.loads(path.read_text())
        changed = (self.output / 'settings.patch').read_bytes() + b'old mode 100644\nnew mode 100755\n'
        (self.output / 'settings.patch').write_bytes(changed)
        manifest['patchSha256'] = self.adapter['sha'](changed)
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, 'unexpected patch'):
            self.apply(self.source, self.results)


if __name__ == '__main__':
    unittest.main()
