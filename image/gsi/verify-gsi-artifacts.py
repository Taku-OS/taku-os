#!/usr/bin/env python3
"""GSI (lineage_taku_gsi_arm64) device layer of the artifact gate.

Reads the product out directory produced by image/gsi/build.sh and checks what
is specific to a public Vanilla GSI: one merged system.img (system_ext and
product live below /system), device-derived public ro.product.* identity
(ro.product.property_source_order), uncompressed mountable APEX archives
(apex_manifest.pb with name + version > 0, stored apex_payload.img with a
supported filesystem signature, including com.android.tethering), dev-preview
and security properties, ADB authentication, no OTA feed, no Google or
internal-test payload, init-readable Core .rc files and in-image executables/
JARs, and (when debugfs is supplied) raw ext4 image parity for root symlinks,
property files and resolved APEX digests. It then runs the shared Core gate
(modules, platform signer, 16 KB ELF alignment, no vendor/odm content).
"""
import argparse
import hashlib
import json
import os
import pathlib
import re
import runpy
import stat
import subprocess
import sys
import tempfile
import zipfile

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
PIXEL_ONLY_PREFIXES = (
    'system/system_ext/priv-app/MoseyApp/',
    'system/system_ext/app/TakuPersonalProxy/',
    'system/system_ext/lib64/taku-flclash/',
    'system/system_ext/bin/taku-flclash/',
    'system/system_ext/framework/taku-camera-effect.apk',
    'system/system_ext/lib64/taku-camera-effect/',
    'system/system_ext/etc/taku-camera-effect/',
    'system/system_ext/etc/init/taku-camera-effect.rc',
)
INIT_EXEC = re.compile(r'^\s*service\s+\S+\s+(/\S+)')
INIT_RUN = re.compile(r'^\s*exec(?:_[a-z]+)?\b.*?--\s+(/\S+)')
INIT_CLASSPATH = re.compile(r'^\s*setenv\s+CLASSPATH\s+(\S+)')
# Public ro.product.* identity must come from the device: vendor TEEs such
# as TrustKernel license the device by brand/model and refuse a generic GSI name.
SOURCE_ORDER_KEY = 'ro.product.property_source_order'
SOURCE_ORDER = 'odm,vendor,product,system_ext,system'
# APEX directories inside the merged system tree; a GSI must not ship .capex files.
APEX_DIRS = ('system/apex', 'system/system_ext/apex', 'system/product/apex')
TETHERING_APEX = 'system/apex/com.android.tethering.apex'
TETHERING_APEX_PACKAGE = 'com.android.tethering'
APEX_ZIP_MAGIC = b'PK\x03\x04'
# Pinned apexd/apex_file.cpp kFsType filesystem signatures inside apex_payload.img.
APEX_FS_MAGICS = (
    ('f2fs', 1024, b'\x10\x20\xf5\xf2'),
    ('ext4', 1024 + 0x38, b'\x53\xef'),
    ('erofs', 1024, b'\xe2\xe1\xf5\xe0'),
)
APEX_FS_PROBE_BYTES = max(off + len(magic) for _, off, magic in APEX_FS_MAGICS)
# Canonical property files that Android init loads on normal boot (O_NOFOLLOW + mode checks).
CANONICAL_PROP_FILES = ('build.prop', 'system_ext/etc/build.prop', 'product/etc/build.prop')
OPTIONAL_INIT_PROP_FILES = ('default.prop', 'prop.default', 'etc/prop.default')
NORMAL_BOOT_PROP_FILES = frozenset(CANONICAL_PROP_FILES)
# Android android-base/properties.h ParseBool exact case-sensitive spellings.
TRUE_BOOL_PROPS = ('true', '1', 'y', 'yes', 'on')
FALSE_BOOL_PROPS = ('false', '0', 'n', 'no', 'off')
INIT_HSPACE = ' \t'
UNSUPPORTED_LINE_SEPS = ('\r', '\x0b', '\x0c', '\x85', '\u2028', '\u2029')
MAX_SYMLINK_HOPS = 40

# Android init loads build.prop files in partition order and overrides earlier
# entries with later assignments, so every occurrence across all property files
# must agree with the expected value. Same rule as image/release_variant.py.
SECURITY_PROPERTIES = {'ro.debuggable': '1', 'ro.adb.secure': '1', 'ro.secure': '1', 'ro.force.debuggable': '0'}
REQUIRED_SECURITY = {'ro.debuggable': 'build.prop', 'ro.secure': None, 'ro.adb.secure': 'system_ext/etc/build.prop'}
REQUIRED_GSI_PROPERTIES = {
    'ro.product.product.name': (PRODUCT_NAME, 'product/etc/build.prop', 'Wrong GSI product name'),
    'ro.product.product.device': (DEVICE, 'product/etc/build.prop', 'Wrong GSI device'),
    'ro.taku.image.target': ('gsi', 'system_ext/etc/build.prop', 'GSI is not marked ro.taku.image.target=gsi'),
    'lineage.updater.uri': (NO_OTA_URI, 'system_ext/etc/build.prop', 'GSI must not consume a real OTA feed'),
}
PROPERTY_FILE = re.compile(r'(^|/)(build\.prop|default\.prop|prop\.default)$')


class GsiViolation(Exception):
    pass


def require(condition, message):
    if not condition:
        raise GsiViolation(message)


