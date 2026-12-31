#!/usr/bin/env python3
"""Apply or verify the complete, hardware-independent Taku framework patch set.

Each patch owns its pinned-source/hash checks and idempotence. Device setup,
kernel/vendor work, carrier defaults and OTA integration belong to device packs.
"""
import argparse
from pathlib import Path
import runpy

IMAGE = Path(__file__).resolve().parents[1]
# Lock screen changes layer on Island's SystemUI manifest. Keep this order for
# fresh, incremental and verify-only builds alike. Each entry pairs a Core patch
# script with every AOSP subrepo it modifies so Nightly OverlayFS resets stay in
# lockstep with Core integration.
PATCH_SPECS = (
    ('apply-home-policy.py', ('frameworks/base', 'packages/modules/Permission')),
    ('apply-trust-onboarding.py', ('lineage-sdk',)),
    ('apply-launcher-patches.py', ('packages/apps/Launcher3',)),
    ('apply-recents-patches.py', ('packages/apps/Launcher3',)),
    ('apply-display-audio-patch.py', ('frameworks/base',)),
    ('apply-display-power-patch.py', ('frameworks/base',)),
    ('apply-system-uid-cli-patch.py', ('frameworks/base',)),
    ('apply-bash-getcwd-patch.py', ('external/bash',)),
    ('apply-localapp-install-policy.py', ('frameworks/base',)),
    ('apply-island-patches.py', ('frameworks/base',)),
    ('apply-lockscreen-patches.py', ('frameworks/base',)),
    ('apply-deskclock-patch.py', ('packages/apps/DeskClock',)),
    ('apply-jelly-selection.py', ('packages/apps/Jelly',)),
    ('apply-fingerprint-enrollment.py', ('packages/apps/Settings',)),
    ('apply-face-enrollment.py', ('packages/apps/Settings',)),
    ('apply-credential-setup.py', ('packages/apps/Settings',)),
    ('apply-seedvault-setup.py', ('packages/apps/Seedvault',)),
    ('apply-emergency-dialer.py', ('packages/services/Telephony',)),
    ('apply-emergency-incall.py', ('packages/apps/Dialer',)),
    ('apply-recovery-branding.py', ('bootable/recovery',)),
)
PATCHES = tuple(name for name, _ in PATCH_SPECS)
CORE_PATCHED_REPOS = tuple(dict.fromkeys(repo for _, repos in PATCH_SPECS for repo in repos))


def integrate(source_root, results_dir, verify_only=False):
    # A current Core snapshot is complete. Missing patches must fail closed;
    # historical narrow snapshots continue using their frozen controllers.
    for name in PATCHES:
        if not (IMAGE / name).is_file():
            raise ValueError(f'Missing required Core patch: {name}')
    for name in PATCHES:
        patch = runpy.run_path(str(IMAGE / name))
        patch['apply'](Path(source_root), Path(results_dir), verify_only=verify_only)
        print(f'{name}: verified' if verify_only else f'{name}: integrated')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', required=True, type=Path)
    parser.add_argument('--results-dir', required=True, type=Path)
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    integrate(args.source_root, args.results_dir, args.verify_only)
