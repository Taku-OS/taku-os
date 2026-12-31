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


def _write_signing_receipt(
    path: Path,
    *,
    ota_sha256: str,
    ota_bytes: int,
    platform_spl: str = "2026-12-01",
    vendor_spl: str = "2026-10-05",
    bootloader: str = "ripcurrent-15.5-99999999",
    rollback_indices: dict[str, int] | None = None,
    outputs: list[dict[str, object]] | None = None,
    schema: str | None = "taku.release-signing/1",
) -> Path:
    indices = rollback_indices or {"boot": 200, "pvmfw": 200, "vbmeta": 200}
    payload: dict[str, object] = {
        "outputs": outputs if outputs is not None else [
            {"file": "signed-target_files.zip", "bytes": 123, "sha256": "1" * 64},
            {"file": "signed-full-ota.zip", "bytes": ota_bytes, "sha256": ota_sha256},
            {"file": "signed-img.zip", "bytes": 456, "sha256": "2" * 64},
        ],
        "platformSecurityPatch": platform_spl,
        "vendorSecurityPatch": vendor_spl,
        "bootloaderVersion": bootloader,
        "avbRollbackIndices": indices,
        "avb": {
            "nodes": [
                {"partition": name, "rollbackIndex": value}
                for name, value in sorted(indices.items())
            ]
        },
    }
    if schema is not None:
        payload["schema"] = schema
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload), encoding="utf-8")
    return path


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
            signing_json = _write_signing_receipt(
                base / "release-signing.json",
                ota_sha256=full_sha,
                ota_bytes=ota.stat().st_size,
            )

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

    def test_signing_receipt_must_match_ota_digest_and_size_and_batch_selects_per_build(self) -> None:
        from unittest import mock

        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            ota_a = base / "ota-a.zip"
            ota_b = base / "ota-b.zip"
            _, sha_a = _build_synthetic_full_ota(
                ota_a,
                build="20261221010101",
                security_patch="2026-12-01",
                firmware_baseline="CP3A.261005.005",
            )
            _, sha_b = _build_synthetic_full_ota(
                ota_b,
                build="20261222020202",
                security_patch="2026-12-01",
                firmware_baseline="CP3A.261005.005",
                extra_metadata="post-build-note=second-build\n",
            )
            self.assertNotEqual(sha_a, sha_b)
            bytes_a = ota_a.stat().st_size
            bytes_b = ota_b.stat().st_size
            url_a = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                f"20261221010101-22cb53203be9da8f/{'a' * 64}/full.zip"
            )
            url_b = (
                "https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/"
                f"20261222020202-22cb53203be9da8f/{'b' * 64}/full.zip"
            )

            receipt_dir = base / "receipts"
            rec_a = _write_signing_receipt(
                receipt_dir / "20261221010101" / "release-signing.json",
                ota_sha256=sha_a,
                ota_bytes=bytes_a,
                platform_spl="2026-12-01",
                vendor_spl="2026-10-05",
                rollback_indices={"boot": 200, "pvmfw": 200, "vbmeta": 200},
            )
            rec_b = _write_signing_receipt(
                receipt_dir / "20261222020202" / "release-signing.json",
                ota_sha256=sha_b,
                ota_bytes=bytes_b,
                platform_spl="2026-12-01",
                vendor_spl="2026-11-05",
                rollback_indices={"boot": 205, "pvmfw": 205, "vbmeta": 205},
            )

            # Same patch date, wrong OTA digest is rejected.
            with self.assertRaisesRegex(MOD.ReleasePublishError, "sha256"):
                MOD.package_release(
                    full_url=url_a,
                    full_bytes=bytes_a,
                    full_sha256=sha_a,
                    version="1.4.5",
                    output_dir=base / "mismatch-sha",
                    repo="Taku-OS/taku-os",
                    local_full_zip=ota_a,
                    release_signing_json=rec_b,
                    enforce_arb=True,
                )

            # Matching sha256 but wrong byte size is rejected.
            bad_size = _write_signing_receipt(
                base / "bad-size.json",
                ota_sha256=sha_a,
                ota_bytes=bytes_a + 1,
            )
            with self.assertRaisesRegex(MOD.ReleasePublishError, "bytes"):
                MOD.load_release_signing_arb(bad_size, expected_ota_sha256=sha_a, expected_ota_bytes=bytes_a)

            # Missing or duplicate signed-full-ota.zip records and bad schema are rejected.
            for label, kwargs, needle in (
                ("missing-outputs", {"outputs": []}, "exactly one signed-full-ota.zip"),
                (
                    "duplicate-ota",
                    {
                        "outputs": [
                            {"file": "signed-full-ota.zip", "bytes": bytes_a, "sha256": sha_a},
                            {"file": "signed-full-ota.zip", "bytes": bytes_a, "sha256": sha_a},
                        ]
                    },
                    "exactly one signed-full-ota.zip",
                ),
                ("bad-schema", {"schema": "taku.other/1"}, "schema"),
                (
                    "bad-record-sha",
                    {"outputs": [{"file": "signed-full-ota.zip", "bytes": bytes_a, "sha256": "XYZ"}]},
                    "invalid sha256",
                ),
            ):
                bad = _write_signing_receipt(base / f"{label}.json", ota_sha256=sha_a, ota_bytes=bytes_a, **kwargs)
                with self.subTest(case=label), self.assertRaisesRegex(MOD.ReleasePublishError, needle):
                    MOD.load_release_signing_arb(bad, expected_ota_sha256=sha_a, expected_ota_bytes=bytes_a)

            # Tampered local ZIP cannot borrow another build's receipt even when expected hash matches receipt.
            with self.assertRaisesRegex(MOD.ReleasePublishError, "Local full OTA SHA-256 mismatch"):
                MOD.package_release(
                    full_url=url_a,
                    full_bytes=bytes_a,
                    full_sha256="f" * 64,
                    version="1.4.5",
                    output_dir=base / "tampered-zip",
                    repo="Taku-OS/taku-os",
                    local_full_zip=ota_a,
                    release_signing_json=rec_a,
                )

            # Batch mode rejects reusing one --release-signing-json across two builds.
            candidates = [
                {"version": "1.4.5", "build": "20261221010101", "url": url_a, "bytes": bytes_a, "sha256": sha_a, "sourceBuild": "20261202140001"},
                {"version": "1.4.6", "build": "20261222020202", "url": url_b, "bytes": bytes_b, "sha256": sha_b, "sourceBuild": "20261221010101"},
            ]
            releases_dir = base / "releases"
            releases_dir.mkdir()
            local_by_url = {url_a: ota_a, url_b: ota_b}
            orig_package = MOD.package_release

            def fake_package(**kwargs):
                return orig_package(**{**kwargs, "local_full_zip": local_by_url[kwargs["full_url"]]})

            with mock.patch.object(MOD, "discover_canary_candidates", return_value=candidates), \
                 self.assertRaisesRegex(MOD.ReleasePublishError, "Cannot reuse a single --release-signing-json"):
                MOD.main([
                    "--from-canary",
                    "--release-signing-json", str(rec_a),
                    "--releases-dir", str(releases_dir),
                    "--output-dir", str(base / "batch-single-fail"),
                ])

            # Batch mode with --release-signing-dir picks each build's own receipt.
            with mock.patch.object(MOD, "discover_canary_candidates", return_value=candidates), \
                 mock.patch.object(MOD, "package_release", side_effect=fake_package), \
                 mock.patch("sys.stdout"):
                rc = MOD.main([
                    "--from-canary",
                    "--release-signing-dir", str(receipt_dir),
                    "--releases-dir", str(releases_dir),
                    "--output-dir", str(base / "batch-ok"),
                    "--write-repo-manifests",
                    "--enforce-arb",
                ])
            self.assertEqual(rc, 0)
            man_a = json.loads((releases_dir / "tokay-20261221010101.json").read_text(encoding="utf-8"))
            man_b = json.loads((releases_dir / "tokay-20261222020202.json").read_text(encoding="utf-8"))
            self.assertEqual(man_a["arb"]["vendorSecurityPatch"], "2026-10-05")
            self.assertEqual(man_a["arb"]["avbRollbackIndices"], {"boot": 200, "pvmfw": 200, "vbmeta": 200})
            self.assertEqual(man_b["arb"]["vendorSecurityPatch"], "2026-11-05")
            self.assertEqual(man_b["arb"]["avbRollbackIndices"], {"boot": 205, "pvmfw": 205, "vbmeta": 205})

            # Duplicate matching receipts in signing dir fail closed as ambiguous.
            dup_dir = base / "dup-receipts"
            _write_signing_receipt(dup_dir / "r1.json", ota_sha256=sha_a, ota_bytes=bytes_a)
            _write_signing_receipt(dup_dir / "r2.json", ota_sha256=sha_a, ota_bytes=bytes_a)
            with self.assertRaisesRegex(MOD.ReleasePublishError, "Ambiguous"):
                MOD.select_release_signing_json(dup_dir, build="20261221010101", expected_ota_sha256=sha_a, expected_ota_bytes=bytes_a)

            # Missing matching receipt fails closed.
            with self.assertRaisesRegex(MOD.ReleasePublishError, "No release-signing.json matching"):
                MOD.select_release_signing_json(receipt_dir, build="20261223030303", expected_ota_sha256="c" * 64, expected_ota_bytes=999)

    def test_cloudfront_tokay_emulator_and_gsi_release_packaging(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            build = "20261229083000"
            ota_path = base / f"TakuOS-1.4.5-tokay-{build}-full.zip"
            _build_synthetic_full_ota(
                ota_path,
                build=build,
                partitions=MOD.PARTIAL_AB_PARTITIONS,
                partial_update=True,
                security_patch="2026-12-01",
                firmware_baseline="CP3A.261005.005",
            )
            ota_sha = MOD.sha256_file(ota_path)
            ota_bytes = ota_path.stat().st_size

            cf_full_url = f"https://download.taku.ai/releases/taku-os/tokay/{build}/TakuOS-1.4.5-tokay-{build}-full.zip"
            cf_emu_url = f"https://download.taku.ai/releases/taku-os/emu64a/{build}/TakuOS-emulator-arm64-{build}-images.tar.gz"
            cf_gsi_base = f"https://download.taku.ai/releases/taku-os/gsi_arm64/{build}"
            emu_sha = "1" * 64
            emu_bytes = 2356010985

            dsu_dir = base / "dsu"
            dsu_dir.mkdir()
            dsu_manifest = dsu_dir / "dsu-manifest.json"
            # Exact schema produced by image/gsi/package-dsu.py (taku.gsi-dsu/1 with filename-keyed files dict)
            dsu_manifest.write_text(json.dumps({
                "schema": "taku.gsi-dsu/1",
                "product": "lineage_taku_gsi_arm64",
                "abi": "arm64-v8a",
                "buildNumber": build,
                "system": {"filesystem": "ext4", "convertedFromSparse": True, "bytes": 4841938944, "sha256": "4" * 64},
                "files": {
                    f"taku-gsi-arm64-{build}.system.img.gz": {"bytes": 2625063216, "sha256": "2" * 64},
                    f"taku-gsi-arm64-{build}-dsu.zip": {"bytes": 2625063432, "sha256": "3" * 64},
                },
            }), encoding="utf-8")
            (dsu_dir / "SHA256SUMS").write_text(f"{'2' * 64}  taku-gsi-arm64-{build}.system.img.gz\n", encoding="utf-8")

            packaged = MOD.package_release(
                full_url=cf_full_url,
                full_bytes=ota_bytes,
                full_sha256=ota_sha,
                version="1.4.5",
                output_dir=base / "out",
                repo="Taku-OS/taku-os",
                source_commit="a" * 40,
                local_full_zip=ota_path,
                verify_full_sha256=True,
                emulator_arm64_url=cf_emu_url,
                emulator_arm64_bytes=emu_bytes,
                emulator_arm64_sha256=emu_sha,
                gsi_dsu_manifest=dsu_manifest,
                gsi_base_url=cf_gsi_base,
            )
            manifest = packaged["manifest"]
            self.assertEqual(manifest["fullOta"]["url"], cf_full_url)
            self.assertEqual(manifest["emulator"]["arm64"]["url"], cf_emu_url)
            self.assertEqual(manifest["emulator"]["arm64"]["sha256"], emu_sha)
            self.assertTrue(manifest["verification"]["emulatorImagePublished"])
            self.assertEqual(manifest["gsi"]["arm64"]["dsuZip"]["url"], f"{cf_gsi_base}/taku-gsi-arm64-{build}-dsu.zip")

            staged_names = {p.name for p in MOD.stage_release_assets(packaged, prerelease=False)}
            self.assertIn("latest.json", staged_names)
            self.assertIn("TakuOS-tokay-recovery.zip", staged_names)
            self.assertIn("TakuOS-emulator-arm64-images.tar.gz.sha256", staged_names)
            self.assertIn("dsu-manifest.json", staged_names)
            self.assertIn("SHA256SUMS", staged_names)

            notes = Path(packaged["notesPath"]).read_text(encoding="utf-8")
            self.assertIn(cf_full_url, notes)
            self.assertIn(cf_emu_url, notes)
            self.assertIn(f"{cf_gsi_base}/taku-gsi-arm64-{build}-dsu.zip", notes)

            # Reject mismatched version/build or non-allowlisted hosts
            for bad_url in (
                f"https://download.taku.ai/releases/taku-os/tokay/{build}/TakuOS-1.4.5-tokay-20261228000000-full.zip",
                f"https://evil.example.com/releases/taku-os/tokay/{build}/TakuOS-1.4.5-tokay-{build}-full.zip",
                f"https://download.taku.ai/releases/taku-os/tokay/{build}/TakuOS-1.4.5-tokay-{build}-full.zip?x=1",
            ):
                with self.subTest(bad_url=bad_url), self.assertRaises(MOD.ReleasePublishError):
                    MOD.validate_full_ota_url(bad_url)
            with self.assertRaisesRegex(MOD.ReleasePublishError, "Full OTA URL version"):
                MOD.package_release(
                    full_url=cf_full_url,
                    full_bytes=ota_bytes,
                    full_sha256=ota_sha,
                    version="1.4.6",
                    output_dir=base / "bad-ver",
                    repo="Taku-OS/taku-os",
                    local_full_zip=ota_path,
                )


if __name__ == "__main__":
    unittest.main()
