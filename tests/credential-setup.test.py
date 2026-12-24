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
                                                   'SetupChooseLockGeneric', 'ChooseLockPatternSize')})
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
        self.assertIn('grid.setPathWidth(ui.dp(3))', source)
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

    def test_pattern_size_caller_and_user_scope(self):
        # Run the entire production gate against host doubles for Android's identity and
        # per-user state. Only the imports change so the JVM can resolve the doubles.
        with tempfile.TemporaryDirectory() as d:
            gate = Path(d) / 'TakuCredentialGate.java'
            gate.write_text(re.sub(r'^import android\.[\w.]+;$', '',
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
