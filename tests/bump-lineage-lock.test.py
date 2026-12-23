#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Offline mock tests for scripts/bump-lineage-lock.py."""
from __future__ import annotations

import hashlib
import http.client
import importlib.util
import io
import json
from pathlib import Path
import socket
import ssl
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("bump_lineage_lock", ROOT / "scripts/bump-lineage-lock.py")
assert SPEC and SPEC.loader
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def _sha1(ch: str) -> str:
    return ch * 40


BUILD_MANIFEST_XML = f"""<manifest>
  <remote name="aosp" fetch="https://android.googlesource.com" revision="refs/tags/android-17.0.0_r1" />
  <remote name="github" fetch=".." review="review.lineageos.org" />
  <remote name="private-unused" fetch="ssh://git@private.invalid" />
  <default remote="github" revision="refs/heads/lineage-24.0" sync-j="4" />
  <project name="LineageOS/android" path="android" revision="{_sha1('a')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_frameworks_base" path="frameworks/base" revision="{_sha1('b')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_frameworks_av" path="frameworks/av" revision="{_sha1('c')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_packages_apps_Updater" path="packages/apps/Updater" revision="{_sha1('d')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_device_google_zumapro" path="device/google/zumapro" revision="{_sha1('1')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_device_google_caimito-kernels" path="device/google/caimito-kernels" revision="{_sha1('2')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_device_google_tokay" path="device/google/tokay" revision="{_sha1('3')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_device_google_caimito" path="device/google/caimito" revision="{_sha1('4')}" upstream="refs/heads/lineage-24.0" />
  <project name="LineageOS/android_device_google_gs-common" path="device/google/gs-common" revision="{_sha1('5')}" upstream="refs/heads/lineage-24.0" />
</manifest>
""".encode("utf-8")

KERNEL_MANIFEST_XML = f"""<manifest>
  <remote name="aosp" fetch="https://android.googlesource.com" />
  <remote name="github" fetch=".." />
  <default revision="refs/heads/lineage-24.0" remote="github" />
  <project path="common/gki" name="kernel/common" remote="aosp" revision="{_sha1('8')}" upstream="refs/tags/android14-6.1-2026-03_r26" />
  <project path="manifest" name="LineageOS/android_kernel_google_gs-6.1_manifest" revision="{_sha1('6')}" upstream="refs/heads/lineage-24.0" />
  <project path="private/devices" name="LineageOS/android_kernel_google_gs-6.1_devices" revision="{_sha1('7')}" upstream="refs/heads/lineage-24.0" />
</manifest>
""".encode("utf-8")

LINEAGE_TOKAY_MK = b"""
PRODUCT_BUILD_PROP_OVERRIDES += \\
    BuildDesc="tokay-user 17 CP3A.261005.005 16271449 release-keys" \\
    BuildFingerprint=google/tokay/tokay:17/CP3A.261005.005/16271449:user/release-keys \\
    DeviceProduct=$(DEVICE_CODENAME)
"""

BOARD_CONFIG_COMMON_MK = b"""
# Security
BOOT_SECURITY_PATCH := 2026-10-05
VENDOR_SECURITY_PATCH := $(BOOT_SECURITY_PATCH)
"""

DEVICE_BAZELRC = b"""
# Prebuilt GKI build number
build --action_env=KLEAF_DOWNLOAD_BUILD_NUMBER_MAP="gki_prebuilts=16965227,gki_prebuilts_aarch64_16k=16965227"
"""

ROOT_WORKSPACE = b"""
download_artifacts_repo(
    name = "gki_prebuilt_fips140",
    build_number = "11690398",
    files = ["fips140.ko"],
    target = "kernel_aarch64_fips140",
)
"""


def _pkt_line(payload: bytes) -> bytes:
    return f"{len(payload) + 4:04x}".encode("ascii") + payload


def _git_advert(lines: list[bytes]) -> bytes:
    out = _pkt_line(b"# service=git-upload-pack\n") + b"0000"
    for line in lines:
        out += _pkt_line(line)
    out += b"0000"
    return out

ADEVTOOL_NEWER = """
builds:
  CP3A.261005.005:
    date: 2026-10-05
    devices:
      - tokay
      - caiman
  CP4A.261205.001:
    date: 2026-12-05
    devices:
      - tokay
  CP4A.261215.999:
    date: 2026-12-15
    devices:
      - caiman
"""

ADEVTOOL_NESTED = """
tokay:
  CP2A.260805.005:
    security_patch: 2026-08-05
  CP4A.261105.002:
    security_patch: 2026-11-05
"""


