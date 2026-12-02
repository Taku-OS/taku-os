"""Public Vanilla GSI (image/gsi/): product, build wiring, verifier, DSU package, Cuttlefish report."""
import gzip
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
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
    data = bytearray(size)
    data[1080:1082] = b'\x53\xef'
    path.write_bytes(bytes(data))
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
                 "TARGET_COPY_OUT_SYSTEM_EXT=system/system_ext", 'droid checkvintf simg2img debugfs',
                 'checkvintf" --check-one', 'verify-island-artifacts.py', 'package-dsu.py',
                 'verify-gsi-artifacts.py', 'TAKU_GSI_BUILD_COMPLETE']
        positions = [self.script.index(step) for step in steps]
        self.assertEqual(positions, sorted(positions))
        self.assertNotIn('WITH_ADB_INSECURE=', self.script)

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
        path.write_text(text)
        return path


def init_paths():
    paths = []
    for name in INIT_FILES:
        for line in (ROOT / name).read_text().splitlines():
            for regex in (VERIFY['INIT_EXEC'], VERIFY['INIT_CLASSPATH']):
                match = regex.match(line)
                if match:
                    paths.extend(p for p in match.group(1).split(':') if p)
    return paths


def make_product(root, image=True):
    tree = ProductTree(root)
    tree.put('system/build.prop', 'ro.secure=1\nro.debuggable=1\n')
    tree.put('system/system_ext/etc/build.prop', 'ro.taku.image.target=gsi\nro.adb.secure=1\n'
             'lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota\n')
    tree.put('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
             'ro.product.product.device=generic_arm64\n')
    for name in INIT_FILES:
        tree.put('system/system_ext/etc/init/' + Path(name).name, (ROOT / name).read_text())
    for path in init_paths():
        target = VERIFY['device_path'](Path(root), path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b'#!/system/bin/sh\n')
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

    def test_google_and_internal_payload_fail(self):
        self.tree.put('system/product/priv-app/PrebuiltGmsCore/PrebuiltGmsCore.apk')
        self.fails('Google/internal payload')
        shutil.rmtree(self.root / 'system/product/priv-app')
        self.tree.put('system/product/etc/build.prop', 'ro.product.product.name=lineage_taku_gsi_arm64\n'
                      'ro.product.product.device=generic_arm64\nro.taku.image.distribution=internal-test-only\n')
        self.fails('internal-test-only')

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
                (content / 'system').mkdir(parents=True)
                for name, target in links.items():
                    (content / name).symlink_to(target)
                image = Path(temp) / 'system.img'
                subprocess.run(['mkfs.ext4', '-q', '-F', '-d', str(content), str(image), '4M'], check=True)
                if expect:
                    self.fails(expect, debugfs=shutil.which('debugfs'), raw_image=image)
                else:
                    report = self.verify(debugfs=shutil.which('debugfs'), raw_image=image)
                    self.assertEqual(report['rootSymlinks'], {'/system_ext': '/system/system_ext',
                                                              '/product': '/system/product'})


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

    def test_unreadable_audit_log_is_not_zero_denials(self):
        for probe in ('avcDenials', 'takuAvcDenials'):
            self.assertIn('AVC_READ_FAILED', CF['PROBES'][probe])
            self.assertNotIn('2>/dev/null', CF['PROBES'][probe])
        obs = healthy('taku')
        obs['avcDenials'] = obs['takuAvcDenials'] = 'AVC_READ_FAILED\n'
        checks = {c['id']: c['passed'] for c in CF['evaluate']('taku', obs)}
        self.assertFalse(checks['avcDenialsRecorded'])
        self.assertFalse(checks['noTakuAvcDenials'])

    @unittest.skipUnless(shutil.which('sh') and shutil.which('grep'), 'POSIX shell required')
    def test_avc_probe_reports_a_failed_log_read(self):
        with tempfile.TemporaryDirectory() as temp:
            tool = Path(temp) / 'logcat'
            for body, expected in (('echo "logcat: permission denied" >&2; exit 1', 'AVC_READ_FAILED'),
                                   ('echo "avc:  denied { read } scontext=u:r:taku_x:s0"; echo ok', '1')):
                tool.write_text('#!/bin/sh\n' + body + '\n')
                tool.chmod(0o755)
                out = subprocess.run(['sh', '-c', CF['PROBES']['avcDenials']], capture_output=True, text=True,
                                     env={'PATH': temp + ':/usr/bin:/bin'}).stdout.strip()
                self.assertEqual(out, expected)

    def test_dsu_reboot_waits_for_a_new_boot_and_regains_root(self):
        class FakeHost(CF['Host']):
            def __init__(self):
                self.calls, self.boot = [], 'old'
                self.completed_reads = 0

            def adb(self, *args, **kwargs):
                self.calls.append(args)
                return ''

            def shell(self, command):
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
        self.assertEqual(adb[-2:], [('root',), ('wait-for-device',)])
        self.assertGreaterEqual(sum(1 for c in host.calls if c == ('boot_id',)), 4)

    def test_refuses_non_arm64_kvm_host(self):
        if CF['platform'].machine() in ('aarch64', 'arm64'):
            self.skipTest('ARM64 host')
        with tempfile.TemporaryDirectory() as temp, self.assertRaisesRegex(SystemExit, 'ARM64'):
            CF['main'](['--cvd-host', temp, '--cf-images', temp, '--baseline', temp, '--taku', temp,
                        '--output', str(Path(temp) / 'out')])


if __name__ == '__main__':
    unittest.main()
