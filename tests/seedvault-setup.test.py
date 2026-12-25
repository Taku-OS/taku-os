# SPDX-License-Identifier: Apache-2.0
"""Run the native Seedvault integration against a disposable Soong module fixture."""
import json
from pathlib import Path
import runpy
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'image/apply-seedvault-setup.py'
PACKAGE = 'app/src/main/java/com/stevesoltys/seedvault/'
HOOK = PACKAGE + 'restore/RestoreActivity.kt'
EXTRA = PACKAGE + 'ui/RestorePage.kt'
BEFORE = b'class RestoreActivity\n'
AFTER = b'class RestoreActivity : Activity()\n'
PATCH = (f'diff --git a/{HOOK} b/{HOOK}\n--- a/{HOOK}\n+++ b/{HOOK}\n@@ -1 +1 @@\n'.encode()
         + b'-' + BEFORE + b'+' + AFTER)


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class SeedvaultSetupTest(unittest.TestCase):
    def test_real_platform_pin_patch_and_all_inputs(self):
        script = runpy.run_path(str(ROOT / SCRIPT))
        manifest, _, files = script['load_contract']()
        hooks = [item['path'] for item in manifest['files']]
        self.assertIn(HOOK, hooks)
        # Setup cancel ends Android's queued restore through the transport.
        self.assertIn(PACKAGE + 'transport/restore/RestoreCoordinator.kt', hooks)
        # Setup restore enters the recovery code on a Taku page in Seedvault's own activity.
        self.assertIn(PACKAGE + 'ui/recoverycode/RecoveryCodeActivity.kt', hooks)
        self.assertIn(PACKAGE + 'ui/recoverycode/SetupRecoveryCodeFragment.kt', files)
        self.assertIn('Android.bp', manifest['protected'])
        self.assertIn('app/src/main/AndroidManifest.xml', manifest['protected'])
        self.assertIn('app/src/main/res/drawable-nodpi/taku_setup_sky.png', files)
        self.assertIn('app/src/main/java/org/agentos/design/TakuTheme.kt', files)
        self.assertIn(EXTRA, files)
        self.assertIn(b'editText.defaultFocusHighlightEnabled = false', files[EXTRA])
        self.assertTrue(all(name.startswith(('app/src/main/java/', 'app/src/main/res/')) for name in files))
        self.assertTrue(set(manifest['protected']).isdisjoint(files))

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        for name in (SCRIPT, 'image/manifests/platform.xml', 'system/seedvault/prepare.py'):
            write(self.root / name, (ROOT / name).read_bytes())
        self.script = script = runpy.run_path(str(self.root / SCRIPT))
        self.apply = script['apply']
        self.source = self.root / 'lineage'
        self.repo = self.source / script['REPOSITORY']
        self.results = self.root / 'results'
        self.revision = script['REVISION']
        self.manifest = script['MANIFEST']
        write(script['PATCH'], PATCH)
        prep = script['PREP']
        for folder in ('android/src', 'android/glass', 'generated/android/src', 'res', 'generated/android/res'):
            (prep['DESIGN'] / folder).mkdir(parents=True)
        write(prep['SKY'], b'background')
        write(prep['HERE'] / 'src/ui/RestorePage.kt', b'class RestorePage\n')
        write(prep['HERE'] / 'res/values/taku_restore.xml', b'<resources/>')
        write(self.repo / HOOK, BEFORE)
        for name in script['PROTECTED']:
            write(self.repo / name, name.encode())
        write(self.repo / 'unrelated', b'unrelated content')
        prep['SOURCE_DIGEST'] = prep['copy_tree'](self.repo, self.root / 'pristine')
        write(self.manifest, json.dumps(script['generate'](self.repo)).encode())

        def git(repo, *args, **kwargs):
            if args == ('rev-parse', 'HEAD'):
                self.assertEqual(repo, self.repo)
                return self.revision.encode()
            return script['git'](repo, *args, **kwargs)

        self.apply.__globals__['git'] = git

    def test_clean_incremental_and_verify_only(self):
        with self.assertRaisesRegex(ValueError, 'not integrated'):
            self.apply(self.source, self.results, verify_only=True)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        report = self.apply(self.source, self.results)
        self.assertEqual(report.name, 'seedvault-setup-integration.json')
        result = json.loads(report.read_text())
        self.assertTrue(result['sourcePatchVerified'])
        self.assertFalse(result['seedvaultCompiled'] or result['deviceVerified'])
        self.assertEqual((self.repo / HOOK).read_bytes(), AFTER)
        self.assertEqual((self.repo / EXTRA).read_bytes(), b'class RestorePage\n')
        for name in self.script['PROTECTED']:
            self.assertEqual((self.repo / name).read_bytes(), name.encode())
        self.assertEqual((self.repo / 'unrelated').read_bytes(), b'unrelated content')

        def times():
            return {p: p.stat().st_mtime_ns for p in self.repo.rglob('*') if p.is_file()}

        before = times()
        self.apply(self.source, self.results)
        self.apply(self.source, self.results, verify_only=True)
        self.assertEqual(before, times())

    def test_wrong_head_and_protected_drift_stop_before_writes(self):
        self.revision = '0' * 40
        with self.assertRaisesRegex(ValueError, 'HEAD'):
            self.apply(self.source, self.results)
        self.revision = self.script['REVISION']
        for name in self.script['PROTECTED']:
            write(self.repo / name, b'changed')
            with self.assertRaisesRegex(ValueError, 'protected input'):
                self.apply(self.source, self.results)
            write(self.repo / name, name.encode())
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        self.assertFalse((self.repo / EXTRA).exists())

    def test_conflicts_partial_edits_and_symlink_are_preserved(self):
        write(self.repo / EXTRA, b'local')
        with self.assertRaisesRegex(ValueError, 'conflicting'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / EXTRA).read_bytes(), b'local')
        write(self.repo / EXTRA, b'class RestorePage\n')
        with self.assertRaisesRegex(ValueError, 'partial'):
            self.apply(self.source, self.results)
        (self.repo / EXTRA).unlink()
        (self.repo / EXTRA).symlink_to(self.root / 'outside')
        with self.assertRaisesRegex(ValueError, 'symlink'):
            self.apply(self.source, self.results)
        self.assertFalse((self.root / 'outside').exists())
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        write(self.repo / HOOK, b'local')
        with self.assertRaisesRegex(ValueError, 'local edit'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), b'local')

    def test_input_drift_and_wrong_output_hash_stop_before_writes(self):
        for path in (self.script['PATCH'], self.script['PREP']['SKY'],
                     self.script['PREP']['HERE'] / 'src/ui/RestorePage.kt'):
            old = path.read_bytes()
            path.write_bytes(old + b'+changed\n')
            with self.assertRaisesRegex(ValueError, 'drift'):
                self.apply(self.source, self.results)
            path.write_bytes(old)
        manifest = json.loads(self.manifest.read_text())
        manifest['files'][0]['afterSha256'] = '0' * 64
        self.manifest.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, 'output differs'):
            self.apply(self.source, self.results)
        self.assertEqual((self.repo / HOOK).read_bytes(), BEFORE)
        self.assertFalse((self.repo / EXTRA).exists())

    def test_disallows_manifest_patch_and_out_of_scope_operations(self):
        transport = (PACKAGE + 'transport/ConfigurableBackupTransport.kt').encode()
        for data in (PATCH.replace(HOOK.encode(), b'Android.bp'), PATCH.replace(HOOK.encode(), transport),
                     PATCH + b'old mode 100644\nnew mode 100755\n'):
            write(self.script['PATCH'], data)
            with self.assertRaisesRegex(ValueError, 'unexpected patch'):
                self.apply(self.source, self.results)


if __name__ == '__main__':
    unittest.main()