def walk_tree(root):
    """Yield every path under root (sorted, no symlink recursion), failing on unreadable dirs."""
    root = pathlib.Path(root)
    if not root.exists():
        return

    def on_error(err):
        raise GsiViolation('Unreadable directory in merged system tree: %s (%s)' % (err.filename, err.strerror))

    try:
        os.listdir(root)
    except OSError as err:
        raise GsiViolation('Unreadable directory in merged system tree: %s (%s)' % (root, err.strerror))

    for dirpath, dirnames, filenames in os.walk(root, topdown=True, onerror=on_error, followlinks=False):
        dirnames.sort()
        filenames.sort()
        base = pathlib.Path(dirpath)
        for name in sorted(dirnames + filenames):
            yield base / name


def _map_device_absolute_link(target, label):
    tparts = pathlib.PurePosixPath(target).parts
    require(len(tparts) >= 2 and tparts[0] == '/',
            'Symlink points outside merged system tree: %s -> %s' % (label, target))
    if tparts[1] in ROOT_LINKS:
        return [tparts[1], *tparts[2:]]
    if tparts[1] == 'system':
        return list(tparts[2:])
    raise GsiViolation('Symlink points outside merged system tree: %s -> %s' % (label, target))


def resolve_in_system_file(system, path, display=None, missing_message=None):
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
            if hops == 0 and missing_message:
                raise GsiViolation(missing_message)
            raise GsiViolation('Missing or dangling path in merged system tree: ' + label)
        except OSError as err:
            raise GsiViolation('Unreadable path in merged system tree: %s (%s)' % (label, err.strerror))
        if stat.S_ISLNK(st.st_mode):
            hops += 1
            require(hops <= MAX_SYMLINK_HOPS, 'Symlink loop in merged system tree: ' + label)
            try:
                target = os.readlink(candidate)
            except OSError as err:
                raise GsiViolation('Unreadable symlink in merged system tree: %s (%s)' % (label, err.strerror))
            if target.startswith('/'):
                current = []
                rel_parts = _map_device_absolute_link(target, label) + rel_parts
            else:
                rel_parts = list(pathlib.PurePosixPath(target).parts) + rel_parts
        elif rel_parts:
            require(stat.S_ISDIR(st.st_mode), 'Non-directory component in path: ' + label)
            current.append(seg)
        else:
            require(stat.S_ISREG(st.st_mode), 'Not a regular file: ' + label)
            return candidate, st
    raise GsiViolation('Not a regular file: ' + label)


def check_init_readable_file(path, display, kind='property file', missing_prefix='Missing build properties: '):
    """Match pinned init/util.cpp ReadFile: O_NOFOLLOW regular file, not group/world-writable."""
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        raise GsiViolation(missing_prefix + str(path))
    except OSError as err:
        raise GsiViolation('Unreadable %s %s (%s)' % (kind, display, err.strerror))
    require(not stat.S_ISLNK(st.st_mode),
            '%s must not be a symlink (init uses O_NOFOLLOW): %s' % (kind.capitalize(), display))
    require(stat.S_ISREG(st.st_mode), '%s is not a regular file: %s' % (kind.capitalize(), display))
    require((st.st_mode & (stat.S_IWGRP | stat.S_IWOTH)) == 0,
            'Insecure mode %04o on %s (init skips group/world-writable files): %s'
            % (stat.S_IMODE(st.st_mode), kind, display))
    return st


def parse_property_file(path, rel):
    """Parse LF-delimited property records matching pinned init/property_service.cpp."""
    try:
        raw = path.read_bytes()
    except OSError as err:
        raise GsiViolation('Unreadable build properties system/%s (%s)' % (rel, err.strerror))
    require(b'\x00' not in raw, 'NUL byte in property file system/' + rel)
    try:
        text = raw.decode('utf-8')
    except UnicodeDecodeError as err:
        raise GsiViolation('Non-UTF-8 bytes in property file system/%s: %s' % (rel, err))
    entries = []
    for number, line in enumerate(text.split('\n'), 1):
        if line.endswith('\r'):
            line = line[:-1]
        for sep in UNSUPPORTED_LINE_SEPS:
            require(sep not in line,
                    'Unsupported control/line-separator character in system/%s:%d' % (rel, number))
        stripped = line.lstrip(INIT_HSPACE)
        if not stripped or stripped.startswith('#'):
            continue
        # Pinned init/property_service.cpp:747 checks literal "import " prefix.
        if stripped.startswith('import '):
            raise GsiViolation('Unsupported property import in system/%s:%d: %s' % (rel, number, stripped))
        if '=' not in stripped:
            continue
        left, right = stripped.split('=', 1)
        raw_key = left.strip(INIT_HSPACE)
        value = right.strip(INIT_HSPACE)
        is_conditional = raw_key.endswith('?')
        normalized_key = raw_key.rstrip('?').strip(INIT_HSPACE)
        entries.append((number, raw_key, normalized_key, is_conditional, value))
    return entries


def iter_property_entries(system):
    """All parsed entries across canonical and discovered property files under system/."""
    entries = []
    canonical_inodes = set()
    seen_inodes = set()

    for rel in CANONICAL_PROP_FILES:
        path = system / rel
        st = check_init_readable_file(path, 'system/' + rel)
        inode_key = (st.st_dev, st.st_ino)
        canonical_inodes.add(inode_key)
        seen_inodes.add(inode_key)
        for number, raw_key, normalized_key, is_conditional, value in parse_property_file(path, rel):
            entries.append((rel, number, raw_key, normalized_key, is_conditional, value))

    canonical_set = set(CANONICAL_PROP_FILES)
    for path in walk_tree(system):
        if not PROPERTY_FILE.search(path.name):
            continue
        rel = path.relative_to(system).as_posix()
        if rel in canonical_set:
            continue
        try:
            st = os.lstat(path)
        except OSError as err:
            raise GsiViolation('Unreadable property path system/%s (%s)' % (rel, err.strerror))
        if stat.S_ISLNK(st.st_mode):
            resolved, target_st = resolve_in_system_file(system, path, display='system/' + rel)
            if (target_st.st_dev, target_st.st_ino) in canonical_inodes:
                # Unused legacy symlink alias to a canonical property file (init ignores
                # symlinks via O_NOFOLLOW); do not double-count canonical declarations.
                continue
            raise GsiViolation('Unexpected symlinked property file system/%s -> %s'
                               % (rel, resolved.relative_to(system).as_posix()))
        check_init_readable_file(path, 'system/' + rel)
        inode_key = (st.st_dev, st.st_ino)
        if inode_key in seen_inodes:
            continue
        seen_inodes.add(inode_key)
        for number, raw_key, normalized_key, is_conditional, value in parse_property_file(path, rel):
            entries.append((rel, number, raw_key, normalized_key, is_conditional, value))
    return entries