def _mock_builds_payload(manifest_sha: str) -> list[dict[str, object]]:
    return [
        {
            "date": "2026-10-19",
            "datetime": 1792368000,
            "type": "nightly",
            "version": "24.0",
            "os_sdk_level": 37,
            "os_patch_level": "2026-10-01",
            "files": [
                {
                    "filename": "lineage-24.0-20261019-nightly-tokay-signed.zip",
                    "url": "https://mirrorbits.lineageos.org/full/tokay/20261019/old.zip",
                    "size": 100,
                    "sha256": "1" * 64,
                },
                {
                    "filename": "build-manifest.xml",
                    "url": "https://mirrorbits.lineageos.org/full/tokay/20261019/build-manifest.xml",
                    "sha256": "2" * 64,
                },
            ],
        },
        {
            "date": "2026-12-21",
            "datetime": 1797811200,
            "type": "nightly",
            "version": "24.0",
            "os_sdk_level": 37,
            "os_patch_level": "2026-12-01",
            "files": [
                {
                    "filename": "lineage-24.0-20261221-nightly-tokay-signed.zip",
                    "url": "https://mirrorbits.lineageos.org/full/tokay/20261221/lineage-24.0-20261221-nightly-tokay-signed.zip",
                    "size": 1800000000,
                    "sha256": "3" * 64,
                },
                {
                    "filename": "build-manifest.xml",
                    "url": "https://mirrorbits.lineageos.org/full/tokay/20261221/build-manifest.xml",
                    "sha256": manifest_sha,
                },
            ],
        },
        {
            "date": "2026-12-22",
            "datetime": 1797897600,
            "type": "experimental",
            "version": "24.0",
            "files": [],
        },
    ]


