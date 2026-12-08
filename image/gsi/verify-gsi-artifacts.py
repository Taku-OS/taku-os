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
import os
import pathlib
import re
import runpy
import stat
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
# Public ro.product.* identity must come from the device: vendor TEEs such
# as TrustKernel license the device by brand/model and refuse a generic GSI name.
SOURCE_ORDER_KEY = 'ro.product.property_source_order'
SOURCE_ORDER = 'odm,vendor,product,system_ext,system'
# APEX directories inside the merged system tree; a GSI must not ship .capex files.
APEX_DIRS = ('system/apex', 'system/system_ext/apex', 'system/product/apex')
APEX_ZIP_MAGIC = b'PK\x03\x04'
IMPORT_LINE = re.compile(r'^import(?:\s|$)')
TRUTHY_BOOL_PROPS = ('true', '1', 'y', 'yes', 'on')
MAX_SYMLINK_HOPS = 40


class GsiViolation(Exception):
    pass


def require(condition, message):
    if not condition:
        raise GsiViolation(message)


def resolve_in_system_file(system, path, display=None):
    """Resolve a regular file or in-image symlink strictly inside system/."""
    label = display or str(path)
    try:
        rel_parts = list(path.relative_to(system).parts)
    except ValueError:
        raise GsiViolation('Path is outside merged system tree: ' + label)
    require(bool(rel_parts), 'Not a regular file: ' + label)
    current = []
    hops = 0
    while rel_parts:
        seg = rel_parts.pop(0)
        if seg in ('', '.'):
            continue
        if seg == '..':
            require(bool(current), 'Symlink escapes merged system tree: ' + label)
            current.pop()
            continue
        candidate = system.joinpath(*current, seg)
        try:
            st = os.lstat(candidate)
        except FileNotFoundError:
            raise GsiViolation('Missing or dangling path in merged system tree: ' + label)
        if stat.S_ISLNK(st.st_mode):
            hops += 1
            require(hops <= MAX_SYMLINK_HOPS, 'Symlink loop in merged system tree: ' + label)
            target = os.readlink(candidate)
            if target.startswith('/'):
                tparts = pathlib.PurePosixPath(target).parts
                require(len(tparts) > 2 and tparts[0] == '/',
                        'Symlink points outside merged system tree: %s -> %s' % (label, target))
                if tparts[1] in ROOT_LINKS:
                    new_parts = [tparts[1], *tparts[2:]]
                elif tparts[1] == 'system':
                    new_parts = list(tparts[2:])
                else:
                    raise GsiViolation('Symlink points outside merged system tree: %s -> %s' % (label, target))
                current = []
                rel_parts = new_parts + rel_parts
            else:
                rel_parts = list(pathlib.PurePosixPath(target).parts) + rel_parts
        elif rel_parts:
            require(stat.S_ISDIR(st.st_mode), 'Non-directory component in path: ' + label)
            current.append(seg)
        else:
            require(stat.S_ISREG(st.st_mode), 'Not a regular file: ' + label)
            return candidate, st
    raise GsiViolation('Not a regular file: ' + label)


def parse_property_file(path, rel):
    """Yield (line_no, raw_key, normalized_key, is_conditional, value) and reject imports."""
    entries = []
    for number, line in enumerate(path.read_text(errors='replace').splitlines(), 1):
        stripped = line.lstrip()
        if not stripped or stripped.startswith('#'):
            continue
        if IMPORT_LINE.match(stripped):
            raise GsiViolation('Unsupported property import in system/%s:%d: %s' % (rel, number, stripped))
        if '=' not in stripped:
            continue
        raw_key, value = (part.strip() for part in stripped.split('=', 1))
        is_conditional = raw_key.endswith('?')
        normalized_key = raw_key.rstrip('?').strip()
        entries.append((number, raw_key, normalized_key, is_conditional, value))
    return entries


