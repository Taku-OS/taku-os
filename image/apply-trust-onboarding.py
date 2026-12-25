# SPDX-License-Identifier: Apache-2.0
"""Never post LineageOS's "Discover Trust" introduction notification.

The pinned lineage-sdk no longer has it, so on that source this is a verified no-op. An older
source that still posts it gets the notify call removed (not silenced): the introduction never
reaches the shade. Trust's security warnings (SELinux, public keys) are left untouched.
"""
import hashlib
from pathlib import Path

# LineageOS 24 lineage-sdk at 87e98fe90bb3c8449438f599783288b769aa5bef.
TARGET = 'lineage-sdk/lineage/lib/main/java/org/lineageos/platform/internal/TrustInterfaceService.java'
SOURCE = 'b353deff7f3f429073c153cfc96d90bc26dbbfc6aa08c1f370ff34b851639ade'
# LineageOS 24 lineage-sdk at 68ee4b71803d1d9174604ac2ecd58dd73a6d5457
# has removed the introduction entirely. Only accept that exact upstream source.
SOURCE_WITHOUT_ONBOARDING = '582940e4626e7dfcf5fccbb5d96826022e51f180d6000ad16ca8ac6bf81fe1ca'
NOTIFY = b'        mNotificationManager.notify(ONBOARDING_NOTIFCATION_ID, notification.build());'
# The introduction shares a channel with security warnings. Drop only the introduction's own
# notify call, including the re-post after a locale change (same line).
REMOVED = b'        // Taku: the Discover Trust introduction is never posted.'



def apply(source_root, results_dir, verify_only=False):
    path = Path(source_root) / TARGET
    if path.resolve() != Path(source_root).resolve() / TARGET:
        raise ValueError('Unexpected Trust service symlink')
    source = path.read_bytes()
    if hashlib.sha256(source).hexdigest() == SOURCE_WITHOUT_ONBOARDING:
        return
    original = source.replace(REMOVED, NOTIFY, 1)
    if original.count(NOTIFY) != 1 or hashlib.sha256(original).hexdigest() != SOURCE:
        raise ValueError('Unexpected Trust service source')
    if source == original:
        if verify_only:
            raise ValueError('Trust onboarding is still posted')
        path.write_bytes(original.replace(NOTIFY, REMOVED))
