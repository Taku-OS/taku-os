#!/usr/bin/env python3
"""ARM64 emulator (taku_emu64a) device layer of the artifact gate.

Reads the unpacked product directory produced by image/emulator/build.sh and
runs the shared Core gate on it, so the emulator proves the same Core contract
as the phones. Only this layer may accept WITH_ADB_INSECURE development
properties; it never accepts a real OTA feed.
"""
import argparse
import json
import pathlib
import runpy
import sys

DEVICE = 'taku_emu64a'
CORE = pathlib.Path(__file__).resolve().parents[3] / 'image/core/verify-core-artifacts.py'
REQUIRED_IMAGES = ('system-qemu.img', 'vendor-qemu.img', 'ramdisk-qemu.img')
NO_OTA_URI = 'http://127.0.0.1:9/emulator-no-ota'


def read_properties(path):
    if not path.is_file():
        raise SystemExit('Missing emulator build properties: ' + str(path))
    return dict(line.split('=', 1) for line in path.read_text().splitlines()
                if '=' in line and not line.startswith('#'))


def verify_product(product, with_core=True, core_config=None, tryon_preinstall=False):
    product = pathlib.Path(product)
    product_props = read_properties(product / 'product/etc/build.prop')
    system_ext = product / 'system_ext/etc/build.prop'
    if not system_ext.is_file():
        system_ext = product / 'system/system_ext/etc/build.prop'
    ext_props = read_properties(system_ext)
    if product_props.get('ro.product.product.device') != DEVICE:
        raise SystemExit('Wrong emulator device')
    if ext_props.get('ro.taku.image.target') != 'emulator':
        raise SystemExit('Emulator image is not marked ro.taku.image.target=emulator')
    if ext_props.get('lineage.updater.uri') != NO_OTA_URI:
        raise SystemExit('Emulator image must not consume a real OTA feed')
    missing = [name for name in REQUIRED_IMAGES if not (product / name).is_file()]
    if missing:
        raise SystemExit('Missing emulator images: ' + str(missing))
    report = {'schema': 'taku.device-verification/1', 'device': DEVICE}
    if with_core:
        core = runpy.run_path(str(CORE), run_name='emu64a_device_core')
        try:
            report['core'] = core['verify_archive'](
                core['ProductTree'](product), core_config, tryon_preinstall=tryon_preinstall)
        except core['CoreViolation'] as error:
            raise SystemExit(str(error))
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--product', type=pathlib.Path, required=True)
    parser.add_argument('--tryon-preinstall', action='store_true')
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args(argv)
    text = json.dumps(verify_product(args.product, tryon_preinstall=args.tryon_preinstall), indent=2) + '\n'
    if args.output:
        args.output.write_text(text)
    sys.stdout.write(text)


if __name__ == '__main__':
    main()