def require_literal_value(key, value, rel, number):
    # Pinned init ExpandProps expands ${...} and also consumes a terminal '$'.
    require('$' not in value, '%s uses property expansion ($) in system/%s:%d' % (key, rel, number))


def check_required_gsi_properties(system, entries=None):
    """Verify GSI identity, target and no-OTA properties have no conflicting overrides."""
    if entries is None:
        entries = iter_property_entries(system)
    found = {}
    for rel, number, _, key, is_conditional, value in entries:
        if key not in REQUIRED_GSI_PROPERTIES:
            continue
        expected, _, message = REQUIRED_GSI_PROPERTIES[key]
        require_literal_value(key, value, rel, number)
        require(value == expected, '%s (%s=%s in system/%s:%d, expected %s)'
                % (message, key, value, rel, number, expected))
        require(not is_conditional, '%s uses unresolved ?= in system/%s:%d' % (key, rel, number))
        found.setdefault(key, []).append(rel)
    for key, (_, where, message) in REQUIRED_GSI_PROPERTIES.items():
        require(key in found and where in found[key], '%s (missing in system/%s)' % (message, where))


def security_properties(system, entries=None):
    """Check each managed security property in every property file under system/."""
    if entries is None:
        entries = iter_property_entries(system)
    found = {}
    for rel, number, _, key, is_conditional, value in entries:
        if key in SECURITY_PROPERTIES:
            require_literal_value(key, value, rel, number)
            require(value == SECURITY_PROPERTIES[key], '%s=%s in system/%s:%d (expected %s)'
                    % (key, value, rel, number, SECURITY_PROPERTIES[key]))
            require(not is_conditional, '%s uses unresolved ?= in system/%s:%d' % (key, rel, number))
            found.setdefault(key, []).append(rel)
    for key, where in REQUIRED_SECURITY.items():
        files = found.get(key, [])
        if where is None:
            # Positive evidence must come from a normal-boot property file pinned init loads.
            require(any(rel in NORMAL_BOOT_PROP_FILES for rel in files),
                    'Missing %s in a normal-boot init property file' % key)
        else:
            require(where in files, 'Missing %s in system/%s' % (key, where))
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
    for rel, number, _, _, is_conditional, value in source_entries:
        require_literal_value(SOURCE_ORDER_KEY, value, rel, number)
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


def _read_varint(data, pos, display):
    result, shift = 0, 0
    while pos < len(data):
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7f) << shift
        if not (byte & 0x80):
            return result, pos
        shift += 7
        require(shift <= 63, 'Malformed protobuf varint in APEX manifest: ' + display)
    raise GsiViolation('Truncated protobuf varint in APEX manifest: ' + display)


def parse_apex_manifest_pb(zf, display):
    """Require apex_manifest.pb with nonempty name (field 1) and positive int64 version (field 2)."""
    names = set(zf.namelist())
    require('apex_manifest.pb' in names, 'APEX missing apex_manifest.pb: ' + display)
    data = zf.read('apex_manifest.pb')
    pos, package_name, version = 0, None, 0
    while pos < len(data):
        tag, pos = _read_varint(data, pos, display)
        field_num, wire_type = tag >> 3, tag & 0x7
        require(field_num > 0, 'Invalid protobuf field 0 in APEX manifest: ' + display)
        if wire_type == 0:
            val, pos = _read_varint(data, pos, display)
            if field_num == 2:
                version = val
        elif wire_type == 1:
            require(pos + 8 <= len(data), 'Truncated APEX manifest: ' + display)
            pos += 8
        elif wire_type == 2:
            length, pos = _read_varint(data, pos, display)
            require(pos + length <= len(data), 'Truncated APEX manifest field: ' + display)
            chunk = data[pos:pos + length]
            pos += length
            if field_num == 1:
                try:
                    package_name = chunk.decode('utf-8')
                except UnicodeDecodeError:
                    raise GsiViolation('Non-UTF-8 package name in APEX manifest: ' + display)
        elif wire_type == 5:
            require(pos + 4 <= len(data), 'Truncated APEX manifest: ' + display)
            pos += 4
        else:
            raise GsiViolation('Unsupported protobuf wire type %d in APEX manifest: %s' % (wire_type, display))
    require(bool(package_name), 'Missing package name in apex_manifest.pb: ' + display)
    require(0 < version < (1 << 63), 'Missing or invalid version in apex_manifest.pb: ' + display)
    return package_name, version


