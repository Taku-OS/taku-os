# SPDX-License-Identifier: Apache-2.0
"""The Trust introduction is never posted; Trust's security warnings stay."""
import hashlib
import runpy
import tempfile
import unittest
from pathlib import Path

IMAGE = Path(__file__).resolve().parents[1] / 'image'
PATCH = 'apply-trust-onboarding.py'
# Exact upstream source from the current lineage-sdk pin. License in the fixture.
PINNED_SERVICE = Path(__file__).resolve().parent / 'fixtures/trust-onboarding/TrustInterfaceService.java'
SERVICE = b'''        mNotificationManager.notify(feature, notification.build());
        createNotificationChannelIfNeeded();
        mNotificationManager.notify(ONBOARDING_NOTIFCATION_ID, notification.build());
'''


class TrustOnboardingTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        module = runpy.run_path(str(IMAGE / PATCH))
        self.apply = module['apply']
        self.apply.__globals__['SOURCE'] = hashlib.sha256(SERVICE).hexdigest()
        self.path = self.root / module['TARGET']
        self.path.parent.mkdir(parents=True)
        self.path.write_bytes(SERVICE)

    def test_only_onboarding_is_removed(self):
        self.assertIn(PATCH, runpy.run_path(str(IMAGE / 'core/integrate.py'))['PATCHES'])
        with self.assertRaisesRegex(ValueError, 'still posted'):
            self.apply(self.root, None, verify_only=True)
        self.assertEqual(self.path.read_bytes(), SERVICE)
        self.apply(self.root, None)
        self.apply(self.root, None)
        self.apply(self.root, None, verify_only=True)
        patched = self.path.read_bytes()
        self.assertNotIn(b'notify(ONBOARDING', patched)
        self.assertIn(b'mNotificationManager.notify(feature, notification.build());', patched)
        self.assertIn(b'Discover Trust introduction is never posted', patched)

    def test_drift_and_duplicate_targets_are_not_overwritten(self):
        for changed in (SERVICE + b'// drift', SERVICE * 2, SERVICE.replace(b'feature', b'other')):
            self.path.write_bytes(changed)
            with self.assertRaisesRegex(ValueError, 'Unexpected Trust'):
                self.apply(self.root, None)
            self.assertEqual(self.path.read_bytes(), changed)

    def test_current_pin_already_has_no_onboarding(self):
        module = runpy.run_path(str(IMAGE / PATCH))
        apply = module['apply']
        source = PINNED_SERVICE.read_bytes()
        self.assertEqual(hashlib.sha256(source).hexdigest(), module['SOURCE_WITHOUT_ONBOARDING'])
        self.assertNotIn(b'ONBOARDING_NOTIFCATION_ID', source)
        warning = b'mNotificationManager.notify(feature, notification.build());'
        self.assertIn(warning, source)
        self.path.write_bytes(source)
        apply(self.root, None, verify_only=True)
        apply(self.root, None)
        apply(self.root, None)
        apply(self.root, None, verify_only=True)
        self.assertEqual(self.path.read_bytes(), source)

        changed = source.replace(warning, b'notification.setSilent(true); ' + warning)
        self.path.write_bytes(changed)
        for verify_only in (False, True):
            with self.assertRaisesRegex(ValueError, 'Unexpected Trust'):
                apply(self.root, None, verify_only=verify_only)
            self.assertEqual(self.path.read_bytes(), changed)


if __name__ == '__main__':
    unittest.main()
