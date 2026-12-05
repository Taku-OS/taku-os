#!/usr/bin/env python3
"""TAKU_RELEASE_HARDENED switch, product-config semantics and leak gates (host only)."""
import io
import json
import os
import pathlib
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
RV = runpy.run_path(str(ROOT / 'image/release_variant.py'))

# vendor/lineage/config/common.mk lines 30-43 at the pinned LineageOS/android_vendor_lineage
# 87daf527b0288b60c9cc07c05a5f5aad1660c234 (image/manifests/platform.xml).
LINEAGE_COMMON = '''
ifeq ($(TARGET_BUILD_VARIANT),eng)
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0
else
ifdef WITH_ADB_INSECURE
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0
else
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=1
PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true
endif
endif
'''


def ro_debuggable(variant, not_debuggable_json):
    """build/soong/scripts/gen_build_prop.py (pinned 183e5957) for user/userdebug/eng."""
    if variant == 'user':
        return '0'
    if variant == 'userdebug' and not_debuggable_json:
        return '0'
    return '1'


def evaluate(top_product, variant='userdebug', env=None):
    """Evaluate a simplified product node with GNU make and Soong's add_json_bool."""
    with tempfile.TemporaryDirectory() as temp:
        root = pathlib.Path(temp)
        (root / 'common.mk').write_text(LINEAGE_COMMON)
        # Like inherit-product: the inherited node's single value is recorded, and the
        # top node's own variable carries an inherit marker for it.
        (root / 'product.mk').write_text(top_product)
        (root / 'Makefile').write_text(
            'include common.mk\n'
            'INHERITED_NOT_DEBUGGABLE := $(PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG)\n'
            'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := @inherit:vendor/lineage/config/common.mk\n'
            'include product.mk\n'
            # node_fns.mk _expand-inherited-values: an own value wins, else the inherited one.
            'OWN := $(filter-out @inherit:%,$(PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG))\n'
            'MARKED := $(filter @inherit:%,$(PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG))\n'
            'RESOLVED := $(if $(OWN),$(OWN),$(if $(MARKED),$(INHERITED_NOT_DEBUGGABLE)))\n'
            'dump:\n'
            "\t@printf '%s\\n' '$(if $(strip $(RESOLVED)),true,false)'\n"
            "\t@printf '%s\\n' '$(strip $(PRODUCT_SYSTEM_EXT_PROPERTIES))'\n")
        output = subprocess.check_output(['make', '-s', 'dump', 'TARGET_BUILD_VARIANT=' + variant],
                                         cwd=root, text=True, env={**os.environ, **(env or {})})
        json_bool, properties = output.splitlines()
        return json_bool == 'true', properties


class ProductConfigTest(unittest.TestCase):
    def test_lineage_default_is_not_debuggable_and_false_does_not_change_it(self):
        # The current Pixel product: no Taku block at all.
        flag, props = evaluate('$(call inherit-product, vendor/taku/image/taku.mk)\n')
        self.assertTrue(flag)
        self.assertEqual(ro_debuggable('userdebug', flag), '0')
        self.assertEqual(props, 'ro.adb.secure=1')
        # add_json_bool treats any non-empty value as true.
        flag, _ = evaluate('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := false\n')
        self.assertEqual(ro_debuggable('userdebug', flag), '0')

    def test_release_block_selects_ro_debuggable_and_keeps_adb_authentication(self):
        for hardened, expected in ((False, '1'), (True, '0')):
            with self.subTest(hardened=hardened):
                product = RV['apply_product']('$(call inherit-product, vendor/taku/image/taku.mk)\n', hardened)
                flag, props = evaluate(product)
                self.assertEqual(ro_debuggable('userdebug', flag), expected)
                self.assertEqual(props, 'ro.adb.secure=1')

    def test_block_does_not_rely_on_the_environment(self):
        product = RV['apply_product']('', True)
        flag, _ = evaluate(product, env={'TAKU_RELEASE_HARDENED': 'false'})
        self.assertTrue(flag)
        product = RV['apply_product']('', False)
        flag, _ = evaluate(product, env={'TAKU_RELEASE_HARDENED': 'true'})
        self.assertFalse(flag)

    def test_only_the_emulator_disables_adb_authentication(self):
        flag, props = evaluate('', env={'WITH_ADB_INSECURE': 'true'})
        self.assertFalse(flag)
        self.assertEqual(props, 'ro.adb.secure=0')
        # Lineage uses ifdef: even "false" disables authentication.
        _, props = evaluate('', env={'WITH_ADB_INSECURE': 'false'})
        self.assertEqual(props, 'ro.adb.secure=0')