def validate_apex_archive(resolved, display):
    """Validate an uncompressed APEX archive against pinned apexd/apex_file.cpp rules."""
    try:
        with open(resolved, 'rb') as stream:
            head = stream.read(len(APEX_ZIP_MAGIC))
    except OSError as err:
        raise GsiViolation('Unreadable APEX file %s (%s)' % (display, err.strerror))
    require(head == APEX_ZIP_MAGIC, 'Invalid APEX ZIP archive (expected ZIP header at offset 0): ' + display)
    try:
        with zipfile.ZipFile(resolved, 'r') as zf:
            infos = {}
            for info in zf.infolist():
                require(info.filename not in infos,
                        'Duplicate ZIP member in APEX archive %s: %s' % (display, info.filename))
                infos[info.filename] = info
            require('original_apex' not in infos,
                    'Compressed APEX payload (contains original_apex): ' + display)
            payload = infos.get('apex_payload.img')
            require(payload is not None, 'APEX missing apex_payload.img: ' + display)
            require(payload.compress_type == zipfile.ZIP_STORED,
                    'APEX apex_payload.img must be stored uncompressed: ' + display)
            require(payload.file_size >= APEX_FS_PROBE_BYTES,
                    'APEX apex_payload.img too small for filesystem magic: ' + display)
            with zf.open(payload, 'r') as payload_stream:
                payload_head = payload_stream.read(APEX_FS_PROBE_BYTES)
            fs_type = next((kind for kind, off, magic in APEX_FS_MAGICS
                            if len(payload_head) >= off + len(magic)
                            and payload_head[off:off + len(magic)] == magic), None)
            require(fs_type is not None,
                    'APEX apex_payload.img has no recognized ext4/erofs/f2fs filesystem magic: ' + display)
            package_name, _ = parse_apex_manifest_pb(zf, display)
            return package_name
    except (zipfile.BadZipFile, OSError) as err:
        raise GsiViolation('Invalid APEX ZIP archive %s: %s' % (display, err))


def uncompressed_apexes(product, entries=None):
    """Every APEX must mount before /data is usable: no .capex, valid ZIP, no compressed_apex flag."""
    system = product / 'system'
    if entries is None:
        entries = iter_property_entries(system)
    apex_manifests, compressed = {}, []
    for rel in APEX_DIRS:
        root = product / rel
        if root.is_symlink():
            raise GsiViolation('APEX directory must not be a symlink: ' + rel)
        if not root.exists():
            continue
        require(root.is_dir(), 'APEX directory is not a directory: ' + rel)
        for path in walk_tree(root):
            if path.suffix == '.capex':
                compressed.append(path.relative_to(product).as_posix())
        try:
            direct = sorted(root.iterdir())
        except OSError as err:
            raise GsiViolation('Unreadable APEX directory %s (%s)' % (rel, err.strerror))
        for path in direct:
            if path.suffix == '.capex':
                compressed.append(path.relative_to(product).as_posix())
            elif path.suffix == '.apex':
                display = path.relative_to(product).as_posix()
                resolved, st = resolve_in_system_file(system, path, display=display)
                require(resolved.suffix != '.capex', 'APEX symlink targets compressed APEX: %s -> %s'
                        % (display, resolved.relative_to(product).as_posix()))
                require(st.st_size > 0, 'Empty APEX file: ' + display)
                apex_manifests[display] = validate_apex_archive(resolved, display)
    require(not compressed, 'GSI ships compressed APEXes (need /data to mount): '
            + ', '.join(sorted(set(compressed))[:10]))
    true_flags = []
    for rel, number, _, norm, _, val in entries:
        if norm != 'apexd.config.compressed_apex':
            continue
        require_literal_value('apexd.config.compressed_apex', val, rel, number)
        if val in TRUE_BOOL_PROPS:
            true_flags.append(rel)
        else:
            require(val in FALSE_BOOL_PROPS,
                    'Unsupported apexd.config.compressed_apex=%s in system/%s:%d (expected false/0)'
                    % (val, rel, number))
    require(not true_flags, 'apexd.config.compressed_apex=true in system/' + ', system/'.join(sorted(set(true_flags))))
    require(TETHERING_APEX in apex_manifests,
            'Missing %s (provides netbpfload)' % TETHERING_APEX)
    require(apex_manifests[TETHERING_APEX] == TETHERING_APEX_PACKAGE,
            '%s manifest declares %s (expected %s)'
            % (TETHERING_APEX, apex_manifests[TETHERING_APEX], TETHERING_APEX_PACKAGE))
    return sorted(apex_manifests)


def device_path(product, path):
    """Map an on-device absolute path onto the merged GSI product tree."""
    parts = pathlib.PurePosixPath(path).parts
    require(len(parts) > 2 and parts[0] == '/', 'Not an absolute device path: ' + path)
    if parts[1] in ROOT_LINKS:
        return product / 'system' / parts[1] / pathlib.PurePosixPath(*parts[2:])
    require(parts[1] == 'system', 'Core init file references a non-system path: ' + path)
    return product / 'system' / pathlib.PurePosixPath(*parts[2:])


