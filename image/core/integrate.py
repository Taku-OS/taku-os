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
# fresh, incremental and verify-only builds alike.
PATCHES = (
    'apply-home-policy.py',
    'apply-trust-onboarding.py',
    'apply-lineage-stats.py',
    'apply-launcher-patches.py',
    'apply-recents-patches.py',
    'apply-display-audio-patch.py',
    'apply-display-power-patch.py',
    'apply-system-uid-cli-patch.py',
    'apply-bash-getcwd-patch.py',
    'apply-localapp-install-policy.py',
    'apply-island-patches.py',
    'apply-lockscreen-patches.py',
    'apply-deskclock-patch.py',
    'apply-fingerprint-enrollment.py',
    'apply-face-enrollment.py',
    'apply-credential-setup.py',
    'apply-seedvault-setup.py',
    'apply-emergency-dialer.py',
    'apply-emergency-incall.py',
    'apply-recovery-branding.py',
)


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
