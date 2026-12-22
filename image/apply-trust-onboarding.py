# SPDX-License-Identifier: Apache-2.0
"""Keep Discover Trust in the shade without interrupting the first Taku Home card."""
import hashlib
from pathlib import Path

# LineageOS 24 lineage-sdk at 87e98fe90bb3c8449438f599783288b769aa5bef.
TARGET = 'lineage-sdk/lineage/lib/main/java/org/lineageos/platform/internal/TrustInterfaceService.java'
SOURCE = 'b353deff7f3f429073c153cfc96d90bc26dbbfc6aa08c1f370ff34b851639ade'
NOTIFY = b'        mNotificationManager.notify(ONBOARDING_NOTIFCATION_ID, notification.build());'
# The introduction shares a HIGH channel with security warnings. Silence only the
# introduction itself, including when Trust re-posts it after a locale change.
SILENT = b'        notification.setSilent(true);\n' + NOTIFY


def apply(source_root, results_dir, verify_only=False):
    path = Path(source_root) / TARGET
    if path.resolve() != Path(source_root).resolve() / TARGET:
        raise ValueError('Unexpected Trust service symlink')
    source = path.read_bytes()
    original = source.replace(SILENT, NOTIFY, 1)
    if original.count(NOTIFY) != 1 or hashlib.sha256(original).hexdigest() != SOURCE:
        raise ValueError('Unexpected Trust service source')
    if source == original:
        if verify_only:
            raise ValueError('Trust onboarding is not silent')
        path.write_bytes(original.replace(NOTIFY, SILENT))
