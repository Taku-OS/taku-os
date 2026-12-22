#!/usr/bin/env python3
"""Unit tests for image/devices/tokay/board_config.py and its build/verify wiring."""
from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("tokay_board_config", ROOT / "image/devices/tokay/board_config.py")
assert SPEC and SPEC.loader
BC = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BC)
RV_SPEC = importlib.util.spec_from_file_location("tokay_release_variant", ROOT / "image/release_variant.py")
RV = importlib.util.module_from_spec(RV_SPEC)
RV_SPEC.loader.exec_module(RV)
DEVICE_SPEC = importlib.util.spec_from_file_location("tokay_device_gate", ROOT / "image/devices/tokay/verify-device-artifacts.py")
DEVICE = importlib.util.module_from_spec(DEVICE_SPEC)
DEVICE_SPEC.loader.exec_module(DEVICE)

SAMPLE_BOARD_CONFIG = """\
# Device config for Pixel 9 (tokay)
DEVICE_PATH := device/google/caimito/tokay

include $(DEVICE_PATH)/BoardConfigCommon.mk
TARGET_OTA_ASSERT_DEVICE := tokay
"""

# Shape of device/google/caimito/lineage_tokay.mk after build.sh's product integration.
SAMPLE_PRODUCT = """\
$(call inherit-product, device/google/caimito/aosp_tokay.mk)
$(call inherit-product, device/google/caimito/tokay/device-lineage.mk)
$(call inherit-product, \\
    vendor/lineage/config/common_full_phone.mk)

PRODUCT_NAME := lineage_tokay
PRODUCT_MODEL := Pixel 9

# Taku development runtime integration
TAKU_PREINSTALL_PERSONAL_PROXY := true
$(call inherit-product, vendor/taku/image/devices/tokay/product.mk)
"""

GOOD_BUILD_VARS = {
    "WITHOUT_RESERVED_SIZE": "true",
    "BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE": "",
    "BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE": "",
    "BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE": "",
    "BOARD_SUPER_PARTITION_SIZE": str(BC.EXPECTED_SUPER_SIZE),
    "BOARD_SUPER_PARTITION_ERROR_LIMIT": str(BC.EXPECTED_SUPER_ERROR_LIMIT),
    "PRODUCT_EXTRA_RECOVERY_KEYS": "",
    "PRODUCT_EXTRA_OTA_KEYS": "",
}