def init_references(product):
    """Executables and CLASSPATH jars named by init-readable Taku .rc files, resolved inside system/."""
    system = product / 'system'
    found = []
    roots = [system / 'system_ext/etc/init', system / 'etc/init', system / 'product/etc/init']
    for root in roots:
        if not root.exists():
            continue
        require(root.is_dir() and not root.is_symlink(), 'Invalid init directory: ' + root.relative_to(product).as_posix())
        try:
            rc_files = sorted(root.glob('*.rc'))
        except OSError as err:
            raise GsiViolation('Unreadable init directory %s (%s)' % (root.relative_to(product).as_posix(), err.strerror))
        for rc in rc_files:
            rel = rc.relative_to(product).as_posix()
            # Pinned init/parser.cpp enumerates DT_REG and loads via ReadFile (O_NOFOLLOW + mode & 0022 == 0).
            if 'taku' not in rc.name and 'agentos' not in rc.name:
                # Non-Taku RC files are skipped only when confirmed non-regular (DT_REG rule);
                # inspection/read errors must propagate rather than silently omitting services.
                try:
                    st = os.lstat(rc)
                except OSError as err:
                    raise GsiViolation('Unreadable init file %s (%s)' % (rel, err.strerror))
                if not stat.S_ISREG(st.st_mode):
                    continue
                try:
                    text = rc.read_text(errors='replace')
                except OSError as err:
                    raise GsiViolation('Unreadable init file %s (%s)' % (rel, err.strerror))
                if '/system_ext/bin/taku' not in text:
                    continue
                check_init_readable_file(rc, rel, kind='init .rc file', missing_prefix='Missing init file: ')
            else:
                check_init_readable_file(rc, rel, kind='init .rc file', missing_prefix='Missing init file: ')
                try:
                    text = rc.read_text(errors='replace')
                except OSError as err:
                    raise GsiViolation('Unreadable init file %s (%s)' % (rel, err.strerror))
            for number, line in enumerate(text.splitlines(), 1):
                typed_paths = []
                match = INIT_EXEC.match(line)
                if match:
                    typed_paths.append(('exec', match.group(1)))
                match = INIT_RUN.match(line)
                if match:
                    typed_paths.append(('exec', match.group(1)))
                match = INIT_CLASSPATH.match(line)
                if match:
                    typed_paths.extend(('classpath', p) for p in match.group(1).split(':') if p)
                for kind, path in typed_paths:
                    target = device_path(product, path)
                    resolve_in_system_file(
                        system, target,
                        display='%s:%d: %s' % (rel, number, path),
                        missing_message='%s:%d: %s does not exist in the merged GSI layout' % (rel, number, path),
                    )
                    found.append({'rc': rel, 'line': number, 'path': path, 'kind': kind})
    require(found, 'No Taku init services found in the GSI product tree')
    return found


def _run_debugfs(debugfs, system_image, command):
    return subprocess.run([str(debugfs), '-R', command, str(system_image)],
                          capture_output=True, text=True, check=False)


def _check_ext4_superblock(system_image):
    try:
        with open(system_image, 'rb') as stream:
            head = stream.read(1082)
    except OSError as err:
        raise GsiViolation('Unreadable raw system image %s (%s)' % (system_image, err.strerror))
    require(len(head) == 1082 and head[1080:1082] == b'\x53\xef',
            'Root symlink check needs the raw ext4 system image (see package-dsu.py --keep-raw)')


def _file_sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as stream:
        while True:
            chunk = stream.read(65536)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def image_symlinks(system_image, debugfs):
    """Read the root symlinks inside a raw ext4 system.img with debugfs."""
    _check_ext4_superblock(system_image)
    links = {}
    for name, expected in ROOT_LINKS.items():
        result = _run_debugfs(debugfs, system_image, 'stat /' + name)
        match = re.search(r'Fast link dest:\s*"([^"]*)"', result.stdout)
        require(match, 'system.img has no /%s symlink' % name)
        require(match.group(1) == expected, '/%s -> %s (expected %s)' % (name, match.group(1), expected))
        links['/' + name] = match.group(1)
    return links


def _debugfs_stat_info(debugfs, system_image, img_path):
    result = _run_debugfs(debugfs, system_image, 'stat ' + img_path)
    require(result.returncode == 0,
            'debugfs stat failed for %s: %s' % (img_path, result.stderr.strip() or 'nonzero exit'))
    type_match = re.search(r'Type:\s+(\S+)\s+Mode:\s+0?([0-7]+)', result.stdout)
    if type_match:
        size_match = re.search(r'Size:\s+(\d+)', result.stdout)
        link_match = re.search(r'Fast link dest:\s*"([^"]*)"', result.stdout)
        return {
            'type': type_match.group(1),
            'mode': int(type_match.group(2), 8),
            'size': int(size_match.group(1)) if size_match else None,
            'link': link_match.group(1) if link_match else None,
        }
    if 'not found' in result.stderr.lower():
        return None
    raise GsiViolation('Unparseable debugfs stat output for %s: %s'
                       % (img_path, (result.stdout + result.stderr).strip()))


def _debugfs_dump_bytes(debugfs, system_image, img_path):
    with tempfile.TemporaryDirectory() as td:
        out = pathlib.Path(td) / 'dumped'
        result = _run_debugfs(debugfs, system_image, 'dump %s %s' % (img_path, out))
        require(result.returncode == 0 and out.is_file(),
                'Failed to read %s from raw system image' % img_path)
        return out.read_bytes()


def _debugfs_sha256(debugfs, system_image, img_path):
    with tempfile.TemporaryDirectory() as td:
        out = pathlib.Path(td) / 'dumped'
        result = _run_debugfs(debugfs, system_image, 'dump %s %s' % (img_path, out))
        require(result.returncode == 0 and out.is_file(),
                'Failed to read %s from raw system image' % img_path)
        return _file_sha256(out)


def _debugfs_readlink(debugfs, system_image, img_path, info):
    if info['link'] is not None:
        return info['link']
    return _debugfs_dump_bytes(debugfs, system_image, img_path).decode('utf-8', errors='replace')


def _debugfs_stderr_errors(stderr):
    """Return non-banner diagnostic lines from debugfs stderr."""
    return [line.strip() for line in stderr.splitlines()
            if line.strip() and not re.match(r'^debugfs\s+\d', line.strip())]