class BumpLineageLockTests(unittest.TestCase):
    def _make_fetcher(self, *, manifest_bytes: bytes = BUILD_MANIFEST_XML, api_sha: str | None = None,
                      vendor_head: str | None = None, kernel_head: str | None = None,
                      adevtool_text: str = ADEVTOOL_NEWER):
        vh = vendor_head or _sha1("e")
        kh = kernel_head or _sha1("f")
        msha = api_sha or hashlib.sha256(manifest_bytes).hexdigest()
        builds_bytes = json.dumps(_mock_builds_payload(msha)).encode("utf-8")

        def fetcher(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
            if url == MOD.DEFAULT_LINEAGE_API.format(device="tokay"):
                return builds_bytes
            if url.endswith("/20261221/build-manifest.xml"):
                return manifest_bytes
            if MOD.DEFAULT_VENDOR_REPO in url:
                return (vh + "\n").encode("utf-8")
            if MOD.DEFAULT_KERNEL_MANIFEST_REPO in url and "api.github.com" in url:
                return (kh + "\n").encode("utf-8")
            if url.endswith(f"/{kh}/default.xml"):
                return KERNEL_MANIFEST_XML
            if url.endswith("/lineage_tokay.mk"):
                return LINEAGE_TOKAY_MK
            if url.endswith("/BoardConfigCommon.mk"):
                return BOARD_CONFIG_COMMON_MK
            if url.endswith("/google/common/device.bazelrc"):
                return DEVICE_BAZELRC
            if url.endswith("/google/common/workspace/root.WORKSPACE"):
                return ROOT_WORKSPACE
            if url == MOD.DEFAULT_ADEVTOOL_INDEX_URL:
                return adevtool_text.encode("utf-8")
            raise AssertionError(f"Unexpected URL fetched: {url}")

        return fetcher

    def test_real_repo_patch_scan_maps_all_active_manifests_and_detects_overlaps(self) -> None:
        scan = MOD.scan_taku_patches(ROOT)
        self.assertEqual(scan["unmappedManifests"], [])
        entries = scan["entries"]
        sources = {e["source"] for e in entries}
        self.assertIn("image/island/manifest.json", sources)
        self.assertIn("image/lockscreen/manifest.json", sources)
        self.assertIn("image/updater/manifest.json", sources)
        self.assertIn("image/branding/manifest.json", sources)
        self.assertIn("system/camera-pipeline/pixel/framework/upstream-lock.json", sources)
        self.assertIn("image/apply-localapp-install-policy.py", sources)
        self.assertIn("image/apply-vendor-exclusions.py", sources)

        report = MOD.build_conflict_report(
            scan,
            {"frameworks/base": _sha1("0"), "packages/apps/Updater": _sha1("0")},
            {"frameworks/base": _sha1("1"), "packages/apps/Updater": _sha1("0")},
        )
        overlaps = {(o["repository"], o["path"]): o for o in report["overlappingFiles"]}
        self.assertIn(("frameworks/base", "packages/SystemUI/AndroidManifest.xml"), overlaps)
        self.assertEqual(overlaps[("frameworks/base", "packages/SystemUI/AndroidManifest.xml")]["risk"], "high")
        self.assertIn(("packages/apps/Updater", "app/src/main/AndroidManifest.xml"), overlaps)
        self.assertEqual(overlaps[("packages/apps/Updater", "app/src/main/AndroidManifest.xml")]["risk"], "medium")

    def test_check_and_write_modes_with_mocked_upstream_and_adevtool(self) -> None:
        fetcher = self._make_fetcher()
        check_report = MOD.run_bump(
            repo_root=ROOT,
            check_adevtool=True,
            write_draft=False,
            fetcher=fetcher,
            resolved_on="2026-12-23",
        )
        self.assertTrue(check_report["updatesAvailable"])
        self.assertEqual(check_report["upstream"]["upstreamBuild"]["date"], "2026-12-21")
        self.assertEqual(check_report["upstream"]["vendorHead"], _sha1("e"))
        self.assertEqual(check_report["upstream"]["kernelManifestCommit"], _sha1("f"))
        self.assertTrue(check_report["firmwareAlert"]["updateAvailable"])
        self.assertEqual(check_report["firmwareAlert"]["latestBuildId"], "CP4A.261205.001")
        self.assertEqual(check_report["firmwareAlert"]["latestSecurityPatch"], "2026-12-05")
        self.assertEqual(check_report["draftFiles"], [])
        self.assertIn("frameworks/base", check_report["conflictPreflight"]["summary"]["movedPatchedRepositories"])

        with tempfile.TemporaryDirectory() as tmp:
            draft_dir = Path(tmp) / "draft"
            orig_lock = (ROOT / "image/source-lock.json").read_bytes()
            write_report = MOD.run_bump(
                repo_root=ROOT,
                check_adevtool=True,
                write_draft=True,
                draft_dir=draft_dir,
                fetcher=fetcher,
                resolved_on="2026-12-23",
            )
            self.assertEqual((ROOT / "image/source-lock.json").read_bytes(), orig_lock)
            self.assertEqual(len(write_report["draftFiles"]), 6)

            platform_xml = (draft_dir / "manifests/platform.xml").read_bytes()
            devices_xml = (draft_dir / "manifests/devices.xml").read_bytes()
            kernel_xml = (draft_dir / "manifests/kernel.xml").read_bytes()
            self.assertNotIn(b"private-unused", platform_xml)
            self.assertNotIn(b"gs-common", platform_xml)
            self.assertNotIn(b"gs-common", devices_xml)
            self.assertIn(_sha1("e").encode("ascii"), devices_xml)
            self.assertIn(_sha1("f").encode("ascii"), kernel_xml)

            source_lock = json.loads((draft_dir / "source-lock.json").read_text(encoding="utf-8"))
            kernel_lock = json.loads((draft_dir / "kernel-source-lock.json").read_text(encoding="utf-8"))
            self.assertEqual(source_lock["manifestCommit"], _sha1("a"))
            self.assertEqual(source_lock["platformManifestSha256"], hashlib.sha256(platform_xml).hexdigest())
            self.assertEqual(source_lock["devicesManifestSha256"], hashlib.sha256(devices_xml).hexdigest())
            self.assertEqual(kernel_lock["manifestCommit"], _sha1("f"))
            self.assertEqual(kernel_lock["kernelManifestSha256"], hashlib.sha256(kernel_xml).hexdigest())
            self.assertEqual(
                source_lock["vendorBaseline"],
                "CP3A.261005.005 / SPL 2026-10-05 as declared by pinned device tree",
            )
            self.assertEqual(kernel_lock["build"]["gkiSourceTag"], "android14-6.1-2026-03_r26")
            self.assertEqual(kernel_lock["prebuiltInputs"]["signedGkiBuild"], "16965227")
            self.assertEqual(kernel_lock["prebuiltInputs"]["fips140Build"], "11690398")
            self.assertEqual(
                kernel_lock["prebuiltInputs"]["declarations"],
                [
                    {
                        "url": f"https://raw.githubusercontent.com/LineageOS/android_kernel_google_gs-6.1_devices/{_sha1('7')}/google/common/device.bazelrc",
                        "sha256": hashlib.sha256(DEVICE_BAZELRC).hexdigest(),
                    },
                    {
                        "url": f"https://raw.githubusercontent.com/LineageOS/android_kernel_google_gs-6.1_devices/{_sha1('7')}/google/common/workspace/root.WORKSPACE",
                        "sha256": hashlib.sha256(ROOT_WORKSPACE).hexdigest(),
                    },
                ],
            )
            self.assertEqual(
                kernel_lock["prebuiltInputs"]["downloadedOutputSha256"],
                "recorded after successful build in kernel-artifacts.json",
            )
            self.assertEqual(write_report["unresolvedKernelProjects"], [])
            self.assertEqual(write_report["unresolvedMetadata"], [])

    def test_manifest_sha256_mismatch_fails_closed(self) -> None:
        bad_fetcher = self._make_fetcher(api_sha="0" * 64)
        with self.assertRaisesRegex(MOD.BumpLockError, "SHA-256 mismatch"):
            MOD.run_bump(repo_root=ROOT, fetcher=bad_fetcher)

    def test_adevtool_parser_handles_nested_and_flat_and_up_to_date(self) -> None:
        nested = MOD.evaluate_adevtool_firmware(ADEVTOOL_NESTED, "CP2A.260805.005 / SPL 2026-08-05")
        self.assertTrue(nested["updateAvailable"])
        self.assertEqual(nested["latestBuildId"], "CP4A.261105.002")
        self.assertEqual(nested["latestSecurityPatch"], "2026-11-05")

        same = MOD.evaluate_adevtool_firmware(ADEVTOOL_NESTED, "CP4A.261105.002 / SPL 2026-11-05")
        self.assertFalse(same["updateAvailable"])

        flat = MOD.evaluate_adevtool_firmware(
            "tokay-CP4A.261105.009:\n  security_patch: 2026-11-05\n",
            "CP3A.261005.005",
        )
        self.assertTrue(flat["updateAvailable"])
        self.assertEqual(flat["latestBuildId"], "CP4A.261105.009")

        real_format = (
            "tokay CP3A.261005.005:\n"
            "  desc: Oct 2026\n"
            "  factory: e44505ee tokay-cp3a.261005.005-factory-e44505ee.zip\n"
            "tokay CP4A.261205.008.B2:\n"
            "  desc: Dec 2026\n"
            "  factory: 47c089b6 tokay-cp4a.261205.008.b2-factory-47c089b6.zip\n"
            "caiman CP4A.261215.001:\n"
            "  desc: Dec 2026\n"
        )
        parsed_real = MOD.evaluate_adevtool_firmware(real_format, "CP2A.260805.005 / SPL 2026-08-05")
        self.assertTrue(parsed_real["updateAvailable"])
        self.assertEqual(parsed_real["latestBuildId"], "CP4A.261205.008.B2")
        self.assertEqual(parsed_real["latestDescription"], "Dec 2026")
        self.assertIn("Dec 2026", parsed_real["message"])

    def test_cli_check_exit_codes(self) -> None:
        fetcher = self._make_fetcher()
        with mock.patch.object(MOD, "fetch_url_bytes", side_effect=fetcher), \
             mock.patch.object(sys, "stdout", io.StringIO()), \
             mock.patch.object(sys, "stderr", io.StringIO()):
            rc_update = MOD.main(["--check", "--check-adevtool"])
            self.assertEqual(rc_update, 2)
            rc_zero = MOD.main(["--check", "--no-exit-on-update"])
            self.assertEqual(rc_zero, 0)

        self.assertFalse(hasattr(MOD, "subprocess"))
        with mock.patch.object(MOD, "fetch_url_bytes", side_effect=MOD.BumpLockError("offline")), \
             mock.patch.object(sys, "stderr", io.StringIO()):
            self.assertEqual(MOD.main(["--check"]), 1)

    def test_cli_check_returns_zero_when_up_to_date(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            fake_root = Path(tmp)
            img = fake_root / "image"
            (img / "manifests").mkdir(parents=True)
            manifest_bytes = BUILD_MANIFEST_XML
            msha = hashlib.sha256(manifest_bytes).hexdigest()
            built = MOD.build_platform_and_devices_manifests(manifest_bytes, vendor_head=_sha1("e"))
            kbuilt = MOD.build_kernel_manifest(KERNEL_MANIFEST_XML, kernel_head=_sha1("f"))
            (img / "manifests/platform.xml").write_bytes(built["platformXml"])
            (img / "manifests/devices.xml").write_bytes(built["devicesXml"])
            (img / "manifests/kernel.xml").write_bytes(kbuilt["kernelXml"])
            (img / "source-lock.json").write_text(json.dumps({
                "manifestCommit": _sha1("a"),
                "vendorBaseline": "CP4A.261205.001 / SPL 2026-12-05",
                "platformManifestSha256": built["platformManifestSha256"],
                "devicesManifestSha256": built["devicesManifestSha256"],
            }))
            (img / "kernel-source-lock.json").write_text(json.dumps({
                "manifestCommit": _sha1("f"),
                "kernelManifestSha256": kbuilt["kernelManifestSha256"],
                "build": {"gkiSourceTag": "android14-6.1-2026-03_r26"},
                "prebuiltInputs": {"signedGkiBuild": "16965227"},
            }))
            report = MOD.run_bump(
                repo_root=fake_root,
                check_adevtool=True,
                fetcher=self._make_fetcher(api_sha=msha),
            )
            self.assertFalse(report["updatesAvailable"])
            self.assertFalse(report["firmwareAlert"]["updateAvailable"])
            with mock.patch.object(MOD, "ROOT", fake_root), \
                 mock.patch.object(MOD, "fetch_url_bytes", side_effect=self._make_fetcher(api_sha=msha)), \
                 mock.patch.object(sys, "stdout", io.StringIO()):
                self.assertEqual(MOD.main(["--check", "--check-adevtool"]), 0)

    def test_kernel_same_commit_ignores_unpinned_upstream_revisions(self) -> None:
        kernel_head = _sha1("f")
        pinned_local_kernel_xml = f"""<manifest>
  <remote name="aosp" fetch="https://android.googlesource.com" />
  <remote name="github" fetch=".." />
  <default revision="refs/heads/lineage-24.0" remote="github" />
  <project path="common/gki" name="kernel/common" remote="aosp" revision="{_sha1('8')}" upstream="refs/tags/android14-6.1-2026-03_r26" />
  <project path="manifest" name="LineageOS/android_kernel_google_gs-6.1_manifest" revision="{kernel_head}" upstream="refs/heads/lineage-24.0" />
  <project path="private/devices" name="LineageOS/android_kernel_google_gs-6.1_devices" revision="{_sha1('9')}" upstream="refs/heads/lineage-24.0" />
</manifest>
""".encode("utf-8")
        unpinned_upstream_kernel_xml = """<manifest>
  <remote name="aosp" fetch="https://android.googlesource.com" />
  <remote name="github" fetch=".." />
  <default revision="refs/heads/lineage-24.0" remote="github" />
  <project path="common/gki" name="kernel/common" remote="aosp" revision="refs/tags/android14-6.1-2026-03_r26" />
  <project path="manifest" name="LineageOS/android_kernel_google_gs-6.1_manifest" />
  <project path="private/devices" name="LineageOS/android_kernel_google_gs-6.1_devices" />
</manifest>
""".encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp:
            fake_root = Path(tmp)
            img = fake_root / "image"
            (img / "manifests").mkdir(parents=True)
            manifest_bytes = BUILD_MANIFEST_XML
            msha = hashlib.sha256(manifest_bytes).hexdigest()
            built = MOD.build_platform_and_devices_manifests(manifest_bytes, vendor_head=_sha1("e"))
            (img / "manifests/platform.xml").write_bytes(built["platformXml"])
            (img / "manifests/devices.xml").write_bytes(built["devicesXml"])
            (img / "manifests/kernel.xml").write_bytes(pinned_local_kernel_xml)
            (img / "source-lock.json").write_text(json.dumps({
                "manifestCommit": _sha1("a"),
                "vendorBaseline": "CP3A.261005.005 / SPL 2026-10-05",
                "platformManifestSha256": built["platformManifestSha256"],
                "devicesManifestSha256": built["devicesManifestSha256"],
            }))
            (img / "kernel-source-lock.json").write_text(json.dumps({
                "manifestCommit": kernel_head,
                "kernelManifestSha256": hashlib.sha256(pinned_local_kernel_xml).hexdigest(),
                "build": {"gkiSourceTag": "android14-6.1-2026-03_r26"},
                "prebuiltInputs": {"signedGkiBuild": "16965227"},
            }))

            base_fetcher = self._make_fetcher(api_sha=msha, kernel_head=kernel_head)

            def fetcher(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
                if url.endswith(f"/{kernel_head}/default.xml"):
                    return unpinned_upstream_kernel_xml
                return base_fetcher(url, accept=accept, timeout=timeout)

            report = MOD.run_bump(
                repo_root=fake_root,
                check_adevtool=True,
                fetcher=fetcher,
            )
            self.assertFalse(report["updatesAvailable"])
            self.assertEqual(report["diffs"]["kernel"]["changed"], [])
            self.assertEqual(report["diffs"]["kernel"]["added"], [])
            self.assertEqual(report["diffs"]["kernel"]["removed"], [])
            self.assertEqual(report["unresolvedKernelProjects"], [])
            self.assertEqual(report["unresolvedMetadata"], [])
            self.assertTrue(report["firmwareAlert"]["updateAvailable"])
            self.assertEqual(report["firmwareAlert"]["latestBuildId"], "CP4A.261205.001")

            # --write retains verified 40-char commit pins for every project in both XML and lock JSON.
            draft_same = fake_root / "draft-same"
            write_report = MOD.run_bump(
                repo_root=fake_root,
                write_draft=True,
                draft_dir=draft_same,
                fetcher=fetcher,
                resolved_on="2026-12-23",
            )
            self.assertEqual(write_report["unresolvedKernelProjects"], [])
            written_kxml = MOD.parse_manifest_xml((draft_same / "manifests/kernel.xml").read_bytes())
            written_revs = MOD._project_revisions(written_kxml)
            written_klock = json.loads((draft_same / "kernel-source-lock.json").read_text(encoding="utf-8"))
            expected_revs = {
                "common/gki": _sha1("8"),
                "manifest": kernel_head,
                "private/devices": _sha1("9"),
            }
            self.assertEqual(written_revs, expected_revs)
            for repo_entry in written_klock["repositories"]:
                self.assertRegex(repo_entry["revision"], r"^[0-9a-f]{40}$")
                self.assertEqual(repo_entry["revision"], expected_revs[repo_entry["path"]])

            with mock.patch.object(MOD, "ROOT", fake_root), \
                 mock.patch.object(MOD, "fetch_url_bytes", side_effect=fetcher), \
                 mock.patch.object(sys, "stdout", io.StringIO()), \
                 mock.patch.object(sys, "stderr", io.StringIO()):
                self.assertEqual(MOD.main(["--check", "--check-adevtool"]), 0)
                self.assertEqual(MOD.main(["--check", "--check-adevtool", "--fail-on-firmware-update"]), 2)

            # Structural changes at the same manifestCommit must still be detected, and --write stops on unresolved project.
            added_project_xml = unpinned_upstream_kernel_xml.replace(
                b"</manifest>",
                b'  <project path="private/extra" name="LineageOS/extra" />\n</manifest>',
            )

            def fetcher_added(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
                if url.endswith(f"/{kernel_head}/default.xml"):
                    return added_project_xml
                return base_fetcher(url, accept=accept, timeout=timeout)

            report_added = MOD.run_bump(
                repo_root=fake_root,
                check_adevtool=False,
                fetcher=fetcher_added,
            )
            self.assertTrue(report_added["updatesAvailable"])
            self.assertEqual(report_added["diffs"]["kernel"]["changed"], [])
            self.assertEqual(
                report_added["diffs"]["kernel"]["added"],
                [{"path": "private/extra", "revision": ""}],
            )
            self.assertEqual([item["path"] for item in report_added["unresolvedKernelProjects"]], ["private/extra"])

            draft_unresolved = fake_root / "draft-unresolved"
            with self.assertRaisesRegex(MOD.BumpLockError, "private/extra"):
                MOD.run_bump(
                    repo_root=fake_root,
                    write_draft=True,
                    draft_dir=draft_unresolved,
                    fetcher=fetcher_added,
                )
            self.assertFalse(draft_unresolved.exists())

    def test_kernel_moved_commit_resolves_branches_and_peeled_tags(self) -> None:
        upstream_xml = b"""<manifest>
  <remote name="aosp" fetch="https://android.googlesource.com" />
  <remote name="github" fetch=".." />
  <default revision="refs/heads/lineage-24.0" remote="github" />
  <project path="common/gki" name="kernel/common" remote="aosp" revision="refs/tags/android14-6.1-2026-03_r26" />
  <project path="manifest" name="LineageOS/android_kernel_google_gs-6.1_manifest" />
  <project path="private/devices" name="LineageOS/android_kernel_google_gs-6.1_devices" />
</manifest>
"""
        new_head = _sha1("f")
        tag_commit = _sha1("2")
        devices_commit = _sha1("3")

        def resolver(remote_url: str, proj_name: str, ref: str) -> str:
            if remote_url == "https://android.googlesource.com/kernel/common" and ref == "refs/tags/android14-6.1-2026-03_r26":
                return tag_commit
            if remote_url == "https://github.com/LineageOS/android_kernel_google_gs-6.1_devices.git" and ref == "refs/heads/lineage-24.0":
                return devices_commit
            raise AssertionError(f"Unexpected resolve request: {remote_url} {proj_name} {ref}")

        built = MOD.build_kernel_manifest(
            upstream_xml,
            kernel_head=new_head,
            retain_current_pins=False,
            ref_resolver=resolver,
        )
        self.assertEqual(built["unresolvedProjects"], [])
        self.assertEqual(
            built["revisions"],
            {
                "common/gki": tag_commit,
                "manifest": new_head,
                "private/devices": devices_commit,
            },
        )
        self.assertEqual(
            MOD._project_revisions(MOD.parse_manifest_xml(built["kernelXml"])),
            built["revisions"],
        )

    def test_metadata_refresh_failure_marks_unresolved_and_withholds_draft(self) -> None:
        base_fetcher = self._make_fetcher()

        def broken_metadata_fetcher(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
            if url.endswith("/google/common/device.bazelrc"):
                return b'build --action_env=KLEAF_DOWNLOAD_BUILD_NUMBER_MAP="gki_prebuilts=16965227,gki_prebuilts_aarch64_16k=99999999"\n'
            if url.endswith("/BoardConfigCommon.mk"):
                return b"# missing vendor spl\n"
            return base_fetcher(url, accept=accept, timeout=timeout)

        check_report = MOD.run_bump(repo_root=ROOT, fetcher=broken_metadata_fetcher, write_draft=False)
        unresolved_fields = {(u["file"], u["field"]) for u in check_report["unresolvedMetadata"]}
        self.assertIn(("source-lock.json", "vendorBaseline"), unresolved_fields)
        self.assertIn(("kernel-source-lock.json", "prebuiltInputs"), unresolved_fields)
        self.assertIsNone(check_report["upstream"]["vendorBaseline"])
        self.assertIsNone(check_report["upstream"]["prebuiltInputs"])

        with tempfile.TemporaryDirectory() as tmp:
            draft_dir = Path(tmp) / "draft-meta-fail"
            with self.assertRaisesRegex(MOD.BumpLockError, "unresolved build metadata"):
                MOD.run_bump(repo_root=ROOT, fetcher=broken_metadata_fetcher, write_draft=True, draft_dir=draft_dir)
            self.assertFalse(draft_dir.exists())

    def test_outbound_transport_validates_dns_redirects_and_pinned_ips(self) -> None:
        class _FakeResponse:
            def __init__(self, status: int, body: bytes = b"", headers: dict[str, list[str]] | None = None):
                self.status = status
                self._body = body
                self.headers = mock.MagicMock()
                hdrs = headers or {}
                self.headers.get_all.side_effect = lambda key: list(hdrs.get(key, []))
                self.closed = False

            def getheader(self, key: str) -> str | None:
                return self.headers.get_all(key)[0] if self.headers.get_all(key) else None

            def read(self, n: int = -1) -> bytes:
                return self._body if n < 0 else self._body[:n]

            def close(self) -> None:
                self.closed = True

        # Reject non-HTTPS, credentials, non-443 ports, control chars, and IPv6 zone IDs.
        for bad_url in (
            "http://example.com/a",
            "https://user:pass@example.com/a",
            "https://@example.com/a",
            "https://example.com:8443/a",
            "https://example.com/a\n",
            "https://[fe80::1%eth0]/a",
        ):
            with self.subTest(bad_url=bad_url), self.assertRaises(MOD.BumpLockError):
                MOD.fetch_url_bytes(bad_url, resolver=lambda *a, **k: self.fail("resolver should not run"))

        # Reject private, loopback, link-local, CGNAT, documentation, unspecified, IPv4-mapped loopback, and mixed DNS results.
        for label, addrs in (
            ("rfc1918-10", ["10.0.0.1"]),
            ("loopback-v4", ["127.0.0.1"]),
            ("link-local-v4", ["169.254.169.254"]),
            ("cgnat", ["100.64.0.1"]),
            ("unspecified", ["0.0.0.0"]),
            ("loopback-v6", ["::1"]),
            ("link-local-v6", ["fe80::1"]),
            ("v4-mapped-loopback", ["::ffff:127.0.0.1"]),
            ("mixed-public-and-private", ["93.184.216.34", "10.1.2.3"]),
        ):
            def bad_resolver(host, port, type=0, _addrs=addrs):
                return [(socket.AF_INET6 if ":" in ip else socket.AF_INET, socket.SOCK_STREAM, 6, "", (ip, port)) for ip in _addrs]

            with self.subTest(case=label), self.assertRaisesRegex(MOD.BumpLockError, "non-public"):
                MOD.fetch_url_bytes(
                    "https://upstream.example/path",
                    resolver=bad_resolver,
                    connection_factory=lambda **kw: self.fail("connection should not open"),
                )

        # Hop-by-hop redirect validation pins each hop to its validated IP with Host/SNI intact and single DNS lookup per hop.
        dns_map = {
            "origin.example": [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.34", 443))],
            "cdn.example": [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("151.101.1.69", 443))],
            "internal.example": [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("127.0.0.1", 443))],
        }
        resolved_hosts: list[str] = []
        connections: list[dict[str, object]] = []

        def tracking_resolver(host: str, port: int, type: int = 0):
            resolved_hosts.append(host)
            return dns_map[host]

        hop_responses = {
            ("origin.example", "93.184.216.34", "/start"): _FakeResponse(
                302, headers={"Location": ["https://cdn.example/final?ok=1"]}
            ),
            ("cdn.example", "151.101.1.69", "/final?ok=1"): _FakeResponse(200, b"verified-body"),
        }

        class _FakeConn:
            def __init__(self, *, hostname: str, pinned_ip: str, port: int, family: int, timeout: int, context: object):
                self.record: dict[str, object] = {
                    "hostname": hostname,
                    "pinned_ip": pinned_ip,
                    "port": port,
                    "family": family,
                }
                connections.append(self.record)
                self._target = ""

            def request(self, method: str, target: str, headers=None):
                self._target = target
                self.record["method"] = method
                self.record["target"] = target
                self.record["headers"] = dict(headers or {})
                # Serialize offline with the same API as the production connection.
                client = MOD.http.client.HTTPConnection(self.record["hostname"])
                with mock.patch.object(client, "send") as send:
                    client.request(method, target, headers=headers)
                self.record["wire"] = b"".join(call.args[0] for call in send.call_args_list).split(b"\r\n")

            def getresponse(self):
                return hop_responses[(self.record["hostname"], self.record["pinned_ip"], self._target)]

            def close(self):
                pass

        body = MOD.fetch_url_bytes(
            "https://origin.example/start",
            accept="application/xml",
            resolver=tracking_resolver,
            connection_factory=_FakeConn,
        )
        self.assertEqual(body, b"verified-body")
        self.assertEqual(resolved_hosts, ["origin.example", "cdn.example"])
        self.assertEqual([c["pinned_ip"] for c in connections], ["93.184.216.34", "151.101.1.69"])
        self.assertEqual([c["hostname"] for c in connections], ["origin.example", "cdn.example"])
        self.assertEqual([c["headers"]["Host"] for c in connections], ["origin.example", "cdn.example"])
        for conn in connections:
            self.assertEqual([h for h in conn["wire"] if h.lower().startswith(b"host:")],
                             [f"Host: {conn['hostname']}".encode()])
            self.assertEqual([h for h in conn["wire"] if h.lower().startswith(b"accept-encoding:")],
                             [b"Accept-Encoding: identity"])

        # Redirect to HTTP downgrade or private DNS target aborts without connecting to the bad hop.
        for label, location, needle in (
            ("http-downgrade", "http://cdn.example/insecure", "non-HTTPS"),
            ("private-dns-redirect", "https://internal.example/secret", "non-public"),
            ("credentialed-redirect", "https://u:p@cdn.example/secret", "credentialed"),
        ):
            conns_bad: list[str] = []

            class _BadRedirectConn:
                def __init__(self, *, hostname: str, pinned_ip: str, **kwargs):
                    conns_bad.append(f"{hostname}@{pinned_ip}")

                def request(self, *args, **kwargs):
                    pass

                def getresponse(self):
                    return _FakeResponse(302, headers={"Location": [location]})

                def close(self):
                    pass

            with self.subTest(case=label), self.assertRaisesRegex(MOD.BumpLockError, needle):
                MOD.fetch_url_bytes(
                    "https://origin.example/start",
                    resolver=tracking_resolver,
                    connection_factory=_BadRedirectConn,
                )
            self.assertEqual(conns_bad, ["origin.example@93.184.216.34"])

        # TLS verification errors fail immediately without falling back to another IP.
        tls_attempts = 0

        class _TlsFailConn:
            def __init__(self, **kwargs):
                nonlocal tls_attempts
                tls_attempts += 1

            def request(self, *args, **kwargs):
                raise ssl.SSLCertVerificationError("hostname mismatch")

            def close(self):
                pass

        with self.assertRaisesRegex(MOD.BumpLockError, "TLS verification failed"):
            MOD.fetch_url_bytes(
                "https://origin.example/start",
                resolver=lambda host, port, type=0: [
                    (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.34", port)),
                    (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.216.35", port)),
                ],
                connection_factory=_TlsFailConn,
            )
        self.assertEqual(tls_attempts, 1)

        # Smart-HTTP _PinnedHTTPSConnection connects directly to pinned_ip with server_hostname=hostname.
        fake_sock = mock.MagicMock()
        fake_ctx = mock.MagicMock()
        fake_ctx.wrap_socket.return_value = mock.MagicMock()
        pinned_conn = MOD._PinnedHTTPSConnection(
            hostname="origin.example",
            pinned_ip="93.184.216.34",
            port=443,
            family=socket.AF_INET,
            timeout=10,
            context=fake_ctx,
        )
        with mock.patch.object(MOD.socket, "socket", return_value=fake_sock), \
             mock.patch.object(MOD.socket, "getaddrinfo", side_effect=AssertionError("must not re-resolve DNS")):
            pinned_conn.connect()
        fake_sock.connect.assert_called_once_with(("93.184.216.34", 443))
        fake_ctx.wrap_socket.assert_called_once_with(fake_sock, server_hostname="origin.example")

    def test_git_smart_http_fallback_uses_same_fetcher_and_peels_tags(self) -> None:
        tag_obj = _sha1("1")
        tag_commit = _sha1("2")
        branch_head = _sha1("3")
        payload = _git_advert([
            f"{branch_head} refs/heads/17-qpr2\x00symref=HEAD:refs/heads/17-qpr2 multi_ack\n".encode("utf-8"),
            f"{tag_obj} refs/tags/android14-6.1-2026-03_r26\n".encode("utf-8"),
            f"{tag_commit} refs/tags/android14-6.1-2026-03_r26^{{}}\n".encode("utf-8"),
        ])
        seen_urls: list[str] = []

        def fake_fetcher(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
            seen_urls.append(url)
            if "api.github.com" in url:
                raise MOD.BumpLockError("rate limited")
            if url.endswith("/info/refs?service=git-upload-pack"):
                return payload
            raise AssertionError(f"Unexpected URL: {url}")

        self.assertEqual(
            MOD.resolve_github_head("GrapheneOS/adevtool", "17-qpr2", fetcher=fake_fetcher),
            branch_head,
        )
        self.assertEqual(
            MOD.resolve_default_branch("GrapheneOS/adevtool", fetcher=fake_fetcher),
            "17-qpr2",
        )
        self.assertEqual(
            MOD.resolve_git_ref(
                "https://android.googlesource.com/kernel/common",
                "refs/tags/android14-6.1-2026-03_r26",
                fetcher=fake_fetcher,
            ),
            tag_commit,
        )
        self.assertTrue(any(u.endswith("/info/refs?service=git-upload-pack") for u in seen_urls))


if __name__ == "__main__":
    unittest.main()