class SwitchTest(unittest.TestCase):
    def test_scan_accepts_only_root_sealed_input_manifests(self):
        listing = json.dumps({'files': [{'path': 'image/emulator/lineage_taku_emu_arm64.mk'}]})
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            for name in ('emulator-input.json', 'input-manifest.json'):
                (root / name).write_text(listing)
            self.assertEqual(RV['scan'](root), [])
            (root / 'image').mkdir()
            (root / 'image/emulator-input.json').write_text(listing)
            self.assertTrue(any(v.startswith('image/emulator-input.json') for v in RV['scan'](root)))

    def test_parse(self):
        for value, expected in ((None, True), ('', True), ('false', False), ('true', True)):
            self.assertIs(RV['parse'](value), expected)
        for value in ('1', 'yes', 'TRUE', 'release'):
            with self.assertRaises(ValueError):
                RV['parse'](value)

    def test_resolve_keeps_the_recorded_candidate(self):
        resolve = RV['resolve']
        self.assertTrue(resolve(None, None))
        self.assertFalse(resolve('false', None))
        self.assertTrue(resolve('true', None))
        self.assertTrue(resolve(None, {'releaseHardened': True}))
        self.assertFalse(resolve(None, {'releaseHardened': False}))
        self.assertTrue(resolve('true', {'releaseHardened': True}))
        self.assertTrue(resolve(None, {}))
        with self.assertRaisesRegex(ValueError, 'differs from the recorded candidate'):
            resolve('false', {'releaseHardened': True})
        with self.assertRaisesRegex(ValueError, 'Invalid run-input'):
            resolve(None, {'releaseHardened': 'true'})
        with self.assertRaisesRegex(ValueError, 'TAKU_BUILD_VARIANT=user'):
            resolve('false', None, build_variant='user')

    def test_controller_value(self):
        value = RV['controller_value']
        self.assertIs(value(None, None, False), True)
        self.assertIs(value('false', None, False, build_variant='userdebug'), False)
        self.assertIs(value('true', {'releaseHardened': False}, False), True)
        self.assertIs(value(None, {'releaseHardened': True}, True), True)
        self.assertIs(value(None, {'releaseHardened': False}, True), False)
        self.assertIsNone(value(None, {'buildNumber': '1'}, True))
        with self.assertRaisesRegex(ValueError, 'legacy candidate'):
            value('true', {'buildNumber': '1'}, True)
        with self.assertRaisesRegex(ValueError, 'differs'):
            value('false', {'releaseHardened': True}, True)
        with self.assertRaisesRegex(ValueError, 'TAKU_BUILD_VARIANT=user'):
            value('false', None, False, build_variant='user')

    def test_resolve_cli_reads_run_input(self):
        with tempfile.TemporaryDirectory() as temp:
            run_input = pathlib.Path(temp) / 'run-input.json'
            run_input.write_text(json.dumps({'releaseHardened': True}))
            env = {k: v for k, v in os.environ.items() if k != 'TAKU_RELEASE_HARDENED'}
            out = subprocess.run([sys.executable, str(ROOT / 'image/release_variant.py'), 'resolve',
                                  '--run-input', str(run_input)], capture_output=True, text=True, env=env)
            self.assertEqual((out.returncode, out.stdout), (0, 'true\n'))
            env['TAKU_RELEASE_HARDENED'] = 'false'
            out = subprocess.run([sys.executable, str(ROOT / 'image/release_variant.py'), 'resolve',
                                  '--run-input', str(run_input)], capture_output=True, text=True, env=env)
            self.assertNotEqual(out.returncode, 0)