def _debugfs_list_dir(debugfs, system_image, img_dir):
    result = _run_debugfs(debugfs, system_image, 'ls -p ' + img_dir)
    require(result.returncode == 0,
            'debugfs ls failed for %s: %s' % (img_dir, result.stderr.strip() or 'nonzero exit'))
    stderr_lines = _debugfs_stderr_errors(result.stderr)
    entries = []
    saw_dot = False
    nonempty = 0
    for line in result.stdout.splitlines():
        text = line.strip()
        if not text:
            continue
        nonempty += 1
        parts = text.split('/')
        # debugfs ls -p emits: /inode/mode/uid/gid/name/size/ (or // for dirs).
        require(len(parts) >= 7 and parts[0] == '' and parts[-1] == '' and parts[1].isdigit()
                and re.fullmatch(r'[0-7]+', parts[2]),
                'Malformed debugfs ls line for %s: %s' % (img_dir, text))
        mode = int(parts[2], 8)
        name = parts[5]
        size_field = parts[6]
        require(size_field == '' or size_field.isdigit(),
                'Malformed debugfs ls size for %s: %s' % (img_dir, text))
        size = int(size_field) if size_field.isdigit() else None
        if name == '.':
            saw_dot = True
        elif name != '..':
            entries.append((name, mode, size))
    if nonempty == 0:
        if stderr_lines and all('file not found' in line.lower() or 'ext2_lookup' in line.lower()
                                for line in stderr_lines):
            return None
        raise GsiViolation('Empty or failed debugfs ls output for %s: %s' % (img_dir, '; '.join(stderr_lines)))
    require(not stderr_lines,
            'debugfs ls reported errors for %s: %s' % (img_dir, '; '.join(stderr_lines)))
    require(saw_dot, 'Incomplete debugfs ls output for %s (missing "." entry)' % img_dir)
    return entries


def _debugfs_find_capex(debugfs, system_image, img_dir):
    entries = _debugfs_list_dir(debugfs, system_image, img_dir)
    if entries is None:
        return []
    found = []
    for name, mode, _ in entries:
        child = img_dir.rstrip('/') + '/' + name
        if name.endswith('.capex'):
            found.append(child.lstrip('/'))
        elif stat.S_IFMT(mode) == stat.S_IFDIR:
            found.extend(_debugfs_find_capex(debugfs, system_image, child))
    return found


def _resolve_debugfs_file(debugfs, system_image, img_path):
    """Resolve a regular file or in-image symlink strictly inside /system in raw system.img."""
    label = img_path.lstrip('/')
    parts = pathlib.PurePosixPath(img_path).parts
    require(len(parts) > 2 and parts[0] == '/' and parts[1] == 'system',
            'Raw system.img path outside /system: ' + img_path)
    rel_parts = list(parts[2:])
    current = []
    hops = 0
    while rel_parts:
        seg = rel_parts.pop(0)
        if seg in ('', '.'):
            continue
        if seg == '..':
            require(bool(current), 'Raw system.img symlink escapes /system: ' + label)
            current.pop()
            continue
        cand = '/system/' + '/'.join([*current, seg])
        info = _debugfs_stat_info(debugfs, system_image, cand)
        require(info is not None, 'Raw system.img missing or dangling path: ' + label)
        if info['type'] == 'symlink':
            hops += 1
            require(hops <= MAX_SYMLINK_HOPS, 'Raw system.img symlink loop: ' + label)
            target = _debugfs_readlink(debugfs, system_image, cand, info)
            if target.startswith('/'):
                current = []
                rel_parts = _map_device_absolute_link(target, label) + rel_parts
            else:
                rel_parts = list(pathlib.PurePosixPath(target).parts) + rel_parts
        elif rel_parts:
            require(info['type'] == 'directory', 'Raw system.img non-directory component: ' + label)
            current.append(seg)
        else:
            require(info['type'] == 'regular', 'Raw system.img not a regular file: ' + label)
            return cand, info
    raise GsiViolation('Raw system.img not a regular file: ' + label)


def _core_entry_to_merged_rel(entry):
    partition, rel = entry.split('/', 1)
    if partition == 'SYSTEM':
        return 'system/' + rel
    if partition == 'SYSTEM_EXT':
        return 'system/system_ext/' + rel
    if partition == 'PRODUCT':
        return 'system/product/' + rel
    raise GsiViolation('Unexpected Core partition entry: ' + entry)


