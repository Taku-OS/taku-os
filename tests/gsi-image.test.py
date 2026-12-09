"""Public Vanilla GSI (image/gsi/): product, build wiring, verifier, DSU package, Cuttlefish report."""
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import unittest.mock
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
GSI_MK = ROOT / 'image/gsi/lineage_taku_gsi_arm64.mk'
BUILD = ROOT / 'image/gsi/build.sh'
CORE_TESTS = runpy.run_path(str(ROOT / 'tests/taku-core.test.py'), run_name='taku_core_helpers')
expand = CORE_TESTS['expand']
RELEASE = runpy.run_path(str(ROOT / 'image/release_variant.py'), run_name='release_variant_gsi')
VERIFY = runpy.run_path(str(ROOT / 'image/gsi/verify-gsi-artifacts.py'), run_name='gsi_verify_under_test')
DSU = runpy.run_path(str(ROOT / 'image/gsi/package-dsu.py'), run_name='gsi_dsu_under_test')
CF = runpy.run_path(str(ROOT / 'image/gsi/cuttlefish-compare.py'), run_name='gsi_cf_under_test')
INIT_FILES = ('image/runtime/taku-runtime.rc', 'system/plugins/taku-godmode.rc',
              'system/assistant/agentos-codex.rc', 'adapters/magpie-runtime/taku-magpie.rc')
HAVE_EXT4_TOOLS = bool(shutil.which('mkfs.ext4') and shutil.which('debugfs'))


def fake_ext4(path, size=64 * 1024):
    with path.open('wb') as image:
        image.truncate(size)
        image.seek(1080)
        image.write(b'\x53\xef')
    return path


class ProductTest(unittest.TestCase):
    def test_vanilla_gsi_inherits_lineage_gsi_then_core(self):
        [config] = expand(GSI_MK.read_text(), [('userdebug', '', '', '')], emulator=True)
        inherited = config['INHERITED_PRODUCTS'].split()
        self.assertEqual(inherited[0], 'vendor/lineage/build/target/product/lineage_gsi_arm64.mk')
        self.assertFalse([p for p in inherited if 'google' in p or 'gapps' in p], inherited)
        props = config['PRODUCT_SYSTEM_EXT_PROPERTIES'].split()
        self.assertIn('ro.taku.image.target=gsi', props)
        self.assertIn('lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota', props)
        self.assertNotIn('internal-test-only', config['PRODUCT_PRODUCT_PROPERTIES'])
        self.assertNotIn('TakuGoogleAssistantOverlay', config['PRODUCT_PACKAGES'])
        # Same Core payload as the Vanilla emulator.
        [emulator] = expand((ROOT / 'image/devices/emu64a/product.mk').read_text(),
                            [('userdebug', 'false', '', '')], emulator=True)
        self.assertEqual(config['PRODUCT_PACKAGES_DEBUG'], emulator['PRODUCT_PACKAGES_DEBUG'])
        self.assertEqual(config['PRODUCT_COPY_FILES'], emulator['PRODUCT_COPY_FILES'])

    def test_makefile_order_identity_and_no_insecure_adb(self):
        text = GSI_MK.read_text()
        code = '\n'.join(line for line in text.splitlines() if not line.lstrip().startswith('#'))
        self.assertLess(code.index('TAKU_INCLUDE_GOOGLE_APPS := false'), code.index('inherit-product'))
        self.assertLess(code.index('lineage_gsi_arm64.mk'), code.index('taku-core.mk'))
        for line in ('PRODUCT_NAME := lineage_taku_gsi_arm64', 'PRODUCT_DEVICE := generic_arm64'):
            self.assertIn(line, code)
        for label, pattern in RELEASE['LEAK_PATTERNS']:
            self.assertIsNone(pattern.search(text), label)
        self.assertNotIn('emulator', code)
        products = (ROOT / 'image/gsi/AndroidProducts.mk').read_text()
        self.assertIn('$(LOCAL_DIR)/lineage_taku_gsi_arm64.mk', products)
        self.assertIn('lineage_taku_gsi_arm64-userdebug', products)

    def test_public_identity_follows_the_device_and_apexes_stay_uncompressed(self):
        # TrustKernel rejected the GSI brand/model, /data never came up and the
        # compressed tethering APEX (netbpfload) could not mount.
        [config] = expand(GSI_MK.read_text(), [('userdebug', '', '', '')], emulator=True)
        self.assertIn('ro.product.property_source_order=odm,vendor,product,system_ext,system',
                      config['PRODUCT_PRODUCT_PROPERTIES'].split())
        code = '\n'.join(l for l in GSI_MK.read_text().splitlines() if not l.lstrip().startswith('#'))
        self.assertRegex(code, re.compile(r'^PRODUCT_COMPRESSED_APEX := false$', re.M))
        self.assertLess(code.rindex('inherit-product'), code.index('PRODUCT_COMPRESSED_APEX := false'))

    def test_marks_the_build_as_a_lineage_gsi(self):
        # gsi_release.mk only matches lineage_gsi_%; our product name does not.
        code = '\n'.join(l for l in GSI_MK.read_text().splitlines() if not l.lstrip().startswith('#'))
        self.assertNotRegex('lineage_taku_gsi_arm64', r'^lineage_gsi_')
        self.assertLess(code.index('lineage_gsi_arm64.mk'), code.index('BUILDING_LINEAGE_GSI := true'))

    def test_dev_release_block_applies_after_last_inherit(self):
        updated = RELEASE['apply_product'](GSI_MK.read_text(), False)
        tail = updated[updated.rindex('inherit-product'):]
        self.assertIn('TAKU_RELEASE_VARIANT := dev', tail)
        self.assertRegex(tail, re.compile(r'^PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=$', re.M))
        self.assertEqual(RELEASE['apply_product'](updated, False), updated)

    def test_repository_scan_still_clean(self):
        self.assertEqual([v for v in RELEASE['scan'](ROOT) if 'gsi' in v], [])


class BuildScriptTest(unittest.TestCase):
    def setUp(self):
        self.script = BUILD.read_text()

    def test_pins_match_the_platform_manifest(self):
        manifest = ET.parse(ROOT / 'image/manifests/platform.xml').getroot()
        pins = {p.get('path'): p.get('revision') for p in manifest.iter('project')}
        for path in ('frameworks/base', 'vendor/lineage'):
            self.assertIn('git -C %s rev-parse HEAD)" = %s' % (path, pins[path]), self.script)

    def test_refuses_release_preview_and_google(self):
        for variable in ('TAKU_RELEASE_HARDENED', 'TAKU_INCLUDE_GOOGLE_APPS'):
            self.assertRegex(self.script, r'\$\{%s:-false\}" != "false" \]; then' % variable)
        self.assertNotIn('vendor/gapps', self.script)
        self.assertNotIn('google_apps.py', self.script)

    def test_gates_in_order(self):
        steps = ['release_variant.py scan /taku', 'integrate.py --source-root /src --results-dir /results\n',
                 '--verify-only', 'apply-product vendor/taku/image/gsi/lineage_taku_gsi_arm64.mk --hardened false',
                 'lunch "lineage_taku_gsi_arm64-', 'check-build-vars --hardened false',
                 "TARGET_COPY_OUT_SYSTEM_EXT=system/system_ext", 'PRODUCT_COMPRESSED_APEX=$compressed_apex',
                 'droid checkvintf simg2img debugfs',
                 'checkvintf" --check-one', 'verify-island-artifacts.py', 'package-dsu.py',
                 'verify-gsi-artifacts.py', 'TAKU_GSI_BUILD_COMPLETE']
        positions = [self.script.index(step) for step in steps]
        self.assertEqual(positions, sorted(positions))
        self.assertNotIn('WITH_ADB_INSECURE=', self.script)

    def test_compressed_apex_build_var_gate(self):
        match = re.search(r'(compressed_apex="\$\(get_build_var PRODUCT_COMPRESSED_APEX\)"[\s\S]*?\bfi\b)', self.script)
        self.assertIsNotNone(match)
        snippet = match.group(1)
        for value, rc, expect_ok in (('false', 0, True), ('true', 0, False), ('', 0, False), ('false', 1, False)):
            with self.subTest(value=value, rc=rc), tempfile.TemporaryDirectory() as temp:
                layout = Path(temp) / 'gsi-layout.txt'
                cmd = (
                    'set -euo pipefail\n'
                    f'get_build_var() {{ printf "%s" "{value}"; return {rc}; }}\n'
                    + snippet.replace('/results/gsi-layout.txt', str(layout))
                )
                result = subprocess.run(['bash', '-c', cmd], capture_output=True, text=True, check=False)
                self.assertEqual(result.returncode == 0, expect_ok, result.stderr)

    def test_tryon_preinstall_sealed_contract(self):
        match = re.search(r'(sealed_tryon=\$\([\s\S]*?export TAKU_PREINSTALL_TRYON)', self.script)
        self.assertIsNotNone(match)
        snippet = match.group(1)
        cases = (
            (False, None, True, 'false'),
            (False, 'false', True, 'false'),
            (False, 'true', False, None),
            (True, None, True, 'true'),
            (True, 'true', True, 'true'),
            (True, 'false', False, None),
            (False, 'maybe', False, None),
        )
        for sealed, env_val, expect_ok, expect_out in cases:
            with self.subTest(sealed=sealed, env=env_val), tempfile.TemporaryDirectory() as temp:
                manifest = Path(temp) / 'emulator-input.json'
                manifest.write_text(json.dumps({'tryonPreinstall': sealed}))
                body = snippet.replace('/taku/emulator-input.json', str(manifest)) + '\nprintf "%s" "$TAKU_PREINSTALL_TRYON"\n'
                env = {'PATH': os.environ['PATH']}
                if env_val is not None:
                    env['TAKU_PREINSTALL_TRYON'] = env_val
                result = subprocess.run(['bash', '-c', 'set -euo pipefail\n' + body],
                                        capture_output=True, text=True, env=env, check=False)
                self.assertEqual(result.returncode == 0, expect_ok, result.stderr)
                if expect_ok:
                    self.assertEqual(result.stdout, expect_out)

    def test_scan_accepts_the_sealed_input_manifest(self):
        # build.sh scans /taku, whose root emulator-input.json lists every sealed path,
        # including the emulator product; the same text elsewhere is still rejected.
        listing = json.dumps({'files': [{'path': 'image/emulator/lineage_taku_emu_arm64.mk', 'sha256': '0' * 64}]})
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'emulator-input.json').write_text(listing)
            self.assertEqual(RELEASE['scan'](root), [])
            (root / 'image').mkdir()
            (root / 'image/emulator-input.json').write_text(listing)
            self.assertTrue(any(v.startswith('image/emulator-input.json') for v in RELEASE['scan'](root)))

    def test_device_pack_dispatch(self):
        entry = (ROOT / 'image/devices/gsi_arm64/build.sh').read_text()
        self.assertIn('exec bash /taku/image/gsi/build.sh "$@"', entry)
        self.assertRegex('gsi_arm64', r'^[a-z0-9][a-z0-9_-]*$')


class ProductTree:
    def __init__(self, root):
        self.root = Path(root)
        self.system = self.root / 'system'

    def put(self, relative, text='', mode=None):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(text, bytes):
            path.write_bytes(text)
        else:
            path.write_text(text)
        path.chmod(0o644 if mode is None else mode)
        return path


def init_paths():
    paths = []
    for name in INIT_FILES:
        for line in (ROOT / name).read_text().splitlines():
            for regex in (VERIFY['INIT_EXEC'], VERIFY['INIT_RUN'], VERIFY['INIT_CLASSPATH']):
                match = regex.match(line)
                if match:
                    paths.extend(p for p in match.group(1).split(':') if p)
    return paths


SOURCE_ORDER_LINE = 'ro.product.property_source_order=odm,vendor,product,system_ext,system\n'
TRUNCATED_ZIP_HEADER = b'PK\x03\x04' + b'\0' * 26
FAKE_APEX_PAYLOAD = b'\0' * (1024 + 0x38) + b'\x53\xef' + b'\0' * 3014


def _encode_varint(value):
    out = bytearray()
    while True:
        byte = value & 0x7f
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            break
    return bytes(out)


def encode_apex_manifest_pb(package_name, version=370000000):
    raw = package_name.encode('utf-8')
    # Protobuf field 1 (name), wire type 2 = 0x0a; field 2 (version), wire type 0 = 0x10.
    data = bytes([0x0a]) + _encode_varint(len(raw)) + raw
    if version is not None:
        data += bytes([0x10]) + _encode_varint(version)
    return data


def write_apex(root, relative, package=None, version=370000000, payload=FAKE_APEX_PAYLOAD,
               payload_compress=zipfile.ZIP_STORED, include_payload=True,
               include_manifest=True, json_only_manifest=False, extra_entries=None):
    path = Path(root) / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    pkg = package if package is not None else path.stem.split('@', 1)[0]
    def _info(name, compress):
        zi = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = compress
        return zi

    with zipfile.ZipFile(path, 'w') as zf:
        if include_manifest:
            if json_only_manifest:
                zf.writestr(_info('apex_manifest.json', zipfile.ZIP_STORED),
                            json.dumps({'name': pkg, 'version': version or 1}))
            else:
                zf.writestr(_info('apex_manifest.pb', zipfile.ZIP_STORED),
                            encode_apex_manifest_pb(pkg, version=version))
        if include_payload:
            zf.writestr(_info('apex_payload.img', payload_compress), payload)
        for name, data in (extra_entries or {}).items():
            zf.writestr(_info(name, zipfile.ZIP_STORED), data)
    path.chmod(0o644)
    return path