class ApplyProductTest(unittest.TestCase):
    BASE = '$(call inherit-product, device/google/zumapro/lineage_common.mk)\n$(call inherit-product, vendor/taku/image/taku.mk)\n'

    def test_block_is_last_unique_and_idempotent(self):
        dev = RV['apply_product'](self.BASE, False)
        self.assertTrue(dev.endswith(RV['BLOCK_END'] + '\n'))
        self.assertIn('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=\n', dev)
        self.assertEqual(RV['apply_product'](dev, False), dev)
        # Switching variants replaces the block, even when more inherits were appended after it.
        later = dev + '$(call inherit-product, vendor/extra.mk)\n'
        hardened = RV['apply_product'](later, True)
        self.assertEqual(hardened.count(RV['BLOCK_BEGIN']), 1)
        self.assertLess(hardened.index('vendor/extra.mk'), hardened.index(RV['BLOCK_BEGIN']))
        self.assertIn('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true\n', hardened)
        self.assertIn('TAKU_RELEASE_VARIANT := release-preview\n', hardened)

    def test_top_product_with_its_own_override_is_rejected(self):
        for line in ('WITH_ADB_INSECURE := true', 'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=',
                     'PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0'):
            with self.subTest(line=line), self.assertRaises(ValueError):
                RV['apply_product'](self.BASE + line + '\n', True)
        with self.assertRaisesRegex(ValueError, 'Malformed'):
            RV['apply_product'](self.BASE + RV['BLOCK_BEGIN'] + '\n', True)


class BuildVarsTest(unittest.TestCase):
    def values(self, hardened, **changes):
        values = {'TARGET_BUILD_VARIANT': 'userdebug', 'WITH_AVB': 'true', 'WITH_ADB_INSECURE': '',
                  'BOARD_AVB_ENABLE': 'true', 'BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS': '--padding_size 4096',
                  'TAKU_RELEASE_VARIANT': RV['VARIANTS'][hardened],
                  'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG': 'true' if hardened else ''}
        values.update(changes)
        return values

    def test_both_variants_pass(self):
        for hardened in (False, True):
            report = RV['check_build_vars'](hardened, self.values(hardened))
            self.assertEqual(report['expectedRoDebuggable'], '0' if hardened else '1')

    def test_leaks_and_mismatches_fail(self):
        cases = [
            (True, {'WITH_ADB_INSECURE': 'true'}, 'WITH_ADB_INSECURE leaked'),
            (False, {'WITH_ADB_INSECURE': 'false'}, 'WITH_ADB_INSECURE leaked'),
            (True, {'WITH_AVB': ''}, 'WITH_AVB must be true'),
            (True, {'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG': ''}, 'PRODUCT_NOT_DEBUGGABLE'),
            (False, {'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG': 'false'}, 'PRODUCT_NOT_DEBUGGABLE'),
            (False, {'TAKU_RELEASE_VARIANT': ''}, 'TAKU_RELEASE_VARIANT'),
            (True, {'TARGET_BUILD_VARIANT': 'eng'}, 'userdebug'),
            (True, {'BOARD_AVB_ENABLE': ''}, 'BOARD_AVB_ENABLE'),
            (True, {'BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS': '--padding_size 4096 --flags 3'}, '--flags 3'),
            (False, {'BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS': '--flags=2'}, '--flags 2'),
        ]
        for hardened, changes, message in cases:
            with self.subTest(message=message, changes=changes):
                with self.assertRaisesRegex(ValueError, message):
                    RV['check_build_vars'](hardened, self.values(hardened, **changes))

    def test_cli_writes_evidence(self):
        with tempfile.TemporaryDirectory() as temp:
            output = pathlib.Path(temp) / 'release-variant.json'
            args = [sys.executable, str(ROOT / 'image/release_variant.py'), 'check-build-vars', '--hardened', 'true',
                    '--output', str(output)]
            for key, value in self.values(True).items():
                args += ['--var', f'{key}={value}']
            subprocess.run(args, check=True, capture_output=True)
            self.assertEqual(json.loads(output.read_text())['variant'], 'release-preview')