class TokayBoardConfigTests(unittest.TestCase):
    def test_apply_is_idempotent_and_placed_before_anchor(self):
        patched = BC.apply_board_config(SAMPLE_BOARD_CONFIG)
        self.assertIn(BC.WITHOUT_RESERVED_LINE, patched)
        self.assertLess(patched.index(BC.WITHOUT_RESERVED_LINE), patched.index(BC.ANCHOR))
        BC.verify_board_config(patched)
        # Second apply produces byte-identical output.
        self.assertEqual(BC.apply_board_config(patched), patched)

    def test_missing_or_duplicate_anchor_fails_closed(self):
        with self.assertRaisesRegex(ValueError, "Expected exactly 1 anchor"):
            BC.apply_board_config("DEVICE_PATH := device/google/caimito/tokay\n")
        dup = SAMPLE_BOARD_CONFIG + "\n" + BC.ANCHOR + "\n"
        with self.assertRaisesRegex(ValueError, "Expected exactly 1 anchor"):
            BC.apply_board_config(dup)

    def test_conflicting_assignment_outside_managed_block_fails_closed(self):
        for line in (
            "WITHOUT_RESERVED_SIZE := false",
            "BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE := 1024",
            "override BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE := 4096",
        ):
            with self.subTest(line=line):
                with self.assertRaisesRegex(ValueError, "Conflicting reserved-size"):
                    BC.apply_board_config(line + "\n" + SAMPLE_BOARD_CONFIG)

    def test_verify_source_rejects_unpatched_or_post_anchor_block(self):
        with self.assertRaisesRegex(ValueError, "Missing or duplicate"):
            BC.verify_board_config(SAMPLE_BOARD_CONFIG)
        wrong_order = SAMPLE_BOARD_CONFIG + "\n" + BC.managed_block()
        with self.assertRaisesRegex(ValueError, "must appear before"):
            BC.verify_board_config(wrong_order)
        tampered_block = BC.apply_board_config(SAMPLE_BOARD_CONFIG).replace(
            BC.WITHOUT_RESERVED_LINE,
            BC.WITHOUT_RESERVED_LINE + "\nWITHOUT_RESERVED_SIZE := false",
        )
        with self.assertRaisesRegex(ValueError, "differs from expected managed block"):
            BC.verify_board_config(tampered_block)

    def test_product_block_clears_recovery_keys_after_the_last_inherit(self):
        patched = BC.apply_product_config(SAMPLE_PRODUCT)
        BC.verify_product_config(patched)
        self.assertEqual(BC.apply_product_config(patched), patched)
        self.assertEqual(patched.count(BC.CLEAR_RECOVERY_KEYS_LINE), 1)
        last_inherit = patched.rindex("$(call inherit-product, vendor/taku/image/devices/tokay/product.mk)")
        self.assertGreater(patched.index(BC.PRODUCT_BLOCK_BEGIN), last_inherit)
        # Every other product statement is kept as it was.
        self.assertEqual(patched.replace(BC.managed_product_block(), ""), SAMPLE_PRODUCT)

        # A later product integration that appends another inherit-product moves the block after it.
        appended = patched + "$(call inherit-product, vendor/taku/extra.mk)\n"
        with self.assertRaisesRegex(ValueError, "after the last inherit-product"):
            BC.verify_product_config(appended)
        moved = BC.apply_product_config(appended)
        BC.verify_product_config(moved)
        self.assertGreater(moved.index(BC.PRODUCT_BLOCK_BEGIN), moved.index("vendor/taku/extra.mk"))

        # A backslash-continued inherit-product is never split.
        continued = "$(call inherit-product, \\\n    vendor/lineage/config/common_full_phone.mk)\nPRODUCT_NAME := x\n"
        self.assertEqual(BC.apply_product_config(continued),
                         "$(call inherit-product, \\\n    vendor/lineage/config/common_full_phone.mk)\n"
                         + BC.managed_product_block() + "PRODUCT_NAME := x\n")

        # A blank line before the last, continued inherit-product is not part of that statement.
        spaced = ("$(call inherit-product, device/google/caimito/aosp_tokay.mk)\n\n"
                  "$(call inherit-product, \\\n    vendor/lineage/config/common_full_phone.mk)\nPRODUCT_NAME := x\n")
        spaced_patched = BC.apply_product_config(spaced)
        self.assertEqual(spaced_patched,
                         "$(call inherit-product, device/google/caimito/aosp_tokay.mk)\n\n"
                         "$(call inherit-product, \\\n    vendor/lineage/config/common_full_phone.mk)\n"
                         + BC.managed_product_block() + "PRODUCT_NAME := x\n")
        BC.verify_product_config(spaced_patched)

    def test_product_block_survives_the_release_variant_block(self):
        for hardened in (False, True):
            with self.subTest(hardened=hardened):
                product = RV.apply_product(BC.apply_product_config(SAMPLE_PRODUCT), hardened)
                BC.verify_product_config(product)
                self.assertTrue(product.endswith(RV.product_block(hardened)))
                # Re-running integration on a tree that already holds both blocks keeps both valid.
                again = RV.apply_product(BC.apply_product_config(product), hardened)
                self.assertEqual(again, product)

    def test_product_block_fails_closed(self):
        with self.assertRaisesRegex(ValueError, "no inherit-product"):
            BC.apply_product_config("PRODUCT_NAME := lineage_tokay\n")
        for line in ("PRODUCT_EXTRA_RECOVERY_KEYS += vendor/lineage/build/target/product/security/lineage",
                     "PRODUCT_EXTRA_OTA_KEYS := vendor/acme/ota",
                     "override PRODUCT_EXTRA_RECOVERY_KEYS :="):
            with self.subTest(line=line):
                with self.assertRaisesRegex(ValueError, "Conflicting extra trust key"):
                    BC.apply_product_config(SAMPLE_PRODUCT + line + "\n")
                with self.assertRaisesRegex(ValueError, "Conflicting extra trust key"):
                    BC.verify_product_config(BC.apply_product_config(SAMPLE_PRODUCT) + line + "\n")
        with self.assertRaisesRegex(ValueError, "Missing or duplicate"):
            BC.verify_product_config(SAMPLE_PRODUCT)
        with self.assertRaisesRegex(ValueError, "after the last inherit-product"):
            BC.verify_product_config(BC.managed_product_block() + SAMPLE_PRODUCT)
        tampered = BC.apply_product_config(SAMPLE_PRODUCT).replace(
            BC.CLEAR_RECOVERY_KEYS_LINE, "PRODUCT_EXTRA_RECOVERY_KEYS ?=")
        with self.assertRaisesRegex(ValueError, "differs from expected managed block"):
            BC.verify_product_config(tampered)

    def test_build_script_applies_and_verifies_recovery_trust_in_every_mode(self):
        build = (ROOT / "image/devices/tokay/build.sh").read_text(encoding="utf-8")
        integrate = build[build.index("integrate_taku() {"):build.index("\n}\n", build.index("integrate_taku() {"))]
        # Applied in the product integration step, independent of TAKU_RELEASE_HARDENED.
        self.assertIn("board_config.py apply --source-root /src", integrate)
        self.assertLess(integrate.index("lineage_tokay.mk"), integrate.index("board_config.py apply"))
        resume = build[build.index('"--resume"'):build.index("\nelse\n", build.index('"--resume"'))]
        self.assertIn("board_config.py verify-source --source-root /src", resume)
        board_vars = build[build.index("board_vars=()"):build.index("board_config.py check-build-vars")]
        for var in BC.EXTRA_TRUST_KEY_BUILD_VARS:
            self.assertIn(var, board_vars)
        self.assertNotIn("TAKU_RELEASE_HARDENED", board_vars)

    def test_device_gate_rejects_declared_extra_trust_keys(self):
        self.assertEqual(DEVICE.verify_recovery_trust({"extra_recovery_keys": " ", "ab_update": "true"}),
                         {"extraRecoveryKeys": [], "extraOtaKeys": []})
        for field in DEVICE.EXTRA_TRUST_KEY_FIELDS:
            with self.subTest(field=field):
                with self.assertRaisesRegex(SystemExit, field + "=vendor/lineage/a vendor/lineage/b"):
                    DEVICE.verify_recovery_trust({field: "vendor/lineage/a vendor/lineage/b"})

    def test_check_build_vars_and_misc_info_gates(self):
        good_vars = dict(GOOD_BUILD_VARS)
        report = BC.check_build_vars(good_vars)
        self.assertTrue(report["withoutReservedSize"])
        self.assertTrue(report["extraTrustKeysCleared"])

        for bad_key, bad_val in (
            ("WITHOUT_RESERVED_SIZE", ""),
            ("BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE", "1188036608"),
            ("BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE", "94371840"),
            ("BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE", "94371840"),
            ("BOARD_SUPER_PARTITION_SIZE", "999999"),
            ("BOARD_SUPER_PARTITION_ERROR_LIMIT", "123456"),
            ("PRODUCT_EXTRA_RECOVERY_KEYS", "vendor/lineage/build/target/product/security/lineage"),
            ("PRODUCT_EXTRA_OTA_KEYS", "vendor/acme/ota"),
        ):
            with self.subTest(bad_key=bad_key):
                mutated = dict(good_vars, **{bad_key: bad_val})
                with self.assertRaises(ValueError):
                    BC.check_build_vars(mutated)
        for var in BC.EXTRA_TRUST_KEY_BUILD_VARS:
            with self.subTest(unmeasured=var):
                with self.assertRaisesRegex(ValueError, var + " was not measured"):
                    BC.check_build_vars({k: v for k, v in good_vars.items() if k != var})

        good_misc = {
            "super_partition_size": str(BC.EXPECTED_SUPER_SIZE),
            "super_partition_error_limit": str(BC.EXPECTED_SUPER_ERROR_LIMIT),
        }
        evidence = BC.verify_target_files_misc_info(good_misc)
        self.assertEqual(evidence["superPartitionSize"], BC.EXPECTED_SUPER_SIZE)

        for key in BC.FORBIDDEN_MISC_RESERVED_KEYS:
            with self.subTest(misc_key=key):
                with self.assertRaisesRegex(ValueError, "Unexpected reserved size"):
                    BC.verify_target_files_misc_info({**good_misc, key: "94371840"})

    def test_cli_apply_verify_and_check_build_vars(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / BC.TARGET_REL
            target.parent.mkdir(parents=True)
            target.write_text(SAMPLE_BOARD_CONFIG, encoding="utf-8")
            product = root / BC.PRODUCT_REL
            product.write_text(SAMPLE_PRODUCT, encoding="utf-8")

            res_bad = subprocess.run(
                [sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                 "verify-source", "--source-root", str(root)],
                capture_output=True, text=True,
            )
            self.assertNotEqual(res_bad.returncode, 0)

            res_apply = subprocess.run(
                [sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                 "apply", "--source-root", str(root)],
                capture_output=True, text=True,
            )
            self.assertEqual(res_apply.returncode, 0, res_apply.stderr)
            BC.verify_product_config(product.read_text(encoding="utf-8"))

            res_verify = subprocess.run(
                [sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                 "verify-source", "--source-root", str(root)],
                capture_output=True, text=True,
            )
            self.assertEqual(res_verify.returncode, 0, res_verify.stderr)

            # Resume / verify-only refuse a product node that lost the recovery trust block.
            product.write_text(SAMPLE_PRODUCT, encoding="utf-8")
            res_stale = subprocess.run(
                [sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                 "verify-source", "--source-root", str(root)],
                capture_output=True, text=True,
            )
            self.assertNotEqual(res_stale.returncode, 0)
            self.assertIn("recovery trust block", res_stale.stderr)

            out_json = root / "tokay-board-config.json"
            res_vars = subprocess.run(
                [
                    sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                    "check-build-vars",
                    "--var", "WITHOUT_RESERVED_SIZE=true",
                    "--var", "BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE=",
                    "--var", "BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE=",
                    "--var", "BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE=",
                    "--var", f"BOARD_SUPER_PARTITION_SIZE={BC.EXPECTED_SUPER_SIZE}",
                    "--var", f"BOARD_SUPER_PARTITION_ERROR_LIMIT={BC.EXPECTED_SUPER_ERROR_LIMIT}",
                    "--var", "PRODUCT_EXTRA_RECOVERY_KEYS=",
                    "--var", "PRODUCT_EXTRA_OTA_KEYS=",
                    "--output", str(out_json),
                ],
                capture_output=True, text=True,
            )
            self.assertEqual(res_vars.returncode, 0, res_vars.stderr)
            self.assertTrue(json.loads(out_json.read_text(encoding="utf-8"))["withoutReservedSize"])


if __name__ == "__main__":
    unittest.main()
