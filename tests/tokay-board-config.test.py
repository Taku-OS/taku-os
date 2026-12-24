#!/usr/bin/env python3
"""Unit tests for image/devices/tokay/board_config.py."""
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

SAMPLE_BOARD_CONFIG = """\
# Device config for Pixel 9 (tokay)
DEVICE_PATH := device/google/caimito/tokay

include $(DEVICE_PATH)/BoardConfigCommon.mk
TARGET_OTA_ASSERT_DEVICE := tokay
"""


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

    def test_check_build_vars_and_misc_info_gates(self):
        good_vars = {
            "WITHOUT_RESERVED_SIZE": "true",
            "BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE": "",
            "BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE": "",
            "BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE": "",
            "BOARD_SUPER_PARTITION_SIZE": str(BC.EXPECTED_SUPER_SIZE),
            "BOARD_SUPER_PARTITION_ERROR_LIMIT": str(BC.EXPECTED_SUPER_ERROR_LIMIT),
        }
        report = BC.check_build_vars(good_vars)
        self.assertTrue(report["withoutReservedSize"])

        for bad_key, bad_val in (
            ("WITHOUT_RESERVED_SIZE", ""),
            ("BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE", "1188036608"),
            ("BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE", "94371840"),
            ("BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE", "94371840"),
            ("BOARD_SUPER_PARTITION_SIZE", "999999"),
            ("BOARD_SUPER_PARTITION_ERROR_LIMIT", "123456"),
        ):
            with self.subTest(bad_key=bad_key):
                mutated = dict(good_vars, **{bad_key: bad_val})
                with self.assertRaises(ValueError):
                    BC.check_build_vars(mutated)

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

            res_verify = subprocess.run(
                [sys.executable, "-B", str(ROOT / "image/devices/tokay/board_config.py"),
                 "verify-source", "--source-root", str(root)],
                capture_output=True, text=True,
            )
            self.assertEqual(res_verify.returncode, 0, res_verify.stderr)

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
                    "--output", str(out_json),
                ],
                capture_output=True, text=True,
            )
            self.assertEqual(res_vars.returncode, 0, res_vars.stderr)
            self.assertTrue(json.loads(out_json.read_text(encoding="utf-8"))["withoutReservedSize"])


if __name__ == "__main__":
    unittest.main()