def make_fake_debugfs(temp_path, img_root):
    # Stub debugfs backed by img_root (supports stat, dump, ls -p; matches e2fsprogs stderr).
    stub = temp_path / 'debugfs'
    stub.write_text(
        '#!%s\n'
        'import os, pathlib, stat, sys\n'
        'root = pathlib.Path(%r)\n'
        'cmd = sys.argv[2]\n'
        'parts = cmd.split()\n'
        'def resolve(p): return root / p.lstrip("/")\n'
        'if parts[0] == "stat":\n'
        '    p = resolve(parts[1])\n'
        '    if not (p.exists() or p.is_symlink()):\n'
        '        sys.stderr.write(f"stat: File not found by ext2_lookup while trying to resolve {parts[1]}\\n")\n'
        '        sys.exit(0)\n'
        '    st = os.lstat(p)\n'
        '    t = "symlink" if stat.S_ISLNK(st.st_mode) else ("directory" if stat.S_ISDIR(st.st_mode) else "regular")\n'
        '    print(f"Inode: {st.st_ino}   Type: {t}    Mode:  {stat.S_IMODE(st.st_mode):04o}")\n'
        '    print(f"Size: {st.st_size}")\n'
        '    if stat.S_ISLNK(st.st_mode): print(f\'Fast link dest: "{os.readlink(p)}"\')\n'
        'elif parts[0] == "dump":\n'
        '    p = resolve(parts[1])\n'
        '    if p.exists() or p.is_symlink():\n'
        '        pathlib.Path(parts[2]).write_bytes(os.readlink(p).encode() if p.is_symlink() else p.read_bytes())\n'
        '    else:\n'
        '        sys.stderr.write(f"dump: File not found by ext2_lookup\\n")\n'
        'elif parts[0] == "ls" and parts[1] == "-p":\n'
        '    d = resolve(parts[2])\n'
        '    if not d.is_dir():\n'
        '        sys.stderr.write(f"ls: File not found by ext2_lookup\\n")\n'
        '        sys.exit(0)\n'
        '    print(f"/1/040755/0/0/.//")\n'
        '    print(f"/2/040755/0/0/..//")\n'
        '    for n in sorted(os.listdir(d)):\n'
        '        st = os.lstat(d / n)\n'
        '        sz = "" if stat.S_ISDIR(st.st_mode) else str(st.st_size)\n'
        '        print(f"/{st.st_ino}/{st.st_mode:06o}/0/0/{n}/{sz}/")\n'
        % (sys.executable, str(img_root))
    )
    stub.chmod(0o755)
    return stub


def make_product(root, image=True):
    tree = ProductTree(root)
    tree.put('system/build.prop', 'ro.secure=1\nro.debuggable=1\n')
    tree.put('system/system_ext/etc/build.prop', 'ro.taku.image.target=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n')
    tree.put('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
             'ro.product.product.device=generic_arm64\n' + SOURCE_ORDER_LINE)
    write_apex(root, 'system/apex/com.android.tethering.apex', package='com.android.tethering')
    write_apex(root, 'system/apex/com.android.art.apex', package='com.android.art')
    write_apex(root, 'system/system_ext/apex/com.android.vndk.v34.apex', package='com.android.vndk.v34')
    for name in INIT_FILES:
        tree.put('system/system_ext/etc/init/' + Path(name).name, (ROOT / name).read_text())
    for path in init_paths():
        target = VERIFY['device_path'](Path(root), path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b'#!/system/bin/sh\n')
        target.chmod(0o644 if path.endswith('.jar') else 0o755)
    if image:
        fake_ext4(Path(root) / 'system.img')
    return tree


class VerifierTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name) / 'generic_arm64'
        self.tree = make_product(self.root)

    def tearDown(self):
        self.temp.cleanup()

    def verify(self, **kwargs):
        return VERIFY['verify_product'](self.root, with_core=False, **kwargs)

    def fails(self, message, **kwargs):
        with self.assertRaisesRegex(VERIFY['GsiViolation'], message):
            self.verify(**kwargs)

    def test_real_init_files_only_use_merged_system_paths(self):
        paths = init_paths()
        self.assertIn('/system_ext/bin/taku-runtime-start', paths)
        self.assertIn('/system_ext/framework/agentos-task-broker.jar', paths)
        for path in paths:
            mapped = VERIFY['device_path'](self.root, path).relative_to(self.root).as_posix()
            self.assertTrue(mapped.startswith('system/'), mapped)
        self.assertEqual(VERIFY['device_path'](self.root, '/system_ext/bin/magpie'),
                         self.root / 'system/system_ext/bin/magpie')

    def test_healthy_product_passes(self):
        report = self.verify()
        self.assertEqual(report['layout'], 'merged-system')
        self.assertEqual(report['properties']['ro.debuggable'], '1')
        self.assertGreaterEqual(len(report['initReferences']), len(set(init_paths())))
        self.assertFalse(report['deviceVerified'])

    def test_missing_init_executable_fails(self):
        (self.root / 'system/system_ext/bin/taku-runtime-start').unlink()
        self.fails('taku-runtime-start does not exist in the merged GSI layout')

    def test_init_reference_outside_system_fails(self):
        self.tree.put('system/system_ext/etc/init/taku-bad.rc', 'service taku_bad /vendor/bin/x\n')
        self.fails('non-system path')

    def test_separate_partitions_fail(self):
        (self.root / 'system_ext.img').write_bytes(b'x')
        self.fails('system.img only')
        (self.root / 'system_ext.img').unlink()
        self.tree.put('product/etc/build.prop', 'x=1\n')
        self.fails('Separate product partition')

    def test_property_gates(self):
        for path, text, message in (
            ('system/build.prop', 'ro.secure=1\nro.debuggable=0\n', 'ro.debuggable=0 in system/build.prop'),
            ('system/build.prop', 'ro.secure=0\nro.debuggable=1\n', 'ro.secure=0 in system/build.prop'),
            ('system/system_ext/etc/build.prop', 'ro.taku.image.target=gsi\nro.adb.secure=0\n'
             'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n', 'ro.adb.secure=0 in system/system_ext'),
            ('system/system_ext/etc/build.prop', 'ro.taku.image.target=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri=https://worker.taku.ai/os-update/v1/canary/{device}\n', 'OTA feed'),
            ('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
             'ro.product.product.device=tokay\n', 'Wrong GSI device'),
        ):
            with self.subTest(message=message):
                original = (self.root / path).read_text()
                self.tree.put(path, text)
                self.fails(message)
                self.tree.put(path, original)

    def test_security_properties_count_in_every_property_file(self):
        report = self.verify()
        self.assertEqual(report['securityProperties']['ro.adb.secure'], ['system_ext/etc/build.prop'])
        for path, text, message in (
            ('system/build.prop', 'ro.secure=1\nro.debuggable=1\nro.adb.secure=0\n', 'ro.adb.secure=0 in system/build.prop'),
            ('system/etc/prop.default', 'ro.adb.secure=0\n', 'ro.adb.secure=0 in system/etc/prop.default'),
            ('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
             'ro.product.product.device=generic_arm64\nro.debuggable=0\n', 'ro.debuggable=0'),
            ('system/system_ext/etc/build.prop', 'ro.taku.image.target=gsi\nro.adb.secure=1\nro.secure?=0\n'
             'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n', 'ro.secure=0'),
            ('system/etc/prop.default', 'ro.force.debuggable=1\n', 'ro.force.debuggable=1'),
        ):
            with self.subTest(path=path, message=message):
                target = self.root / path
                original = target.read_text() if target.is_file() else None
                self.tree.put(path, text)
                self.fails(message)
                if original is None:
                    target.unlink()
                else:
                    self.tree.put(path, original)
        self.tree.put('system/build.prop', 'ro.debuggable=1\n')
        self.fails('Missing ro.secure')
        # ro.secure declared only in an unused subtree OR in recovery-only /system/default.prop must fail.
        for non_boot in ('system/etc/unused/build.prop', 'system/default.prop'):
            extra = self.tree.put(non_boot, 'ro.secure=1\n')
            self.fails('Missing ro.secure in a normal-boot init property file')
            extra.unlink()
        self.tree.put('system/build.prop', 'ro.secure=1\nro.debuggable=1\n')
        self.verify()

    def test_healthy_product_reports_identity_source_and_apexes(self):
        self.assertTrue(zipfile.is_zipfile(self.root / 'system/apex/com.android.tethering.apex'))
        report = self.verify()
        self.assertEqual(report['productPropertySourceOrder'], 'odm,vendor,product,system_ext,system')
        self.assertEqual(report['apexCount'], 3)

    def test_product_identity_must_derive_from_the_device(self):
        product_prop = 'system/product/etc/build.prop'
        ext_prop = 'system/system_ext/etc/build.prop'
        base = 'ro.product.product.name=lineage_taku_gsi_arm64\nro.product.product.device=generic_arm64\n'
        ext_base = 'ro.taku.image.target=gsi\nro.adb.secure=1\nlineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n'
        for path, text, message in (
            (product_prop, base, 'must be set once'),
            (product_prop, base + 'ro.product.property_source_order=product,odm,vendor,system_ext,system\n',
             'must be set once'),
            ('system/build.prop', 'ro.secure=1\nro.debuggable=1\n' + SOURCE_ORDER_LINE, 'must be set once'),
            ('system/build.prop', 'ro.secure=1\nro.debuggable=1\nro.product.model=Taku GSI on ARM64\n',
             'ro.product.model is set explicitly in build.prop'),
            (ext_prop, ext_base + 'ro.product.brand?=Taku\n', 'ro.product.brand is set explicitly'),
            (product_prop, base + 'ro.product.property_source_order?=odm,vendor,product,system_ext,system\n',
             'unresolved \\?='),
            (product_prop, base + 'ro.product.property_source_order=${ro.custom.order}\n', 'property expansion'),
            (ext_prop, 'ro.taku.image.target?=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n', 'unresolved \\?='),
            (ext_prop, 'ro.taku.image.target=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri?=http://127.0.0.1:9/gsi-no-ota\n', 'unresolved \\?='),
            (product_prop, 'ro.product.product.name?=lineage_taku_gsi_arm64\n'
             'ro.product.product.device=generic_arm64\n' + SOURCE_ORDER_LINE, 'unresolved \\?='),
            # Conflicting duplicate in same file and later-partition override (init is last-wins).
            (ext_prop, ext_base + 'lineage.updater.uri=https://ota.example/\n', 'OTA feed'),
            (product_prop, base + SOURCE_ORDER_LINE + 'lineage.updater.uri=https://ota.example/\n', 'OTA feed'),
            (product_prop, base + SOURCE_ORDER_LINE + 'ro.taku.image.target=device\n', 'ro.taku.image.target=gsi'),
            # ExpandProps syntax (braced ${...} and terminal '$') on managed properties.
            (ext_prop, 'ro.taku.image.target=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri=${ro.ota.url}\n', 'property expansion'),
            (product_prop, base + SOURCE_ORDER_LINE + 'ro.taku.image.distribution=${ro.dist}\n',
             'property expansion'),
            (product_prop, base + SOURCE_ORDER_LINE + 'ro.taku.image.distribution=internal-test-only$\n',
             'property expansion'),
            # Property import directives (including paths containing '=').
            ('system/build.prop', 'ro.secure=1\nro.debuggable=1\nimport /system/etc/a=b.prop\n',
             'Unsupported property import'),
            (product_prop, base + SOURCE_ORDER_LINE + '  import /product/etc/extra.prop\n',
             'Unsupported property import'),
            # Bare CR inside comment or Unicode line separator must not synthesize records.
            (product_prop, base + '# comment\r' + SOURCE_ORDER_LINE, 'control/line-separator'),
            (product_prop, base + '# comment\u2028' + SOURCE_ORDER_LINE, 'control/line-separator'),
        ):
            with self.subTest(path=path, message=message):
                original = (self.root / path).read_text()
                self.tree.put(path, text)
                self.fails(message)
                self.tree.put(path, original)
        prop_default = self.tree.put('system/etc/prop.default', 'import /system/etc/extra.prop\n')
        self.fails('Unsupported property import')
        prop_default.unlink()
        # Unresolved ?= must not satisfy required security properties either.
        original_ext = (self.root / ext_prop).read_text()
        self.tree.put(ext_prop, 'ro.taku.image.target=gsi\nro.adb.secure?=1\n'
                      'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n')
        self.fails('unresolved \\?=')
        self.tree.put(ext_prop, original_ext)
        # Positive grammar cases: CRLF, comments mentioning import, import=x property, non-space import\t.
        original_sys = (self.root / 'system/build.prop').read_text()
        (self.root / 'system/build.prop').write_bytes(
            b'# import /system/etc/ignored.prop\r\nimport=x\r\nimport\t/ignored\r\nro.secure=1\r\nro.debuggable=1\r\n')
        (self.root / 'system/build.prop').chmod(0o644)
        self.verify()
        self.tree.put('system/build.prop', original_sys)

    def test_canonical_property_file_modes_and_symlinks(self):
        prop = self.root / 'system/product/etc/build.prop'
        original = prop.read_text()
        # Canonical file replaced by symlink (init uses O_NOFOLLOW).
        sibling = self.tree.put('system/product/etc/real.prop', original)
        prop.unlink()
        prop.symlink_to('real.prop')
        self.fails('O_NOFOLLOW')
        prop.unlink()
        sibling.unlink()
        self.tree.put('system/product/etc/build.prop', original)
        # Group-writable and world-writable modes (init skips mode & 0022).
        for bad_mode in (0o664, 0o646):
            prop.chmod(bad_mode)
            self.fails('Insecure mode')
        prop.chmod(0o644)
        # Unused legacy alias symlink pointing to canonical regular file must not double-count.
        alias = self.root / 'system/product/build.prop'
        alias.symlink_to('etc/build.prop')
        self.verify()
        alias.unlink()
        # Symlinked property file pointing to a non-canonical file must be rejected.
        other = self.tree.put('system/etc/other.prop', 'ro.foo=bar\n')
        bad_link = self.root / 'system/etc/prop.default'
        bad_link.symlink_to('other.prop')
        self.fails('Unexpected symlinked property file')
        bad_link.unlink()
        other.unlink()
        self.verify()

    def test_compressed_apexes_fail(self):
        capex = self.tree.put('system/apex/com.android.adbd.capex')
        self.fails('compressed APEXes.*com.android.adbd.capex')
        capex.unlink()
        nested = self.tree.put('system/apex/nested/com.android.hidden.capex')
        self.fails('compressed APEXes.*com.android.hidden.capex')
        shutil.rmtree(nested.parent)
        ext = self.tree.put('system/system_ext/apex/com.android.compos.capex')
        self.fails('compressed APEXes.*system_ext/apex/com.android.compos.capex')
        ext.unlink()
        for bad_val, message in (
            ('true', 'apexd.config.compressed_apex=true in system/build.prop'),
            ('1', 'apexd.config.compressed_apex=true in system/build.prop'),
            ('yes', 'apexd.config.compressed_apex=true in system/build.prop'),
            ('on', 'apexd.config.compressed_apex=true in system/build.prop'),
            ('TRUE', 'Unsupported apexd.config.compressed_apex=TRUE'),
            ('${ro.apex.comp:-true}', 'property expansion'),
            ('true$', 'property expansion'),
        ):
            with self.subTest(bad_val=bad_val):
                self.tree.put('system/build.prop', f'ro.secure=1\nro.debuggable=1\napexd.config.compressed_apex={bad_val}\n')
                self.fails(message)
        for ok_val in ('false', '0'):
            self.tree.put('system/build.prop', f'ro.secure=1\nro.debuggable=1\napexd.config.compressed_apex={ok_val}\n')
            self.verify()

    def test_missing_or_invalid_tethering_apex_fails(self):
        tethering = self.root / 'system/apex/com.android.tethering.apex'
        tethering.unlink()
        self.fails('com.android.tethering.apex')
        # Directory masquerading as an APEX must be rejected.
        tethering.mkdir()
        self.fails('Not a regular file.*com.android.tethering.apex')
        tethering.rmdir()
        # Empty file, non-ZIP, and truncated 4-byte ZIP magic must be rejected.
        tethering.write_bytes(b'')
        self.fails('Empty APEX file.*com.android.tethering.apex')
        tethering.write_bytes(b'not-a-zip')
        self.fails('Invalid APEX ZIP archive.*com.android.tethering.apex')
        tethering.write_bytes(TRUNCATED_ZIP_HEADER)
        self.fails('Invalid APEX ZIP archive.*com.android.tethering.apex')
        # Compressed APEX disguised with .apex suffix (contains original_apex).
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   extra_entries={'original_apex': b'compressed'})
        self.fails('contains original_apex')
        # Missing payload, deflated payload, short/non-fs payload, missing/name-only/JSON-only manifest, wrong pkg.
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   include_payload=False)
        self.fails('missing apex_payload.img')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   payload_compress=zipfile.ZIP_DEFLATED)
        self.fails('stored uncompressed')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   payload=b'apex-ext4-image')
        self.fails('too small for filesystem magic')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   payload=b'\0' * 4096)
        self.fails('no recognized ext4/erofs/f2fs filesystem magic')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', include_manifest=False)
        self.fails('missing apex_manifest.pb')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   version=None)
        self.fails('Missing or invalid version')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   version=0)
        self.fails('Missing or invalid version')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering',
                   json_only_manifest=True)
        self.fails('missing apex_manifest.pb')
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.other')
        self.fails('manifest declares com.android.other')
        # Duplicate ZIP member names (even ancillary) are rejected by Android libziparchive.
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering')
        with zipfile.ZipFile(tethering, 'a') as zf:
            zf.writestr('ancillary.txt', b'a')
            zf.writestr('ancillary.txt', b'b')
        self.fails('Duplicate ZIP member.*ancillary.txt')
        # Prepended junk before ZIP header must fail even though zipfile tolerates it.
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering')
        tethering.write_bytes(b'JUNK' + tethering.read_bytes())
        self.fails('ZIP header at offset 0')
        tethering.unlink()
        # Dangling, escaping, cyclic, and .capex-targeted symlinks must be rejected.
        tethering.symlink_to('missing.apex')
        self.fails('Missing or dangling.*com.android.tethering.apex')
        tethering.unlink()
        tethering.symlink_to('../../../outside.apex')
        self.fails('escapes merged system tree.*com.android.tethering.apex')
        tethering.unlink()
        tethering.symlink_to('/vendor/apex/com.android.tethering.apex')
        self.fails('points outside merged system tree.*com.android.tethering.apex')
        tethering.unlink()
        tethering.symlink_to('com.android.tethering.apex')
        self.fails('Symlink loop.*com.android.tethering.apex')
        tethering.unlink()
        hidden_capex = write_apex(self.root, 'system/etc/hidden.capex', package='com.android.tethering')
        tethering.symlink_to('../etc/hidden.capex')
        self.fails('targets compressed APEX')
        tethering.unlink()
        hidden_capex.unlink()
        # Valid in-image relative and device-absolute symlinks to a real APEX pass.
        real = write_apex(self.root, 'system/apex/com.android.tethering@37.apex', package='com.android.tethering')
        tethering.symlink_to('com.android.tethering@37.apex')
        self.verify()
        tethering.unlink()
        tethering.symlink_to('/system/apex/com.android.tethering@37.apex')
        self.verify()
        tethering.unlink()
        real.unlink()
        write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering')
        self.verify()

    def test_init_reference_symlinks_resolve_in_image(self):
        # Taku RC itself must be a regular non-symlink file with init-safe mode (DT_REG + ReadFile).
        rc = self.root / 'system/system_ext/etc/init/taku-runtime.rc'
        rc_text = rc.read_text()
        rc_real = self.tree.put('system/system_ext/etc/init/real-taku-runtime.txt', rc_text)
        rc.unlink()
        rc.symlink_to('real-taku-runtime.txt')
        self.fails('O_NOFOLLOW')
        rc.unlink()
        rc_real.unlink()
        self.tree.put('system/system_ext/etc/init/taku-runtime.rc', rc_text)
        rc.chmod(0o664)
        self.fails('Insecure mode')
        rc.chmod(0o644)
        # Executable final-component device-absolute symlink resolves inside system/.
        target = self.root / 'system/system_ext/bin/taku-runtime-start'
        original = target.read_bytes()
        real = self.root / 'system/bin/real-taku-runtime-start'
        real.parent.mkdir(parents=True, exist_ok=True)
        real.write_bytes(original)
        target.unlink()
        target.symlink_to('/system/bin/real-taku-runtime-start')
        self.verify()
        # Out-of-image host symlink is rejected.
        target.unlink()
        target.symlink_to('/bin/sh')
        self.fails('points outside merged system tree')
        target.unlink()
        target.write_bytes(original)
        real.unlink()
        # Intermediate device-absolute directory symlinks (including exact '/system') work inside system/.
        bin_dir = self.root / 'system/system_ext/bin'
        moved_bin = self.root / 'system/alt_bin'
        bin_dir.rename(moved_bin)
        bin_dir.symlink_to('/system/alt_bin')
        self.verify()
        bin_dir.unlink()
        moved_bin.rename(bin_dir)
        sys_root_link = self.root / 'system/sys_root_alias'
        sys_root_link.symlink_to('/system')
        target.unlink()
        target.symlink_to('/system/sys_root_alias/bin/real-taku-runtime-start')
        real.write_bytes(original)
        self.verify()
        target.unlink()
        target.write_bytes(original)
        real.unlink()
        sys_root_link.unlink()
        # Neutral-named RC read failure must fail closed rather than silently skip.
        neutral_rc = self.tree.put('system/system_ext/etc/init/neutral.rc', '# neutral\n')
        real_read_text = Path.read_text

        def failing_read_text(path_self, *args, **kwargs):
            if path_self.name == 'neutral.rc':
                raise PermissionError(13, 'Permission denied', str(path_self))
            return real_read_text(path_self, *args, **kwargs)

        with unittest.mock.patch.object(Path, 'read_text', failing_read_text):
            self.fails('Unreadable init file.*neutral.rc')
        neutral_rc.unlink()
        self.verify()

    def test_unreadable_directory_fails_closed(self):
        real_walk = os.walk

        def failing_walk(top, topdown=True, onerror=None, followlinks=False):
            if onerror is not None:
                onerror(PermissionError(13, 'Permission denied', str(Path(top) / 'locked')))
            return real_walk(top, topdown=topdown, onerror=onerror, followlinks=followlinks)

        with unittest.mock.patch.object(VERIFY['os'], 'walk', side_effect=failing_walk):
            self.fails('Unreadable directory.*locked')

    def test_raw_image_parity_with_debugfs(self):
        with tempfile.TemporaryDirectory() as temp:
            temp_path = Path(temp)
            img_root = temp_path / 'img_root'
            shutil.copytree(self.root / 'system', img_root / 'system', symlinks=True)
            (img_root / 'system_ext').symlink_to('/system/system_ext')
            (img_root / 'product').symlink_to('/system/product')
            raw = fake_ext4(temp_path / 'raw.img')
            stub = make_fake_debugfs(temp_path, img_root)
            report = self.verify(debugfs=stub, raw_image=raw)
            self.assertEqual(report['rootSymlinks'], {'/system_ext': '/system/system_ext', '/product': '/system/product'})
            # Stale product build.prop inside raw image fails even when staging is clean.
            raw_prop = img_root / 'system/product/etc/build.prop'
            orig_prop = raw_prop.read_bytes()
            raw_prop.write_bytes(orig_prop + b'ro.product.model=Stale\n')
            self.fails('differs from staged tree', debugfs=stub, raw_image=raw)
            raw_prop.write_bytes(orig_prop)
            # Insecure mode on raw image build.prop fails.
            raw_prop.chmod(0o664)
            self.fails('insecure mode 0664', debugfs=stub, raw_image=raw)
            raw_prop.chmod(0o644)
            # Bidirectional optional prop parity: staged regular prop.default missing or symlinked in raw fails.
            staged_opt = self.tree.put('system/etc/prop.default', 'ro.example=1\n')
            self.fails('missing staged property file /system/etc/prop.default', debugfs=stub, raw_image=raw)
            raw_opt = img_root / 'system/etc/prop.default'
            raw_opt.parent.mkdir(parents=True, exist_ok=True)
            raw_opt.symlink_to('../build.prop')
            self.fails('must be regular, found symlink', debugfs=stub, raw_image=raw)
            raw_opt.unlink()
            raw_opt.write_bytes(staged_opt.read_bytes())
            raw_opt.chmod(0o644)
            self.verify(debugfs=stub, raw_image=raw)
            staged_opt.unlink()
            self.fails('extra property file /system/etc/prop.default', debugfs=stub, raw_image=raw)
            raw_opt.unlink()
            # Extra .capex directly AND nested inside a raw-image APEX subdirectory fails.
            extra_capex = img_root / 'system/apex/com.android.stale.capex'
            extra_capex.write_bytes(b'x')
            self.fails('Raw system.img ships compressed APEX', debugfs=stub, raw_image=raw)
            extra_capex.unlink()
            nested_capex = img_root / 'system/apex/nested/com.android.stale.capex'
            nested_capex.parent.mkdir(parents=True, exist_ok=True)
            nested_capex.write_bytes(b'x')
            self.fails('Raw system.img ships compressed APEX.*nested/com.android.stale.capex',
                       debugfs=stub, raw_image=raw)
            shutil.rmtree(nested_capex.parent)
            # Same-size drift on regular AND symlinked versioned tethering APEX target both fail.
            raw_teth = img_root / 'system/apex/com.android.tethering.apex'
            orig_teth = raw_teth.read_bytes()
            raw_teth.write_bytes(b'X' * len(orig_teth))
            self.fails('APEX digest differs from staged tree', debugfs=stub, raw_image=raw)
            raw_teth.write_bytes(orig_teth)
            staged_teth = self.root / 'system/apex/com.android.tethering.apex'
            staged_teth.unlink()
            staged_ver = write_apex(self.root, 'system/apex/com.android.tethering@37.apex',
                                    package='com.android.tethering')
            staged_teth.symlink_to('com.android.tethering@37.apex')
            raw_teth.unlink()
            raw_ver = img_root / 'system/apex/com.android.tethering@37.apex'
            raw_ver.write_bytes(staged_ver.read_bytes())
            raw_teth.symlink_to('com.android.tethering@37.apex')
            self.verify(debugfs=stub, raw_image=raw)
            raw_ver.write_bytes(b'Y' * len(staged_ver.read_bytes()))
            self.fails('APEX digest differs from staged tree', debugfs=stub, raw_image=raw)
            raw_ver.unlink()
            raw_teth.unlink()
            raw_teth.write_bytes(orig_teth)
            staged_teth.unlink()
            staged_ver.unlink()
            write_apex(self.root, 'system/apex/com.android.tethering.apex', package='com.android.tethering')
            # Exact '/system' intermediate directory symlink inside both staging and raw image passes.
            staged_teth.unlink()
            staged_alias = self.root / 'system/apex_root_alias'
            staged_alias.symlink_to('/system')
            staged_ver = write_apex(self.root, 'system/apex/com.android.tethering@37.apex',
                                    package='com.android.tethering')
            staged_teth.symlink_to('/system/apex_root_alias/apex/com.android.tethering@37.apex')
            raw_teth.unlink()
            raw_alias = img_root / 'system/apex_root_alias'
            raw_alias.symlink_to('/system')
            raw_ver = img_root / 'system/apex/com.android.tethering@37.apex'
            raw_ver.write_bytes(staged_ver.read_bytes())
            raw_teth.symlink_to('/system/apex_root_alias/apex/com.android.tethering@37.apex')
            self.verify(debugfs=stub, raw_image=raw)
            raw_ver.unlink()
            raw_teth.unlink()
            raw_alias.unlink()
            raw_teth.write_bytes(orig_teth)
            staged_teth.unlink()
            staged_ver.unlink()
            staged_alias.unlink()
            staged_teth.write_bytes(orig_teth)
            # Unparseable / failing debugfs stat and ls outputs must fail closed.
            bad_stub = temp_path / 'bad_debugfs'
            bad_stub.write_text('#!/bin/sh\necho "unexpected noise"\nexit 0\n')
            bad_stub.chmod(0o755)
            self.fails('no /system_ext symlink|Unparseable', debugfs=bad_stub, raw_image=raw)
            bad_opt_stub = temp_path / 'bad_opt_debugfs'
            bad_opt_stub.write_text(
                '#!%s\n'
                'import subprocess, sys\n'
                'if sys.argv[2] == "stat /system/etc/prop.default":\n'
                '    print("garbled output")\n'
                '    sys.exit(0)\n'
                'sys.exit(subprocess.call([%r, *sys.argv[1:]]))\n'
                % (sys.executable, str(stub))
            )
            bad_opt_stub.chmod(0o755)
            self.fails('Unparseable debugfs stat output', debugfs=bad_opt_stub, raw_image=raw)
            bad_ls_err_stub = temp_path / 'bad_ls_err_debugfs'
            bad_ls_err_stub.write_text(
                '#!%s\n'
                'import subprocess, sys\n'
                'if sys.argv[2] == "ls -p /system/apex":\n'
                '    sys.stderr.write("ls: Inode is corrupted\\n")\n'
                '    sys.exit(0)\n'
                'sys.exit(subprocess.call([%r, *sys.argv[1:]]))\n'
                % (sys.executable, str(stub))
            )
            bad_ls_err_stub.chmod(0o755)
            self.fails('Empty or failed debugfs ls output', debugfs=bad_ls_err_stub, raw_image=raw)
            bad_ls_row_stub = temp_path / 'bad_ls_row_debugfs'
            bad_ls_row_stub.write_text(
                '#!%s\n'
                'import subprocess, sys\n'
                'if sys.argv[2] == "ls -p /system/apex":\n'
                '    print("/1/040755/0/0/.//")\n'
                '    print("malformed row")\n'
                '    sys.exit(0)\n'
                'sys.exit(subprocess.call([%r, *sys.argv[1:]]))\n'
                % (sys.executable, str(stub))
            )
            bad_ls_row_stub.chmod(0o755)
            self.fails('Malformed debugfs ls line', debugfs=bad_ls_row_stub, raw_image=raw)
            bad_ls_partial_stub = temp_path / 'bad_ls_partial_debugfs'
            bad_ls_partial_stub.write_text(
                '#!%s\n'
                'import subprocess, sys\n'
                'if sys.argv[2] == "ls -p /system/apex":\n'
                '    sys.stderr.write("debugfs 1.47.0 (5-Feb-2023)\\n")\n'
                '    sys.stderr.write("ls: Directory block checksum failed\\n")\n'
                '    print("/1/040755/0/0/.//")\n'
                '    print("/2/040755/0/0/..//")\n'
                '    sys.exit(0)\n'
                'sys.exit(subprocess.call([%r, *sys.argv[1:]]))\n'
                % (sys.executable, str(stub))
            )
            bad_ls_partial_stub.chmod(0o755)
            self.fails('debugfs ls reported errors', debugfs=bad_ls_partial_stub, raw_image=raw)
            self.verify(debugfs=stub, raw_image=raw)

    def test_google_and_internal_payload_fail(self):
        self.tree.put('system/product/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk')
        self.fails('Google/internal payload')
        shutil.rmtree(self.root / 'system/product/priv-app')
        self.tree.put('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
                      'ro.product.product.device=generic_arm64\nro.taku.image.distribution=internal-test-only\n')
        self.fails('internal-test-only')

    def test_pixel_only_payload_rejected_in_public_gsi(self):
        cam_runtime = runpy.run_path(
            str(ROOT / 'system/camera-pipeline/pixel/integration/runtime.py'),
            run_name='gsi_cam_runtime_under_test',
        )
        camera_install_rels = tuple('system/system_ext/' + dest for dest in cam_runtime['INSTALL'].values())
        for rel in (
            'system/system_ext/priv-app/MoseyApp/MoseyApp.apk',
            'system/system_ext/app/TakuPersonalProxy/TakuPersonalProxy.apk',
            'system/system_ext/lib64/taku-flclash/unwanted.so',
            *camera_install_rels,
        ):
            with self.subTest(rel=rel):
                path = self.tree.put(rel, b'pixel-only')
                self.fails('Pixel-only payload')
                path.unlink()

    def test_combined_gsi_and_core_gate_with_empty_dirs_resolver_and_raw_parity(self):
        sys.path.insert(0, str(ROOT / 'tests'))
        import apk_signing_fixture
        core = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'), run_name='gsi_test_core')
        artifact_tests = runpy.run_path(str(ROOT / 'tests/image-artifacts.test.py'), run_name='gsi_test_art')
        cert = artifact_tests['AOSP_TEST_CERTIFICATE']
        cfg = core['load_config']()
        # Populate the merged product/system_ext tree so with_core=True succeeds.
        prod_prop = self.root / 'system/product/etc/build.prop'
        prod_prop.write_text(prod_prop.read_text() + 'ro.boot.vendor.overlay.theme=com.android.internal.systemui.navbar.gestural\n')
        self.tree.put('system/product/overlay/NavigationBarModeGestural/NavigationBarModeGesturalOverlay.apk', b'overlay')
        self.tree.put('system/system_ext/overlay/TakuGestureOverlay/TakuGestureOverlay.apk',
                      apk_signing_fixture.sign(b'gesture', cert))
        for entry in cfg['requiredEntries']:
            rel = 'system/' + entry.replace('SYSTEM_EXT/', 'system_ext/').replace('PRODUCT/', 'product/').replace('SYSTEM/', '')
            if entry.endswith('.apk'):
                self.tree.put(rel, apk_signing_fixture.sign(entry.encode(), cert))
            else:
                self.tree.put(rel, b'#!/system/bin/sh\n', mode=0o755 if '/bin/' in '/' + entry else 0o644)
        self.tree.put('system/system_ext/etc/resolv.conf', 'nameserver 127.0.0.1\n')
        # M5: Empty top-level product/ and system_ext/ directories must not break merged Core verification.
        (self.root / 'product').mkdir(exist_ok=True)
        (self.root / 'system_ext').mkdir(exist_ok=True)
        report = VERIFY['verify_product'](self.root, with_core=True)
        self.assertEqual(report['core']['sourceLeakGate'], 'passed')
        # m6 + m1: Stale system/etc/resolv.conf, missing resolv.conf, or commented loopback fails combined GSI+Core gate.
        stale = self.tree.put('system/etc/resolv.conf', 'nameserver 192.0.2.1\n')
        with self.assertRaisesRegex(VERIFY['GsiViolation'], 'must not be installed in system'):
            VERIFY['verify_product'](self.root, with_core=True)
        stale.unlink()
        resolv = self.root / 'system/system_ext/etc/resolv.conf'
        resolv.unlink()
        with self.assertRaisesRegex(VERIFY['GsiViolation'], 'Missing loopback resolver'):
            VERIFY['verify_product'](self.root, with_core=True)
        self.tree.put('system/system_ext/etc/resolv.conf', '# nameserver 127.0.0.1\nnameserver 192.0.2.1\n')
        with self.assertRaisesRegex(VERIFY['GsiViolation'], 'Missing loopback resolver'):
            VERIFY['verify_product'](self.root, with_core=True)
        self.tree.put('system/system_ext/etc/resolv.conf', 'nameserver 127.0.0.1\n')
        # M8 + M4 + M3: Raw system.img parity covers required Core helpers, executable modes, and real camera payloads.
        cam_runtime = runpy.run_path(
            str(ROOT / 'system/camera-pipeline/pixel/integration/runtime.py'),
            run_name='gsi_cam_runtime_raw_check',
        )
        with tempfile.TemporaryDirectory() as temp:
            temp_path = Path(temp)
            img_root = temp_path / 'img_root'
            shutil.copytree(self.root / 'system', img_root / 'system', symlinks=True)
            (img_root / 'system_ext').symlink_to('/system/system_ext')
            (img_root / 'product').symlink_to('/system/product')
            raw = fake_ext4(temp_path / 'raw.img')
            stub = make_fake_debugfs(temp_path, img_root)
            ok = VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            self.assertEqual(ok['rootSymlinks'], {'/system_ext': '/system/system_ext', '/product': '/system/product'})
            # Removing taku-display-migrate ONLY from raw system.img must fail closed.
            raw_migrate = img_root / 'system/system_ext/bin/taku-display-migrate'
            saved = raw_migrate.read_bytes()
            raw_migrate.unlink()
            with self.assertRaisesRegex(VERIFY['GsiViolation'], 'taku-display-migrate'):
                VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            # Mutating taku-display-migrate bytes ONLY in raw system.img must fail closed.
            raw_migrate.write_bytes(saved + b'# drift')
            raw_migrate.chmod(0o755)
            with self.assertRaisesRegex(VERIFY['GsiViolation'], 'size mismatch|digest differs'):
                VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            # M4: Unchanged bytes with non-executable mode (0600) on raw helper must fail closed.
            raw_migrate.write_bytes(saved)
            raw_migrate.chmod(0o600)
            with self.assertRaisesRegex(VERIFY['GsiViolation'], 'non-executable mode 0600'):
                VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            raw_migrate.chmod(0o755)
            # Non-executable classpath JAR remains valid at 0644, while 0600 fails as unreadable.
            raw_jar = img_root / 'system/system_ext/framework/agentos-task-broker.jar'
            raw_jar.chmod(0o600)
            with self.assertRaisesRegex(VERIFY['GsiViolation'], 'unreadable mode 0600'):
                VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            raw_jar.chmod(0o644)
            # Injecting /system/etc/resolv.conf ONLY in raw system.img must fail closed.
            (img_root / 'system/etc').mkdir(parents=True, exist_ok=True)
            (img_root / 'system/etc/resolv.conf').write_text('nameserver 192.0.2.1\n')
            with self.assertRaisesRegex(VERIFY['GsiViolation'], 'must not contain /system/etc/resolv.conf'):
                VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
            (img_root / 'system/etc/resolv.conf').unlink()
            # M3: Injecting MoseyApp or any actual Pixel camera install path ONLY in raw system.img must fail closed.
            for raw_rel in (
                'system/system_ext/priv-app/MoseyApp/MoseyApp.apk',
                *('system/system_ext/' + dest for dest in cam_runtime['INSTALL'].values()),
            ):
                with self.subTest(raw_pixel_only=raw_rel):
                    bad = img_root / raw_rel
                    existed = bad.parent.exists()
                    bad.parent.mkdir(parents=True, exist_ok=True)
                    bad.write_bytes(b'pixel-only')
                    with self.assertRaisesRegex(VERIFY['GsiViolation'], 'Pixel-only payload'):
                        VERIFY['verify_product'](self.root, debugfs=stub, raw_image=raw, with_core=True)
                    bad.unlink()
                    if not existed and bad.parent.is_dir() and not any(bad.parent.iterdir()):
                        bad.parent.rmdir()

    def test_symlink_check_rejects_non_ext4(self):
        (self.root / 'system.img').write_bytes(b'\0' * 4096)
        self.fails('raw ext4', debugfs='debugfs')

    @unittest.skipUnless(HAVE_EXT4_TOOLS, 'mkfs.ext4/debugfs not installed')
    def test_root_symlinks_in_a_real_ext4_image(self):
        for links, expect in (({'system_ext': '/system/system_ext', 'product': '/system/product'}, None),
                              ({'system_ext': '/system_ext_wrong', 'product': '/system/product'}, '/system_ext ->'),
                              ({'product': '/system/product'}, 'no /system_ext symlink')):
            with self.subTest(links=links), tempfile.TemporaryDirectory() as temp:
                content = Path(temp) / 'root'
                shutil.copytree(self.root / 'system', content / 'system', symlinks=True)
                for name, target in links.items():
                    (content / name).symlink_to(target)
                image = Path(temp) / 'system.img'
                subprocess.run(['mkfs.ext4', '-q', '-F', '-d', str(content), str(image), '8M'], check=True)
                if expect:
                    self.fails(expect, debugfs=shutil.which('debugfs'), raw_image=image)
                else:
                    report = self.verify(debugfs=shutil.which('debugfs'), raw_image=image)
                    self.assertEqual(report['rootSymlinks'], {'/system_ext': '/system/system_ext',
                                                              '/product': '/system/product'})
                    # Mutating staging after packaging must fail the raw-image parity check.
                    prop = self.root / 'system/build.prop'
                    orig = prop.read_text()
                    self.tree.put('system/build.prop', orig + '# drift\n')
                    self.fails('differs from staged tree', debugfs=shutil.which('debugfs'), raw_image=image)
                    self.tree.put('system/build.prop', orig)
                    # Removing a required helper (taku-display-migrate) only from raw ext4 image must fail.
                    missing_dir = Path(temp) / 'root_missing_migrate'
                    shutil.copytree(content, missing_dir, symlinks=True)
                    (missing_dir / 'system/system_ext/bin/taku-display-migrate').unlink()
                    missing_img = Path(temp) / 'missing_migrate.img'
                    subprocess.run(['mkfs.ext4', '-q', '-F', '-d', str(missing_dir), str(missing_img), '8M'], check=True)
                    self.fails('taku-display-migrate', debugfs=shutil.which('debugfs'), raw_image=missing_img)


class DsuPackageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp.name)
        self.image = fake_ext4(self.dir / 'system.img')

    def tearDown(self):
        self.temp.cleanup()

    def test_package_contents_and_reproducibility(self):
        first = DSU['package'](self.image, self.dir / 'a', '20261202')
        second = DSU['package'](self.image, self.dir / 'b', '20261202')
        self.assertEqual(first, second)
        raw = self.image.read_bytes()
        out = self.dir / 'a'
        self.assertEqual(gzip.decompress((out / 'taku-gsi-arm64-20261202.system.img.gz').read_bytes()), raw)
        with zipfile.ZipFile(out / 'taku-gsi-arm64-20261202-dsu.zip') as archive:
            self.assertEqual(archive.namelist(), ['system.img'])
            self.assertEqual(archive.read('system.img'), raw)
        self.assertEqual(first['system'], {'filesystem': 'ext4', 'convertedFromSparse': False,
                                           'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()})
        for line in (out / 'SHA256SUMS').read_text().splitlines():
            digest, name = line.split('  ')
            self.assertEqual(hashlib.sha256((out / name).read_bytes()).hexdigest(), digest)
        self.assertEqual(json.loads((out / 'dsu-manifest.json').read_text()), first)
        start = first['install']['start']
        self.assertEqual(start[start.index('KEY_SYSTEM_SIZE') + 1], str(len(raw)))
        self.assertIn('com.android.dynsystem/com.android.dynsystem.VerificationActivity', start)

    def test_sparse_image_is_converted(self):
        sparse = self.dir / 'sparse.img'
        sparse.write_bytes((0xED26FF3A).to_bytes(4, 'little') + b'\0' * 4092)
        with self.assertRaisesRegex(DSU['DsuError'], '--simg2img'):
            DSU['package'](sparse, self.dir / 'x', '1')
        tool = self.dir / 'simg2img'
        tool.write_text('#!%s\nimport shutil,sys\nshutil.copyfile(%r, sys.argv[2])\n' % (sys.executable, str(self.image)))
        tool.chmod(0o755)
        manifest = DSU['package'](sparse, self.dir / 'y', '1', simg2img=tool, keep_raw=self.dir / 'raw.img')
        self.assertTrue(manifest['system']['convertedFromSparse'])
        self.assertEqual((self.dir / 'raw.img').read_bytes(), self.image.read_bytes())

    def test_rejections(self):
        (self.dir / 'junk.img').write_bytes(b'\0' * 4096)
        with self.assertRaisesRegex(DSU['DsuError'], 'neither'):
            DSU['package'](self.dir / 'junk.img', self.dir / 'o1', '1')
        odd = fake_ext4(self.dir / 'odd.img', 4096 * 2 + 100)
        with self.assertRaisesRegex(DSU['DsuError'], 'multiple'):
            DSU['package'](odd, self.dir / 'o2', '1')
        with self.assertRaisesRegex(DSU['DsuError'], 'build number'):
            DSU['package'](self.image, self.dir / 'o3', '../x')
        (self.dir / 'o4').mkdir()
        (self.dir / 'o4/stale').write_text('x')
        with self.assertRaisesRegex(DSU['DsuError'], 'not empty'):
            DSU['package'](self.image, self.dir / 'o4', '1')


def device_response(ok=True, result=None):
    # Same envelope as core/taku-device.sh.
    if result is None:
        result = {'schema': 'taku.device-capabilities/1',
                  'capabilities': [{'id': 'aec', 'status': 'unavailable', 'reason': 'AEC_UNAVAILABLE'}]}
    body = {'protocol': 'taku/0.1', 'type': 'response', 'id': 'device-cli', 'ok': ok}
    body['result' if ok else 'error'] = result
    return json.dumps(body)


def healthy(variant):
    obs = {'bootCompleted': '1\n', 'gsiRunning': '1\n', 'selinux': 'Enforcing\n',
           'vintf': 'Device manifest <==> framework compatibility matrix? compatible? true\n',
           'fatal': '0\n', 'rootLinks': '/system/system_ext\n/system/product\n', 'avcDenials': '3\n'}
    if variant == 'taku':
        obs.update({
            'productName': 'lineage_taku_gsi_arm64', 'takuTarget': 'gsi', 'debuggable': '1', 'adbSecure': '1',
            'takuAvcDenials': '0', 'services': ''.join('%s=running\n' % s for s in CF['TAKU_SERVICES']),
            'packages': ''.join('%s=package:/system_ext/app/x.apk\n' % p for p in CF['TAKU_PACKAGES']),
            'homeRole': 'org.agentos.agent\n', 'assistantRole': 'org.agentos.agent\n',
            'ime': CF['IME'] + '\n', 'voiceModels': '12\n', 'virtualDisplay': 'true\n',
            'deviceProbe': device_response(),
        })
    return obs


class CuttlefishReportTest(unittest.TestCase):
    def test_healthy_control_group_passes(self):
        results = {v: CF['evaluate'](v, healthy(v)) for v in ('baseline', 'taku')}
        self.assertTrue(all(c['scope'] == 'generic' for c in results['baseline']))
        self.assertTrue(CF['summarize'](results)['passed'])

    def test_product_probe_reads_the_product_partition(self):
        # A GSI's /system/build.prop carries ro.product.system.name=generic_system.
        self.assertEqual(CF['PROBES']['productName'], 'getprop ro.product.product.name')
        obs = healthy('taku')
        obs['productName'] = 'generic_system\n'
        checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
        self.assertFalse(checks['product'])

    def test_failures_are_reported_per_check(self):
        for variant, key, value, check in (
            ('taku', 'services', 'taku_broker=stopped\n', 'coreServices'),
            ('taku', 'selinux', 'Permissive\n', 'selinuxEnforcing'),
            ('taku', 'deviceProbe', 'sh: not found', 'deviceProbe'),
            ('taku', 'takuAvcDenials', '2\n', 'noTakuAvcDenials'),
            ('baseline', 'rootLinks', '\n', 'mergedRootSymlinks'),
            ('baseline', 'vintf', '', 'vintfCompatible'),
        ):
            with self.subTest(check=check):
                obs = healthy(variant)
                obs[key] = value
                checks = {c['id']: c['passed'] for c in CF['evaluate'](variant, obs)}
                self.assertFalse(checks[check])
                other = 'taku' if variant == 'baseline' else 'baseline'
                report = CF['summarize']({variant: CF['evaluate'](variant, obs),
                                          other: CF['evaluate'](other, healthy(other))})
                self.assertFalse(report['passed'])

    def test_device_probe_envelope(self):
        script = (ROOT / 'core/taku-device.sh').read_text()
        self.assertIn('"protocol":"taku/0.1","type":"response","id":"device-cli","ok":true,"result":%s', script)
        bare = json.dumps({'schema': 'taku.device-capabilities/1', 'capabilities': [{'id': 'aec'}]})
        for value in (device_response(ok=False, result={'code': 'X'}), bare,
                      device_response(result={'schema': 'taku.device-capabilities/1', 'capabilities': []}),
                      device_response(result={'schema': 'other', 'capabilities': [{'id': 'aec'}]}), ''):
            with self.subTest(value=value):
                obs = healthy('taku')
                obs['deviceProbe'] = value
                checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
                self.assertFalse(checks['deviceProbe'])

    def test_assistant_role_must_be_the_agent(self):
        # Same holder the HOME/ASSISTANT policy enforces on devices.
        self.assertIn("android.app.role.ASSISTANT org.agentos.agent", (ROOT / 'image/runtime/start').read_text())
        for value in ('org.agentos.assistant\n', '\n', 'org.agentos.agent\norg.agentos.assistant\n'):
            with self.subTest(value=value):
                obs = healthy('taku')
                obs['assistantRole'] = value
                checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
                self.assertFalse(checks['assistantRole'])

    def test_unreadable_logs_are_not_zero_denials_or_crashes(self):
        for name in ('avcDenials', 'takuAvcDenials', 'fatal'):
            self.assertNotIn(name, CF['PROBES'], 'log counts must not run as shell probes')
        counts = CF['count_logs'](lambda buffer: None)
        self.assertEqual(counts, {'avcDenials': 'AVC_READ_FAILED', 'takuAvcDenials': 'AVC_READ_FAILED',
                                  'fatal': 'CRASH_READ_FAILED'})
        obs = healthy('taku')
        obs.update(counts)
        checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
        self.assertFalse(checks['avcDenialsRecorded'])
        self.assertFalse(checks['noTakuAvcDenials'])
        self.assertFalse(checks['noCrashes'])

    def test_log_read_requires_adb_and_logcat_success(self):
        sentinel = CF['LOG_EXIT_SENTINEL']
        self.assertEqual(CF['log_lines'](0, 'a\nb\n%s0\n' % sentinel), ['a', 'b'])
        self.assertEqual(CF['log_lines'](0, '%s0\n' % sentinel), [])
        for code, output in ((0, 'a\n%s1\n' % sentinel),          # logcat failed
                             (0, 'a\n'),                            # transport cut before the sentinel
                             (0, 'a\n%s0\ntrailing\n' % sentinel),  # sentinel not last
                             (1, 'a\n%s0\n' % sentinel),            # adb failed
                             (0, '')):
            with self.subTest(code=code, output=output):
                self.assertIsNone(CF['log_lines'](code, output))

    @unittest.skipUnless(shutil.which('sh'), 'POSIX shell required')
    def test_large_log_streams_and_counts_single_records(self):
        """A log far beyond ARG_MAX with one AVC and one fatal record must count each as 1.

        The fake toolbox mirrors Android, where printf is an external command: any printf
        argument over 128 KiB fails, so the previous `out=$(logcat); printf "$out"` probe
        read an empty stream and reported 0.
        """
        filler = 'I/ActivityManager( 123): ' + 'x' * 100 + '\n'
        records = {
            'all': filler * 12000 + 'W/foo: type=1400 avc:  denied { read } for scontext=u:r:taku_broker:s0\n'
                   + filler * 12000,
            'crash': filler * 12000 + 'E/AndroidRuntime: FATAL EXCEPTION: main\n' + filler * 100,
        }
        with tempfile.TemporaryDirectory() as temp:
            bin_dir = Path(temp) / 'bin'
            bin_dir.mkdir()
            for buffer, text in records.items():
                (Path(temp) / buffer).write_text(text)
            self.assertGreater(len(records['all']), 1024 * 1024)
            (bin_dir / 'logcat').write_text('#!/bin/sh\n[ "$1 $2" = "-d -b" ] || exit 2\n'
                                            'exec cat "%s/$3"\n' % temp)
            (bin_dir / 'printf').write_text('#!/bin/sh\nfor a; do [ ${#a} -le 131072 ] || '
                                            '{ echo "printf: Argument list too long" >&2; exit 126; }; done\n'
                                            'exec /usr/bin/printf "$@"\n')
            for tool in bin_dir.iterdir():
                tool.chmod(0o755)
            env = {'PATH': '%s:/usr/bin:/bin' % bin_dir}

            def read(buffer):
                result = subprocess.run(['sh', '-c', CF['log_command'](buffer)], capture_output=True,
                                        text=True, env=env)
                return CF['log_lines'](result.returncode, result.stdout)

            counts = CF['count_logs'](read)
            self.assertEqual(counts, {'avcDenials': '1\n', 'takuAvcDenials': '1\n', 'fatal': '1\n'})
            obs = healthy('taku')
            obs.update(counts)
            checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
            self.assertTrue(checks['avcDenialsRecorded'])
            self.assertFalse(checks['noTakuAvcDenials'])
            self.assertFalse(checks['noCrashes'])

            # The fake really enforces the limit: the old capture-and-printf probe, with printf
            # resolved to the external tool as on Android (host shells use a builtin), reads nothing.
            old = subprocess.run(['sh', '-c', 'out=$(logcat -d -b all 2>&1) || exit 9; '
                                  '"%s" "%%s\\n" "$out" | grep -c "avc:  denied"' % (bin_dir / 'printf')],
                                 capture_output=True, text=True, env=env)
            self.assertEqual(old.stdout.strip(), '0')
            self.assertIn('Argument list too long', old.stderr)

            # logcat failing after partial output is a failed read, not a partial count.
            (bin_dir / 'logcat').write_text('#!/bin/sh\necho "avc:  denied { read } taku"\nexit 1\n')
            self.assertEqual(CF['count_logs'](read)['avcDenials'], 'AVC_READ_FAILED')

    def test_host_read_log_fails_closed_on_adb_errors_and_timeouts(self):
        sentinel = CF['LOG_EXIT_SENTINEL']
        host = CF['Host'](Path('/host'), Path('/images'), Path('/out'), 'serial', io.StringIO())
        big = 'line\n' * 300000
        for outcome, expected in (
                ((0, big + 'avc:  denied taku\n' + sentinel + '0\n'), 300001),
                ((255, big + sentinel + '0\n'), None),
                ((0, big), None),
                (subprocess.TimeoutExpired('adb', 1), None)):
            with self.subTest(expected=expected):
                def fake_run(args, **kwargs):
                    self.assertEqual(args[-1], CF['log_command']('all'))
                    if isinstance(outcome, Exception):
                        raise outcome
                    return subprocess.CompletedProcess(args, outcome[0], outcome[1], '')
                with unittest.mock.patch.object(CF['subprocess'], 'run', fake_run):
                    lines = host.read_log('all')
                self.assertEqual(None if lines is None else len(lines), expected)
        self.assertLess(len(host.log.getvalue()), 4096, 'host.log must not hold whole buffers')

    def test_dsu_reboot_waits_for_a_new_boot_and_regains_root(self):
        class FakeHost(CF['Host']):
            def __init__(self):
                super().__init__(Path('/host'), Path('/images'), Path('/out'), '127.0.0.1:6520', io.StringIO())
                self.calls, self.boot = [], 'old'

            def run(self, args, **kwargs):
                assert '-s' not in args
                return self.adb(*args[1:], **kwargs)

            def adb(self, *args, **kwargs):
                self.calls.append(args)
                if args == ('devices',):
                    return self.serial + '\tdevice\n'
                if 'install' in args:
                    assert self.calls[-2] == ('shell', 'gsi_tool', 'wipe')
                    assert args[:4] == ('shell', '-T', 'gsi_tool', 'install')
                    assert '--wipe' not in args
                    assert '--no-reboot' in args
                    assert args[args.index('--userdata-size') + 1] == '8589934592'
                    assert kwargs['stdin'].read() == b'x' * 4096
                return ''

            def shell(self, command, **kwargs):
                if 'boot_id' in command:
                    # The old adbd keeps answering for a while after `adb reboot`.
                    reads = sum(1 for c in self.calls if c == ('boot_id',))
                    self.calls.append(('boot_id',))
                    return ('old' if reads < 3 else 'new') + '\n'
                return '1\n'

        host = FakeHost()
        with tempfile.TemporaryDirectory() as temp, unittest.mock.patch.object(CF['time'], 'sleep'):
            image = Path(temp) / 'system.img'
            image.write_bytes(b'x' * 4096)
            host.install_dsu(image)
        adb = [c for c in host.calls if c != ('boot_id',)]
        reboot = adb.index(('reboot',))
        self.assertEqual(adb[reboot + 1], ('wait-for-disconnect',))
        self.assertEqual(adb[reboot + 2], ('connect', host.serial))
        self.assertEqual(adb[-4:], [('root',), ('connect', host.serial), ('devices',), ('wait-for-device',)])
        self.assertGreaterEqual(sum(1 for c in host.calls if c == ('boot_id',)), 4)

    @unittest.skipUnless(shutil.which('sh') and shutil.which('grep'), 'POSIX shell required')
    def test_crash_probe_executes_and_fails_closed(self):
        for body, expected, passed in (
            ('echo "logcat error 0" >&2; exit 1', 'CRASH_READ_FAILED', False),
            ('echo "FATAL EXCEPTION: main"; echo "UnsatisfiedLinkError"', '2', False),
            ('echo "ordinary message"', '0', True),
            ('exit 0', '0', True),
        ):
            with self.subTest(body=body), tempfile.TemporaryDirectory() as temp:
                tool = Path(temp) / 'logcat'
                tool.write_text('#!/bin/sh\n' + body + '\n')
                tool.chmod(0o755)
                result = subprocess.run(['sh', '-c', CF['log_command']('crash')], capture_output=True,
                                        text=True, env={'PATH': temp + ':/usr/bin:/bin'})
                fatal = CF['count_logs'](lambda buffer: CF['log_lines'](result.returncode, result.stdout))['fatal']
                self.assertEqual(fatal.strip(), expected)
                for variant in ('baseline', 'taku'):
                    obs = healthy(variant)
                    obs['fatal'] = fatal
                    checks = {c['id']: c['passed'] for c in CF['evaluate'](variant, obs)}
                    self.assertEqual(checks['noCrashes'], passed)

    def test_malformed_crash_counts_never_pass(self):
        for output in ('', 'CRASH_READ_FAILED\n0', 'error 0', '0\nerror', None):
            obs = healthy('baseline')
            obs['fatal'] = output
            checks = {c['id']: c['passed'] for c in CF['evaluate']('baseline', obs)}
            self.assertFalse(checks['noCrashes'], output)

    def test_refuses_non_arm64_kvm_host(self):
        if CF['platform'].machine() in ('aarch64', 'arm64'):
            self.skipTest('ARM64 host')
        with tempfile.TemporaryDirectory() as temp, self.assertRaisesRegex(SystemExit, 'ARM64'):
            CF['main'](['--cvd-host', temp, '--cf-images', temp, '--baseline', temp, '--taku', temp,
                        '--output', str(Path(temp) / 'out')])


class CuttlefishHostTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        patch = unittest.mock.patch.dict(os.environ, HOME=self.temp.name, ADB_VENDOR_KEYS='')
        patch.start()
        self.addCleanup(patch.stop)

    def host(self, **kwargs):
        return CF['Host'](Path('/host'), Path('/images'), Path('/out'), '127.0.0.1:6520', io.StringIO(), **kwargs)

    def test_launch_isolates_usb_and_preserves_upstream_defaults(self):
        for options in ({}, {'vm_manager': 'qemu_cli', 'data_image_mb': 12288},
                        {'userdata_format': 'f2fs', 'data_image_mb': 12288},
                        {'vm_manager': 'qemu_cli', 'userdata_format': 'ext4', 'boot_timeout': 1200,
                         'data_image_mb': 12288}):
            with self.subTest(options=options):
                host = self.host(**options)
                with unittest.mock.patch.object(host, 'run') as run, unittest.mock.patch.object(host, 'wait_boot') as wait:
                    host.launch()
                command = run.call_args.args[0]
                self.assertIn('--enable_usb=false', command)
                self.assertIn('--resume=false', command)
                for name in ('vm_manager', 'userdata_format'):
                    flags = [v for v in command if str(v).startswith('--' + name + '=')]
                    self.assertEqual(flags, ['--%s=%s' % (name, options[name])] if name in options else [])
                policies = [v for v in command if str(v).startswith('--data_policy=')]
                self.assertEqual(policies, ['--data_policy=always_create'] if 'userdata_format' in options else [])
                sizes = [v for v in command if str(v).startswith('--blank_data_image_mb=')]
                self.assertEqual(sizes, ['--blank_data_image_mb=12288'] if 'userdata_format' in options else [])
                self.assertEqual(run.call_args.kwargs['timeout'], options.get('boot_timeout', CF['BOOT_TIMEOUT']))
                wait.assert_called_once_with()

    def test_format_requires_a_valid_precomputed_size_before_launch(self):
        for size in (None, 0, -1, 2147483648):
            with self.subTest(size=size):
                host = self.host(userdata_format='ext4', data_image_mb=size)
                with unittest.mock.patch.object(host, 'run') as run, self.assertRaisesRegex(ValueError, 'data_image_mb'):
                    host.launch()
                run.assert_not_called()

    def test_data_image_sizing_rounds_up_and_rejects_integer_overflow(self):
        for image_bytes, expected in ((4096, 5588), (1024 ** 2, 5588), (1024 ** 2 + 4096, 5590)):
            self.assertEqual(CF['data_image_size_mb'](image_bytes, 1024), expected)
        self.assertEqual(CF['data_image_size_mb'](1024 ** 2, 1181113956), 2147483646)
        for image_bytes, userdata in ((4096, 1181113957), (2147483647 * 1024 ** 2, 1)):
            with self.assertRaisesRegex(ValueError, 'stock data image size.*supported range'):
                CF['data_image_size_mb'](image_bytes, userdata)
        self.assertEqual(CF['data_image_size_mb'](4 * 1024 ** 3, 8192, 8 * 1024 ** 3), 26066)
        self.assertEqual(CF['data_image_size_mb'](4 * 1024 ** 3, 8192, 32 * 1024 ** 3), 49584)
        with self.assertRaisesRegex(ValueError, 'stock data image size.*supported range'):
            CF['data_image_size_mb'](4096, 1, 2147483647 * 1024 ** 2)

    def test_new_wait_does_not_reuse_state_from_before_reboot(self):
        for wait in ('wait_device', 'wait_boot'):
            for old_state in ('device', 'unauthorized'):
                with self.subTest(wait=wait, old_state=old_state):
                    host = self.host(boot_timeout=12)
                    host.last_adb_state = old_state
                    now = [0.0]

                    def run(args, **kwargs):
                        self.assertEqual(args[1:], ['connect', host.serial])
                        now[0] += kwargs['timeout']
                        raise subprocess.TimeoutExpired(args, kwargs['timeout'])

                    with unittest.mock.patch.object(host, 'run', side_effect=run), \
                            unittest.mock.patch.object(CF['time'], 'monotonic', side_effect=lambda: now[0]), \
                            unittest.mock.patch.object(CF['time'], 'sleep', side_effect=lambda t: now.__setitem__(0, now[0] + t)):
                        with self.assertRaisesRegex(RuntimeError, 'last ADB state: unknown') as error:
                            getattr(host, wait)()
                    self.assertNotIn('unauthorized', str(error.exception))
                    self.assertEqual(now[0], 12)

    def test_tcp_connect_retries_after_transport_disappears(self):
        host = self.host(boot_timeout=100)
        waits = 0

        def adb(*args, **kwargs):
            nonlocal waits
            if args == ('wait-for-device',):
                waits += 1
                if waits < 3:
                    raise subprocess.TimeoutExpired(args, kwargs['timeout'])
            if args == ('shell', 'cat /proc/sys/kernel/random/boot_id'):
                return 'new\n'
            return '1\n'

        with unittest.mock.patch.object(host, 'adb', side_effect=adb), \
                unittest.mock.patch.object(host, 'run', return_value='') as calls, \
                unittest.mock.patch.object(CF['time'], 'sleep'):
            self.assertEqual(host.wait_boot(previous_boot_id='old'), 'new')
        connects = [c for c in calls.call_args_list if c.args[0] == [Path('/host/bin/adb'), 'connect', host.serial]]
        self.assertEqual(len(connects), 3)

    def test_disconnected_transport_obeys_total_boot_deadline(self):
        host = self.host(boot_timeout=12)
        now = [0.0]

        def adb(*args, **kwargs):
            if args == ('wait-for-device',):
                now[0] += kwargs['timeout']
                raise subprocess.TimeoutExpired(args, kwargs['timeout'])
            return ''

        with unittest.mock.patch.object(host, 'adb', side_effect=adb), \
                unittest.mock.patch.object(host, 'run', return_value=''), \
                unittest.mock.patch.object(CF['time'], 'monotonic', side_effect=lambda: now[0]), \
                unittest.mock.patch.object(CF['time'], 'sleep', side_effect=lambda t: now.__setitem__(0, now[0] + t)):
            with self.assertRaisesRegex(RuntimeError, '12 seconds'):
                host.wait_boot(previous_boot_id='old')
        self.assertEqual(now[0], 12)

    def test_failed_wipe_only_tolerates_confirmed_empty_install(self):
        for status in ('normal\n', 'installed\ndisabled\n', '', 'error', 'status-error'):
            with self.subTest(status=status), tempfile.TemporaryDirectory() as temp:
                image = fake_ext4(Path(temp) / 'system.img')
                host = self.host()

                def adb(*args, **kwargs):
                    if args == ('shell', 'gsi_tool', 'wipe'):
                        raise RuntimeError('wipe failed')
                    if args == ('shell', 'gsi_tool', 'status'):
                        if status == 'status-error':
                            raise RuntimeError('status failed')
                        return status
                    return ''

                with unittest.mock.patch.object(host, 'adb', side_effect=adb) as calls, \
                        unittest.mock.patch.object(host, 'wait_device'), \
                        unittest.mock.patch.object(host, 'wait_boot'), \
                        unittest.mock.patch.object(host, 'boot_id', return_value='old'):
                    if status == 'normal\n':
                        host.install_dsu(image)
                    else:
                        with self.assertRaises(RuntimeError):
                            host.install_dsu(image)
                installs = [c for c in calls.call_args_list if 'install' in c.args]
                self.assertEqual(len(installs), int(status == 'normal\n'))

    def test_wait_for_device_nonzero_exit_retries_through_real_subprocess(self):
        root = Path(self.temp.name)
        (root / 'bin').mkdir()
        tool = root / 'bin/adb'
        tool.write_text('#!' + sys.executable + '\n' + '''
import pathlib, sys
args = sys.argv[1:]
root = pathlib.Path(__file__).resolve().parent.parent
if args == ['connect', '127.0.0.1:6520']:
    pass
elif args == ['devices']:
    print('127.0.0.1:6520\\tdevice')
else:
    assert args == ['-s', '127.0.0.1:6520', 'wait-for-device'], args
    counter = root / 'waits'
    count = int(counter.read_text()) + 1 if counter.exists() else 1
    counter.write_text(str(count))
    if count < 3:
        print('error: transport is closing', file=sys.stderr)
        sys.exit(1)
''')
        tool.chmod(0o755)
        host = CF['Host'](root, root, root, '127.0.0.1:6520', io.StringIO(), boot_timeout=30)
        with unittest.mock.patch.object(CF['time'], 'sleep'):
            host.wait_device()
        self.assertEqual((root / 'waits').read_text(), '3')
        self.assertIn('transport is closing', host.log.getvalue())

    def test_persistent_transport_errors_respect_deadline(self):
        for failure in ('nonzero', 'timeout'):
            with self.subTest(failure=failure):
                host = self.host(boot_timeout=12)
                now = [0.0]

                def run(args, **kwargs):
                    self.assertGreater(kwargs['timeout'], 0)
                    self.assertLessEqual(kwargs['timeout'], 12 - now[0])
                    if args[-1] == 'devices':
                        return host.serial + '\toffline\n'
                    if args[-1] == 'wait-for-device':
                        if failure == 'timeout':
                            now[0] += kwargs['timeout']
                            raise subprocess.TimeoutExpired(args, kwargs['timeout'])
                        raise RuntimeError('Command failed (1): transport closing')
                    return ''

                with unittest.mock.patch.object(host, 'run', side_effect=run), \
                        unittest.mock.patch.object(CF['time'], 'monotonic', side_effect=lambda: now[0]), \
                        unittest.mock.patch.object(CF['time'], 'sleep', side_effect=lambda t: now.__setitem__(0, now[0] + t)):
                    with self.assertRaisesRegex(RuntimeError, '12 seconds.*offline'):
                        host.wait_device()
                self.assertEqual(now[0], 12)

    def test_unauthorized_is_diagnosed_in_transport_and_boot_waits(self):
        for wait in ('wait_device', 'wait_boot'):
            with self.subTest(wait=wait):
                host = self.host(boot_timeout=12)
                now = [0.0]

                def run(args, **kwargs):
                    if args[-1] == 'devices':
                        return 'List of devices attached\nother\tdevice\n' + host.serial + '\tunauthorized\n'
                    return ''

                with unittest.mock.patch.object(host, 'run', side_effect=run), \
                        unittest.mock.patch.object(CF['time'], 'monotonic', side_effect=lambda: now[0]), \
                        unittest.mock.patch.object(CF['time'], 'sleep', side_effect=lambda t: now.__setitem__(0, now[0] + t)):
                    with self.assertRaisesRegex(RuntimeError, '12 seconds.*unauthorized') as error:
                        getattr(host, wait)()
                for text in ('ro.adb.secure=1', '--adb-vendor-keys', 'ADB_VENDOR_KEYS', 'public key', host.serial):
                    self.assertIn(text, str(error.exception))
                    self.assertIn(text, host.log.getvalue())
                self.assertEqual(host.log.getvalue().count('ADB unauthorized'), 1)
                self.assertEqual(now[0], 12)

    def test_authorization_can_recover_and_other_serials_are_ignored(self):
        host = self.host(boot_timeout=30)
        states = iter(('unauthorized', 'device'))

        def run(args, **kwargs):
            if args[-1] == 'devices':
                return 'other\tunauthorized\n' + host.serial + '\t' + next(states) + '\n'
            return ''

        with unittest.mock.patch.object(host, 'run', side_effect=run), unittest.mock.patch.object(CF['time'], 'sleep'):
            host.wait_device()
        self.assertEqual(host.last_adb_state, 'device')
        self.assertEqual(host.log.getvalue().count('ADB unauthorized'), 1)
        with self.assertRaises(RuntimeError) as error:
            host.remaining(0)
        self.assertNotIn('unauthorized', str(error.exception))

    def test_disconnect_timeout_still_requires_new_completed_boot(self):
        for mode in ('success', 'old-boot', 'incomplete-boot'):
            with self.subTest(mode=mode):
                host = self.host(boot_timeout=12)
                now, reads = [0.0], [0]

                def run(args, **kwargs):
                    command = list(map(str, args[1:]))
                    if command == ['devices']:
                        return host.serial + '\tdevice\n'
                    if command == ['connect', host.serial]:
                        return ''
                    self.assertEqual(command[:2], ['-s', host.serial])
                    command = command[2:]
                    if command == ['wait-for-disconnect']:
                        self.assertEqual(kwargs['timeout'], 12)
                        now[0] += kwargs['timeout']
                        raise subprocess.TimeoutExpired(args, kwargs['timeout'])
                    if command == ['shell', 'cat /proc/sys/kernel/random/boot_id']:
                        reads[0] += 1
                        return 'old\n' if mode == 'old-boot' or reads[0] < 3 else 'new\n'
                    if command == ['shell', 'getprop sys.boot_completed']:
                        return '0\n' if mode == 'incomplete-boot' else '1\n'
                    return ''

                image = fake_ext4(Path(self.temp.name) / 'system.img')
                with unittest.mock.patch.object(host, 'run', side_effect=run) as calls, \
                        unittest.mock.patch.object(CF['time'], 'monotonic', side_effect=lambda: now[0]), \
                        unittest.mock.patch.object(CF['time'], 'sleep', side_effect=lambda t: now.__setitem__(0, now[0] + t)):
                    if mode == 'success':
                        host.install_dsu(image)
                    else:
                        with self.assertRaisesRegex(RuntimeError, '12 seconds'):
                            host.install_dsu(image)
                        self.assertEqual(now[0], 24)  # disconnect budget plus one boot deadline
                self.assertIn('still requiring a new completed boot', host.log.getvalue())
                self.assertGreaterEqual(reads[0], 3)
                roots = [c for c in calls.call_args_list if c.args[0][-1] == 'root']
                self.assertEqual(len(roots), 2 if mode == 'success' else 1)

    def test_real_subprocess_receives_exact_binary_stream_and_strict_install_options(self):
        # Exercise Host.run and its file descriptor across a real process boundary.
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'bin').mkdir()
            image = root / 'system.img'
            image.write_bytes(bytes(range(256)) * 256)
            tool = root / 'bin/adb'
            tool.write_text('#!' + sys.executable + '\n' + '''
import hashlib, json, os, pathlib, sys
args = sys.argv[1:]
if args[0] in ('connect', 'devices'):
    assert args == ['connect', '127.0.0.1:6520'] or args == ['devices'], args
else:
    assert args[:2] == ['-s', '127.0.0.1:6520'], args
    args = args[2:]
root = pathlib.Path(__file__).resolve().parent.parent
(root / 'env.json').write_text(json.dumps({key: os.environ.get(key) for key in ('HOME', 'ADB_VENDOR_KEYS')}))
with (root / 'calls.jsonl').open('a') as log:
    log.write(json.dumps(args) + '\\n')
if 'install' in args:
    assert args[:4] == ['shell', '-T', 'gsi_tool', 'install'], args
    assert '--wipe' not in args and '--no-reboot' in args, args
    assert args[args.index('--gsi-size') + 1] == '65536', args
    assert args[args.index('--userdata-size') + 1] == '1073741824', args
    (root / 'digest').write_text(hashlib.sha256(sys.stdin.buffer.read()).hexdigest())
elif args == ['shell', 'cat /proc/sys/kernel/random/boot_id']:
    print('new' if (root / 'rebooted').exists() else 'old')
elif args == ['shell', 'getprop sys.boot_completed']:
    print('1')
elif args == ['reboot']:
    (root / 'rebooted').touch()
elif args == ['devices']:
    print('List of devices attached\\n127.0.0.1:6520\\tdevice')
''')
            tool.chmod(0o755)
            key = root / 'test-key'
            key.write_text('synthetic-key-content')
            host = CF['Host'](root, root, root, '127.0.0.1:6520', io.StringIO(), userdata_size_mb=1024,
                              adb_vendor_keys=[key])
            host.install_dsu(image)
            self.assertEqual(json.loads((root / 'env.json').read_text()),
                             {'HOME': str(root), 'ADB_VENDOR_KEYS': str(key)})
            self.assertNotIn('synthetic-key-content', host.log.getvalue())
            self.assertEqual((root / 'digest').read_text(), hashlib.sha256(image.read_bytes()).hexdigest())
            calls = [json.loads(line) for line in (root / 'calls.jsonl').read_text().splitlines()]
            install = next(i for i, c in enumerate(calls) if 'install' in c)
            self.assertEqual(calls[install - 1], ['shell', 'gsi_tool', 'wipe'])
            self.assertEqual(calls[install + 1], ['shell', 'gsi_tool', 'enable'])
            self.assertEqual(calls[calls.index(['reboot']) + 2], ['connect', host.serial])


class CuttlefishKeysTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.default = self.root / '.android/adbkey'
        self.default.parent.mkdir()
        self.default.write_text('synthetic-default-key')
        patch = unittest.mock.patch.dict(os.environ, HOME=str(self.root), ADB_VENDOR_KEYS='')
        patch.start()
        self.addCleanup(patch.stop)

    def test_original_home_key_survives_each_variant_home(self):
        for variant in ('baseline', 'taku'):
            host = CF['Host'](self.root, self.root, self.root / variant, 'serial', io.StringIO())
            self.assertEqual(host.env['HOME'], str(self.root / variant))
            self.assertEqual(host.env['ADB_VENDOR_KEYS'], str(self.default))
        self.assertEqual(os.environ['HOME'], str(self.root))
        self.assertEqual(os.environ['ADB_VENDOR_KEYS'], '')
        self.assertEqual(self.default.read_text(), 'synthetic-default-key')

    def test_cli_and_environment_keys_merge_without_implicit_default(self):
        key = self.root / 'explicit-key'
        key.write_text('synthetic-explicit-key')
        directory = self.root / 'keys'
        directory.mkdir()
        for env, cli, expected in (
            ('', [key], [key]),
            (str(directory), None, [directory]),
            (os.pathsep.join(map(str, (directory, key))), [key, directory], [key, directory]),
        ):
            with self.subTest(env=env, cli=cli), unittest.mock.patch.dict(os.environ, ADB_VENDOR_KEYS=env):
                self.assertEqual(CF['resolve_adb_vendor_keys'](cli), os.pathsep.join(map(str, expected)))

    def test_no_key_is_allowed_but_invalid_paths_fail_closed(self):
        self.default.unlink()
        self.assertIsNone(CF['resolve_adb_vendor_keys']())
        for path in (self.default, self.root / 'missing-directory'):
            with self.assertRaisesRegex(ValueError, 'existing, readable'):
                CF['resolve_adb_vendor_keys']([path])
        key = self.root / 'unreadable'
        key.touch()
        for path in (key, self.root):
            with unittest.mock.patch.object(CF['os'], 'access', return_value=False), \
                    self.assertRaisesRegex(ValueError, 'readable file or searchable directory'):
                CF['resolve_adb_vendor_keys']([path])
        fifo = self.root / 'fifo'
        os.mkfifo(fifo)
        with self.assertRaisesRegex(ValueError, 'existing, readable'):
            CF['resolve_adb_vendor_keys']([fifo])


class CuttlefishCliTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.baseline = fake_ext4(self.root / 'baseline.img')
        self.taku = fake_ext4(self.root / 'taku.img')
        self.super_image = self.root / 'super.img'
        with self.super_image.open('wb') as image:
            image.truncate(4 * 1024 ** 2)
        self.output = self.root / 'output'
        self.argv = ['--cvd-host', str(self.root), '--cf-images', str(self.root),
                     '--baseline', str(self.baseline), '--taku', str(self.taku), '--output', str(self.output)]
        access = os.access
        for patch in (
            unittest.mock.patch.dict(os.environ, HOME=str(self.root), ADB_VENDOR_KEYS=''),
            unittest.mock.patch.object(CF['platform'], 'machine', return_value='aarch64'),
            unittest.mock.patch.object(CF['os'], 'access', side_effect=lambda p, m: True if p == '/dev/kvm' else access(p, m)),
            unittest.mock.patch('sys.stdout', new_callable=io.StringIO),
            unittest.mock.patch('sys.stderr', new_callable=io.StringIO),
        ):
            patch.start()
            self.addCleanup(patch.stop)

    def test_both_images_are_validated_before_any_variant_or_output(self):
        for image in (self.baseline, self.taku):
            for invalid in (b'', b'\0' * 4096, b'\x3a\xff\x26\xed' + b'\0' * 4092,
                            b'\x1f\x8b' + b'\0' * 4094, self.baseline.read_bytes() + b'x'):
                with self.subTest(image=image.name, length=len(invalid)):
                    image.write_bytes(invalid)
                    with unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
                        with self.assertRaises(SystemExit) as error:
                            CF['main'](self.argv)
                        self.assertEqual(error.exception.code, 2)
                        scope['run_variant'].assert_not_called()
                    self.assertFalse(self.output.exists())
                    fake_ext4(image)

    def test_missing_directory_and_unreadable_images_fail(self):
        for bad in (self.root / 'missing.img', self.root):
            with self.subTest(path=bad), self.assertRaisesRegex(ValueError, 'readable regular file'):
                CF['validate_raw_ext4'](bad)
        with unittest.mock.patch.object(CF['os'], 'access', return_value=False), \
                self.assertRaisesRegex(ValueError, 'readable regular file'):
            CF['validate_raw_ext4'](self.taku)
        with unittest.mock.patch('builtins.open', side_effect=PermissionError('permission denied')), \
                unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
            with self.assertRaises(SystemExit) as error:
                CF['main'](self.argv)
            self.assertEqual(error.exception.code, 2)
            scope['run_variant'].assert_not_called()
        self.assertFalse(self.output.exists())

    def test_cli_defaults_and_overrides_reach_the_host(self):
        for extra, expected in (
            ([], {'userdata_size_mb': 8192, 'boot_timeout': 900, 'vm_manager': None, 'userdata_format': None}),
            (['--userdata-size-mb', '1024', '--boot-timeout', '1800', '--vm-manager', 'qemu_cli',
              '--userdata-format', 'ext4'],
             {'userdata_size_mb': 1024, 'boot_timeout': 1800, 'vm_manager': 'qemu_cli', 'userdata_format': 'ext4'}),
        ):
            with self.subTest(extra=extra):
                host = unittest.mock.Mock()
                host.shell.return_value = ''
                factory = unittest.mock.Mock(return_value=host)
                observations = unittest.mock.Mock(side_effect=[healthy('baseline'), healthy('taku')])
                with unittest.mock.patch.dict(CF['run_variant'].__globals__, Host=factory, observe=observations):
                    self.assertEqual(CF['main'](self.argv + extra), 0)
                self.assertEqual(factory.call_count, 2)
                for call in factory.call_args_list:
                    size = 5588 if expected['userdata_format'] else None
                    self.assertEqual(call.kwargs, dict(expected, adb_vendor_keys=None, data_image_mb=size))
                self.assertEqual([c.args[0] for c in host.install_dsu.call_args_list], [self.baseline, self.taku])
                self.assertTrue(json.loads((self.output / 'report.json').read_text())['passed'])
                shutil.rmtree(self.output)

    def test_invalid_cli_options_are_rejected_before_launch(self):
        for option, values in (
            ('--userdata-size-mb', ('0', '-1', '1.5', 'nan', '2147483648')),
            ('--boot-timeout', ('0', '-1', '1.5', 'inf', '2147483648')),
            ('--vm-manager', ('qemu', 'invalid')),
            ('--userdata-format', ('raw', 'invalid')),
        ):
            for value in values:
                with self.subTest(option=option, value=value), \
                        unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
                    with self.assertRaises(SystemExit) as error:
                        CF['main'](self.argv + [option, value])
                    self.assertEqual(error.exception.code, 2)
                    scope['run_variant'].assert_not_called()
                    self.assertFalse(self.output.exists())

    def test_userdata_format_launches_with_sized_disk_through_real_subprocess(self):
        # The real CLI, run_variant, Host.launch and Host.run must reach a launcher
        # that enforces upstream's always_create => explicit positive size contract.
        fake_ext4(self.taku, 1024 ** 2 + 4096)
        (self.root / 'bin').mkdir()
        launcher = self.root / 'bin/launch_cvd'
        launcher.write_text('#!' + sys.executable + '\n' + '''
import json, pathlib, sys
root = pathlib.Path(__file__).resolve().parent.parent
flags = dict(arg[2:].split('=', 1) for arg in sys.argv[1:] if arg.startswith('--') and '=' in arg)
if flags.get('data_policy') == 'always_create':
    size = flags.get('blank_data_image_mb', '')
    if not size.isdecimal() or int(size) <= 0:
        sys.exit('Expected positive --blank_data_image_mb for image creation')
    image_bytes = max((root / name).stat().st_size for name in ('baseline.img', 'taku.img'))
    if int(size) * 1024 ** 2 < image_bytes + 1024 * 1024 ** 2:
        sys.exit('Stock data image cannot hold the GSI and DSU userdata')
else:
    assert not {'data_policy', 'blank_data_image_mb', 'userdata_format'}.intersection(flags), flags
with (root / 'launches.jsonl').open('a') as log:
    log.write(json.dumps(flags) + '\\n')
''')
        launcher.chmod(0o755)
        for bad in (None, '0', '-1', 'not-a-number', '1024'):
            args = [str(launcher), '--data_policy=always_create']
            if bad is not None:
                args.append('--blank_data_image_mb=' + bad)
            rejected = subprocess.run(args, capture_output=True, text=True)
            self.assertNotEqual(rejected.returncode, 0, bad)
        for filesystem in (None, 'ext4', 'f2fs'):
            if filesystem == 'f2fs':
                fake_ext4(self.baseline, 1024 ** 2 + 4096)
                fake_ext4(self.taku)
            with self.subTest(filesystem=filesystem), \
                    unittest.mock.patch.object(CF['Host'], 'wait_boot'), \
                    unittest.mock.patch.object(CF['Host'], 'install_dsu'), \
                    unittest.mock.patch.object(CF['Host'], 'stop'), \
                    unittest.mock.patch.object(CF['Host'], 'shell', return_value=''), \
                    unittest.mock.patch.dict(CF['run_variant'].__globals__,
                                            observe=unittest.mock.Mock(side_effect=[healthy('baseline'), healthy('taku')])):
                extra = ['--userdata-format', filesystem] if filesystem else []
                output = self.root / ('out-' + str(filesystem))
                self.assertEqual(CF['main'](self.argv + ['--userdata-size-mb', '1024', '--output', str(output)] + extra), 0)
                launches = [json.loads(line) for line in (self.root / 'launches.jsonl').read_text().splitlines()]
                for flags in launches[-2:]:
                    if filesystem:
                        self.assertEqual(flags['userdata_format'], filesystem)
                        self.assertEqual(flags['data_policy'], 'always_create')
                        self.assertEqual(int(flags['blank_data_image_mb']), 5590)
                    else:
                        self.assertNotIn('data_policy', flags)
                        self.assertNotIn('blank_data_image_mb', flags)
        self.assertEqual(len(launches), 6)

    def test_default_userdata_obeys_partition_space_checks_through_real_subprocesses(self):
        # Sparse host files keep this 4 GiB GSI / 8 GiB userdata case cheap. The
        # actual CLI -> launch -> install_dsu -> adb subprocess path stays intact.
        fake_ext4(self.taku, 4 * 1024 ** 3)
        (self.root / 'bin').mkdir()
        launcher = self.root / 'bin/launch_cvd'
        launcher.write_text('#!' + sys.executable + '\n' + '''
import json, os, pathlib, sys
flags = dict(arg[2:].split('=', 1) for arg in sys.argv[1:] if arg.startswith('--') and '=' in arg)
assert flags['data_policy'] == 'always_create'
size = flags.get('blank_data_image_mb', '')
if not size.isdecimal() or int(size) <= 0:
    sys.exit('Expected positive --blank_data_image_mb')
(pathlib.Path(os.environ['HOME']) / 'disk.json').write_text(json.dumps(flags))
''')
        launcher.chmod(0o755)
        adb = self.root / 'bin/adb'
        adb.write_text('#!' + sys.executable + '\n' + '''
import json, os, pathlib, sys
root = pathlib.Path(__file__).resolve().parent.parent
home = pathlib.Path(os.environ['HOME'])
args = sys.argv[1:]
assert args[:2] == ['-s', '0.0.0.0:6520'], args
if args[2:6] == ['shell', '-T', 'gsi_tool', 'install']:
    config = json.loads((root / 'space-policy.json').read_text())
    disk = int(json.loads((home / 'disk.json').read_text())['blank_data_image_mb']) * 1024 ** 2
    free = disk * 95 // 100 - 2048 * 1024 ** 2
    userdata = int(args[args.index('--userdata-size') + 1])
    system = int(args[args.index('--gsi-size') + 1])
    assert userdata == 8 * 1024 ** 3, userdata  # Exercise the CLI default.
    for name, size in [('userdata', userdata), ('system', system)]:
        if free <= size:
            sys.exit(name + ': INSTALL_ERROR_NO_SPACE')
        if config['policy'] == 'legacy':
            if free * 100 < disk * 40:
                sys.exit(name + ': INSTALL_ERROR_FILE_SYSTEM_CLUTTERED (40% before allocation)')
        elif free - size < config['super_bytes']:
            sys.exit(name + ': INSTALL_ERROR_FILE_SYSTEM_CLUTTERED (VAB super reserve)')
        free -= size
    # Our sizing is conservative: it preserves BOTH reserves after both allocations.
    assert free * 100 >= disk * 40
    assert free >= config['super_bytes']
    (home / 'installed.json').write_text(json.dumps({'userdata': userdata, 'system': system}))
''')
        adb.chmod(0o755)
        for policy, filesystem, super_gib, encoding, expected in (
            ('legacy', 'ext4', 8, 'raw', 26066),
            ('legacy', 'f2fs', 8, 'sparse', 26066),
            ('vab', 'ext4', 32, 'sparse', 49584),
            ('vab', 'f2fs', 32, 'raw', 49584),
        ):
            super_bytes = super_gib * 1024 ** 3
            if encoding == 'raw':
                with self.super_image.open('wb') as image:
                    image.truncate(super_bytes)
            else:
                # One DONT_CARE chunk describes the logical super partition.
                self.super_image.write_bytes(struct.pack('<I4H4I', 0xed26ff3a, 1, 0, 28, 12,
                                                        4096, super_bytes // 4096, 1, 0)
                                             + struct.pack('<2H2I', 0xcac3, 0, super_bytes // 4096, 12))
            (self.root / 'space-policy.json').write_text(json.dumps({'policy': policy, 'super_bytes': super_bytes}))
            with self.subTest(policy=policy, filesystem=filesystem, encoding=encoding), \
                    unittest.mock.patch.object(CF['Host'], 'wait_boot'), \
                    unittest.mock.patch.object(CF['Host'], 'wait_device'), \
                    unittest.mock.patch.object(CF['Host'], 'boot_id', return_value='before'), \
                    unittest.mock.patch.object(CF['Host'], 'stop'), \
                    unittest.mock.patch.object(CF['Host'], 'shell', return_value=''), \
                    unittest.mock.patch.dict(CF['run_variant'].__globals__,
                                            observe=unittest.mock.Mock(side_effect=[healthy('baseline'), healthy('taku')])):
                output = self.root / ('out-' + policy + '-' + filesystem)
                self.assertEqual(CF['main'](self.argv + ['--userdata-format', filesystem, '--output', str(output)]), 0)
                for name, image in (('baseline', self.baseline), ('taku', self.taku)):
                    flags = json.loads((output / name / 'disk.json').read_text())
                    self.assertEqual(int(flags['blank_data_image_mb']), expected)
                    installed = json.loads((output / name / 'installed.json').read_text())
                    self.assertEqual(installed, {'system': image.stat().st_size, 'userdata': 8 * 1024 ** 3})

    def test_invalid_super_image_fails_formatted_preflight_only(self):
        header = [0xed26ff3a, 1, 0, 28, 12, 4096, 2048, 1, 0]
        invalid = [None, b'', b'\x3a\xff\x26\xed', struct.pack('<I4H4I', *header)]
        for field, value in ((1, 2), (3, 27), (4, 11), (5, 0), (5, 4097), (6, 0), (7, 0), (7, 2)):
            fields = header.copy()
            fields[field] = value
            invalid.append(struct.pack('<I4H4I', *fields) + b'\0' * 12)
        for data in invalid:
            if data is None:
                self.super_image.unlink(missing_ok=True)
            else:
                self.super_image.write_bytes(data)
            with self.subTest(data=data), unittest.mock.patch.dict(
                    CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
                with self.assertRaises(SystemExit) as error:
                    CF['main'](self.argv + ['--userdata-format', 'ext4'])
                self.assertEqual(error.exception.code, 2)
                self.assertIn('super', sys.stderr.getvalue())
                scope['run_variant'].assert_not_called()
                self.assertFalse(self.output.exists())
        # Default policy still ignores super.img and preserves upstream sizing.
        with unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock(return_value={})) as scope:
            CF['main'](self.argv)
            self.assertEqual(scope['run_variant'].call_count, 2)

    def test_empty_cli_key_is_rejected_before_launch_even_with_valid_default(self):
        default = self.root / '.android/adbkey'
        default.parent.mkdir()
        default.write_text('synthetic-default-key')
        with unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock(return_value=[])) as scope:
            with self.assertRaises(SystemExit) as error:
                CF['main'](self.argv + ['--adb-vendor-keys', ''])
            self.assertEqual(error.exception.code, 2)
            scope['run_variant'].assert_not_called()
        self.assertFalse(self.output.exists())
        self.assertIn('ADB_VENDOR_KEYS', sys.stderr.getvalue())

    def test_formatted_data_image_overflow_fails_before_output_or_variants(self):
        for userdata in ('1181113957', '2147483647'):
            with self.subTest(userdata=userdata), \
                    unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
                with self.assertRaises(SystemExit) as error:
                    CF['main'](self.argv + ['--userdata-format', 'ext4', '--userdata-size-mb', userdata])
                self.assertEqual(error.exception.code, 2)
                scope['run_variant'].assert_not_called()
                self.assertFalse(self.output.exists())
                self.assertIn('--userdata-format: required stock data image size', sys.stderr.getvalue())

    def test_key_paths_are_validated_before_either_vm_or_output(self):
        for source in ('cli', 'env', 'default'):
            with self.subTest(source=source):
                extra = ['--adb-vendor-keys', str(self.root / 'missing')] if source == 'cli' else []
                env = str(self.root / 'missing') if source == 'env' else ''
                default = self.root / '.android/adbkey'
                if source == 'default':
                    default.parent.mkdir()
                    default.touch()
                access = os.access
                with unittest.mock.patch.dict(os.environ, ADB_VENDOR_KEYS=env), \
                        unittest.mock.patch.object(CF['os'], 'access', side_effect=lambda p, m: False if p == default else access(p, m)), \
                        unittest.mock.patch.dict(CF['main'].__globals__, run_variant=unittest.mock.Mock()) as scope:
                    with self.assertRaises(SystemExit) as error:
                        CF['main'](self.argv + extra)
                    self.assertEqual(error.exception.code, 2)
                    scope['run_variant'].assert_not_called()
                self.assertFalse(self.output.exists())
                self.assertIn('ADB_VENDOR_KEYS', sys.stderr.getvalue())

    def test_multiple_and_repeated_cli_key_paths_reach_both_hosts(self):
        key = self.root / 'key'
        key.touch()
        directory = self.root / 'keys'
        directory.mkdir()
        hosts = []
        real_host = CF['Host']

        def factory(*args, **kwargs):
            host = real_host(*args, **kwargs)
            hosts.append(host)
            for method in ('launch', 'install_dsu', 'stop', 'shell'):
                setattr(host, method, unittest.mock.Mock(return_value=''))
            return host

        # Keep the real Host initializer, env assembly and run_variant orchestration.
        with unittest.mock.patch.dict(CF['run_variant'].__globals__, Host=factory,
                                      observe=unittest.mock.Mock(side_effect=[healthy('baseline'), healthy('taku')])):
            self.assertEqual(CF['main'](self.argv + ['--adb-vendor-keys', str(key), str(directory),
                                                  '--adb-vendor-keys', str(key)]), 0)
        self.assertEqual(len(hosts), 2)
        for name, host in zip(('baseline', 'taku'), hosts):
            self.assertEqual(host.env['HOME'], str(self.output / name))
            self.assertEqual(host.env['ADB_VENDOR_KEYS'], os.pathsep.join(map(str, (key, directory))))


if __name__ == '__main__':
    unittest.main()