class TargetFilesTest(unittest.TestCase):
    def check(self, hardened, files, flags=0, avb='true'):
        names = list(files)
        return RV['verify_target_files'](lambda n: files[n].encode(), names, hardened,
                                         {'avb_enable': avb}, flags)

    def files(self, debuggable):
        return {'SYSTEM/build.prop': f'ro.secure=1\nro.debuggable={debuggable}\nro.force.debuggable=0\n',
                'SYSTEM_EXT/etc/build.prop': 'ro.adb.secure=1\n'}

    def test_variants(self):
        self.assertEqual(self.check(False, self.files('1'), flags=1)['variant'], 'dev')
        self.assertEqual(self.check(True, self.files('0'))['variant'], 'release-preview')

    def test_failures(self):
        with self.assertRaisesRegex(ValueError, 'ro.debuggable=1'):
            self.check(True, self.files('1'))
        files = self.files('0')
        files['INIT_BOOT/RAMDISK/system/etc/ramdisk/build.prop'] = 'ro.debuggable=1\n'
        with self.assertRaisesRegex(ValueError, 'INIT_BOOT'):
            self.check(True, files)
        with self.assertRaisesRegex(ValueError, 'AVB is not enabled'):
            self.check(True, self.files('0'), avb='false')
        with self.assertRaisesRegex(ValueError, 'Missing ro.adb.secure'):
            self.check(False, {'SYSTEM/build.prop': 'ro.secure=1\nro.debuggable=1\n'})

    def test_every_occurrence_counts_including_optional_assignments(self):
        # init keeps the first ro.* value, so a later correct line must not hide an earlier one.
        cases = [
            ('SYSTEM/build.prop', 'ro.secure=1\nro.debuggable=1\nro.debuggable=0\n', 'ro.debuggable=1 in SYSTEM/build.prop:2'),
            ('SYSTEM/build.prop', 'ro.secure=1\nro.debuggable=0\nro.debuggable=1\n', 'ro.debuggable=1 in SYSTEM/build.prop:3'),
            ('SYSTEM/build.prop', 'ro.secure=1\nro.debuggable?=1\n', 'ro.debuggable=1'),
            ('SYSTEM_EXT/etc/build.prop', 'ro.adb.secure=0\nro.adb.secure=1\n', 'ro.adb.secure=0'),
            ('SYSTEM_EXT/etc/build.prop', 'ro.adb.secure?=0\nro.adb.secure=1\n', 'ro.adb.secure=0'),
            ('PRODUCT/etc/build.prop', 'ro.force.debuggable ?= 1\n', 'ro.force.debuggable=1'),
        ]
        for name, text, message in cases:
            with self.subTest(text=text):
                files = self.files('0')
                files[name] = text
                with self.assertRaisesRegex(ValueError, message):
                    self.check(True, files)
        files = self.files('0')
        files['SYSTEM/build.prop'] = 'ro.secure=1\nro.debuggable?=0\n'
        self.assertEqual(self.check(True, files)['properties']['ro.debuggable'], {'SYSTEM/build.prop': '0'})