def verify_raw_image(product, system_image, debugfs, expected_apexes,
                     init_refs=(), core_entries=()):
    """Verify root symlinks, property files, APEX digests, and required files inside raw system.img."""
    links = image_symlinks(system_image, debugfs)
    system = product / 'system'

    # Canonical property files in raw image must match staged bytes and init's mode/type rules.
    for rel in CANONICAL_PROP_FILES:
        img_path = '/system/' + rel
        info = _debugfs_stat_info(debugfs, system_image, img_path)
        require(info is not None, 'Raw system.img missing canonical property file ' + img_path)
        require(info['type'] == 'regular',
                'Raw system.img property file %s must be regular, found %s' % (img_path, info['type']))
        require((info['mode'] & (stat.S_IWGRP | stat.S_IWOTH)) == 0,
                'Raw system.img property file %s has insecure mode %04o' % (img_path, info['mode'] & 0o7777))
        staged_bytes = (system / rel).read_bytes()
        raw_bytes = _debugfs_dump_bytes(debugfs, system_image, img_path)
        require(raw_bytes == staged_bytes,
                'Raw system.img property file %s differs from staged tree' % img_path)

    # Optional init-loaded property files must match bidirectionally between staging and raw image.
    for rel in OPTIONAL_INIT_PROP_FILES:
        img_path = '/system/' + rel
        staged = system / rel
        staged_exists = staged.exists() or staged.is_symlink()
        staged_regular = staged_exists and not staged.is_symlink() and staged.is_file()
        info = _debugfs_stat_info(debugfs, system_image, img_path)
        if staged_regular:
            require(info is not None,
                    'Raw system.img missing staged property file ' + img_path)
            require(info['type'] == 'regular',
                    'Raw system.img property file %s must be regular, found %s' % (img_path, info['type']))
            require((info['mode'] & (stat.S_IWGRP | stat.S_IWOTH)) == 0,
                    'Raw system.img property file %s has insecure mode %04o' % (img_path, info['mode'] & 0o7777))
            require(_debugfs_dump_bytes(debugfs, system_image, img_path) == staged.read_bytes(),
                    'Raw system.img property file %s differs from staged tree' % img_path)
        elif info is not None and info['type'] != 'symlink':
            raise GsiViolation('Raw system.img contains extra property file %s absent from staging' % img_path)

    # APEX directories in raw image: zero .capex at any depth, exact inventory, and streaming SHA-256
    # parity on every distinct resolved APEX target (including symlinked versioned targets).
    raw_apexes = []
    verified_targets = {}
    for rel in APEX_DIRS:
        img_dir = '/' + rel
        raw_capex = _debugfs_find_capex(debugfs, system_image, img_dir)
        require(not raw_capex, 'Raw system.img ships compressed APEX: ' + ', '.join(raw_capex[:10]))
        entries = _debugfs_list_dir(debugfs, system_image, img_dir)
        staged_dir = product / rel
        if staged_dir.is_dir():
            require(entries is not None, 'Raw system.img missing APEX directory ' + img_dir)
        for name, mode, size in (entries or ()):
            entry_rel = rel + '/' + name
            if not name.endswith('.apex'):
                continue
            ftype = stat.S_IFMT(mode)
            staged_entry = product / entry_rel
            require(staged_entry.exists() or staged_entry.is_symlink(),
                    'Raw system.img contains unexpected APEX not in staging: ' + entry_rel)
            if ftype == stat.S_IFREG:
                require(not staged_entry.is_symlink() and staged_entry.is_file(),
                        'Raw system.img APEX type mismatch for ' + entry_rel)
                require(size == staged_entry.lstat().st_size,
                        'Raw system.img APEX size mismatch for %s (image=%s, staged=%s)'
                        % (entry_rel, size, staged_entry.lstat().st_size))
            elif ftype == stat.S_IFLNK:
                require(staged_entry.is_symlink(), 'Raw system.img APEX type mismatch for ' + entry_rel)
                sinfo = _debugfs_stat_info(debugfs, system_image, '/' + entry_rel)
                require(sinfo is not None, 'Raw system.img missing symlink ' + entry_rel)
                require(_debugfs_readlink(debugfs, system_image, '/' + entry_rel, sinfo) == os.readlink(staged_entry),
                        'Raw system.img APEX symlink mismatch for ' + entry_rel)
            else:
                raise GsiViolation('Raw system.img invalid APEX entry type for ' + entry_rel)
            raw_resolved, _ = _resolve_debugfs_file(debugfs, system_image, '/' + entry_rel)
            staged_resolved, _ = resolve_in_system_file(system, staged_entry, display=entry_rel)
            expected_resolved = '/' + staged_resolved.relative_to(product).as_posix()
            require(raw_resolved == expected_resolved,
                    'Raw system.img APEX target mismatch for %s (image=%s, staged=%s)'
                    % (entry_rel, raw_resolved, expected_resolved))
            if raw_resolved not in verified_targets:
                raw_digest = _debugfs_sha256(debugfs, system_image, raw_resolved)
                staged_digest = _file_sha256(staged_resolved)
                require(raw_digest == staged_digest,
                        'Raw system.img APEX digest differs from staged tree for %s (target %s)'
                        % (entry_rel, raw_resolved))
                verified_targets[raw_resolved] = raw_digest
            raw_apexes.append(entry_rel)
    require(sorted(raw_apexes) == sorted(expected_apexes),
            'Raw system.img APEX inventory differs from staging (image=%s, staged=%s)'
            % (sorted(raw_apexes), sorted(expected_apexes)))

    # Raw image must neither ship /system/etc/resolv.conf nor Pixel-only paths.
    require(_debugfs_stat_info(debugfs, system_image, '/system/etc/resolv.conf') is None,
            'Raw system.img must not contain /system/etc/resolv.conf')
    for prefix in PIXEL_ONLY_PREFIXES:
        raw_forbidden = '/' + prefix.rstrip('/')
        require(_debugfs_stat_info(debugfs, system_image, raw_forbidden) is None,
                'Raw system.img contains Pixel-only payload: ' + raw_forbidden)

    # Verify required installed files (init .rc files, init references, and Core gate entries) match staged bytes.
    for rel in sorted({ref['rc'] for ref in init_refs}):
        staged = product / rel
        img_path = '/' + rel
        info = _debugfs_stat_info(debugfs, system_image, img_path)
        require(info is not None, 'Raw system.img missing init .rc file ' + img_path)
        require(info['type'] == 'regular',
                'Raw system.img init .rc file %s must be regular, found %s' % (img_path, info['type']))
        require((info['mode'] & (stat.S_IWGRP | stat.S_IWOTH)) == 0,
                'Raw system.img init .rc file %s has insecure mode %04o' % (img_path, info['mode'] & 0o7777))
        require(_debugfs_dump_bytes(debugfs, system_image, img_path) == staged.read_bytes(),
                'Raw system.img init .rc file %s differs from staged tree' % img_path)

    required_rels = set()
    executable_rels = set()
    for ref in init_refs:
        staged = device_path(product, ref['path'])
        rel = staged.relative_to(product).as_posix()
        required_rels.add(rel)
        if ref.get('kind', 'exec') == 'exec':
            executable_rels.add(rel)
    for entry in core_entries:
        rel = _core_entry_to_merged_rel(entry)
        required_rels.add(rel)
        if '/bin/' in '/' + entry:
            executable_rels.add(rel)
    verified_files = {}
    for rel in sorted(required_rels):
        staged = product / rel
        staged_resolved, _ = resolve_in_system_file(system, staged, display='/' + rel)
        expected_resolved = '/' + staged_resolved.relative_to(product).as_posix()
        raw_resolved, info = _resolve_debugfs_file(debugfs, system_image, '/' + rel)
        require(raw_resolved == expected_resolved,
                'Raw system.img file target mismatch for /%s (image=%s, staged=%s)'
                % (rel, raw_resolved, expected_resolved))
        require((info['mode'] & (stat.S_IWGRP | stat.S_IWOTH)) == 0,
                'Raw system.img file /%s has insecure mode %04o' % (rel, info['mode'] & 0o7777))
        if rel in executable_rels:
            require((info['mode'] & 0o555) == 0o555,
                    'Raw system.img executable /%s has non-executable mode %04o'
                    % (rel, info['mode'] & 0o7777))
        else:
            require((info['mode'] & 0o444) == 0o444,
                    'Raw system.img file /%s has unreadable mode %04o'
                    % (rel, info['mode'] & 0o7777))
        require(info['size'] == staged_resolved.lstat().st_size,
                'Raw system.img file size mismatch for /%s (image=%s, staged=%s)'
                % (rel, info['size'], staged_resolved.lstat().st_size))
        if raw_resolved not in verified_files:
            raw_digest = _debugfs_sha256(debugfs, system_image, raw_resolved)
            staged_digest = _file_sha256(staged_resolved)
            require(raw_digest == staged_digest,
                    'Raw system.img file digest differs from staged tree for /' + rel)
            verified_files[raw_resolved] = raw_digest
    return links


