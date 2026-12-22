# SPDX-License-Identifier: Apache-2.0
"""Only the Trust introduction should lose its heads-up alert."""
import hashlib
import runpy
import tempfile
import unittest
from pathlib import Path

IMAGE = Path(__file__).resolve().parents[1] / 'image'
PATCH = 'apply-trust-onboarding.py'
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

    def test_only_onboarding_is_silent(self):
        self.assertIn(PATCH, runpy.run_path(str(IMAGE / 'core/integrate.py'))['PATCHES'])
        with self.assertRaisesRegex(ValueError, 'not silent'):
            self.apply(self.root, None, verify_only=True)
        self.assertEqual(self.path.read_bytes(), SERVICE)
        self.apply(self.root, None)
        self.apply(self.root, None)
        self.apply(self.root, None, verify_only=True)
        self.assertEqual(self.path.read_bytes(), SERVICE.replace(
            b'        mNotificationManager.notify(ONBOARDING',
            b'        notification.setSilent(true);\n        mNotificationManager.notify(ONBOARDING'))

    def test_drift_and_duplicate_targets_are_not_overwritten(self):
        for changed in (SERVICE + b'// drift', SERVICE * 2, SERVICE.replace(b'feature', b'other')):
            self.path.write_bytes(changed)
            with self.assertRaisesRegex(ValueError, 'Unexpected Trust'):
                self.apply(self.root, None)
            self.assertEqual(self.path.read_bytes(), changed)


if __name__ == '__main__':
    unittest.main()
