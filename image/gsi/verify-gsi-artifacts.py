#!/usr/bin/env python3
"""GSI (lineage_taku_gsi_arm64) device layer of the artifact gate.

Reads the product out directory produced by image/gsi/build.sh and checks what
is specific to a public Vanilla GSI: one merged system.img (system_ext and
product live below /system), identity and dev-preview properties, ADB
authentication, no OTA feed, no Google or internal-test payload, and that every
executable named by a Core init .rc file exists in the merged tree. It then runs
the shared Core gate (modules, platform signer, 16 KB ELF alignment, no
vendor/odm content) on the same tree.
"""
import argparse
import json
import pathlib
import re
import runpy
import subprocess
import sys

PRODUCT_NAME = 'lineage_taku_gsi_arm64'
DEVICE = 'generic_arm64'
CORE = pathlib.Path(__file__).resolve().parents[2] / 'image/core/verify-core-artifacts.py'
NO_OTA_URI = 'http://127.0.0.1:9/gsi-no-ota'
# A GSI ships the system partition only; these must not be separate images.
FORBIDDEN_IMAGES = ('system_ext.img', 'product.img', 'vendor.img', 'odm.img', 'boot.img', 'vendor_boot.img')
# Root symlinks that make /system_ext/... and /product/... resolve in the merged layout.
ROOT_LINKS = {'system_ext': '/system/system_ext', 'product': '/system/product'}
GOOGLE_MARKERS = ('GmsCore', 'Phonesky', 'GoogleServicesFramework', 'TakuGoogleAssistantOverlay',
                  'PrebuiltGmsCore', 'GoogleRestore', 'TakuInternal')
INIT_EXEC = re.compile(r'^\s*service\s+\S+\s+(/\S+)')
INIT_CLASSPATH = re.compile(r'^\s*setenv\s+CLASSPATH\s+(\S+)')


class GsiViolation(Exception):
    pass


def require(condition, message):
    if not condition:
        raise GsiViolation(message)


def read_properties(path):
    require(path.is_file(), 'Missing build properties: ' + str(path))
    values = {}
    for line in path.read_text(errors='replace').splitlines():
        if '=' in line and not line.lstrip().startswith('#'):
            key, value = line.split('=', 1)
            # init keeps the first value of a read-only property.
            values.setdefault(key.strip().removesuffix('?').strip(), value.strip())
    return values


# Every occurrence counts: init keeps the first value of a read-only ro.* property and
# loads system/build.prop and prop.default before system_ext, so a stray value in any
# file can win. Same rule as image/release_variant.py verify_target_files.
SECURITY_PROPERTIES = {'ro.debuggable': '1', 'ro.adb.secure': '1', 'ro.secure': '1', 'ro.force.debuggable': '0'}
REQUIRED_SECURITY = {'ro.debuggable': 'build.prop', 'ro.secure': None, 'ro.adb.secure': 'system_ext/etc/build.prop'}
PROPERTY_FILE = re.compile(r'(^|/)(build\.prop|default\.prop|prop\.default)$')


def security_properties(system):
    """Check each managed security property in every property file under system/."""
    found = {}
    for path in sorted(p for p in system.rglob('*') if p.is_file() and PROPERTY_FILE.search(p.name)):
        rel = path.relative_to(system).as_posix()
        for number, line in enumerate(path.read_text(errors='replace').splitlines(), 1):
            if '=' not in line or line.lstrip().startswith('#'):
                continue
            key, value = (part.strip() for part in line.split('=', 1))
            key = key.removesuffix('?').strip()
            if key in SECURITY_PROPERTIES:
                require(value == SECURITY_PROPERTIES[key], '%s=%s in system/%s:%d (expected %s)'
                        % (key, value, rel, number, SECURITY_PROPERTIES[key]))
                found.setdefault(key, []).append(rel)
    for key, where in REQUIRED_SECURITY.items():
        require(key in found and (where is None or where in found[key]),
                'Missing %s%s' % (key, '' if where is None else ' in system/' + where))
    return {key: sorted(set(files)) for key, files in sorted(found.items())}


def device_path(product, path):
    """Map an on-device absolute path onto the merged GSI product tree."""
    parts = pathlib.PurePosixPath(path).parts
    require(len(parts) > 2 and parts[0] == '/', 'Not an absolute device path: ' + path)
    if parts[1] in ROOT_LINKS:
        return product / 'system' / parts[1] / pathlib.PurePosixPath(*parts[2:])
    require(parts[1] == 'system', 'Core init file references a non-system path: ' + path)
    return product / 'system' / pathlib.PurePosixPath(*parts[2:])