def verify_product(product, debugfs=None, raw_image=None, with_core=True, core_config=None, tryon_preinstall=False):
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

    entries = iter_property_entries(system)
    check_required_gsi_properties(system, entries)
    security = security_properties(system, entries)
    for rel, number, _, norm, _, val in entries:
        if norm == 'ro.taku.image.distribution':
            require_literal_value('ro.taku.image.distribution', val, rel, number)
            require(val != 'internal-test-only',
                    'Vanilla GSI carries the internal-test-only distribution marker')
    google = sorted(p.relative_to(product).as_posix() for p in walk_tree(system)
                    if any(marker in p.name for marker in GOOGLE_MARKERS))
    require(not google, 'Vanilla GSI contains Google/internal payload: ' + ', '.join(google[:10]))
    pixel_only = sorted(
        p.relative_to(product).as_posix() for p in walk_tree(system)
        if any(
            p.relative_to(product).as_posix() == prefix.rstrip('/')
            or p.relative_to(product).as_posix().startswith(prefix.rstrip('/') + '/')
            for prefix in PIXEL_ONLY_PREFIXES
        )
    )
    require(not pixel_only, 'Vanilla GSI contains Pixel-only payload: ' + ', '.join(pixel_only[:10]))
    identity_source = product_identity_source(system, entries)
    apexes = uncompressed_apexes(product, entries)
    init_refs = init_references(product)

    report = {'schema': 'taku.gsi-verification/1', 'product': PRODUCT_NAME, 'device': DEVICE,
              'layout': 'merged-system', 'systemImageBytes': system_image.stat().st_size,
              'properties': {'ro.debuggable': '1', 'ro.adb.secure': '1', 'lineage.updater.uri': NO_OTA_URI},
              'securityProperties': security,
              'productPropertySourceOrder': identity_source, 'apexCount': len(apexes),
              'initReferences': init_refs, 'deviceVerified': False}
    core_required_entries = ()
    if with_core:
        core = runpy.run_path(str(CORE), run_name='gsi_device_core')
        cfg = core_config or core['load_config']()
        tree = core['ProductTree'](product, merged_system=True)
        try:
            report['core'] = core['verify_archive'](tree, cfg, tryon_preinstall=tryon_preinstall)
        except core['CoreViolation'] as error:
            raise GsiViolation(str(error))
        names = set(tree.namelist())
        installed_names = {n for n in names if n.split('/', 1)[0] in cfg['corePartitions']}
        matched_suffixes = [
            n for suffix in (*cfg['requiredSuffixes'], *cfg['navigationSuffixes'])
            for n in sorted(installed_names) if n.endswith(suffix)
        ]
        extra_core = ['SYSTEM_EXT/app/TakuTryOn/TakuTryOn.apk'] if tryon_preinstall else []
        core_required_entries = tuple(dict.fromkeys([
            *cfg['requiredEntries'], 'SYSTEM_EXT/etc/resolv.conf', *extra_core, *matched_suffixes,
        ]))
    if debugfs:
        report['rootSymlinks'] = verify_raw_image(
            product, raw_image or system_image, debugfs, apexes,
            init_refs=init_refs, core_entries=core_required_entries)
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--product', type=pathlib.Path, required=True)
    parser.add_argument('--debugfs', type=pathlib.Path, help='debugfs binary to read root symlinks and verify raw system.img')
    parser.add_argument('--raw-system-image', type=pathlib.Path,
                        help='raw system image for the symlink and parity checks (default: <product>/system.img)')
    parser.add_argument('--tryon-preinstall', action='store_true')
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args(argv)
    try:
        report = verify_product(args.product, args.debugfs, args.raw_system_image,
                                tryon_preinstall=args.tryon_preinstall)
    except GsiViolation as error:
        raise SystemExit(str(error))
    text = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.write_text(text)
    sys.stdout.write(text)


if __name__ == '__main__':
    main()
