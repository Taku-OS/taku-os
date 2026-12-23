#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Offline tests for ROM recovery boot-stack extraction and GitHub Release packaging."""
from __future__ import annotations

import bz2
import hashlib
import importlib.util
import json
import lzma
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("publish_rom_release", ROOT / "scripts/publish-rom-release.py")
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def _varint_bytes(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def _pb_field(number: int, wire: int, payload: bytes | int) -> bytes:
    tag = _varint_bytes((number << 3) | wire)
    if wire == 0:
        assert isinstance(payload, int)
        return tag + _varint_bytes(payload)
    assert isinstance(payload, (bytes, bytearray))
    return tag + _varint_bytes(len(payload)) + bytes(payload)


def _build_synthetic_full_ota(
    path: Path,
    *,
    build: str = "20261118070714",
    device: str = "tokay",
    corrupt_boot_hash: bool = False,
    partitions: frozenset[str] | None = None,
    partial_update: bool = False,
    security_patch: str = "2026-10-01",
    firmware_baseline: str = "CP2A.260805.005",
    extra_metadata: str = "",
) -> tuple[dict[str, bytes], str]:
    block_size = 4096
    blobs = bytearray()
    part_updates: list[bytes] = []
    expected_images: dict[str, bytes] = {}
    selected = partitions if partitions is not None else MOD.EXPECTED_AB_PARTITIONS

    for idx, pname in enumerate(sorted(selected)):
        if pname == "boot":
            b0 = b"BOOT-HEADER-" + (b"A" * (block_size - 12))
            b1 = b"\x00" * block_size
            b2 = (b"KERNEL-XZ-" * 500)[:block_size]
            full_img = b0 + b1 + b2
            raw0 = bz2.compress(b0)
            off0 = len(blobs)
            blobs.extend(raw0)
            raw2 = lzma.compress(b2)
            off2 = len(blobs)
            blobs.extend(raw2)
            ops = [
                _pb_field(1, 0, MOD.OP_REPLACE_BZ)
                + _pb_field(2, 0, off0)
                + _pb_field(3, 0, len(raw0))
                + _pb_field(6, 2, _pb_field(1, 0, 0) + _pb_field(2, 0, 1))
                + _pb_field(8, 2, hashlib.sha256(raw0).digest()),
                _pb_field(1, 0, MOD.OP_ZERO)
                + _pb_field(6, 2, _pb_field(1, 0, 1) + _pb_field(2, 0, 1)),
                _pb_field(1, 0, MOD.OP_REPLACE_XZ)
                + _pb_field(2, 0, off2)
                + _pb_field(3, 0, len(raw2))
                + _pb_field(6, 2, _pb_field(1, 0, 2) + _pb_field(2, 0, 1))
                + _pb_field(8, 2, hashlib.sha256(raw2).digest()),
            ]
        else:
            full_img = f"{pname}-{idx}-".encode("utf-8").ljust(block_size, b"X")
            off = len(blobs)
            blobs.extend(full_img)
            ops = [
                _pb_field(1, 0, MOD.OP_REPLACE)
                + _pb_field(2, 0, off)
                + _pb_field(3, 0, len(full_img))
                + _pb_field(6, 2, _pb_field(1, 0, 0) + _pb_field(2, 0, 1))
                + _pb_field(8, 2, hashlib.sha256(full_img).digest()),
            ]

        if pname in MOD.RECOVERY_PARTITIONS:
            expected_images[f"{pname}.img"] = full_img

        digest = hashlib.sha256(full_img).digest()
        if corrupt_boot_hash and pname == "boot":
            digest = b"\xff" * 32

        info_msg = _pb_field(1, 0, len(full_img)) + _pb_field(2, 2, digest)
        part_msg = _pb_field(1, 2, pname.encode("utf-8")) + _pb_field(7, 2, info_msg)
        for op_msg in ops:
            part_msg += _pb_field(8, 2, op_msg)
        part_updates.append(_pb_field(13, 2, part_msg))

    manifest_bytes = _pb_field(3, 0, block_size) + b"".join(part_updates) + _pb_field(16, 0, int(partial_update))
    sig_bytes = b"SYNTHETIC-SIG"
    payload_bin = b"CrAU" + struct.pack(">QQI", 2, len(manifest_bytes), len(sig_bytes)) + manifest_bytes + sig_bytes + bytes(blobs)

    metadata = (
        "ota-type=AB\n"
        f"post-build=google/tokay/tokay:17/{firmware_baseline}/15828068:user/release-keys\n"
        f"post-build-incremental={build}\n"
        "post-sdk-level=37\n"
        f"post-security-patch-level={security_patch}\n"
        "post-timestamp=1794985647\n"
        f"pre-device={device}\n"
        f"{extra_metadata}"
    ).encode("utf-8")

    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("META-INF/com/android/metadata", metadata)
        zf.writestr("payload.bin", payload_bin)
        zf.writestr("payload_properties.txt", b"FILE_HASH=synthetic\n")
        zf.writestr("META-INF/com/android/otacert", b"-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n")

    return expected_images, hashlib.sha256(path.read_bytes()).hexdigest()


class PublishRomReleaseTests(unittest.TestCase):
    def test_url_validation_rejects_untrusted_origins_and_queries(self) -> None:
        valid = (
            "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
            "20261118070714-22cb53203be9da8f/"
            "fbd50dcafa988357bce12a5e4e0e57879d127f898482d69d6bac913a552fdebe/full.zip"
        )
        parsed = MOD.validate_full_ota_url(valid)
        self.assertEqual(parsed["build"], "20261118070714")

        for bad in (
            valid.replace("https://", "http://"),
            valid.replace("worker.taku.ai", "example.com"),
            valid + "?token=abc",
            valid.replace("/tokay/", "/caiman/"),
        ):
            with self.assertRaises(MOD.ReleasePublishError):
                MOD.validate_full_ota_url(bad)

    def test_reconstructs_all_recovery_partitions_and_writes_deterministic_zip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            ota_zip = base / "full.zip"
            expected_images, full_sha = _build_synthetic_full_ota(ota_zip)
            url = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                "20261118070714-22cb53203be9da8f/" + ("a" * 64) + "/full.zip"
            )

            out1 = base / "out1"
            out2 = base / "out2"
            res1 = MOD.package_release(
                full_url=url,
                full_bytes=ota_zip.stat().st_size,
                full_sha256=full_sha,
                version="1.4.0",
                output_dir=out1,
                repo="Taku-OS/taku-os",
                source_build="20261111080323",
                local_full_zip=ota_zip,
                verify_full_sha256=True,
            )
            res2 = MOD.package_release(
                full_url=url,
                full_bytes=ota_zip.stat().st_size,
                full_sha256=full_sha,
                version="1.4.0",
                output_dir=out2,
                repo="Taku-OS/taku-os",
                source_build="20261111080323",
                local_full_zip=ota_zip,
            )

            zip1 = Path(res1["recoveryZipPath"]).read_bytes()
            zip2 = Path(res2["recoveryZipPath"]).read_bytes()
            self.assertEqual(zip1, zip2, "Recovery ZIP packaging must be byte-for-byte deterministic")

            with zipfile.ZipFile(res1["recoveryZipPath"]) as zf:
                for img_name, raw_bytes in expected_images.items():
                    self.assertEqual(zf.read(img_name), raw_bytes)
                sums = zf.read("SHA256SUMS.txt").decode("utf-8")
                self.assertIn("TakuOS-1.4.0-tokay-20261118070714-full.zip", sums)

            notes = Path(res1["notesPath"]).read_text(encoding="utf-8")
            self.assertIn("fastboot -s SERIAL flash vendor_boot vendor_boot.img", notes)
            self.assertIn('adb -s SERIAL sideload "TakuOS-1.4.0-tokay-20261118070714-full.zip"', notes)

    def test_rejects_corrupted_partition_hash_or_wrong_device(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            url = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                "20261118070714-22cb53203be9da8f/" + ("b" * 64) + "/full.zip"
            )
            bad_hash_zip = base / "bad-hash.zip"
            _, sha1 = _build_synthetic_full_ota(bad_hash_zip, corrupt_boot_hash=True)
            with self.assertRaises(MOD.ReleasePublishError):
                MOD.package_release(
                    full_url=url,
                    full_bytes=bad_hash_zip.stat().st_size,
                    full_sha256=sha1,
                    version="1.4.0",
                    output_dir=base / "o1",
                    repo="Taku-OS/taku-os",
                    local_full_zip=bad_hash_zip,
                )

            wrong_dev_zip = base / "wrong-dev.zip"
            _, sha2 = _build_synthetic_full_ota(wrong_dev_zip, device="caiman")
            with self.assertRaises(MOD.ReleasePublishError):
                MOD.package_release(
                    full_url=url,
                    full_bytes=wrong_dev_zip.stat().st_size,
                    full_sha256=sha2,
                    version="1.4.0",
                    output_dir=base / "o2",
                    repo="Taku-OS/taku-os",
                    local_full_zip=wrong_dev_zip,
                )

    def test_stages_evergreen_aliases_for_non_prerelease_and_omits_on_prerelease(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            ota_zip = base / "full.zip"
            _, full_sha = _build_synthetic_full_ota(ota_zip)
            url = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                "20261118070714-22cb53203be9da8f/" + ("c" * 64) + "/full.zip"
            )
            packaged = MOD.package_release(
                full_url=url,
                full_bytes=ota_zip.stat().st_size,
                full_sha256=full_sha,
                version="1.4.0",
                output_dir=base / "out",
                repo="Taku-OS/taku-os",
                local_full_zip=ota_zip,
                include_full_ota=True,
            )

            latest_assets = {p.name: p for p in MOD.stage_release_assets(packaged, prerelease=False)}
            self.assertIn("TakuOS-1.4.0-tokay-20261118070714-full.zip", latest_assets)
            self.assertIn("TakuOS-1.4.0-tokay-20261118070714-recovery.zip", latest_assets)
            self.assertIn("TakuOS-tokay-full.zip", latest_assets)
            self.assertIn("TakuOS-tokay-recovery.zip", latest_assets)
            self.assertIn("latest.json", latest_assets)
            self.assertEqual(
                latest_assets["TakuOS-tokay-full.zip"].read_bytes(),
                ota_zip.read_bytes(),
            )

            prerelease_names = {p.name for p in MOD.stage_release_assets(packaged, prerelease=True)}
            self.assertNotIn("TakuOS-tokay-full.zip", prerelease_names)
            self.assertNotIn("TakuOS-tokay-recovery.zip", prerelease_names)
            self.assertNotIn("latest.json", prerelease_names)

    def test_partial_15_accepted_and_legacy_14_requires_opt_in(self) -> None:
        self.assertEqual(len(MOD.LEGACY_PARTIAL_AB_PARTITIONS), 14)
        self.assertEqual(len(MOD.PARTIAL_AB_PARTITIONS), 15)
        self.assertIn("pvmfw", MOD.PARTIAL_AB_PARTITIONS)
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            url = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                "20261118070714-22cb53203be9da8f/" + ("d" * 64) + "/full.zip"
            )
            ota15 = base / "partial15.zip"
            _, sha15 = _build_synthetic_full_ota(
                ota15, partitions=MOD.PARTIAL_AB_PARTITIONS, partial_update=True
            )
            res15 = MOD.package_release(
                full_url=url,
                full_bytes=ota15.stat().st_size,
                full_sha256=sha15,
                version="1.4.5",
                output_dir=base / "o15",
                repo="Taku-OS/taku-os",
                local_full_zip=ota15,
            )
            self.assertEqual(res15["manifest"]["arb"]["partitionContract"], "partial-15")

            ota14 = base / "partial14.zip"
            _, sha14 = _build_synthetic_full_ota(
                ota14, partitions=MOD.LEGACY_PARTIAL_AB_PARTITIONS, partial_update=True
            )
            with self.assertRaisesRegex(MOD.ReleasePublishError, "pvmfw"):
                MOD.package_release(
                    full_url=url,
                    full_bytes=ota14.stat().st_size,
                    full_sha256=sha14,
                    version="1.4.5",
                    output_dir=base / "o14-deny",
                    repo="Taku-OS/taku-os",
                    local_full_zip=ota14,
                )
            res14 = MOD.package_release(
                full_url=url,
                full_bytes=ota14.stat().st_size,
                full_sha256=sha14,
                version="1.4.5",
                output_dir=base / "o14-allow",
                repo="Taku-OS/taku-os",
                local_full_zip=ota14,
                allow_legacy_partial_14=True,
            )
            self.assertEqual(res14["manifest"]["arb"]["partitionContract"], "legacy-partial-14")

    def test_structured_arb_and_monotonic_enforcement(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            url = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                "20261221010101-22cb53203be9da8f/" + ("e" * 64) + "/full.zip"
            )
            ota = base / "cp3a.zip"
            _, full_sha = _build_synthetic_full_ota(
                ota,
                build="20261221010101",
                security_patch="2026-12-01",
                firmware_baseline="CP3A.261005.005",
            )
            signing_json = base / "release-signing.json"
            signing_json.write_text(json.dumps({
                "platformSecurityPatch": "2026-12-01",
                "vendorSecurityPatch": "2026-10-05",
                "bootloaderVersion": "ripcurrent-15.5-99999999",
                "avbRollbackIndices": {"boot": 200, "pvmfw": 200, "vbmeta": 200},
                "avb": {
                    "nodes": [
                        {"partition": "boot", "rollbackIndex": 200},
                        {"partition": "pvmfw", "rollbackIndex": 200},
                        {"partition": "vbmeta", "rollbackIndex": 200},
                    ]
                },
            }))

            # Historical latest.json without `arb` still succeeds if candidate has complete `arb`.
            historical_prev = {
                "build": "20261202140001",
                "platformSecurityPatch": "2026-10-01",
                "firmwareBaseline": "CP2A.260805.005",
            }
            packaged = MOD.package_release(
                full_url=url,
                full_bytes=ota.stat().st_size,
                full_sha256=full_sha,
                version="1.4.5",
                output_dir=base / "ok",
                repo="Taku-OS/taku-os",
                local_full_zip=ota,
                release_signing_json=signing_json,
                previous_manifest=historical_prev,
                enforce_arb=True,
            )
            arb = packaged["manifest"]["arb"]
            self.assertEqual(arb, {
                "partitionContract": "full-26",
                "firmwareBaseline": "CP3A.261005.005",
                "platformSecurityPatch": "2026-12-01",
                "vendorSecurityPatch": "2026-10-05",
                "avbRollbackIndices": {"boot": 200, "pvmfw": 200, "vbmeta": 200},
                "minBootloaderVersion": "ripcurrent-15.5-99999999",
            })

            # Missing arb fields fail closed when enforce_arb=True.
            with self.assertRaisesRegex(MOD.ReleasePublishError, "vendorSecurityPatch"):
                MOD.package_release(
                    full_url=url,
                    full_bytes=ota.stat().st_size,
                    full_sha256=full_sha,
                    version="1.4.5",
                    output_dir=base / "missing-arb",
                    repo="Taku-OS/taku-os",
                    local_full_zip=ota,
                    enforce_arb=True,
                )

            # Regressions & missing fields in previous structured arb fail closed.
            modern_prev = {
                "build": "20261202140001",
                "platformSecurityPatch": "2026-10-01",
                "arb": {
                    "firmwareBaseline": "CP2A.260805.005",
                    "platformSecurityPatch": "2026-10-01",
                    "vendorSecurityPatch": "2026-10-05",
                    "avbRollbackIndices": {"boot": 200, "vbmeta": 200},
                    "minBootloaderVersion": "ripcurrent-15.4-12345678",
                },
            }
            MOD.verify_arb_against_previous_manifest(modern_prev, packaged["manifest"])

            for label, bad_prev, needle in (
                ("spl", {**modern_prev, "arb": {**modern_prev["arb"], "platformSecurityPatch": "2026-12-05"}}, "platformSecurityPatch regressed"),
                ("vspl", {**modern_prev, "arb": {**modern_prev["arb"], "vendorSecurityPatch": "2026-11-05"}}, "vendorSecurityPatch regressed"),
                ("rb", {**modern_prev, "arb": {**modern_prev["arb"], "avbRollbackIndices": {"boot": 201, "vbmeta": 200}}}, "rollbackIndex decreased"),
                ("dropped", {**modern_prev, "arb": {**modern_prev["arb"], "avbRollbackIndices": {"boot": 200, "dtbo": 1}}}, "dropped AVB partitions"),
                ("missing-prev-rb", {**modern_prev, "arb": {k: v for k, v in modern_prev["arb"].items() if k != "avbRollbackIndices"}}, "avbRollbackIndices"),
            ):
                with self.subTest(case=label), self.assertRaisesRegex(MOD.ReleasePublishError, needle):
                    MOD.verify_arb_against_previous_manifest(bad_prev, packaged["manifest"])

            # write_repo_manifests rejects regressing candidate when enforce_arb=True.
            releases_dir = base / "releases"
            releases_dir.mkdir()
            (releases_dir / "latest.json").write_text(json.dumps({
                **modern_prev,
                "arb": {**modern_prev["arb"], "avbRollbackIndices": {"boot": 205, "vbmeta": 200}},
            }))
            with self.assertRaisesRegex(MOD.ReleasePublishError, "rollbackIndex decreased"):
                MOD.write_repo_manifests(releases_dir, packaged["manifest"], enforce_arb=True)


if __name__ == "__main__":
    unittest.main()
