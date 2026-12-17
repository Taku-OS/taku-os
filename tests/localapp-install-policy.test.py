#!/usr/bin/env python3
"""Exercise both framework edits and the command-line check without network access."""
import hashlib
import importlib.util
import runpy
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('localapp_policy', ROOT / 'image/apply-localapp-install-policy.py')
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)

# Short source excerpts retain the actual pinned insertion points. Only their whole-file digests differ.
SOURCES = {
    policy.TARGET: b"""        final PackageManagerInternal pmi = LocalServices.getService(PackageManagerInternal.class);
        final PackageStateInternal existingPkgSetting = pmi.getPackageStateInternal(mPackageName);

        if (!isInstallationAllowed(existingPkgSetting)) {
""",
    policy.EXISTING: b"""        final int callingUid = Binder.getCallingUid();
        if (mContext.checkCallingOrSelfPermission(android.Manifest.permission.INSTALL_PACKAGES)
                != PackageManager.PERMISSION_GRANTED
""",
}


class LocalAppInstallPolicyTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.args = ['--source-root', str(self.root)]
        for name, source in SOURCES.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(source)
        self.lock_excerpts(SOURCES)

    def lock_excerpts(self, sources):
        locks = [(name, hashlib.sha256(sources[name]).hexdigest(), anchor, guard)
                 for name, _, anchor, guard in policy.PATCHES]
        override = patch.object(policy, 'PATCHES', locks)
        override.start()
        self.addCleanup(override.stop)

    def contents(self):
        return {name: (self.root / name).read_bytes() for name in SOURCES}

    def test_install_boundary_is_documented_at_each_entry_point(self):
        for path in ('AGENTS.md', 'tooling/app-kit/README.md',
                     'system/assistant/assets/skills/taku-open-access/references/device.md',
                     'system/assistant/assets/skills/taku-app-development/references/native.md'):
            with self.subTest(path=path):
                contract = (ROOT / path).read_text()
                for term in ('UID 1000', 'UID 0', 'UID 2000', 'Untrusted installer caller', 'exits 1',
                             'INSTALL_FAILED_VERIFICATION_FAILURE: Local apps require the system local app installer'):
                    self.assertIn(term, contract)

    def test_image_integration_includes_policy(self):
        self.assertIn('apply-localapp-install-policy.py',
                      runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES'])

    def test_apply_then_reapply_and_check_without_writes(self):
        with self.assertRaisesRegex(ValueError, 'Missing local app namespace guard'):
            policy.main([*self.args, '--check'])
        self.assertEqual(self.contents(), SOURCES)
        policy.main(self.args)
        expected = {name: SOURCES[name].replace(anchor.encode(), (guard + anchor).encode())
                    for name, _, anchor, guard in policy.PATCHES}
        self.assertEqual(self.contents(), expected)
        with patch.object(Path, 'write_bytes', side_effect=AssertionError('Unexpected write')):
            policy.main(self.args)
            policy.main([*self.args, '--check'])

    def test_check_requires_both_guards(self):
        policy.main(self.args)
        (self.root / policy.EXISTING).write_bytes(SOURCES[policy.EXISTING])
        before = self.contents()
        with self.assertRaisesRegex(ValueError, 'Missing local app namespace guard'):
            policy.main([*self.args, '--check'])
        self.assertEqual(self.contents(), before)

    def test_source_or_guard_drift_rejects_both_files_without_writing(self):
        name = policy.EXISTING
        source = SOURCES[name]
        for bad in (source + b'// drift', source.replace(b'\n', b'\r\n'),
                    policy.EXISTING_GUARD.encode() + source,
                    source.replace(policy.EXISTING_ANCHOR.encode(),
                                   (policy.EXISTING_GUARD * 2 + policy.EXISTING_ANCHOR).encode())):
            with self.subTest(source=bad):
                (self.root / name).write_bytes(bad)
                before = self.contents()
                for mode in ([], ['--check']):
                    with self.assertRaisesRegex(ValueError, 'Unexpected package manager source'):
                        policy.main([*self.args, *mode])
                    self.assertEqual(self.contents(), before)

    def test_missing_or_duplicate_anchor_rejected_even_with_matching_digest(self):
        name = policy.EXISTING
        anchor = policy.EXISTING_ANCHOR.encode()
        for replacement in (b'', anchor + b'\n' + anchor):
            with self.subTest(replacement=replacement):
                data = SOURCES[name].replace(anchor, replacement)
                (self.root / name).write_bytes(data)
                self.lock_excerpts({**SOURCES, name: data})
                before = self.contents()
                with self.assertRaisesRegex(ValueError, 'Unexpected package manager source'):
                    policy.main(self.args)
                self.assertEqual(self.contents(), before)


if __name__ == '__main__':
    unittest.main()