def init_references(product):
    """Executables and CLASSPATH jars named by Taku init files, with their merged location."""
    found = []
    roots = [product / 'system/system_ext/etc/init', product / 'system/etc/init', product / 'system/product/etc/init']
    for root in roots:
        for rc in sorted(root.glob('*.rc')) if root.is_dir() else ():
            text = rc.read_text(errors='replace')
            if 'taku' not in rc.name and 'agentos' not in rc.name and '/system_ext/bin/taku' not in text:
                continue
            for number, line in enumerate(text.splitlines(), 1):
                paths = []
                match = INIT_EXEC.match(line)
                if match:
                    paths.append(match.group(1))
                match = INIT_CLASSPATH.match(line)
                if match:
                    paths.extend(p for p in match.group(1).split(':') if p)
                for path in paths:
                    target = device_path(product, path)
                    rel = rc.relative_to(product).as_posix()
                    require(target.is_file(), '%s:%d: %s does not exist in the merged GSI layout' % (rel, number, path))
                    found.append({'rc': rel, 'line': number, 'path': path})
    require(found, 'No Taku init services found in the GSI product tree')
    return found


def image_symlinks(system_image, debugfs):
    """Read the root symlinks inside a raw ext4 system.img with debugfs."""
    with open(system_image, 'rb') as stream:
        head = stream.read(1082)
    require(len(head) == 1082 and head[1080:1082] == b'\x53\xef',
            'Root symlink check needs the raw ext4 system image (see package-dsu.py --keep-raw)')
    links = {}
    for name, expected in ROOT_LINKS.items():
        result = subprocess.run([str(debugfs), '-R', 'stat /' + name, str(system_image)],
                                capture_output=True, text=True, check=False)
        match = re.search(r'Fast link dest:\s*"([^"]*)"', result.stdout)
        require(match, 'system.img has no /%s symlink' % name)
        require(match.group(1) == expected, '/%s -> %s (expected %s)' % (name, match.group(1), expected))
        links['/' + name] = match.group(1)
    return links


def verify_product(product, debugfs=None, raw_image=None, with_core=True, core_config=None):
    product = pathlib.Path(product)
    system = product / 'system'
    require((system / 'system_ext').is_dir() and not (system / 'system_ext').is_symlink(),
            'system_ext is not merged into system/system_ext')
    require((system / 'product').is_dir() and not (system / 'product').is_symlink(),
            'product is not merged into system/product')
    for name in ('system_ext', 'product'):
        stray = product / name
        require(not stray.is_dir() or not any(stray.iterdir()), 'Separate %s partition output in a GSI' % name)
    system_image = product / 'system.img'
    require(system_image.is_file(), 'Missing merged system.img')
    present = [name for name in FORBIDDEN_IMAGES if (product / name).is_file()]
    require(not present, 'GSI must ship system.img only, found: ' + ', '.join(present))

    system_props = read_properties(system / 'build.prop')
    ext_props = read_properties(system / 'system_ext/etc/build.prop')
    product_props = read_properties(system / 'product/etc/build.prop')
    require(product_props.get('ro.product.product.name') == PRODUCT_NAME, 'Wrong GSI product name')
    require(product_props.get('ro.product.product.device') == DEVICE, 'Wrong GSI device')
    require(ext_props.get('ro.taku.image.target') == 'gsi', 'GSI is not marked ro.taku.image.target=gsi')
    require(ext_props.get('lineage.updater.uri') == NO_OTA_URI, 'GSI must not consume a real OTA feed')
    security = security_properties(system)
    for props in (system_props, ext_props, product_props):
        require(props.get('ro.taku.image.distribution') != 'internal-test-only',
                'Vanilla GSI carries the internal-test-only distribution marker')
    google = sorted(p.relative_to(product).as_posix() for p in system.rglob('*')
                    if any(marker in p.name for marker in GOOGLE_MARKERS))
    require(not google, 'Vanilla GSI contains Google/internal payload: ' + ', '.join(google[:10]))

    report = {'schema': 'taku.gsi-verification/1', 'product': PRODUCT_NAME, 'device': DEVICE,
              'layout': 'merged-system', 'systemImageBytes': system_image.stat().st_size,
              'properties': {'ro.debuggable': '1', 'ro.adb.secure': '1', 'lineage.updater.uri': NO_OTA_URI},
              'securityProperties': security,
              'initReferences': init_references(product), 'deviceVerified': False}
    if debugfs:
        report['rootSymlinks'] = image_symlinks(raw_image or system_image, debugfs)
    if with_core:
        core = runpy.run_path(str(CORE), run_name='gsi_device_core')
        try:
            report['core'] = core['verify_archive'](core['ProductTree'](product), core_config)
        except core['CoreViolation'] as error:
            raise GsiViolation(str(error))
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--product', type=pathlib.Path, required=True)
    parser.add_argument('--debugfs', type=pathlib.Path, help='debugfs binary to read root symlinks in system.img')
    parser.add_argument('--raw-system-image', type=pathlib.Path,
                        help='raw system image for the symlink check (default: <product>/system.img)')
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args(argv)
    try:
        report = verify_product(args.product, args.debugfs, args.raw_system_image)
    except GsiViolation as error:
        raise SystemExit(str(error))
    text = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.write_text(text)
    sys.stdout.write(text)


if __name__ == '__main__':
    main()