class LeakScanTest(unittest.TestCase):
    def test_repository_has_no_leak(self):
        self.assertEqual(RV['scan'](ROOT), [])
        out = subprocess.run([sys.executable, str(ROOT / 'image/release_variant.py'), 'scan'],
                             capture_output=True, text=True)
        self.assertEqual(out.returncode, 0, out.stderr)

    def tree(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = pathlib.Path(temp.name)
        for relative in ('image/emulator/lineage_taku_emu_arm64.mk', 'image/emulator/AndroidProducts.mk',
                         'image/taku.mk', 'image/taku-core.mk'):
            (root / relative).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / relative, root / relative)
        return root

    def test_clean_snapshot_without_git(self):
        self.assertEqual(RV['scan'](self.tree()), [])

    def test_leaks_outside_the_emulator_are_reported(self):
        cases = {
            'image/gsi/lineage_taku_gsi_arm64.mk': 'WITH_ADB_INSECURE := true\n',
            'image/taku.mk': 'export WITH_ADB_INSECURE=false\n',
            'image/devices/mt8300/device.mk': 'PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0\n',
            'image/devices/mt8300/props.prop': 'ro.debuggable = 1\n',
            'image/devices/mt8300/board.mk': 'PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=\n',
            'scripts/flash.sh': 'export WITH_ADB_INSECURE=true\n',
            'image/gsi/AndroidProducts.mk': 'PRODUCT_MAKEFILES := $(LOCAL_DIR)/../image/emulator/lineage_taku_emu_arm64.mk\n',
            'image/gsi/product.mk': '$(call inherit-product, vendor/taku/image/emulator/extra.mk)\n',
            'image/gsi/relative.mk': '$(call inherit-product, $(LOCAL_DIR)/../emulator/lineage_taku_emu_arm64.mk)\n',
            'image/gsi/relative-board.mk': 'include $(LOCAL_DIR)/../emulator/BoardConfig.mk\n',
            'image/gsi/optional.mk': 'PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure?=0\n',
            'image/gsi/optional-debug.mk': 'PRODUCT_SYSTEM_PROPERTIES += ro.debuggable?=1\n',
            'image/gsi/optional-force.mk': 'PRODUCT_VENDOR_PROPERTIES += ro.force.debuggable ?= true\n',
            'image/gsi/shell.mk': 'WITH_ADB_INSECURE != echo true\n',
            'image/gsi/define.mk': 'define WITH_ADB_INSECURE\ntrue\nendef\n',
            'image/gsi/override.mk': 'override PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG :=\n',
        }
        for relative, text in cases.items():
            with self.subTest(relative=relative):
                root = self.tree()
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                with path.open('a') as stream:
                    stream.write(text)
                violations = RV['scan'](root)
                self.assertTrue(any(v.startswith(relative) for v in violations), violations)

    def test_reads_are_allowed(self):
        root = self.tree()
        (root / 'image/check.sh').write_text('get_build_var WITH_ADB_INSECURE\nifdef WITH_ADB_INSECURE\n'
                                            'echo ro.debuggable=0 ro.adb.secure=1\n')
        self.assertEqual(RV['scan'](root), [])

    def test_untracked_files_in_a_git_checkout_are_scanned(self):
        root = self.tree()
        subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
        (root / 'image/new-device.mk').write_text('WITH_ADB_INSECURE := true\n')
        self.assertTrue(any(v.startswith('image/new-device.mk') for v in RV['scan'](root)))

    def test_emulator_line_must_stay_exact(self):
        root = self.tree()
        emulator = root / 'image/emulator/lineage_taku_emu_arm64.mk'
        emulator.write_text(emulator.read_text().replace('WITH_ADB_INSECURE := true', 'WITH_ADB_INSECURE ?= 1'))
        self.assertTrue(RV['scan'](root))

    def test_documentation_and_tests_may_describe_the_flags(self):
        root = self.tree()
        for relative in ('docs/x.md', 'tests/x.test.py', 'image/README.md'):
            (root / relative).parent.mkdir(parents=True, exist_ok=True)
            (root / relative).write_text('WITH_ADB_INSECURE := true\n')
        self.assertEqual(RV['scan'](root), [])


class BuildEntryTest(unittest.TestCase):
    def test_build_script_wires_the_gates(self):
        build = (ROOT / 'image/devices/tokay/build.sh').read_text()
        apply = build.index('release_variant.py apply-product device/google/caimito/lineage_tokay.mk')
        lunch = build.index('lunch "lineage_tokay-')
        check = build.index('release_variant.py check-build-vars')
        self.assertLess(apply, lunch)
        self.assertLess(lunch, check)
        self.assertLess(check, build.index('m -j"$jobs" target-files-package bacon'))
        self.assertLess(build.index('export WITH_AVB=true'), check)
        self.assertIn('release_variant.py scan /taku', build)
        self.assertIn('release_variant.py resolve --run-input /results/run-input.json', build)
        for name in ('PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG', 'WITH_ADB_INSECURE', 'TAKU_RELEASE_VARIANT',
                     'WITH_AVB', 'BOARD_AVB_ENABLE', 'BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS'):
            self.assertIn(name, build[lunch:check])
        # AVB must be read back from Kati, not echoed from this script's own export.
        self.assertNotIn('--var "WITH_AVB=$WITH_AVB"', build)

    def test_emulator_refuses_release_preview(self):
        script = (ROOT / 'image/devices/emu64a/build.sh').read_text()
        guard = script.index('TAKU_RELEASE_HARDENED:-false')
        self.assertLess(guard, script.index('lunch '))

    def test_controller_records_the_variant(self):
        controller = (ROOT / 'scripts/pixel9-image.py').read_text()
        self.assertIn("inputs['releaseHardened']=release_hardened", controller)
        self.assertIn('*variant_env,launch_image', controller)
        self.assertIn("'release-variant.json'", controller)
        for entry in ('def rebuild', 'def retry', 'def updater_preview', 'def google_apps_preview'):
            body = controller[controller.index(entry):]
            body = body[:body.index('\ndef ', 1)]
            self.assertIn('check_release_variant(', body, entry)


if __name__ == '__main__':
    unittest.main()
