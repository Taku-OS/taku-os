# SPDX-License-Identifier: Apache-2.0
"""Check native Settings integration without credentials, a device or a ROM build."""
from pathlib import Path
import json
import re
import runpy
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
LAYER = 'image/apply-credential-setup.py'
PACKAGE = 'src/com/android/settings/password/'
SOURCES = ROOT / 'system/credential-setup/settings'
JAVA = SOURCES / PACKAGE


class CredentialSetupTest(unittest.TestCase):
    def test_pinned_inputs_and_shared_resource_order(self):
        patches = runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES']
        self.assertEqual(patches.count(Path(LAYER).name), 1)
        self.assertLess(patches.index('apply-fingerprint-enrollment.py'), patches.index(Path(LAYER).name))
        manifest, _, files = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        other, _, fp_files = runpy.run_path(str(ROOT / 'image/apply-fingerprint-enrollment.py'))['load_contract']()
        self.assertEqual(manifest['revision'], other['revision'])
        self.assertEqual({x['path'] for x in manifest['files']}, {
            PACKAGE + name + '.java' for name in ('ChooseLockPattern', 'ChooseLockPassword',
                                                   'SetupChooseLockGeneric', 'ChooseLockPatternSize',
                                                   'ChooseLockSettingsHelper', 'ConfirmLockPassword',
                                                   'ConfirmLockPattern')})
        self.assertTrue(set(files).isdisjoint(fp_files))
        self.assertIn('res/drawable-nodpi/taku_fp_sky.png', fp_files)
        for face in ('medium', 'regular', 'space'):
            self.assertIn(f'res/font/taku_fp_{face}.ttf', fp_files)
        self.assertIn(b'taku_fp_back', fp_files['res/values/taku_fp.xml'])

    def test_language_keys_and_format_placeholders(self):
        def values(path):
            return {item.attrib['name']: sorted(re.findall(r'%[0-9$]*[ds]', item.text))
                    for item in ET.parse(path).findall('string')}
        for name in ('taku_pattern.xml', 'taku_password.xml'):
            en = values(SOURCES / 'res/values' / name)
            for locale in ('de-rDE', 'fr-rFR', 'it-rIT', 'es-rUS', 'pt-rBR', 'zh-rCN'):
                self.assertEqual(en, values(SOURCES / 'res' / ('values-' + locale) / name), locale)
            references = set(re.findall(r'R\.string\.(taku_\w+)', '\n'.join(
                p.read_text() for p in JAVA.glob('*.java'))))
            self.assertTrue(set(en) <= references, set(en) - references)

    def test_presentation_cannot_create_compare_save_or_log_credentials(self):
        source = '\n'.join(p.read_text() for p in JAVA.glob('*.java'))
        for token in ('LockscreenCredential', 'getCredential(', 'setLockCredential(', 'setPattern(',
                      'setOnPatternListener(', 'setInStealthMode(', 'getText().toString(',
                      'getSharedPreferences(', 'android.util.Log', 'android.util.Slog', 'System.out',
                      'setAllowAutoRevoke', 'setRecentsScreenshotEnabled(true)'):
            self.assertNotIn(token, source)
        self.assertNotRegex(source, r'clearFlags\([^)]*FLAG_SECURE')
        for name in ('TakuCredentialUi', 'TakuPinDialog'):
            self.assertIn('addFlags(WindowManager.LayoutParams.FLAG_SECURE)', (JAVA / (name + '.java')).read_text())
        gate = (JAVA / 'TakuCredentialGate.java').read_text()
        for check in ('USER_SETUP_COMPLETE', 'MATCH_SYSTEM_ONLY', 'getCallingActivity()',
                      'getLaunchedFromUid()', 'checkSignatures(', 'isDeviceSecure()',
                      'state.getBinder(KEY) == PRESENTATION'):
            self.assertIn(check, gate)
        self.assertNotIn('Build.FINGERPRINT', gate)
        self.assertIn('preference.performClick()', source)
        self.assertIn('ValueAnimator.areAnimatorsEnabled()', source)
        self.assertIn('Settings.Global.ANIMATOR_DURATION_SCALE', source)
        _, patch, _ = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        additions = '\n'.join(line[1:] for line in patch.decode().splitlines() if line.startswith('+'))
        self.assertEqual(additions.count('TakuCredentialGate.mark('), 2)
        self.assertEqual(additions.count('mTakuPattern.saving()'), 2)
        self.assertIn('mUserId == UserHandle.myUserId()', additions)
        self.assertIn('restored == Stage.FirstChoiceValid', additions)
        self.assertIn('mFirstPassword.zeroize()', additions)
        self.assertNotIn('setLockCredential(', additions)

    def test_pattern_feedback_uses_only_visible_current_input(self):
        ui = (JAVA / 'TakuPatternUi.java').read_text()
        _, patch, _ = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        hooks = patch.decode()
        self.assertIn('() -> mInputPattern', hooks)
        self.assertIn('mTakuPattern.cellAdded()', hooks)
        self.assertIn('mTakuPattern.cleared()', hooks)
        self.assertIn('grid.setPathWidth(ui.dp(highlights == null ? 3 : 6))', ui)
        self.assertIn('mBoard.setAlpha(Color.alpha(TakuLayerColors.PATTERN_GRID) / 255f)', ui)
        self.assertIn('mHaloRadius = ui.dp(14)', ui)
        self.assertIn('mPaint.setAlpha(Math.round(255 * .16f))', ui)
        for guard in ('mGrid.isInStealthMode()', '!mGrid.isVisibleDots()', '!mGrid.isShowErrorPath()',
                      'mGrid.isEmpty()'):
            self.assertIn(guard, ui)
        self.assertIn('stage == Stage.ChoiceTooShort || stage == Stage.ConfirmWrong', ui)
        self.assertIn('int stroke = error ? ERROR : SELECTED', ui)
        self.assertIn('mGrid.setColors(stroke, stroke, ERROR)', ui)
        self.assertIn('if (mError) colors(false)', ui)

    def test_pin_pad_excludes_ime_only_while_attached(self):
        ui = (JAVA / 'TakuPasswordUi.java').read_text()
        pad = (JAVA / 'TakuPinPad.java').read_text()
        attach, detach = ui.split('void detach()')
        # PIN and alphanumeric password share a host. Preserve flags owned by Settings.
        self.assertRegex(attach, r'mAddedImeFlag = !alpha\s+&& '
                         r'\(host\.getWindow\(\)\.getAttributes\(\)\.flags & FLAG_ALT_FOCUSABLE_IM\) == 0;')
        block = 'if (mAddedImeFlag) host.getWindow().addFlags(FLAG_ALT_FOCUSABLE_IM);'
        self.assertLess(attach.index(block), attach.index('new TakuPinPad('))
        self.assertNotIn('clearFlags(FLAG_ALT_FOCUSABLE_IM)', attach)
        self.assertIn('if (mAddedImeFlag) mHost.getWindow().clearFlags(FLAG_ALT_FOCUSABLE_IM);', detach)
        self.assertIn('mEntry.setShowSoftInputOnFocus(false)', pad)
        self.assertIn('mEntry.dispatchKeyEvent(', pad)
        self.assertIn('showSoftInput(mEntry, 0)', attach)
        _, patch, _ = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        self.assertIn('else if (mTakuPassword == null || mIsAlphaMode)', patch.decode())

    def test_setup_editors_hide_platform_outline_and_defer_empty_password_feedback(self):
        ui = (JAVA / 'TakuPasswordUi.java').read_text()
        confirm = (JAVA / 'TakuConfirmUi.java').read_text()
        self.assertIn('styleEntry(mUi, mEntry)', ui)
        self.assertIn('TakuPasswordUi.styleEntry(mUi, entry)', confirm)
        self.assertIn('new TakuPinPad(mUi, entry', confirm)
        self.assertIn('entry.setDefaultFocusHighlightEnabled(false)', ui.split('static void styleEntry')[1])
        self.assertIn('boolean emptyPassword = !pin && !confirm && mEntry.length() == 0', ui)
        self.assertIn('emptyPassword || messages == null ? "" : TextUtils.join', ui)
        self.assertIn('wrong && !pin ? mHost.getText(R.string.taku_password_password_mismatch)', ui)

    def test_material_box_is_suspended_while_setup_owns_the_editor(self):
        password = (JAVA / 'TakuPasswordUi.java').read_text()
        confirm = (JAVA / 'TakuConfirmUi.java').read_text()
        # TextInputLayout can restore its outline on focus / typing even after setBackground(null).
        helper = password.split('static Runnable suspendBox(EditText entry)')[1].split('\n    }')[0]
        self.assertIn('box.getEditText() == entry', helper)
        self.assertIn('box.getBoxBackgroundMode()', helper)
        self.assertIn('box.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_NONE)', helper)
        self.assertIn('return () -> box.setBoxBackgroundMode(mode)', helper)
        for source in (password, confirm):
            self.assertLess(source.index('suspendBox(entry)'), source.index('mOwner.removeView(entry)'))
            self.assertLess(source.index('mOwner.addView(mEntry,'), source.index('mRestoreBox.run()'))

    def test_setup_pin_dots_keep_focus_and_policy_errors(self):
        ui = (JAVA / 'TakuPasswordUi.java').read_text()
        pad = (JAVA / 'TakuPinPad.java').read_text()
        self.assertIn('mEntry.setDefaultFocusHighlightEnabled(false)', pad)
        self.assertIn('if (mPad != null) mEntry.requestFocus()', ui)
        self.assertIn('mRules.setTextColor(pinLengthHint ? Color.TRANSPARENT : color)', ui)
        self.assertIn(r'TextUtils.join("\n", messages)', ui)
        _, patch, _ = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        hook = patch.decode().split('boolean pinLengthHint = ')[1].split(';')[0]
        for guard in ('!mIsAlphaMode', 'mUiStage == Stage.Introduction', 'mIsErrorTooShort',
                      'mValidationErrors.size() == 1',
                      'mValidationErrors.get(0).requirement == LockPatternUtils.MIN_LOCK_PASSWORD_SIZE'):
            self.assertIn(guard, hook)

    def test_layout_rule_holds_at_every_font_scale_and_window_height(self):
        # The column arithmetic is pure. Run it on the host for font scales up to 2.0, windows
        # from 480 dp, narrow widths and an open keyboard: nothing overlaps or shrinks, it scrolls.
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(['javac', '--release', '17', '-d', d, JAVA / 'TakuCredentialLayout.java',
                            ROOT / 'tests/fixtures/credential-setup/CredentialLayoutTest.java'], check=True)
            subprocess.run(['java', '-ea', '-cp', d, 'com.android.settings.password.CredentialLayoutTest'],
                           check=True)

    def test_display_and_accessibility_settings_never_select_the_stock_layout(self):
        ui = (JAVA / 'TakuCredentialUi.java').read_text()
        allowed = ui[ui.index('static boolean allowed('):ui.index('static TakuCredentialUi attach(')]
        for gone in ('fontScale', 'isTouchExplorationEnabled', 'LAYOUT_DIRECTION', 'screenHeightDp',
                     'screenWidthDp', 'isInMultiWindowMode', 'orientation'):
            self.assertNotIn(gone, allowed)
        self.assertIn('TakuCredentialGate.enabled(host) || TakuCredentialGate.confirming(host)', allowed)
        self.assertIn('new ScrollView(host)', ui)
        self.assertIn('setAccessibilityHeading(true)', ui)
        self.assertIn('mTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE)', ui)
        self.assertIn('LAYOUT_DIRECTION_RTL', ui)
        pad = (JAVA / 'TakuPinPad.java').read_text()
        # The real password field stays the accessible node: it announces changes and obeys
        # "speak passwords". It draws nothing over the dots; the keys keep the 1-2-3 order.
        self.assertIn('mEntry.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES)', pad)
        self.assertIn('mEntry.setTextColor(Color.TRANSPARENT)', pad)
        self.assertNotIn('setAlpha(0f)', pad)
        self.assertIn('setLayoutDirection(LAYOUT_DIRECTION_LTR)', pad)
        self.assertIn('TakuCredentialUi.button(key)', pad)
        pattern = (JAVA / 'TakuPatternUi.java').read_text()
        # LockPatternView keeps its own explore-by-touch delegate and hover handling.
        self.assertNotIn('setAccessibilityDelegate', pattern)
        self.assertIn('requestDisallowInterceptTouchEvent(true)', pattern)
        self.assertIn('TakuFingerprintUi.Actions', (JAVA / 'TakuPinDialog.java').read_text())

    def test_confirm_lock_restyle_keeps_native_verification_and_throttling(self):
        _, patch, _ = runpy.run_path(str(ROOT / LAYER))['load_contract']()
        def added(name):
            lines, current = [], None
            for line in patch.decode().splitlines():
                if line.startswith('diff --git '):
                    current = line.split(' b/')[-1]
                elif current == PACKAGE + name and line.startswith('+') and not line.startswith('+++ '):
                    lines.append(line[1:])
            return '\n'.join(lines)
        helper = added('ChooseLockSettingsHelper.java')
        self.assertIn('TakuCredentialGate.markConfirm(', helper)
        self.assertIn('intent, external);', helper)
        for name in ('ConfirmLockPassword.java', 'ConfirmLockPattern.java'):
            hook = added(name)
            for rule in ('TakuCredentialGate.confirming(getActivity())', '!mRemoteValidation', '!mFrp',
                         '!mRepairMode', '!mIsManagedProfile', 'mUserId == UserHandle.myUserId()',
                         'mEffectiveUserId == mUserId', 'mForgotButton == null',
                         'mCancelButton.getVisibility() != View.VISIBLE', 'emergency == null',
                         'mTakuConfirm.detach()'):
                self.assertIn(rule, hook, name)
            for forbidden in ('LockscreenCredential', 'verifyCredential', 'checkCredential', 'Log.'):
                self.assertNotIn(forbidden, hook, name)
        password = added('ConfirmLockPassword.java')
        self.assertIn('this::handleNext', password)
        self.assertIn('mTakuConfirm.checking(true)', password)
        self.assertIn('mTakuConfirm.checking(false)', password)
        self.assertIn('mTakuConfirm.inputEnabled(shouldEnableInput)', password)
        self.assertIn('!isPatternInputClickSupported()', added('ConfirmLockPattern.java'))
        confirm = (JAVA / 'TakuConfirmUi.java').read_text()
        for forbidden in ('setResult(', 'finish()', 'LockPatternChecker', 'getLockoutEndTime',
                          'reportFailedAttempt', 'setText(s', 'toString()'):
            self.assertNotIn(forbidden, confirm)
        self.assertIn('error.addTextChangedListener(mErrorWatcher)', confirm)
        self.assertIn('mNativeError.removeTextChangedListener(mErrorWatcher)', confirm)
        gate = (JAVA / 'TakuCredentialGate.java').read_text()
        self.assertIn('ConfirmLockPassword.InternalActivity.class.getName()', gate)
        self.assertIn('TakuFingerprintGate.setupCaller(source)', gate)
        self.assertIn('TakuCredentialUi.backdrop(this);', added('SetupChooseLockGeneric.java'))
        trampoline = gate[gate.index('static boolean trampoline('):gate.index('static void markConfirm(')]
        for rule in ('trustedPicker(host)', 'PASSWORD_TYPE_KEY', 'StorageManager.isFileEncrypted()'):
            self.assertIn(rule, trampoline)

    def test_pattern_size_caller_and_user_scope(self):
        # Run the entire production gate against host doubles for Android's identity and
        # per-user state. Only the imports change so the JVM can resolve the doubles.
        with tempfile.TemporaryDirectory() as d:
            gate = Path(d) / 'TakuCredentialGate.java'
            gate.write_text(re.sub(r'^import (?:android|com\.android\.settings\.biometrics)\.[\w.]+;$', '',
                                   (JAVA / gate.name).read_text(), flags=re.M))
            harness = ROOT / 'tests/fixtures/credential-setup/PatternSizeGateTest.java'
            subprocess.run(['javac', '--release', '17', '-d', d, gate, harness], check=True)
            subprocess.run(['java', '-ea', '-cp', d, 'com.android.settings.password.PatternSizeGateTest'],
                           check=True)

    def test_scoped_generation_and_conflict_handling(self):
        with tempfile.TemporaryDirectory() as d:
            folder = Path(d).resolve()
            def write(path, data):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(data)
            generator = 'system/credential-setup/update-patch.py'
            for name in (LAYER, 'image/settings-layer.py', 'image/manifests/platform.xml',
                         generator, 'system/fingerprint-enrollment/update-patch.py'):
                write(folder / name, (ROOT / name).read_bytes())
            generate = runpy.run_path(str(folder / generator))['generate']
            adapter = runpy.run_path(str(folder / LAYER))['adapter']
            for name in (PACKAGE + 'TakuCredentialUi.java', 'res/values/taku_pattern.xml',
                         'res/values/taku_password.xml'):
                write(folder / adapter['SOURCES'] / name, name.encode())
            before, after = folder / 'before', folder / 'after'
            root, results = folder / 'src', folder / 'results'
            settings = root / adapter['REPOSITORY']
            file = PACKAGE + 'ChooseLockPattern.java'
            for path in (settings, before, after):
                write(path / file, b'original\n')
            write(after / file, b'new\n')
            generate(before, after)
            generate(before, after, check=True)
            apply = adapter['apply']
            def metadata(repo, *args):
                self.assertEqual(repo, settings)
                if args == ('rev-parse', 'HEAD'):
                    return adapter['REVISION'].encode()
                self.assertEqual(args, ('cat-file', 'blob', 'HEAD:' + file))
                return b'original\n'
            apply.__globals__['git'] = metadata
            with self.assertRaisesRegex(ValueError, 'not integrated'):
                apply(root, results, verify_only=True)
            report = apply(root, results)
            self.assertEqual(report.name, 'credential-setup-integration.json')
            self.assertFalse(json.loads(report.read_text())['settingsCompiled'])
            self.assertEqual((settings / file).read_bytes(), b'new\n')
            apply(root, results, verify_only=True)
            write(settings / file, b'local edit\n')
            with self.assertRaisesRegex(ValueError, 'preserving local edit'):
                apply(root, results)
            self.assertEqual((settings / file).read_bytes(), b'local edit\n')
            write(before / 'AndroidManifest.xml', b'original\n')
            write(after / 'AndroidManifest.xml', b'changed\n')
            with self.assertRaisesRegex(ValueError, 'out-of-scope'):
                generate(before, after)


if __name__ == '__main__':
    unittest.main()
