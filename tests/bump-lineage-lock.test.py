#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Offline mock tests for scripts/bump-lineage-lock.py."""
from __future__ import annotations

import hashlib
import importlib.util
import io
import json
from pathlib import Path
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
  <remote name="github" fetch=".." />
  <default revision="refs/heads/lineage-24.0" remote="github" />
  <project path="manifest" name="LineageOS/android_kernel_google_gs-6.1_manifest" revision="{_sha1('6')}" upstream="refs/heads/lineage-24.0" />
  <project path="private/devices" name="LineageOS/android_kernel_google_gs-6.1_devices" revision="{_sha1('7')}" upstream="refs/heads/lineage-24.0" />
</manifest>
""".encode("utf-8")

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

        with mock.patch.object(MOD, "fetch_url_bytes", side_effect=MOD.BumpLockError("offline")), \
             mock.patch.object(MOD.subprocess, "run") as run_mock, \
             mock.patch.object(sys, "stderr", io.StringIO()):
            self.assertEqual(MOD.main(["--check"]), 1)
            run_mock.assert_not_called()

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
            self.assertTrue(report["firmwareAlert"]["updateAvailable"])
            self.assertEqual(report["firmwareAlert"]["latestBuildId"], "CP4A.261205.001")

            with mock.patch.object(MOD, "ROOT", fake_root), \
                 mock.patch.object(MOD, "fetch_url_bytes", side_effect=fetcher), \
                 mock.patch.object(sys, "stdout", io.StringIO()), \
                 mock.patch.object(sys, "stderr", io.StringIO()):
                self.assertEqual(MOD.main(["--check", "--check-adevtool"]), 0)
                self.assertEqual(MOD.main(["--check", "--check-adevtool", "--fail-on-firmware-update"]), 2)

            # Structural changes at the same manifestCommit must still be detected.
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


if __name__ == "__main__":
    unittest.main()
