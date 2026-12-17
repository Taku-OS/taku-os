#!/usr/bin/env python3
"""Release signing: key coverage, key directory checks and generated key sets, without AOSP tools."""
from __future__ import annotations

import importlib.util
import io
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def load(name: str, path: str):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


SIGN = load("sign_release", "image/sign-release.py")
KEYS = load("make_release_keys", "scripts/make-release-keys.py")
DEV = "build/make/target/product/security/"

APKCERTS = "\n".join([
    f'name="framework-res.apk" certificate="{DEV}platform.x509.pem" private_key="{DEV}platform.pk8"',
    f'name="Settings.apk" certificate="{DEV}platform.x509.pem" private_key="{DEV}platform.pk8"',
    f'name="Contacts.apk" certificate="{DEV}shared.x509.pem" private_key="{DEV}shared.pk8"',
    f'name="Updater.apk" certificate="{DEV}testkey.x509.pem" private_key="{DEV}testkey.pk8"',
    'name="TakuAgent.apk" certificate="PRESIGNED" private_key=""',
    'name="TakuInputMethod.apk" certificate="PRESIGNED" private_key=""',
])
APEXKEYS = "\n".join([
    'name="com.android.tzdata.apex" public_key="a.avbpubkey" private_key="a.pem" container_certificate="a.x509.pem" container_private_key="a.pk8" partition="system"',
    'name="com.google.mainline.apex" public_key="PRESIGNED" private_key="PRESIGNED" container_certificate="PRESIGNED" container_private_key="PRESIGNED" partition="system"',
])
MISC = "avb_enable=true\navb_vbmeta_key_path=external/avb/test/data/testkey_rsa4096.pem\navb_boot_key_path=x.pem\nab_update=true\n"


FAKE_TOOL = """#!__PYTHON__
import hashlib, json, os, pathlib, sys
name = pathlib.Path(sys.argv[0]).name
cmd = name + (":" + sys.argv[1] if name == "avbtool" and len(sys.argv) > 1 else "")
if os.environ.get("TAKU_SIGN_TEST_FAIL") == cmd:
    print("injected failure", file=sys.stderr)
    raise SystemExit(2)
if name == "apksigner":
    path = pathlib.Path(sys.argv[-1])
    raw = path.read_bytes()
    if raw in (b"framework", b"agent"):
        cert = os.environ.get("TAKU_SIGN_TEST_PLATFORM_SHA")
    elif raw == b"ime":
        cert = os.environ.get("TAKU_SIGN_TEST_IME_SHA", "i" * 64)
    else:
        cert = os.environ.get("TAKU_SIGN_TEST_RELEASE_SHA", "r" * 64)
    print(f"Signer #1 certificate SHA-256 digest: {cert}")
elif name == "aapt2":
    signers = os.environ.get("TAKU_SIGN_TEST_IME_SIGNERS")
    if signers is None:
        signers = json.dumps([os.environ.get("TAKU_SIGN_TEST_IME_SHA", "i" * 64)])
    signers_list = json.loads(signers)
    print("Binary APK")
    print("Package name=org.agentos.assistant id=7f")
    print("  type array id=01 entryCount=1")
    print("    resource 0x7f010000 array/ime_reply_signers")
    print(f"      () (array) size={len(signers_list)}")
    print(f"        {json.dumps(signers_list)}")
elif name == "check_ota_package_signature":
    print("Whole package signature VERIFIED")
    if not os.environ.get("TAKU_SIGN_TEST_MISSING_PAYLOAD"):
        print("Payload signatures VERIFIED")
elif name == "avbtool":
    args = sys.argv[1:]
    if args[0] == "extract_public_key":
        pathlib.Path(args[args.index("--output") + 1]).write_bytes(
            pathlib.Path(args[args.index("--key") + 1]).read_bytes())
    elif args[0] == "verify_image":
        print("vbmeta: Successfully verified fixture signature")
    elif args[0] == "calculate_vbmeta_digest":
        print(hashlib.sha256(b"release-signing-vbmeta").hexdigest())
"""


