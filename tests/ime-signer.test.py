#!/usr/bin/env python3
"""Tests for build-time release IME knownSigner configuration and verification."""
from __future__ import annotations

import glob
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]


def load(name: str, rel: str):
    spec = importlib.util.spec_from_file_location(name, ROOT / rel)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


IME = load("ime_signer", "image/ime_signer.py")
RELEASE_CERT = "a" * 64
ALT_CERT = "b" * 64


class ImeSignerTests(unittest.TestCase):
    def test_validate_release_cert_rejects_dev_and_malformed_digests(self) -> None:
        self.assertEqual(IME.validate_release_cert_sha256(f"  {RELEASE_CERT} \n"), RELEASE_CERT)
        for bad in (
            IME.DEVELOPMENT_IME_CERT_SHA256,
            IME.DEVELOPMENT_IME_CERT_SHA256.upper(),
            "A" * 64,
            "a" * 63,
            "a" * 65,
            "g" * 64,
            "",
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                IME.validate_release_cert_sha256(bad)

    def test_apply_to_source_writes_xml_preserves_mtime_and_writes_receipt(self) -> None:
        with tempfile.TemporaryDirectory(prefix="taku-ime-signer-") as tmp:
            base = Path(tmp)
            src = base / "src"
            xml_path = src / IME.IME_REPLIES_REL
            xml_path.parent.mkdir(parents=True)
            xml_path.write_text((ROOT / "system/assistant/res/values/ime_replies.xml").read_text(), encoding="utf-8")
            results = base / "results"

            first = IME.apply_to_source(src, RELEASE_CERT, results)
            self.assertTrue(first["changed"])
            self.assertEqual(IME.parse_ime_replies_xml(xml_path.read_text(encoding="utf-8")), [RELEASE_CERT])
            self.assertEqual(IME.verify_source(src, RELEASE_CERT), [RELEASE_CERT])
            receipt = json.loads((results / "ime-signer.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["imeSignerSha256"], RELEASE_CERT)

            fixed_ns = 1_700_000_000_000_000_000
            os.utime(xml_path, ns=(fixed_ns, fixed_ns))
            second = IME.apply_to_source(src, RELEASE_CERT, results)
            self.assertFalse(second["changed"])
            self.assertEqual(xml_path.stat().st_mtime_ns, fixed_ns)

            xml_path.write_text(xml_path.read_text() + "<!-- drift -->")
            with self.assertRaisesRegex(ValueError, "overlay differs"):
                IME.verify_source(src, RELEASE_CERT)
            with mock.patch.dict(os.environ, {"TAKU_IME_SIGNER_SHA256": ""}):
                self.assertEqual(IME.main(["apply", "--source-root", str(src)]), 0)
            self.assertFalse(xml_path.exists())
            IME.apply_to_source(src, RELEASE_CERT)
            outside = base / "outside.xml"
            outside.write_text("<resources/>", encoding="utf-8")
            xml_path.unlink()
            xml_path.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "symlink"):
                IME.apply_to_source(src, ALT_CERT, results)

    def test_resolve_requested_signer_enforces_env_and_run_input_consistency(self) -> None:
        with tempfile.TemporaryDirectory(prefix="taku-ime-resolve-") as tmp:
            results = Path(tmp)
            self.assertIsNone(IME.resolve_requested_signer(results, {}))
            self.assertEqual(
                IME.resolve_requested_signer(results, {"TAKU_IME_SIGNER_SHA256": RELEASE_CERT}),
                RELEASE_CERT,
            )
            (results / "run-input.json").write_text(json.dumps({"imeSignerSha256": RELEASE_CERT}), encoding="utf-8")
            self.assertEqual(IME.resolve_requested_signer(results, {}), RELEASE_CERT)
            self.assertEqual(
                IME.resolve_requested_signer(results, {"TAKU_IME_SIGNER_SHA256": RELEASE_CERT}),
                RELEASE_CERT,
            )
            with self.assertRaisesRegex(ValueError, "Conflicting IME signer"):
                IME.resolve_requested_signer(results, {"TAKU_IME_SIGNER_SHA256": ALT_CERT})
            (results / "run-input.json").write_text(
                json.dumps({"imeSignerSha256": IME.DEVELOPMENT_IME_CERT_SHA256}), encoding="utf-8"
            )
            with self.assertRaisesRegex(ValueError, "public development IME"):
                IME.resolve_requested_signer(results, {})

    def test_parse_aapt2_ime_reply_signers_covers_single_multi_and_config_overrides(self) -> None:
        single = f"""
Binary APK
Package name=org.agentos.assistant id=7f
  type array id=01 entryCount=1
    resource 0x7f010000 array/ime_reply_signers
      () (array) size=1
        ["{RELEASE_CERT}"]
"""
        self.assertEqual(IME.parse_aapt2_ime_reply_signers(single), [RELEASE_CERT])

        multi_and_override = f"""
Binary APK
Package name=org.agentos.assistant id=7f
  type array id=01 entryCount=1
    resource 0x7f010000 array/ime_reply_signers
      () (array) size=1
        ["{RELEASE_CERT}"]
      (v36) (array) size=1
        ["{IME.DEVELOPMENT_IME_CERT_SHA256}"]
  type string id=02 entryCount=1
"""
        parsed = IME.parse_aapt2_ime_reply_signers(multi_and_override)
        self.assertEqual(parsed, [RELEASE_CERT, IME.DEVELOPMENT_IME_CERT_SHA256])

        with self.assertRaisesRegex(ValueError, "Missing array/ime_reply_signers"):
            IME.parse_aapt2_ime_reply_signers("Binary APK\nPackage name=org.agentos.assistant id=7f\n")

        empty = """
Binary APK
Package name=org.agentos.assistant id=7f
  type array id=01 entryCount=1
    resource 0x7f010000 array/ime_reply_signers
      () (array) size=0
        []
"""
        with self.assertRaisesRegex(ValueError, "Empty array/ime_reply_signers"):
            IME.parse_aapt2_ime_reply_signers(empty)

    def test_verify_apk_and_cli_with_stub_aapt2(self) -> None:
        with tempfile.TemporaryDirectory(prefix="taku-ime-stub-") as tmp:
            base = Path(tmp)
            apk = base / "product/system_ext/priv-app/TakuAssistant/TakuAssistant.apk"
            apk.parent.mkdir(parents=True)
            apk.write_bytes(b"apk-stub")
            aapt2 = base / "aapt2"
            aapt2.write_text(
                f"""#!{sys.executable}
import os
print("Binary APK")
print("Package name=org.agentos.assistant id=7f")
print("  type array id=01 entryCount=1")
print("    resource 0x7f010000 array/ime_reply_signers")
print("      () (array) size=1")
print('        ["' + os.environ["TEST_CERT"] + '"]')
""",
                encoding="utf-8",
            )
            aapt2.chmod(0o755)

            proof = IME.verify_apk(apk, aapt2, RELEASE_CERT, env={**os.environ, "TEST_CERT": RELEASE_CERT})
            self.assertTrue(proof["verified"])

            with self.assertRaisesRegex(ValueError, "public development IME"):
                IME.verify_apk(apk, aapt2, RELEASE_CERT, env={**os.environ, "TEST_CERT": IME.DEVELOPMENT_IME_CERT_SHA256})

            with self.assertRaisesRegex(ValueError, "does not match"):
                IME.verify_apk(apk, aapt2, RELEASE_CERT, env={**os.environ, "TEST_CERT": ALT_CERT})

            # CLI is a quiet no-op when no release IME signer was requested.
            results = base / "results"
            results.mkdir()
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("TAKU_IME_SIGNER_SHA256", None)
                self.assertEqual(IME.main(["verify-apk", "--product", str(base / "product"), "--aapt2", str(aapt2), "--results-dir", str(results)]), 0)
            self.assertFalse((results / "ime-signer.json").exists())

    def test_verify_apk_with_real_aapt2_if_available(self) -> None:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or os.path.expanduser("~/Library/Android/sdk")
        aapt2_list = sorted(glob.glob(os.path.join(sdk, "build-tools/*/aapt2")))
        jars = sorted(glob.glob(os.path.join(sdk, "platforms/android-*/android.jar")))
        if not aapt2_list or not jars:
            self.skipTest("Local Android SDK aapt2/android.jar not present")
        aapt2 = Path(aapt2_list[-1])
        android_jar = Path(jars[-1])

        with tempfile.TemporaryDirectory(prefix="taku-ime-real-") as tmp:
            base = Path(tmp)
            src = base / "src"
            xml_rel = Path(IME.IME_REPLIES_REL)
            xml_file = src / xml_rel
            xml_file.parent.mkdir(parents=True)
            xml_file.write_text("<resources/>", encoding="utf-8")
            IME.apply_to_source(src, RELEASE_CERT)

            manifest = base / "AndroidManifest.xml"
            manifest.write_text(
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.assistant"><application/></manifest>',
                encoding="utf-8",
            )
            res_zip = base / "res.zip"
            apk = base / "TakuAssistant.apk"
            subprocess.run([str(aapt2), "compile", str(xml_file), "-o", str(res_zip)], check=True)
            dev_zip = base / "dev.zip"
            dev_xml = ROOT / "system/assistant/res/values/ime_replies.xml"
            subprocess.run([str(aapt2), "compile", str(dev_xml), "-o", str(dev_zip)], check=True)
            subprocess.run([str(aapt2), "link", "-o", str(apk), "-I", str(android_jar),
                            "--manifest", str(manifest), str(dev_zip), "-R", str(res_zip)], check=True)

            proof = IME.verify_apk(apk, aapt2, RELEASE_CERT)
            self.assertEqual(proof["signers"], [RELEASE_CERT])

    def test_pixel9_image_ime_signer_validation_and_resume_pinning(self) -> None:
        scripts_dir = str(ROOT / "scripts")
        added = False
        if scripts_dir not in sys.path:
            sys.path.insert(0, scripts_dir)
            added = True
        try:
            builder = load("pixel9_image_test_target", "scripts/pixel9-image.py")
        finally:
            if added:
                sys.path.remove(scripts_dir)

        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("TAKU_IME_SIGNER_SHA256", None)
            self.assertIsNone(builder.pixel_ime_signer())

        with mock.patch.dict(os.environ, {"TAKU_IME_SIGNER_SHA256": RELEASE_CERT}):
            self.assertEqual(builder.pixel_ime_signer(), RELEASE_CERT)
            self.assertEqual(builder.pixel_ime_signer({"imeSignerSha256": RELEASE_CERT}), RELEASE_CERT)
            with self.assertRaisesRegex(SystemExit, "recorded IME signer"):
                builder.pixel_ime_signer({"imeSignerSha256": ALT_CERT})
            with self.assertRaisesRegex(SystemExit, "recorded IME signer"):
                builder.pixel_ime_signer({})

        with mock.patch.dict(os.environ, {"TAKU_IME_SIGNER_SHA256": IME.DEVELOPMENT_IME_CERT_SHA256}):
            with self.assertRaisesRegex(SystemExit, "public development IME certificate"):
                builder.pixel_ime_signer()


if __name__ == "__main__":
    unittest.main()