def read_properties(path, system=None):
    require(path.exists() or path.is_symlink(), 'Missing build properties: ' + str(path))
    if system is not None:
        rel = path.relative_to(system).as_posix()
        resolved, _ = resolve_in_system_file(system, path, display='system/' + rel)
    else:
        require(path.is_file(), 'Missing build properties: ' + str(path))
        rel = path.name
        resolved = path
    values = {}
    for _, raw_key, _, is_conditional, value in parse_property_file(resolved, rel):
        # init treats key?=value as property name "key?", not "key": unresolved ?=
        # must never satisfy required positive property checks.
        if not is_conditional:
            # init keeps the first value of a read-only property.
            values.setdefault(raw_key, value)
    return values


# Every occurrence counts: init keeps the first value of a read-only ro.* property and
# loads system/build.prop and prop.default before system_ext, so a stray value in any
# file can win. Same rule as image/release_variant.py verify_target_files.
SECURITY_PROPERTIES = {'ro.debuggable': '1', 'ro.adb.secure': '1', 'ro.secure': '1', 'ro.force.debuggable': '0'}
REQUIRED_SECURITY = {'ro.debuggable': 'build.prop', 'ro.secure': None, 'ro.adb.secure': 'system_ext/etc/build.prop'}
PROPERTY_FILE = re.compile(r'(^|/)(build\.prop|default\.prop|prop\.default)$')


def iter_property_entries(system):
    """All parsed entries across every property file under system/."""
    entries = []
    for path in sorted(p for p in system.rglob('*') if PROPERTY_FILE.search(p.name)):
        rel = path.relative_to(system).as_posix()
        resolved, _ = resolve_in_system_file(system, path, display='system/' + rel)
        for number, raw_key, normalized_key, is_conditional, value in parse_property_file(resolved, rel):
            entries.append((rel, number, raw_key, normalized_key, is_conditional, value))
    return entries


def security_properties(system, entries=None):
    """Check each managed security property in every property file under system/."""
    if entries is None:
        entries = iter_property_entries(system)
    found = {}
    for rel, number, _, key, is_conditional, value in entries:
        if key in SECURITY_PROPERTIES:
            require(value == SECURITY_PROPERTIES[key], '%s=%s in system/%s:%d (expected %s)'
                    % (key, value, rel, number, SECURITY_PROPERTIES[key]))
            require(not is_conditional, '%s uses unresolved ?= in system/%s:%d' % (key, rel, number))
            found.setdefault(key, []).append(rel)
    for key, where in REQUIRED_SECURITY.items():
        require(key in found and (where is None or where in found[key]),
                'Missing %s%s' % (key, '' if where is None else ' in system/' + where))
    return {key: sorted(set(files)) for key, files in sorted(found.items())}


def property_values(system, key, entries=None):
    """Every value of key across the property files under system/, as (file, value)."""
    if entries is None:
        entries = iter_property_entries(system)
    return [(rel, value) for rel, _, _, norm, _, value in entries if norm == key]


def product_identity_source(system, entries=None):
    """ro.product.* derives from odm/vendor first, set once in the product partition."""
    if entries is None:
        entries = iter_property_entries(system)
    source_entries = [item for item in entries if item[3] == SOURCE_ORDER_KEY]
    for rel, number, _, _, is_conditional, _ in source_entries:
        require(not is_conditional, '%s uses unresolved ?= in system/%s:%d' % (SOURCE_ORDER_KEY, rel, number))
    values = [(rel, value) for rel, _, _, _, _, value in source_entries]
    require(values == [('product/etc/build.prop', SOURCE_ORDER)],
            '%s must be set once to %s in system/product/etc/build.prop, found %s'
            % (SOURCE_ORDER_KEY, SOURCE_ORDER, values or 'nothing'))
    for name in ('brand', 'device', 'manufacturer', 'model', 'name'):
        explicit = property_values(system, 'ro.product.' + name, entries)
        require(not explicit, 'ro.product.%s is set explicitly in %s; it must derive from the device'
                % (name, ', '.join(sorted({f for f, _ in explicit}))))
    return SOURCE_ORDER