def _chain_descriptor(name: str, key: bytes) -> bytes:
    raw = name.encode("ascii")
    following = (76 + len(raw) + len(key) + 7) // 8 * 8
    blob = struct.pack(">QQ4I60s", 4, following, 1, len(raw), len(key), 0, b"\0" * 60) + raw + key
    return blob + b"\0" * (16 + following - len(blob))


def _vbmeta(key: bytes, chains: list[tuple[str, bytes]] = (), algorithm: int = 1, footer: bool = False) -> bytes:
    descriptors = b"".join(_chain_descriptor(name, public) for name, public in chains)
    key_area = (len(key) + 63) // 64 * 64
    auxiliary = key + b"\0" * (key_area - len(key)) + descriptors
    auxiliary += b"\0" * (-len(auxiliary) % 64)
    header = bytearray(256)
    struct.pack_into(">4sIIQQI", header, 0, b"AVB0", 1, 0, 64, len(auxiliary), algorithm)
    struct.pack_into(">11QII", header, 32, 0, 32, 32, 32, 0, len(key), 0, 0, key_area, len(descriptors), 12345, 0, 0)
    blob = bytes(header) + b"\0" * 64 + auxiliary
    if footer:
        prefix = b"boot-partition-payload" * 8
        return prefix + blob + struct.pack(">4sIIQQQ28s", b"AVBf", 1, 0, len(prefix), len(prefix), len(blob), b"\0" * 28)
    return blob


def _write_ota(path: Path, metadata: str, cert_pem: str, payload: bytes | None = None, duplicate: bool = False) -> None:
    if payload is None:
        payload = struct.pack(">4sQQI", b"CrAU", 2, 4, 8) + b"meta" + b"s" * 8 + b"payload-body"
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("META-INF/com/android/metadata", metadata)
        archive.writestr("META-INF/com/android/otacert", cert_pem)
        archive.writestr("payload.bin", payload)
        if duplicate:
            archive.writestr("payload.bin", payload)


def _install_fake_tools(source: Path) -> dict[str, Path]:
    host_bin = source / "out/host/linux-x86/bin"
    host_bin.mkdir(parents=True, exist_ok=True)
    for name in ("sign_target_files_apks", "ota_from_target_files", "img_from_target_files",
                 "apksigner", "check_ota_package_signature", "avbtool", "aapt2"):
        tool = host_bin / name
        tool.write_text(FAKE_TOOL.replace("__PYTHON__", sys.executable))
        tool.chmod(0o755)
    return {name: host_bin / name for name in ("apksigner", "check_ota_package_signature", "avbtool", "aapt2")}


def plan(apkcerts: str = APKCERTS) -> dict:
    return SIGN.required_keys(SIGN.parse_records(apkcerts), SIGN.parse_records(APEXKEYS), SIGN.parse_properties(MISC))


