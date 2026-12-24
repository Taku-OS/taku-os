#!/usr/bin/env python3
"""Pixel 9 (tokay) device layer of the artifact gate.

Owns what only this device defines: product/vendor identity, the Pixel A/B
partition set, OTA pre-device, and the device-only Taku prebuilts installed by
image/taku.mk. Core checks live in image/core/verify-core-artifacts.py;
image/verify-artifacts.py runs both layers for a full tokay build.
"""
import argparse
import json
import pathlib
import runpy
import sys
import zipfile

DEVICE = 'tokay'
CORE = pathlib.Path(__file__).resolve().parents[3] / 'image/core/verify-core-artifacts.py'
REQUIRED_IMAGES = ('boot', 'init_boot', 'vendor_boot', 'vendor_kernel_boot', 'dtbo', 'pvmfw',
                   'system', 'system_ext', 'product', 'vendor', 'vendor_dlkm', 'system_dlkm', 'vbmeta')
# Tokay has no recovery partition: recovery, with its OTA trust store, boots from the vendor_boot ramdisk.
RECOVERY_TRUST_IMAGES = ('vendor_boot',)
# image/devices/tokay/board_config.py clears these; release signing trusts only releasekey.
EXTRA_TRUST_KEY_FIELDS = ('extra_recovery_keys', 'extra_ota_keys')
# Device-only Taku prebuilts (TAKU_PREINSTALL_PERSONAL_PROXY in image/devices/tokay/product.mk).
DEVICE_PREBUILT_PATTERNS = (
    'SYSTEM_EXT/app/TakuPersonalProxy/*',
    'SYSTEM_EXT/lib64/taku-flclash/*',
    'SYSTEM_EXT/bin/taku-flclash/*',
)


def verify_identity(system, product_props, vendor):
    # Lineage's reusable system partition identifies itself as generic. Device
    # identity is defined by the product/vendor partitions and OTA pre-device.
    if (system.get('ro.product.system.device') not in ('generic', DEVICE)
            or product_props.get('ro.product.product.device') != DEVICE
            or vendor.get('ro.product.vendor.device') != DEVICE):
        raise SystemExit('Wrong target device')


def verify_images(names):
    missing = ['IMAGES/' + p + '.img' for p in REQUIRED_IMAGES if 'IMAGES/' + p + '.img' not in names]
    if missing:
        raise SystemExit('Missing images: ' + str(missing))


def verify_ota_metadata(metadata):
    if metadata.get('pre-device') != DEVICE:
        raise SystemExit('Wrong OTA device')


def verify_recovery_trust(misc_info):
    declared = {field: misc_info.get(field, '').split() for field in EXTRA_TRUST_KEY_FIELDS}
    extra = {field: keys for field, keys in declared.items() if keys}
    if extra:
        raise SystemExit('Target-files declares extra OTA/recovery trust keys: '
                         + '; '.join(f'{field}={" ".join(keys)}' for field, keys in sorted(extra.items())))
    return {'extraRecoveryKeys': [], 'extraOtaKeys': []}


def verify_device_prebuilts(archive, names):
    import fnmatch
    core = runpy.run_path(str(CORE), run_name='tokay_device_core')
    entries = sorted(n for n in names if any(fnmatch.fnmatch(n, p) for p in DEVICE_PREBUILT_PATTERNS))
    native = core['native_report']((entry, archive.read(entry)) for entry in entries)
    if native['violations']:
        raise SystemExit('Device ARM64 ELF is not 16 KB page aligned:\n  ' + '\n  '.join(native['violations']))
    return {'scannedFiles': native['files'], 'arm64Elf': native['elf']}


def verify_archive(archive):
    names = set(archive.namelist())

    def properties(path):
        return dict(line.split('=', 1) for line in archive.read(path).decode().splitlines()
                    if '=' in line and not line.startswith('#'))
    verify_identity(properties('SYSTEM/build.prop'), properties('PRODUCT/etc/build.prop'),
                    properties('VENDOR/build.prop'))
    verify_images(names)
    recovery_trust = verify_recovery_trust(properties('META/misc_info.txt'))
    # image/apply-vendor-exclusions.py: Pixel's Quick Share extension crash-loops without certified Play services.
    excluded_vendor_apps = sorted(n for n in names if n.startswith('SYSTEM_EXT/priv-app/MoseyApp/'))
    if excluded_vendor_apps:
        raise SystemExit('Excluded vendor app is still installed: ' + str(excluded_vendor_apps))
    return {'schema': 'taku.device-verification/1', 'device': DEVICE, 'recoveryTrust': recovery_trust,
            'devicePrebuilts': verify_device_prebuilts(archive, names)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--target-files', type=pathlib.Path, required=True)
    parser.add_argument('--with-core', action='store_true', help='also run the Core gate')
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args(argv)
    with zipfile.ZipFile(args.target_files) as archive:
        report = verify_archive(archive)
        if args.with_core:
            core = runpy.run_path(str(CORE), run_name='tokay_device_core')
            try:
                report['core'] = core['verify_archive'](archive)
            except core['CoreViolation'] as error:
                raise SystemExit(str(error))
    text = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.write_text(text)
    sys.stdout.write(text)


if __name__ == '__main__':
    main()