def uncompressed_apexes(product, entries=None):
    """Every APEX must mount before /data is usable: no .capex, no compressed_apex flag."""
    system = product / 'system'
    apexes, compressed = [], []
    for rel in APEX_DIRS:
        root = product / rel
        if root.is_symlink():
            raise GsiViolation('APEX directory must not be a symlink: ' + rel)
        if not root.exists():
            continue
        require(root.is_dir(), 'APEX directory is not a directory: ' + rel)
        for capex in sorted(root.rglob('*.capex')):
            compressed.append(capex.relative_to(product).as_posix())
        for path in sorted(root.iterdir()):
            if path.suffix == '.capex':
                compressed.append(path.relative_to(product).as_posix())
            elif path.suffix == '.apex':
                display = path.relative_to(product).as_posix()
                resolved, st = resolve_in_system_file(system, path, display=display)
                require(resolved.suffix != '.capex', 'APEX symlink targets compressed APEX: %s -> %s'
                        % (display, resolved.relative_to(product).as_posix()))
                require(st.st_size > 0, 'Empty APEX file: ' + display)
                with open(resolved, 'rb') as stream:
                    head = stream.read(len(APEX_ZIP_MAGIC))
                require(head == APEX_ZIP_MAGIC, 'Invalid APEX payload (expected ZIP header): ' + display)
                apexes.append(display)
    require(not compressed, 'GSI ships compressed APEXes (need /data to mount): '
            + ', '.join(sorted(set(compressed))[:10]))
    flags = sorted({f for f, v in property_values(system, 'apexd.config.compressed_apex', entries)
                    if v.lower() in TRUTHY_BOOL_PROPS})
    require(not flags, 'apexd.config.compressed_apex=true in system/' + ', system/'.join(flags))
    require('system/apex/com.android.tethering.apex' in apexes,
            'Missing system/apex/com.android.tethering.apex (provides netbpfload)')
    return apexes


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

    system_props = read_properties(system / 'build.prop', system)
    ext_props = read_properties(system / 'system_ext/etc/build.prop', system)
    product_props = read_properties(system / 'product/etc/build.prop', system)
    require(product_props.get('ro.product.product.name') == PRODUCT_NAME, 'Wrong GSI product name')
    require(product_props.get('ro.product.product.device') == DEVICE, 'Wrong GSI device')
    require(ext_props.get('ro.taku.image.target') == 'gsi', 'GSI is not marked ro.taku.image.target=gsi')
    require(ext_props.get('lineage.updater.uri') == NO_OTA_URI, 'GSI must not consume a real OTA feed')
    entries = iter_property_entries(system)
    security = security_properties(system, entries)
    for _, _, _, norm, _, val in entries:
        if norm == 'ro.taku.image.distribution':
            require(val != 'internal-test-only',
                    'Vanilla GSI carries the internal-test-only distribution marker')
    google = sorted(p.relative_to(product).as_posix() for p in system.rglob('*')
                    if any(marker in p.name for marker in GOOGLE_MARKERS))
    require(not google, 'Vanilla GSI contains Google/internal payload: ' + ', '.join(google[:10]))
    identity_source = product_identity_source(system, entries)
    apexes = uncompressed_apexes(product, entries)

    report = {'schema': 'taku.gsi-verification/1', 'product': PRODUCT_NAME, 'device': DEVICE,
              'layout': 'merged-system', 'systemImageBytes': system_image.stat().st_size,
              'properties': {'ro.debuggable': '1', 'ro.adb.secure': '1', 'lineage.updater.uri': NO_OTA_URI},
              'securityProperties': security,
              'productPropertySourceOrder': identity_source, 'apexCount': len(apexes),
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