class ReleaseSigningTests(unittest.TestCase):
    def test_required_keys_follow_the_target_metadata(self) -> None:
        result = plan()
        self.assertEqual(result["problems"], [])
        self.assertEqual(result["keys"], ["ime", "platform", "releasekey", "shared"])
        self.assertEqual(result["apex"], ["com.android.tzdata.apex"])
        self.assertEqual(result["avbPartitions"], ["boot", "vbmeta"])
        self.assertEqual(result["presigned"], ["com.google.mainline.apex"])
        self.assertEqual(result["independentPresigned"], {"TakuInputMethod.apk": "ime"})

        no_ime = plan("\n".join(line for line in APKCERTS.splitlines() if "TakuInputMethod.apk" not in line))
        self.assertEqual(no_ime["keys"], ["platform", "releasekey", "shared"])
        self.assertEqual(no_ime["independentPresigned"], {})

    def test_takuagent_is_resigned_with_the_platform_key(self) -> None:
        arguments = SIGN.sign_arguments(Path("/keys"), plan())
        self.assertIn("TakuAgent.apk=/keys/platform", arguments)
        self.assertIn("TakuInputMethod.apk=/keys/ime", arguments)
        self.assertIn("com.android.tzdata.apex=/keys/apex/com.android.tzdata.pem", arguments)
        self.assertEqual(arguments[arguments.index("--avb_vbmeta_key") + 1], "/keys/avb.pem")
        self.assertEqual(arguments[:3], ["-o", "-d", "/keys"])

    def test_unmapped_or_missing_apps_stop_signing(self) -> None:
        missing = plan(APKCERTS.replace('name="TakuAgent.apk"', 'name="Other.apk"'))
        self.assertTrue(any("TakuAgent.apk is missing" in p for p in missing["problems"]))
        custom = plan(APKCERTS + '\nname="Vendor.apk" certificate="vendor/acme/keys/acme.x509.pem" private_key="vendor/acme/keys/acme.pk8"')
        self.assertTrue(any("Vendor.apk uses a key outside" in p for p in custom["problems"]))

    def test_generated_keys_pass_the_signing_checks(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            target = base / "target_files.zip"
            with zipfile.ZipFile(target, "w") as archive:
                archive.writestr("META/apkcerts.txt", APKCERTS)
                archive.writestr("META/apexkeys.txt", APEXKEYS)
                archive.writestr("META/misc_info.txt", MISC)
            keys = base / "keys"
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(target), "--bits", "2048"]), 0)
            self.assertEqual(oct(keys.stat().st_mode & 0o777), "0o700")
            self.assertEqual(oct((keys / "platform.pk8").stat().st_mode & 0o777), "0o600")
            self.assertFalse(list(keys.glob("*.key.pem")), "temporary PEM keys are removed")
            target_plan = SIGN.read_plan(target)
            SIGN.check_key_directory(keys, [ROOT], target_plan)
            staging = base / "staging"
            staging.mkdir()
            SIGN.stage_keys_for_aosp(keys, staging, target_plan)
            self.assertEqual(oct(staging.stat().st_mode & 0o777), "0o700")
            self.assertFalse((staging / "releasekey.x509.pem").is_symlink())
            self.assertTrue((staging / "releasekey.x509.pem").is_file())
            self.assertTrue((staging / "releasekey.pk8").is_symlink())
            self.assertEqual((staging / "releasekey.pk8").resolve(), (keys / "releasekey.pk8").resolve())
            self.assertTrue((staging / "avb.pem").is_symlink())
            self.assertTrue((staging / "apex/com.android.tzdata.pem").is_symlink())
            self.assertFalse((staging / "apex/com.android.tzdata.x509.pem").is_symlink())
            summary = json.loads((keys / "public-certificates.json").read_text())
            source = base / "src"
            (source / DEV).mkdir(parents=True)
            certificates = SIGN.check_not_development_keys(keys, source, target_plan)
            self.assertEqual(certificates["platform"], summary["certificates"]["platform"])

            # A key directory that holds the public development key is refused.
            shutil.copy(keys / "platform.x509.pem", source / DEV / "platform.x509.pem")
            with self.assertRaisesRegex(SIGN.SigningError, "public AOSP development key"):
                SIGN.check_not_development_keys(keys, source, target_plan)

            # Loose permissions, missing keys and keys inside a protected tree are refused.
            os.chmod(keys / "shared.pk8", 0o644)
            with self.assertRaisesRegex(SIGN.SigningError, "shared.pk8"):
                SIGN.check_key_directory(keys, [ROOT], target_plan)
            os.chmod(keys / "shared.pk8", 0o600)
            (keys / "avb.pem").unlink()
            with self.assertRaisesRegex(SIGN.SigningError, "Missing release keys: avb.pem"):
                SIGN.check_key_directory(keys, [ROOT], target_plan)
            with self.assertRaisesRegex(SIGN.SigningError, "outside"):
                SIGN.check_key_directory(keys, [base], target_plan)

            # The generator refuses a non-empty directory and the repository.
            self.assertEqual(KEYS.main([str(keys), "--bits", "2048"]), 1)
            self.assertEqual(KEYS.main([str(ROOT / "out" / "release-keys-test"), "--bits", "2048"]), 1)
            self.assertFalse((ROOT / "out" / "release-keys-test").exists())

            # The signed OTA must report release-keys, full A/B CrAU v2 payload, and pass check_ota_package_signature.
            source_tools = _install_fake_tools(source)
            ota = base / "ota.zip"
            release_cert = keys / "releasekey.x509.pem"
            release_pem = release_cert.read_text()
            ab_meta = "ota-type=AB\npost-build=Taku/x/tokay:17/ID/1:userdebug/release-keys\n"
            _write_ota(ota, ab_meta, release_pem)
            verified_ota = SIGN.verify_ota(ota, certificates, release_cert, source_tools["check_ota_package_signature"], {})
            self.assertEqual(verified_ota["signerCertificateSha256"], certificates["releasekey"])
            self.assertTrue(verified_ota["signatureVerified"])

            _write_ota(ota, "ota-type=AB\npost-build=Taku/x/tokay:17/ID/1:userdebug/test-keys\n", release_pem)
            with self.assertRaisesRegex(SIGN.SigningError, "release-keys"):
                SIGN.verify_ota(ota, certificates, release_cert, source_tools["check_ota_package_signature"], {})
            _write_ota(ota, ab_meta, release_pem, payload=b"not-crau-payload-at-all!!")
            with self.assertRaisesRegex(SIGN.SigningError, "v2 payload"):
                SIGN.verify_ota(ota, certificates, release_cert, source_tools["check_ota_package_signature"], {})
            _write_ota(ota, ab_meta, release_pem, duplicate=True)
            with self.assertRaisesRegex(SIGN.SigningError, "Duplicate OTA"):
                SIGN.verify_ota(ota, certificates, release_cert, source_tools["check_ota_package_signature"], {})
            _write_ota(ota, ab_meta, release_pem)
            with self.assertRaisesRegex(SIGN.SigningError, "both signature layers"):
                SIGN.verify_ota(ota, certificates, release_cert, source_tools["check_ota_package_signature"],
                               {"TAKU_SIGN_TEST_MISSING_PAYLOAD": "1"})

    def test_web_preview_never_inherits_platform_signature_after_resigning(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            certs = {"releasekey": "r" * 64, "platform": "p" * 64}
            ota = io.BytesIO()
            with zipfile.ZipFile(ota, "w") as bundle:
                bundle.writestr("releasekey.x509.pem", "fixture")
            target = base / "signed.zip"
            with zipfile.ZipFile(target, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                archive.writestr("SYSTEM/etc/security/otacerts.zip", ota.getvalue())
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("SYSTEM_EXT/app/TakuWebPreview/TakuWebPreview.apk", b"preview")

            def verify(preview_key):
                def signers(tool, apk, env):
                    return [certs[preview_key if apk.read_bytes() == b"preview" else "platform"]]
                with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                     mock.patch.object(SIGN, "apk_signers", side_effect=signers):
                    return SIGN.verify_signed_target_files(target, certs, set(), Path("apksigner"), base / "scratch", {})

            self.assertEqual(verify("releasekey")["apksChecked"], 3)
            with self.assertRaisesRegex(SIGN.SigningError, "TakuWebPreview"):
                verify("platform")

    def test_presigned_v2_stripped_jar_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            otacert_pem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----\n"
            certs = {"releasekey": "r" * 64, "platform": "p" * 64}
            dev_cert = "d" * 64
            google_cert = "f" * 64
            signed_zip = base / "signed-target_files.zip"
            with zipfile.ZipFile(signed_zip, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                ota_buf = base / "otacerts.zip"
                with zipfile.ZipFile(ota_buf, "w") as otacerts:
                    otacerts.writestr("releasekey.x509.pem", otacert_pem)
                archive.write(ota_buf, "SYSTEM/etc/security/otacerts.zip")
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("PRODUCT/app/PrebuiltExchange3Google/PrebuiltExchange3Google.apk", b"presigned")

            def fake_apk_signers(_apksigner: Path, apk: Path, _env: dict[str, str]) -> list[str]:
                data = apk.read_bytes()
                if data == b"presigned":
                    raise subprocess.CalledProcessError(1, "apksigner", stderr="Signature stripped?")
                if data in (b"framework", b"agent"):
                    return [certs["platform"]]
                return [certs["releasekey"]]

            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[google_cert]):
                result = SIGN.verify_signed_target_files(
                    signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                    presigned={"PrebuiltExchange3Google.apk"},
                )
            self.assertEqual(result["apksChecked"], 3)
            self.assertEqual(result["presignedV2Stripped"], ["PRODUCT/app/PrebuiltExchange3Google/PrebuiltExchange3Google.apk"])

            # Still rejects presigned APKs if JAR signer matches a development certificate.
            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[dev_cert]):
                with self.assertRaisesRegex(SIGN.SigningError, "development key"):
                    SIGN.verify_signed_target_files(
                        signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                        presigned={"PrebuiltExchange3Google.apk"},
                    )

            # Non-presigned APKs never fall back to keytool JAR verification.
            with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                 mock.patch.object(SIGN, "apk_signers", side_effect=fake_apk_signers), \
                 mock.patch.object(SIGN, "jar_signers", return_value=[google_cert]):
                with self.assertRaises(subprocess.CalledProcessError):
                    SIGN.verify_signed_target_files(
                        signed_zip, certs, {dev_cert}, Path("/bin/apksigner"), base / "scratch", {},
                        presigned=set(),
                    )

    def test_verify_only_checks_avb_ota_and_signed_images(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            source = base / "src"
            (source / DEV).mkdir(parents=True)
            tools = _install_fake_tools(source)

            unsigned = base / "unsigned-target_files.zip"
            with zipfile.ZipFile(unsigned, "w") as archive:
                archive.writestr("META/apkcerts.txt", APKCERTS)
                archive.writestr("META/apexkeys.txt", APEXKEYS)
                archive.writestr("META/misc_info.txt", MISC)

            keys = base / "keys"
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(unsigned), "--bits", "2048"]), 0)
            target_plan = SIGN.read_plan(unsigned)
            certs = SIGN.check_not_development_keys(keys, source, target_plan)
            avb_pub = (keys / "avb.pem").read_bytes()
            boot_img = _vbmeta(avb_pub, footer=True)
            vbmeta_img = _vbmeta(avb_pub, chains=[("boot", avb_pub)])

            out_dir = base / "out"
            out_dir.mkdir()
            otacerts_buf = io.BytesIO()
            with zipfile.ZipFile(otacerts_buf, "w") as otacerts:
                otacerts.writestr("releasekey.x509.pem", (keys / "releasekey.x509.pem").read_text())

            signed = out_dir / "signed-target_files.zip"
            with zipfile.ZipFile(signed, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                archive.writestr("SYSTEM/etc/security/otacerts.zip", otacerts_buf.getvalue())
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk", b"ime")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk", b"assistant")
                archive.writestr("IMAGES/vbmeta.img", vbmeta_img)
                archive.writestr("IMAGES/boot.img", boot_img)

            ota = out_dir / "signed-full-ota.zip"
            _write_ota(
                ota,
                "ota-type=AB\npost-build=Taku/x/tokay:17/ID/1:userdebug/release-keys\n",
                (keys / "releasekey.x509.pem").read_text(),
            )
            images = out_dir / "signed-img.zip"
            with zipfile.ZipFile(images, "w") as archive:
                archive.writestr("android-info.txt", "require board=tokay\n")
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img)

            env_patch = {
                "TAKU_SIGN_TEST_RELEASE_SHA": certs["releasekey"],
                "TAKU_SIGN_TEST_PLATFORM_SHA": certs["platform"],
                "TAKU_SIGN_TEST_IME_SHA": certs["ime"],
            }
            with mock.patch.dict(os.environ, env_patch):
                rc = SIGN.main([
                    "--verify-only",
                    "--target-files", str(unsigned),
                    "--keys", str(keys),
                    "--source-root", str(source),
                    "--output", str(out_dir),
                ])
            self.assertEqual(rc, 0)
            evidence = json.loads((out_dir / "release-signing.json").read_text())
            self.assertTrue(evidence["verifyOnly"])
            self.assertTrue(evidence["ota"]["signatureVerified"])
            self.assertEqual(evidence["independentPresigned"], {"TakuInputMethod.apk": "ime"})
            self.assertEqual(evidence["targetFiles"]["assistantImeReplySigners"], [certs["ime"]])
            self.assertEqual([n["partition"] for n in evidence["avb"]["nodes"]], ["boot", "vbmeta"])
            self.assertEqual(evidence["images"]["images"], ["boot.img", "vbmeta.img"])

            # Tampered signed-img.zip must fail byte-for-byte consistency check.
            with zipfile.ZipFile(images, "w") as archive:
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img + b"tampered")
            with mock.patch.dict(os.environ, env_patch):
                self.assertEqual(SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 1)

            # Restore signed-img.zip, then fail AVB verification on wrong key / unsigned node / tool error.
            with zipfile.ZipFile(images, "w") as archive:
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img)
            with self.assertRaisesRegex(SIGN.SigningError, "public key mismatch"):
                with zipfile.ZipFile(signed, "w") as archive:
                    archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                    archive.writestr("SYSTEM/etc/security/otacerts.zip", otacerts_buf.getvalue())
                    archive.writestr("IMAGES/vbmeta.img", _vbmeta(b"other-avb-key" * 4, chains=[("boot", avb_pub)]))
                    archive.writestr("IMAGES/boot.img", boot_img)
                SIGN.verify_avb(signed, keys / "avb.pem", tools["avbtool"], base / "avb-s", {})
            with self.assertRaisesRegex(SIGN.SigningError, "Unsigned AVB node"):
                with zipfile.ZipFile(signed, "w") as archive:
                    archive.writestr("IMAGES/vbmeta.img", vbmeta_img)
                    archive.writestr("IMAGES/boot.img", _vbmeta(avb_pub, algorithm=0, footer=True))
                SIGN.verify_avb(signed, keys / "avb.pem", tools["avbtool"], base / "avb-s", {})
            with zipfile.ZipFile(signed, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                archive.writestr("SYSTEM/etc/security/otacerts.zip", otacerts_buf.getvalue())
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk", b"ime")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk", b"assistant")
                archive.writestr("IMAGES/vbmeta.img", vbmeta_img)
                archive.writestr("IMAGES/boot.img", boot_img)
            with mock.patch.dict(os.environ, env_patch | {"TAKU_SIGN_TEST_FAIL": "avbtool:verify_image"}):
                self.assertEqual(SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 1)
            with mock.patch.dict(os.environ, env_patch | {"TAKU_SIGN_TEST_FAIL": "check_ota_package_signature"}):
                self.assertEqual(SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 1)

    def test_ime_key_isolation_and_assistant_resource_verification(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            source = base / "src"
            (source / DEV).mkdir(parents=True)
            tools = _install_fake_tools(source)

            unsigned = base / "unsigned-target_files.zip"
            with zipfile.ZipFile(unsigned, "w") as archive:
                archive.writestr("META/apkcerts.txt", APKCERTS)
                archive.writestr("META/apexkeys.txt", APEXKEYS)
                archive.writestr("META/misc_info.txt", MISC)

            keys = base / "keys"
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(unsigned), "--bits", "2048"]), 0)
            target_plan = SIGN.read_plan(unsigned)
            certs = SIGN.check_not_development_keys(keys, source, target_plan)

            # Reject ime certificate matching public dev IME cert, platform key, or releasekey.
            with mock.patch.object(SIGN, "certificate_sha256", side_effect=lambda pem: (
                SIGN.DEVELOPMENT_IME_CERT_SHA256 if "ime" in pem else certs["platform"]
            )):
                (keys / "ime.x509.pem").write_text("ime-cert")
                with self.assertRaisesRegex(SIGN.SigningError, "public development IME"):
                    SIGN.check_not_development_keys(keys, source, target_plan)

            # Reset real keys directory for collision checks.
            shutil.rmtree(keys)
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(unsigned), "--bits", "2048"]), 0)
            certs = SIGN.check_not_development_keys(keys, source, target_plan)

            shutil.copy(keys / "platform.x509.pem", keys / "ime.x509.pem")
            shutil.copy(keys / "platform.pk8", keys / "ime.pk8")
            with self.assertRaisesRegex(SIGN.SigningError, "distinct from the platform key"):
                SIGN.check_not_development_keys(keys, source, target_plan)

            shutil.copy(keys / "releasekey.x509.pem", keys / "ime.x509.pem")
            shutil.copy(keys / "releasekey.pk8", keys / "ime.pk8")
            with self.assertRaisesRegex(SIGN.SigningError, "distinct from releasekey"):
                SIGN.check_not_development_keys(keys, source, target_plan)

            # Regenerate distinct ime key via --add-missing after removing only ime pair.
            old_platform_pk8 = (keys / "platform.pk8").read_bytes()
            (keys / "ime.x509.pem").unlink()
            (keys / "ime.pk8").unlink()
            self.assertEqual(KEYS.main([str(keys), "--target-files", str(unsigned), "--bits", "2048", "--add-missing"]), 0)
            self.assertEqual((keys / "platform.pk8").read_bytes(), old_platform_pk8)
            certs = SIGN.check_not_development_keys(keys, source, target_plan)
            self.assertEqual(json.loads((keys / "public-certificates.json").read_text())["certificates"]["ime"], certs["ime"])

            # Check verify_signed_target_files rejections around IME signature & TakuAssistant resources.
            otacerts_buf = io.BytesIO()
            with zipfile.ZipFile(otacerts_buf, "w") as otacerts:
                otacerts.writestr("releasekey.x509.pem", (keys / "releasekey.x509.pem").read_text())
            signed = base / "signed-target_files.zip"
            with zipfile.ZipFile(signed, "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                archive.writestr("SYSTEM/etc/security/otacerts.zip", otacerts_buf.getvalue())
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk", b"ime")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk", b"assistant")

            env_ok = {
                "TAKU_SIGN_TEST_RELEASE_SHA": certs["releasekey"],
                "TAKU_SIGN_TEST_PLATFORM_SHA": certs["platform"],
                "TAKU_SIGN_TEST_IME_SHA": certs["ime"],
            }
            verified = SIGN.verify_signed_target_files(
                signed, certs, SIGN.development_certificates(source),
                tools["apksigner"], base / "scratch", env_ok,
                presigned=set(target_plan["presigned"]),
                independent_presigned=target_plan["independentPresigned"],
                aapt2=tools["aapt2"],
            )
            self.assertEqual(verified["assistantImeReplySigners"], [certs["ime"]])

            with self.assertRaisesRegex(SIGN.SigningError, "development key"):
                SIGN.verify_signed_target_files(
                    signed, certs, SIGN.development_certificates(source),
                    tools["apksigner"], base / "scratch",
                    env_ok | {"TAKU_SIGN_TEST_IME_SHA": SIGN.DEVELOPMENT_IME_CERT_SHA256},
                    presigned=set(target_plan["presigned"]),
                    independent_presigned=target_plan["independentPresigned"],
                    aapt2=tools["aapt2"],
                )

            with self.assertRaisesRegex(SIGN.SigningError, "release ime key"):
                SIGN.verify_signed_target_files(
                    signed, certs, SIGN.development_certificates(source),
                    tools["apksigner"], base / "scratch",
                    env_ok | {"TAKU_SIGN_TEST_IME_SHA": certs["platform"]},
                    presigned=set(target_plan["presigned"]),
                    independent_presigned=target_plan["independentPresigned"],
                    aapt2=tools["aapt2"],
                )

            with self.assertRaisesRegex(SIGN.SigningError, "public development IME certificate"):
                SIGN.verify_signed_target_files(
                    signed, certs, SIGN.development_certificates(source),
                    tools["apksigner"], base / "scratch",
                    env_ok | {"TAKU_SIGN_TEST_IME_SIGNERS": json.dumps([SIGN.DEVELOPMENT_IME_CERT_SHA256])},
                    presigned=set(target_plan["presigned"]),
                    independent_presigned=target_plan["independentPresigned"],
                    aapt2=tools["aapt2"],
                )

            with self.assertRaisesRegex(SIGN.SigningError, "does not match the release ime signing key"):
                SIGN.verify_signed_target_files(
                    signed, certs, SIGN.development_certificates(source),
                    tools["apksigner"], base / "scratch",
                    env_ok | {"TAKU_SIGN_TEST_IME_SIGNERS": json.dumps(["f" * 64])},
                    presigned=set(target_plan["presigned"]),
                    independent_presigned=target_plan["independentPresigned"],
                    aapt2=tools["aapt2"],
                )


if __name__ == "__main__":
    unittest.main()
