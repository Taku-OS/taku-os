#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Tests for 14/15/26-partition OTA payload inspection contracts."""
from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "image/inspect-ota-payload.py"
SPEC = importlib.util.spec_from_file_location("inspect_ota_payload", SCRIPT)
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)

FULL_26_PARTITIONS = frozenset(
    "abl bl1 bl2 bl31 boot dtbo gcf gsa gsa_bl1 init_boot ldfw modem pbl "
    "product pvmfw system system_dlkm system_ext tzsw vbmeta vbmeta_system "
    "vbmeta_vendor vendor vendor_boot vendor_dlkm vendor_kernel_boot".split()
)


def _varint(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def _field(number: int, wire: int, payload: bytes | int) -> bytes:
    tag = _varint((number << 3) | wire)
    if wire == 0:
        assert isinstance(payload, int)
        return tag + _varint(payload)
    assert isinstance(payload, (bytes, bytearray))
    return tag + _varint(len(payload)) + bytes(payload)


def _write_ota(
    path: Path,
    partitions: list[str] | frozenset[str],
    *,
    partial: bool,
    device: str = "tokay",
    boot_version: str | None = "1794985647",
) -> None:
    manifest = bytearray()
    for name in partitions:
        part_msg = _field(1, 2, name.encode("utf-8"))
        if name == "boot" and boot_version is not None:
            part_msg += _field(17, 2, boot_version.encode("utf-8"))
        manifest.extend(_field(13, 2, part_msg))
    manifest.extend(_field(16, 0, int(partial)))
    payload_bin = (
        b"CrAU" + struct.pack(">QQI", 2, len(manifest), 4) + bytes(manifest) + b"SIG!"
    )
    metadata = f"ota-type=AB\npre-device={device}\npost-sdk-level=37\n".encode("utf-8")
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("payload.bin", payload_bin)
        zf.writestr("META-INF/com/android/metadata", metadata)


class InspectOtaPayloadTests(unittest.TestCase):
    def test_15_partition_contract_passes_by_default(self) -> None:
        self.assertEqual(len(MOD.LEGACY_PRESERVED_FIRMWARE_PARTITIONS), 14)
        self.assertEqual(len(MOD.PRESERVED_FIRMWARE_PARTITIONS), 15)
        self.assertIn("pvmfw", MOD.PRESERVED_FIRMWARE_PARTITIONS)
        with tempfile.TemporaryDirectory() as tmp:
            ota = Path(tmp) / "ota15.zip"
            _write_ota(ota, sorted(MOD.PRESERVED_FIRMWARE_PARTITIONS), partial=True)
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), str(ota), "--require-preserved-firmware"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            report = json.loads(proc.stdout)
            self.assertEqual(report["preservedFirmwareContract"], "15-partition")
            self.assertEqual(len(report["partitions"]), 15)

    def test_14_partition_legacy_requires_explicit_opt_in(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ota = Path(tmp) / "ota14.zip"
            _write_ota(ota, sorted(MOD.LEGACY_PRESERVED_FIRMWARE_PARTITIONS), partial=True)
            denied = subprocess.run(
                [sys.executable, str(SCRIPT), str(ota), "--require-preserved-firmware"],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(denied.returncode, 0)
            self.assertIn("pvmfw", denied.stderr)
            self.assertIn("--allow-legacy-14-partitions", denied.stderr)

            allowed = subprocess.run(
                [
                    sys.executable,
                    str(SCRIPT),
                    str(ota),
                    "--require-preserved-firmware",
                    "--allow-legacy-14-partitions",
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(allowed.returncode, 0, allowed.stderr)
            report = json.loads(allowed.stdout)
            self.assertEqual(report["preservedFirmwareContract"], "legacy-14-partition")

    def test_rejects_full_26_duplicates_wrong_device_and_missing_boot_version(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            full_ota = base / "full26.zip"
            _write_ota(full_ota, sorted(FULL_26_PARTITIONS), partial=False)
            self.assertNotEqual(
                subprocess.run(
                    [sys.executable, str(SCRIPT), str(full_ota), "--require-preserved-firmware"],
                    capture_output=True,
                    text=True,
                ).returncode,
                0,
            )

            dup = base / "dup.zip"
            parts = sorted(MOD.PRESERVED_FIRMWARE_PARTITIONS) + ["pvmfw"]
            _write_ota(dup, parts, partial=True)
            self.assertNotEqual(
                subprocess.run(
                    [sys.executable, str(SCRIPT), str(dup), "--require-preserved-firmware"],
                    capture_output=True,
                    text=True,
                ).returncode,
                0,
            )

            wrong_dev = base / "caiman.zip"
            _write_ota(wrong_dev, sorted(MOD.PRESERVED_FIRMWARE_PARTITIONS), partial=True, device="caiman")
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), str(wrong_dev), "--require-preserved-firmware"],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("not tokay", proc.stderr)

            no_ver = base / "no-boot-ver.zip"
            _write_ota(no_ver, sorted(MOD.PRESERVED_FIRMWARE_PARTITIONS), partial=True, boot_version=None)
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), str(no_ver), "--require-preserved-firmware"],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("boot timestamp is missing", proc.stderr)


if __name__ == "__main__":
    unittest.main()
