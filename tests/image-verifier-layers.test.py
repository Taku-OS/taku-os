#!/usr/bin/env python3
"""Core / device verifier layering, 16 KB alignment and signing key boundary.

Package-contract tests only: no ROM build, no phone.
"""
import gzip
import io
import json
import os
import pathlib
import re
import runpy
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tests'))
import apk_signing_fixture  # noqa: E402

CORE = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'), run_name='core_under_test')
EMU = runpy.run_path(str(ROOT / 'image/devices/emu64a/verify-device-artifacts.py'), run_name='emu_under_test')
TOKAY = runpy.run_path(str(ROOT / 'image/devices/tokay/verify-device-artifacts.py'), run_name='tokay_under_test')
sys.path.insert(0, str(ROOT / 'image/core'))
import signing_keys  # noqa: E402

ARTIFACT_TESTS = runpy.run_path(str(ROOT / 'tests/image-artifacts.test.py'), run_name='artifact_fixture')
TEST_CERTIFICATE = ARTIFACT_TESTS['AOSP_TEST_CERTIFICATE']
CoreViolation = CORE['CoreViolation']


def elf(align=16384, machine=183, loads=1):
    """Minimal ELF64 LE object with `loads` PT_LOAD headers aligned to `align`."""
    header = bytearray(64)
    header[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HH', header, 16, 3, machine)
    struct.pack_into('<Q', header, 32, 64)
    struct.pack_into('<HH', header, 54, 56, loads)
    body = b''
    for index in range(loads):
        body += struct.pack('<IIQQQQQQ', 1, 5, 0, index * 0x100000, 0, 0x200, 0x200, align)
    return bytes(header) + body + b'\0' * 0x200


def apk(entries, align_stored=True):
    """entries: list of (name, data, stored). Stored entries are 16 KB aligned unless told not to."""
    memory = io.BytesIO()
    with zipfile.ZipFile(memory, 'w') as archive:
        for name, data, stored in entries:
            info = zipfile.ZipInfo(name)
            info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
            if stored:
                offset = memory.tell() + 30 + len(name.encode())
                pad = (-(offset + 4)) % 16384 + 4
                if not align_stored:
                    pad += 4096
                info.extra = struct.pack('<HH', 0xd935, pad - 4) + b'\0' * (pad - 4)
            archive.writestr(info, data)
    return memory.getvalue()


def tarball(members):
    memory = io.BytesIO()
    with tarfile.open(fileobj=memory, mode='w:gz') as archive:
        for name, data in members:
            info = tarfile.TarInfo(name)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return memory.getvalue()


class PageAlignment(unittest.TestCase):
    def report(self, name, raw):
        return CORE['native_report']([(name, raw)])

    def test_16kb_arm64_elf_passes(self):
        result = self.report('lib.so', elf(16384))
        self.assertEqual(result['violations'], [])
        self.assertEqual(result['elf'], 1)

    def test_64kb_alignment_is_accepted(self):
        self.assertEqual(self.report('codex', elf(65536))['violations'], [])

    def test_4kb_arm64_elf_is_rejected(self):
        result = self.report('magpie-runtime', elf(4096))
        self.assertEqual(len(result['violations']), 1)
        self.assertIn('p_align=0x1000', result['violations'][0])

    def test_non_arm64_elf_is_out_of_scope(self):
        self.assertEqual(self.report('host-tool', elf(4096, machine=62))['elf'], 0)

    def test_stored_jni_must_be_zip_16kb_aligned(self):
        good = apk([('lib/arm64-v8a/libgood.so', elf(), True)])
        self.assertEqual(self.report('Good.apk', good)['violations'], [])
        bad = apk([('lib/arm64-v8a/libbad.so', elf(), True)], align_stored=False)
        violations = self.report('Bad.apk', bad)['violations']
        self.assertTrue(any('stored JNI ZIP data offset' in v for v in violations), violations)

    def test_compressed_jni_elf_alignment_is_still_checked(self):
        bad = apk([('lib/arm64-v8a/libold.so', elf(4096), False)])
        violations = self.report('Old.apk', bad)['violations']
        self.assertEqual(violations, ['Old.apk!/lib/arm64-v8a/libold.so: LOAD[0] p_align=0x1000 < 0x4000'])

    def test_runtime_tarball_executables_are_checked(self):
        self.assertEqual(self.report('codex.tar.gz', tarball([('codex', elf(65536))]))['violations'], [])
        violations = self.report('codex.tar.gz', tarball([('codex', elf(4096))]))['violations']
        self.assertEqual(len(violations), 1)
        self.assertIn('codex.tar.gz!/codex', violations[0])

    def test_gzip_compressed_bare_executable_is_checked(self):
        violations = self.report('tool.gz', gzip.compress(elf(4096)))['violations']
        self.assertEqual(len(violations), 1, violations)
        self.assertIn('p_align=0x1000', violations[0])

    def test_segment_bounds_and_power_of_two_are_reported_separately(self):
        raw = bytearray(elf(16384))
        struct.pack_into('<Q', raw, 64 + 32, 1 << 20)  # p_filesz past EOF
        self.assertIn('past the end of the file', self.report('a.so', bytes(raw))['violations'][0])
        self.assertIn('not a power of two', self.report('b.so', elf(0x6000))['violations'][0])

    def test_truncated_runtime_archive_cannot_hide_executables(self):
        raw = tarball([('codex', elf(4096) + os.urandom(4096))])
        violations = self.report('codex.tar.gz', raw[:len(raw) // 2])['violations']
        self.assertEqual(violations, ['codex.tar.gz: unreadable gzip stream'])

    def test_cli_rejects_unaligned_prebuilt(self):
        with tempfile.TemporaryDirectory() as temp:
            good, bad = pathlib.Path(temp, 'good'), pathlib.Path(temp, 'bad')
            good.write_bytes(elf())
            bad.write_bytes(elf(4096))
            script = str(ROOT / 'image/core/verify-core-artifacts.py')
            ok = subprocess.run([sys.executable, script, '--prebuilt', str(good)], capture_output=True, text=True)
            self.assertEqual(ok.returncode, 0, ok.stderr)
            fail = subprocess.run([sys.executable, script, '--prebuilt', str(bad)], capture_output=True, text=True)
            self.assertNotEqual(fail.returncode, 0)
            self.assertIn('not 16 KB page aligned', fail.stderr)


class FullImageGate(unittest.TestCase):
    """The tokay full-image verifier runs the Core layer."""

    def setUp(self):
        self.case = ARTIFACT_TESTS['ArtifactBoundary']('test_package_pass_never_claims_phone_pass')

    def tearDown(self):
        self.case.doCleanups()

    def run_verifier(self, mutate=None, **kw):
        product, results = self.case.fixture(**kw)
        target = next((product / 'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
        if mutate:
            with zipfile.ZipFile(target, 'a') as archive:
                mutate(archive)
        process = subprocess.run([sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(product), str(results)],
                                 capture_output=True, text=True)
        return process, results

    def test_receipt_records_both_layers(self):
        process, results = self.run_verifier()
        self.assertEqual(process.returncode, 0, process.stderr)
        receipt = json.loads((results / 'baseline-receipt.json').read_text())
        self.assertEqual(receipt['deviceVerification']['device'], 'tokay')
        core = receipt['coreVerification']
        self.assertEqual(core['sourceLeakGate'], 'passed')
        self.assertEqual(core['pageAlignment']['pageSize'], 16384)
        self.assertFalse(core['signatures']['cryptographicallyVerified'])
        self.assertEqual(set(core['signatures']['platformModules']), {'TakuAssistant', 'TakuNotebook', 'TakuGestureOverlay'})
        self.assertIn('vbmeta', core['sizes']['images'])

    def test_injected_4kb_core_binary_fails_the_image(self):
        def inject(archive):
            archive.writestr('SYSTEM_EXT/bin/taku-native-helper', elf(4096))
        process, results = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('Core ARM64 ELF is not 16 KB page aligned', process.stderr)
        self.assertIn('SYSTEM_EXT/bin/taku-native-helper', process.stderr)
        self.assertFalse((results / 'baseline-receipt.json').exists())

    def test_injected_unaligned_jni_in_core_apk_fails_the_image(self):
        def inject(archive):
            archive.writestr('SYSTEM_EXT/app/TakuVoice/TakuVoice.apk',
                             apk([('lib/arm64-v8a/libvoice.so', elf(), True)], align_stored=False))
        process, _ = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('stored JNI ZIP data offset not 16 KB aligned', process.stderr)

    def test_core_module_in_vendor_partition_is_a_leak(self):
        def inject(archive):
            archive.writestr('VENDOR/bin/taku-device', b'core module placed on vendor')
        process, _ = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('leaked into Core', process.stderr)
        self.assertIn('VENDOR/bin/taku-device', process.stderr)

    def test_platform_modules_signed_by_different_keys_are_rejected(self):
        other = apk_signing_fixture.OTHER_CERTIFICATE
        process, _ = self.run_verifier(signers={'TakuNotebook': other})
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('signed by different keys', process.stderr)

    def test_platform_module_missing_from_apkcerts_is_rejected(self):
        def inject(archive):
            archive.writestr('SYSTEM_EXT/priv-app/TakuMemory/TakuMemory.apk',
                             apk_signing_fixture.sign(b'memory', TEST_CERTIFICATE))
        process, _ = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('not declared with the platform key: TakuMemory', process.stderr)

    def test_injected_4kb_input_method_library_fails_the_image(self):
        def inject(archive):
            archive.writestr('SYSTEM_EXT/lib64/taku-inputmethod/libFcitx5Config.so', elf(4096))
        process, _ = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('SYSTEM_EXT/lib64/taku-inputmethod/libFcitx5Config.so', process.stderr)
        self.assertIn('not 16 KB page aligned', process.stderr)

    def test_core_input_method_library_in_vendor_is_a_leak(self):
        def inject(archive):
            archive.writestr('VENDOR/lib64/taku-inputmethod/libFcitx5Config.so', elf())
        process, _ = self.run_verifier(inject)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn('VENDOR/lib64/taku-inputmethod/libFcitx5Config.so', process.stderr)

    def test_presigned_input_method_keeps_its_own_key(self):
        other = apk_signing_fixture.OTHER_CERTIFICATE

        def inject(archive):
            archive.writestr('SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk', apk_signing_fixture.sign(b'ime', other))
        process, results = self.run_verifier(inject)
        self.assertEqual(process.returncode, 0, process.stderr)
        signatures = json.loads((results / 'baseline-receipt.json').read_text())['coreVerification']['signatures']
        self.assertNotEqual(signatures['presignedModules']['TakuInputMethod'], signatures['platformCertificateSha256'])


class SignatureRules(unittest.TestCase):
    def archive(self, apks, apkcerts=''):
        memory = io.BytesIO()
        with zipfile.ZipFile(memory, 'w') as archive:
            archive.writestr('META/apkcerts.txt', apkcerts)
            for entry, data in apks.items():
                archive.writestr(entry, data)
        return zipfile.ZipFile(io.BytesIO(memory.getvalue()))

    def test_platform_module_declared_presigned_is_rejected(self):
        archive = self.archive({'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk':
                                apk_signing_fixture.sign(b'a', TEST_CERTIFICATE)},
                               'name="TakuAssistant.apk" certificate="PRESIGNED" private_key=""\n')
        with self.assertRaisesRegex(CoreViolation, 'not declared with the platform key'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_presigned_module_resigned_by_image_is_rejected(self):
        archive = self.archive({'SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk':
                                apk_signing_fixture.sign(b'a', TEST_CERTIFICATE)},
                               'name="TakuInputMethod.apk" certificate="build/make/target/product/security/platform.x509.pem"\n')
        with self.assertRaisesRegex(CoreViolation, 'Presigned module was re-signed'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_unsigned_platform_module_is_rejected(self):
        archive = self.archive({'SYSTEM_EXT/priv-app/TakuMemory/TakuMemory.apk': b'unsigned'},
                               'name="TakuMemory.apk" certificate="platform.x509.pem"\n')
        with self.assertRaisesRegex(CoreViolation, 'no v2/v3 APK signature'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_platform_module_with_empty_declared_certificate_is_rejected(self):
        archive = self.archive({'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk':
                                apk_signing_fixture.sign(b'a', TEST_CERTIFICATE)},
                               'name="TakuAssistant.apk" certificate="" private_key=""\n')
        with self.assertRaisesRegex(CoreViolation, 'not declared with the platform key'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_unsigned_presigned_module_is_rejected(self):
        archive = self.archive({'SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk': b'unsigned'})
        with self.assertRaisesRegex(CoreViolation, 'Presigned module has no v2/v3 APK signature'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_platform_presigned_agent_accepts_dev_and_release_platform_key_and_rejects_mismatch(self):
        config = CORE['load_config']()
        # Pre-signing dev build: PRESIGNED with dev platform key matching TakuAssistant.
        dev = self.archive({
            'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk': apk_signing_fixture.sign(b'a', TEST_CERTIFICATE),
            'SYSTEM_EXT/app/TakuAgent/TakuAgent.apk': apk_signing_fixture.sign(b'agent', TEST_CERTIFICATE),
        }, 'name="TakuAssistant.apk" certificate="platform.x509.pem"\nname="TakuAgent.apk" certificate="PRESIGNED"\n')
        sig = CORE['verify_signatures'](dev, set(dev.namelist()), config)
        self.assertEqual(sig['platformModules']['TakuAgent'], sig['platformModules']['TakuAssistant'])
        # Post sign-release.py release build: re-signed with release platform key.
        rel = self.archive({
            'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk': apk_signing_fixture.sign(b'a', apk_signing_fixture.OTHER_CERTIFICATE),
            'SYSTEM_EXT/app/TakuAgent/TakuAgent.apk': apk_signing_fixture.sign(b'agent', apk_signing_fixture.OTHER_CERTIFICATE),
        }, 'name="TakuAssistant.apk" certificate="platform.x509.pem"\nname="TakuAgent.apk" certificate="platform.x509.pem"\n')
        sig_rel = CORE['verify_signatures'](rel, set(rel.namelist()), config)
        self.assertEqual(sig_rel['platformModules']['TakuAgent'], sig_rel['platformModules']['TakuAssistant'])
        # Mismatch: TakuAgent still on dev test key while platform is on release key must fail.
        mismatch = self.archive({
            'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk': apk_signing_fixture.sign(b'a', apk_signing_fixture.OTHER_CERTIFICATE),
            'SYSTEM_EXT/app/TakuAgent/TakuAgent.apk': apk_signing_fixture.sign(b'agent', TEST_CERTIFICATE),
        }, 'name="TakuAssistant.apk" certificate="platform.x509.pem"\nname="TakuAgent.apk" certificate="PRESIGNED"\n')
        with self.assertRaisesRegex(CoreViolation, 'signed by different keys'):
            CORE['verify_signatures'](mismatch, set(mismatch.namelist()), config)

    def test_presigned_copies_with_different_signers_are_rejected(self):
        archive = self.archive({
            'SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk': apk_signing_fixture.sign(b'a', TEST_CERTIFICATE),
            'PRODUCT/app/TakuInputMethod/TakuInputMethod.apk':
                apk_signing_fixture.sign(b'b', apk_signing_fixture.OTHER_CERTIFICATE)})
        with self.assertRaisesRegex(CoreViolation, 'Presigned module copies are signed by different keys'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config']())

    def test_v31_rotated_signer_takes_precedence(self):
        import hashlib
        import ssl
        raw = apk_signing_fixture.sign(b'rotated', TEST_CERTIFICATE, schemes=[
            (apk_signing_fixture.V2_BLOCK_ID, TEST_CERTIFICATE),
            (apk_signing_fixture.V3_BLOCK_ID, TEST_CERTIFICATE),
            (apk_signing_fixture.V31_BLOCK_ID, apk_signing_fixture.OTHER_CERTIFICATE)])
        self.assertEqual(CORE['apk_signer_certificate'](raw),
                         ssl.PEM_cert_to_DER_cert(apk_signing_fixture.OTHER_CERTIFICATE))

    def test_corrupt_signing_block_is_a_violation_not_a_crash(self):
        raw = bytearray(apk_signing_fixture.sign(b'a', TEST_CERTIFICATE))
        magic = raw.find(b'APK Sig Block 42')
        raw[magic - 8:magic] = struct.pack('<Q', 10 ** 6)  # trailing size disagrees with leading size
        with self.assertRaisesRegex(CoreViolation, 'Invalid APK signing block size'):
            CORE['apk_signer_certificate'](bytes(raw))
        truncated = apk_signing_fixture.sign(b'a', TEST_CERTIFICATE)
        eocd = truncated.rfind(b'PK\x05\x06')
        self.assertIsNone(CORE['apk_signer_certificate'](truncated[:eocd + 10]))

    def test_expected_product_line_platform_key_is_enforced(self):
        archive = self.archive({'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk':
                                apk_signing_fixture.sign(b'a', TEST_CERTIFICATE)})
        with self.assertRaisesRegex(CoreViolation, 'differs from the product line platform certificate'):
            CORE['verify_signatures'](archive, set(archive.namelist()), CORE['load_config'](), 'f' * 64)


class SourceLeakGate(unittest.TestCase):
    def root_with(self, text, name='image/taku-core.mk'):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        path = pathlib.Path(temp.name, name)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        return pathlib.Path(temp.name)

    def test_repository_core_has_no_device_content(self):
        self.assertEqual(CORE['source_leaks'](CORE['load_config']()), [])

    def test_device_names_and_vendor_paths_are_rejected(self):
        for text in ['$(call inherit-product, device/oem/lineage_tokay.mk)\n',
                     'PRODUCT_PACKAGES += taku_tokay_overlay\n',
                     'PRODUCT_PACKAGES += lineage_mt6897_hal\n',
                     'PRODUCT_PACKAGES += libmediatek_audio\n',
                     'PRODUCT_PACKAGES += taku_odm_config\n',
                     'include vendor/taku/image/devices/emu64a/product.mk\n',
                     '$(call inherit-product, device/oem/generic/product.mk)\n',
'PRODUCT_PACKAGES += tokay-only-module\n',
                     '$(call inherit-product, device/google/zumapro/device.mk)\n',
                     'PRODUCT_COPY_FILES += a:$(TARGET_COPY_OUT_VENDOR)/etc/a\n',
                     '$(call inherit-product, vendor/google_devices/tokay/proprietary/device-vendor.mk)\n',
                     'PRODUCT_ODM_PROPERTIES += ro.x=1\n',
                     'PRODUCT_PACKAGES += mt6897-hal\n']:
            with self.subTest(text=text):
                leaks = CORE['source_leaks'](CORE['load_config'](), self.root_with(text))
                self.assertEqual(len(leaks), 1, leaks)

    def test_core_owned_vendor_trees_and_comments_are_allowed(self):
        text = ('# Pixel 9 (tokay) specifics live in image/devices/tokay.\n'
                '$(call inherit-product, vendor/taku/image/product-branding.mk)\n'
                'PRODUCT_PRODUCT_PROPERTIES += ro.boot.vendor.overlay.theme=x\n')
        self.assertEqual(CORE['source_leaks'](CORE['load_config'](), self.root_with(text)), [])

    def test_core_module_blueprints_are_scanned(self):
        for name in ('Android.bp', 'system/memory/Android.bp', 'image/gestures/overlay/Android.bp'):
            for text in ('android_app {\n    name: "X",\n    vendor: true,\n}\n',
                         'android_app {\n    name: "X",\n    device_specific: true,\n}\n',
                         'android_app {\n    name: "taku_tokay_x",\n}\n'):
                with self.subTest(name=name, text=text):
                    leaks = CORE['source_leaks'](CORE['load_config'](), self.root_with(text, name))
                    self.assertEqual(len(leaks), 1, leaks)

    def test_blueprint_under_image_core_is_scanned(self):
        leaks = CORE['source_leaks'](CORE['load_config'](),
                                     self.root_with('cc_prebuilt_binary {\n    vendor: true,\n}\n', 'image/core/x/Android.bp'))
        self.assertEqual(len(leaks), 1, leaks)


def blueprint_install_paths():
    """(module, partition-relative install path) for every installed Core Android.bp module."""
    def props(body):
        values = dict(re.findall(r'^\s{4}(\w+):\s*"([^"]*)"', body, re.M))
        values.update(re.findall(r'^\s{4}(\w+):\s*(true|false)', body, re.M))
        for key, items in re.findall(r'^\s{4}(\w+):\s*\[([^\]]*)\]', body, re.M):
            values[key] = re.findall(r'"([^"]+)"', items)
        return values
    modules = {}
    for path in ROOT.rglob('Android.bp'):
        relative = path.relative_to(ROOT).as_posix()
        if relative.startswith(('tests/', 'out/')) or '/node_modules/' in relative or '/out/' in relative:
            continue
        for kind, body in re.findall(r'\n(\w+) \{(.*?)\n\}', '\n' + path.read_text(), re.S):
            values = props(body)
            values['kind'] = kind
            modules[values['name']] = values
    for module in modules.values():
        for default in module.get('defaults', []):
            for key, value in modules[default].items():
                if key not in ('name', 'kind'):
                    module.setdefault(key, value)

    custom_types = {m['name']: m['module_type'] for m in modules.values() if m['kind'] == 'soong_config_module_type'}

    def join(*parts):
        return '/'.join(part for part in parts if part)
    for name, m in modules.items():
        kind = m['kind']
        if kind == 'soong_config_module_type':
            continue
        kind = custom_types.get(kind, kind)
        if kind in ('android_app', 'android_app_import'):
            yield name, join('priv-app' if m.get('privileged') == 'true' else 'app', name, name + '.apk')
        elif kind == 'runtime_resource_overlay':
            yield name, join('overlay', name, name + '.apk')
        elif kind == 'java_library' and m.get('installable') != 'false':
            yield name, join('framework', name + '.jar')
        elif kind == 'sh_binary':
            yield name, join('bin', m.get('sub_dir'), m.get('filename', name))
        elif kind in ('cc_binary', 'cc_prebuilt_binary'):
            yield name, join('bin', m.get('relative_install_path'), m.get('stem', name))
        elif kind == 'cc_prebuilt_library_shared':
            yield name, join('lib64', m.get('relative_install_path'), m.get('stem', name) + '.so')
        elif kind == 'prebuilt_etc':
            if m.get('dsts'):
                for dst in m['dsts']:
                    yield name, join('etc', m.get('sub_dir'), dst)
            else:
                yield name, join('etc', m.get('sub_dir'), m.get('filename', name))
            for rc in m.get('init_rc', []):
                yield name, join('etc/init', rc.rsplit('/', 1)[-1])
        elif kind == 'install_symlink':
            yield name, m['installed_location']
        elif kind not in ('java_import', 'android_library_import', 'filegroup', 'cc_defaults', 'java_library'):
            raise AssertionError('Unmodelled Android.bp module type ' + kind + ': ' + name)


class CoreInventory(unittest.TestCase):
    """Every module Core installs is inside the 16 KB scan and the vendor/odm leak gate."""

    def test_every_installed_core_module_is_a_core_entry(self):
        config = CORE['load_config']()
        paths = list(blueprint_install_paths())
        self.assertGreater(len(paths), 60)
        device_only = {name for name, _ in paths if name == 'TakuPersonalProxy' or name.startswith('taku-flclash-')}
        missing = [(name, path) for name, path in paths
                   if name not in device_only and not CORE['is_core_entry'](path, config)]
        self.assertEqual(missing, [])
        for name, path in paths:
            if name in device_only:
                self.assertFalse(CORE['is_core_entry'](path, config), path)
        for path in ('lib64/taku-inputmethod/libFcitx5Config.so', 'bin/taku-inputmethod/libscel2org5.so',
                     'bin/codex', 'etc/sysconfig/taku-arrival-location-policy',
                     'etc/permissions/org.agentos.memory.xml', 'etc/taku-audio/models/model.onnx'):
            self.assertTrue(CORE['is_core_entry'](path, config), path)


class EmulatorLayer(unittest.TestCase):
    def product(self, device='taku_emu64a', uri=EMU['NO_OTA_URI'], vendor_leak=False, unaligned=False):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        product = pathlib.Path(temp.name)

        def put(name, data):
            path = product / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data if isinstance(data, bytes) else data.encode())
        put('product/etc/build.prop', 'ro.product.product.device=' + device + '\n'
            'ro.boot.vendor.overlay.theme=com.android.internal.systemui.navbar.gestural\n')
        put('system_ext/etc/build.prop', 'ro.taku.image.target=emulator\nlineage.updater.uri=' + uri + '\n')
        for name in EMU['REQUIRED_IMAGES']:
            put(name, b'image')
        config = CORE['load_config']()
        for suffix in (s for s in config['requiredSuffixes'] if not s.endswith('.apk')):
            put('system_ext' + ('/bin' if '/' not in suffix[1:] else '') + suffix, b'module')
        put('product/overlay/NavigationBarModeGestural/NavigationBarModeGesturalOverlay.apk', b'overlay')
        for entry in config['requiredEntries']:
            put('system_ext/' + entry.split('/', 1)[1], b'module')
        put('system_ext/etc/resolv.conf', 'nameserver 127.0.0.1\n')
        put('system_ext/priv-app/TakuAssistant/TakuAssistant.apk', apk_signing_fixture.sign(b'a', TEST_CERTIFICATE))
        put('system_ext/app/TakuNotebook/TakuNotebook.apk', apk_signing_fixture.sign(b'n', TEST_CERTIFICATE))
        put('system_ext/overlay/TakuGestureOverlay/TakuGestureOverlay.apk', apk_signing_fixture.sign(b'g', TEST_CERTIFICATE))
        put('system_ext/bin/magpie-runtime', elf(4096 if unaligned else 16384))
        if vendor_leak:
            put('vendor/bin/taku-device', b'leak')
        return product

    def test_emulator_runs_the_same_core_gate(self):
        report = EMU['verify_product'](self.product())
        self.assertEqual(report['device'], 'taku_emu64a')
        self.assertEqual(report['core']['pageAlignment']['arm64Elf'], 1)
        self.assertIsNotNone(report['core']['signatures']['platformCertificateSha256'])

    def test_merged_system_layout_is_read(self):
        product = self.product()
        (product / 'system').mkdir(exist_ok=True)
        shutil.move(str(product / 'product'), str(product / 'system/product'))
        shutil.move(str(product / 'system_ext'), str(product / 'system/system_ext'))
        tree = CORE['ProductTree'](product)
        self.assertIn('PRODUCT/etc/build.prop', tree.namelist())
        self.assertIn('SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk', tree.namelist())

    def test_emulator_rejects_wrong_device_and_real_ota(self):
        with self.assertRaisesRegex(SystemExit, 'Wrong emulator device'):
            EMU['verify_product'](self.product(device='tokay'))
        with self.assertRaisesRegex(SystemExit, 'real OTA feed'):
            EMU['verify_product'](self.product(uri='https://worker.taku.ai/os-update/v1/canary'))

    def test_emulator_core_gate_rejects_leak_and_unaligned_binary(self):
        with self.assertRaisesRegex(SystemExit, 'leaked into Core'):
            EMU['verify_product'](self.product(vendor_leak=True))
        with self.assertRaisesRegex(SystemExit, '16 KB'):
            EMU['verify_product'](self.product(unaligned=True))

    def test_shared_core_gate_enforces_resolver_placement_and_content(self):
        stale = self.product()
        (stale / 'system/etc').mkdir(parents=True)
        (stale / 'system/etc/resolv.conf').write_text('nameserver 192.0.2.1\n')
        with self.assertRaisesRegex(SystemExit, 'must not be installed in system'):
            EMU['verify_product'](stale)
        missing = self.product()
        (missing / 'system_ext/etc/resolv.conf').unlink()
        with self.assertRaisesRegex(SystemExit, 'Missing loopback resolver configuration'):
            EMU['verify_product'](missing)


class TokayLayer(unittest.TestCase):
    def test_tokay_owns_identity_partitions_and_ota_device(self):
        with self.assertRaisesRegex(SystemExit, 'Wrong target device'):
            TOKAY['verify_identity']({'ro.product.system.device': 'generic'},
                                     {'ro.product.product.device': 'tokay'}, {'ro.product.vendor.device': 'caiman'})
        with self.assertRaisesRegex(SystemExit, 'Missing images'):
            TOKAY['verify_images']({'IMAGES/system.img'})
        with self.assertRaisesRegex(SystemExit, 'Wrong OTA device'):
            TOKAY['verify_ota_metadata']({'pre-device': 'taku_emu64a'})

    def test_device_only_prebuilts_are_16kb_checked(self):
        for entry, payload in (
            ('SYSTEM_EXT/app/TakuPersonalProxy/TakuPersonalProxy.apk',
             apk([('lib/arm64-v8a/libclash.so', elf(4096), False)])),
            ('SYSTEM_EXT/lib64/taku-flclash/libclash.so', elf(4096)),
            ('SYSTEM_EXT/bin/taku-flclash/libcrashlytics-trampoline.so', elf(4096)),
        ):
            with self.subTest(entry=entry):
                memory = io.BytesIO()
                with zipfile.ZipFile(memory, 'w') as archive:
                    archive.writestr(entry, payload)
                with zipfile.ZipFile(io.BytesIO(memory.getvalue())) as archive:
                    with self.assertRaisesRegex(SystemExit, 'Device ARM64 ELF is not 16 KB'):
                        TOKAY['verify_device_prebuilts'](archive, set(archive.namelist()))

    def test_tokay_rejects_excluded_vendor_apps(self):
        memory = io.BytesIO()
        with zipfile.ZipFile(memory, 'w') as archive:
            archive.writestr('SYSTEM/build.prop', 'ro.product.system.device=generic\n')
            archive.writestr('PRODUCT/etc/build.prop', 'ro.product.product.device=tokay\n')
            archive.writestr('VENDOR/build.prop', 'ro.product.vendor.device=tokay\n')
            for name in TOKAY['REQUIRED_IMAGES']:
                archive.writestr('IMAGES/' + name + '.img', b'img')
            archive.writestr('SYSTEM_EXT/priv-app/MoseyApp/MoseyApp.apk', b'excluded')
        with zipfile.ZipFile(io.BytesIO(memory.getvalue())) as archive:
            with self.assertRaisesRegex(SystemExit, 'Excluded vendor app'):
                TOKAY['verify_archive'](archive)


class SigningKeyBoundary(unittest.TestCase):
    def key_dir(self, certificate):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        directory = pathlib.Path(temp.name)
        config = signing_keys.load()
        for name in config['releaseKeyNames']:
            (directory / (name + '.x509.pem')).write_text(certificate)
            (directory / (name + '.pk8')).write_bytes(b'not a real key; never read')
        return directory

    def test_repository_config_is_valid(self):
        process = subprocess.run([sys.executable, str(ROOT / 'image/core/signing_keys.py'), 'check'],
                                 capture_output=True, text=True)
        self.assertEqual(process.returncode, 0, process.stderr)

    def test_dev_variant_uses_public_test_key_for_every_line(self):
        for line in ('tokay', 'mt6897', 'gsi', 'emu64a'):
            result = signing_keys.resolve(line, 'dev', environ={})
            self.assertFalse(result['releaseKey'])
            self.assertEqual(result['keyDir'], 'build/make/target/product/security')

    def test_release_requires_the_product_line_key_directory(self):
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'TAKU_RELEASE_KEY_DIR_TOKAY'):
            signing_keys.resolve('tokay', 'release', environ={})
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'development-only'):
            signing_keys.resolve('emu64a', 'release', environ={})

    def test_release_rejects_public_test_keys(self):
        directory = self.key_dir(TEST_CERTIFICATE)
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'public AOSP test key'):
            signing_keys.resolve('gsi', 'release', environ={'TAKU_RELEASE_KEY_DIR_GSI': str(directory)})

    def test_release_rejects_public_test_key_in_any_key_slot(self):
        other = apk_signing_fixture.OTHER_CERTIFICATE
        directory = self.key_dir(other)
        (directory / 'releasekey.x509.pem').write_text(TEST_CERTIFICATE)  # AOSP testkey
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'release releasekey key is a public AOSP test key'):
            signing_keys.resolve('tokay', 'release', environ={'TAKU_RELEASE_KEY_DIR_TOKAY': str(directory)})

    def test_corrupt_release_certificate_is_a_boundary_error(self):
        directory = self.key_dir(apk_signing_fixture.OTHER_CERTIFICATE)
        (directory / 'media.x509.pem').write_text('not a certificate')
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'Unreadable certificate'):
            signing_keys.resolve('tokay', 'release', environ={'TAKU_RELEASE_KEY_DIR_TOKAY': str(directory)})

    def test_release_lines_cannot_share_a_platform_key(self):
        other = apk_signing_fixture.OTHER_CERTIFICATE
        tokay, mtk = self.key_dir(other), self.key_dir(other)
        environ = {'TAKU_RELEASE_KEY_DIR_TOKAY': str(tokay), 'TAKU_RELEASE_KEY_DIR_MT6897': str(mtk)}
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'share one platform key'):
            signing_keys.resolve('tokay', 'release', environ=environ)
        result = signing_keys.resolve('tokay', 'release', environ={'TAKU_RELEASE_KEY_DIR_TOKAY': str(tokay)})
        self.assertTrue(result['releaseKey'])
        self.assertEqual(result['signTargetFilesArgs'], ['-d', str(tokay), '-e', f'TakuAgent.apk={tokay / "platform"}'])

    def test_pinned_release_certificate_must_match(self):
        other = apk_signing_fixture.OTHER_CERTIFICATE
        config = signing_keys.load()
        config['productLines']['tokay']['releasePlatformCertificateSha256'] = 'f' * 64
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'pinned certificate'):
            signing_keys.resolve('tokay', 'release', config,
                                 {'TAKU_RELEASE_KEY_DIR_TOKAY': str(self.key_dir(other))})

    def test_config_rejects_shared_or_public_release_pins(self):
        config = signing_keys.load()
        config['productLines']['tokay']['releasePlatformCertificateSha256'] = 'a' * 64
        config['productLines']['gsi']['releasePlatformCertificateSha256'] = 'a' * 64
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'share a release platform certificate'):
            signing_keys.check_config(config)
        config['productLines']['gsi']['releasePlatformCertificateSha256'] = config['publicTestCertificateSha256'][0]
        with self.assertRaisesRegex(signing_keys.SigningBoundaryError, 'public test certificate'):
            signing_keys.check_config(config)

    def test_every_platform_and_presigned_module_is_classified(self):
        """Android.bp is the source of truth; core-artifacts.json must classify every app."""
        config = CORE['load_config']()
        declared = {'platform': set(), 'presigned': set()}
        for path in ROOT.rglob('Android.bp'):
            relative = path.relative_to(ROOT).as_posix()
            if relative.startswith(('tests/', 'out/')) or '/node_modules/' in relative:
                continue
            for block in re.findall(r'\n(\w+) \{(.*?)\n\}', '\n' + path.read_text(), re.S):
                name = re.search(r'\bname:\s*"([^"]+)"', block[1])
                if not name:
                    continue
                if re.search(r'certificate:\s*"platform"', block[1]):
                    declared['platform'].add(name.group(1))
                if re.search(r'presigned:\s*true', block[1]):
                    declared['presigned'].add(name.group(1))
        self.assertEqual(declared['platform'], set(config['platformSignedModules']))
        self.assertEqual(declared['presigned'], set(config['presignedModules']) | set(config['platformPresignedModules']))
        named = {'TakuAssistant', 'TakuGodMode', 'TakuAudioEngine', 'TakuMemory', 'TakuSurfaces',
                 'TakuArrival', 'TakuClock', 'TakuWeather'}
        self.assertLessEqual(named, declared['platform'])
        self.assertLessEqual({'TakuAgent', 'TakuInputMethod'}, declared['presigned'])
        self.assertEqual(set(config['platformPresignedModules']), {'TakuAgent'})


if __name__ == '__main__':
    unittest.main()
