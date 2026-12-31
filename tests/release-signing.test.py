#!/usr/bin/env python3
"""Release signing: key coverage, key directory checks and generated key sets, without AOSP tools."""
from __future__ import annotations

import hashlib
import importlib.util
import io
import json
import os
import shutil
import ssl
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import warnings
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
elif name == "unpack_bootimg":
    # Fixture images are JSON: [[ramdisk file, vendor ramdisk table name or null, hex bytes], ...].
    args = sys.argv[1:]
    image = json.loads(pathlib.Path(args[args.index("--boot_img") + 1]).read_text())
    out = pathlib.Path(args[args.index("--out") + 1])
    out.mkdir(parents=True)
    (out / "dtb").write_bytes(b"dtb")
    for file_name, table_name, data in image:
        (out / file_name).write_bytes(bytes.fromhex(data))
        if table_name is not None:
            (out / "vendor-ramdisk-by-name").mkdir(exist_ok=True)
            (out / "vendor-ramdisk-by-name" / ("ramdisk_" + table_name)).symlink_to("../" + file_name)
elif name == "lz4":
    # Fixture LZ4 frames are the frame magic followed by the raw bytes.
    assert sys.argv[1:3] == ["-d", "-c"], sys.argv
    sys.stdout.buffer.write(pathlib.Path(sys.argv[3]).read_bytes()[4:])
elif name in ("sign_target_files_apks", "ota_from_target_files", "img_from_target_files"):
    # "Signs" by delivering the output of the same name prepared by the test.
    output = pathlib.Path(sys.argv[-1])
    output.write_bytes((pathlib.Path(os.environ["TAKU_SIGN_TEST_PREPARED"]) / output.name).read_bytes())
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


def _vbmeta(key: bytes, chains: list[tuple[str, bytes]] = (), algorithm: int = 1, footer: bool = False, rollback_index: int = 12345) -> bytes:
    descriptors = b"".join(_chain_descriptor(name, public) for name, public in chains)
    key_area = (len(key) + 63) // 64 * 64
    auxiliary = key + b"\0" * (key_area - len(key)) + descriptors
    auxiliary += b"\0" * (-len(auxiliary) % 64)
    header = bytearray(256)
    struct.pack_into(">4sIIQQI", header, 0, b"AVB0", 1, 0, 64, len(auxiliary), algorithm)
    struct.pack_into(">11QII", header, 32, 0, 32, 32, 32, 0, len(key), 0, 0, key_area, len(descriptors), rollback_index, 0, 0)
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
    names = (*SIGN.SIGNING_TOOLS, *SIGN.VERIFICATION_TOOLS, "avbtool", "aapt2")
    for name in names:
        tool = host_bin / name
        tool.write_text(FAKE_TOOL.replace("__PYTHON__", sys.executable))
        tool.chmod(0o755)
    return {name: host_bin / name for name in names}


def _otacerts(*entries: tuple[str, str]) -> bytes:
    """An otacerts.zip with these (name, PEM) entries, repeated names included."""
    buffer = io.BytesIO()
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)  # zipfile warns on the duplicate names under test
        with zipfile.ZipFile(buffer, "w") as archive:
            for name, pem in entries:
                archive.writestr(name, pem)
    return buffer.getvalue()


def _cpio(members: list[tuple[str, int, bytes]], trailer: bool = True) -> bytes:
    """A cpio newc archive, as mkbootfs writes ramdisks."""
    out = bytearray()

    def add(name: str, mode: int, data: bytes) -> None:
        encoded = name.encode() + b"\0"
        fields = (len(out) // 4 + 1, mode, 0, 0, 1, 0, len(data), 0, 0, 0, 0, len(encoded), 0)
        out.extend(b"070701" + b"".join(b"%08X" % value for value in fields) + encoded)
        out.extend(b"\0" * (-len(out) % 4))
        out.extend(data)
        out.extend(b"\0" * (-len(out) % 4))

    for name, mode, data in members:
        add(name, mode, data)
    if trailer:
        add("TRAILER!!!", 0, b"")
    return bytes(out) + b"\0" * (-len(out) % 512)


def _ramdisk(otacerts: bytes | None = None, compression: str = "lz4") -> bytes:
    members = [("system", 0o040755, b""), ("system/etc", 0o040755, b""), ("init", 0o100750, b"init")]
    if otacerts is not None:
        members.append((SIGN.RAMDISK_OTACERTS, 0o100644, otacerts))
    raw = _cpio(members)
    if compression == "lz4":
        return SIGN.BOOT_RAMDISK.LZ4_FRAME_MAGIC + raw
    if compression == "gzip":
        import gzip
        return gzip.compress(raw)
    return raw


def _boot_image(*ramdisks: tuple[str, str | None, bytes]) -> bytes:
    return json.dumps([[name, table, data.hex()] for name, table, data in ramdisks]).encode()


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

    def test_nsh_genui_never_inherits_platform_signature_after_resigning(self) -> None:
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
                archive.writestr("SYSTEM_EXT/app/TakuNshGenUi/TakuNshGenUi.apk", b"nshgenui")

            def verify(nsh_key):
                def signers(tool, apk, env):
                    return [certs[nsh_key if apk.read_bytes() == b"nshgenui" else "platform"]]
                with mock.patch.object(SIGN, "certificate_sha256", return_value=certs["releasekey"]), \
                     mock.patch.object(SIGN, "apk_signers", side_effect=signers):
                    return SIGN.verify_signed_target_files(target, certs, set(), Path("apksigner"), base / "scratch", {})

            self.assertEqual(verify("releasekey")["apksChecked"], 3)
            with self.assertRaisesRegex(SIGN.SigningError, "TakuNshGenUi"):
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
                # sign_target_files_apks names entries after the staged key path.
                otacerts.writestr("tmp/taku-sign-keys-x/releasekey.x509.pem", (keys / "releasekey.x509.pem").read_text())
            vendor_store = "VENDOR_BOOT/RAMDISK/" + SIGN.RAMDISK_OTACERTS
            vendor_boot_img = _boot_image(("vendor_ramdisk00", "", _ramdisk(otacerts_buf.getvalue())))

            def write_signed(vendor_boot: bytes = vendor_boot_img, store: bytes = otacerts_buf.getvalue()) -> None:
                with zipfile.ZipFile(signed, "w") as archive:
                    archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\n")
                    archive.writestr("SYSTEM/etc/security/otacerts.zip", store)
                    archive.writestr(vendor_store, store)
                    archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                    archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                    archive.writestr("SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk", b"ime")
                    archive.writestr("SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk", b"assistant")
                    archive.writestr("IMAGES/vbmeta.img", vbmeta_img)
                    archive.writestr("IMAGES/boot.img", boot_img)
                    archive.writestr("IMAGES/vendor_boot.img", vendor_boot)

            signed = out_dir / "signed-target_files.zip"
            write_signed()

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
                archive.writestr("vendor_boot.img", vendor_boot_img)

            env_patch = {
                "TAKU_SIGN_TEST_RELEASE_SHA": certs["releasekey"],
                "TAKU_SIGN_TEST_PLATFORM_SHA": certs["platform"],
                "TAKU_SIGN_TEST_IME_SHA": certs["ime"],
            }
            # Repeated --verify-only runs must leave what is already in the output directory alone.
            kept = out_dir / "ramdisk-scratch" / "kept.txt"
            kept.parent.mkdir()
            kept.write_text("operator file")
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
            self.assertEqual(evidence["images"]["images"], ["boot.img", "vbmeta.img", "vendor_boot.img"])
            self.assertEqual(evidence["targetFiles"]["otaCertificateStores"],
                             {"SYSTEM/etc/security/otacerts.zip": [certs["releasekey"]],
                              vendor_store: [certs["releasekey"]]})
            [vendor_record] = evidence["recoveryRamdisks"]["images"]
            self.assertEqual(vendor_record["file"], "vendor_boot.img")
            self.assertEqual(vendor_record["sha256"], hashlib.sha256(vendor_boot_img).hexdigest())
            self.assertEqual(vendor_record["otacerts"][0]["targetFiles"], vendor_store)
            self.assertEqual(kept.read_text(), "operator file")
            self.assertFalse(list(out_dir.glob("taku-ramdisk-verify-*")))

            # A signed vendor_boot.img whose ramdisk trust store repeats releasekey fails --verify-only.
            release_pem = (keys / "releasekey.x509.pem").read_text()
            broken = _boot_image(("vendor_ramdisk00", "", _ramdisk(_otacerts(
                ("releasekey.x509.pem", release_pem), ("releasekey.x509.pem", release_pem)))))
            write_signed(broken)
            with zipfile.ZipFile(images, "w") as archive:
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img)
                archive.writestr("vendor_boot.img", broken)
            stderr = io.StringIO()
            with mock.patch.dict(os.environ, env_patch), mock.patch.object(sys, "stderr", stderr):
                self.assertEqual(SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 1)
            self.assertIn("differs from " + vendor_store, stderr.getvalue())

            # A release certificate with an invalid Base64 character or an indented BEGIN marker fails
            # --verify-only: recovery's BoringSSL cannot load it, although a lenient parser still yields
            # the release digest.
            corrupted = release_pem.replace("\n", "\n!", 1)
            self.assertEqual(hashlib.sha256(ssl.PEM_cert_to_DER_cert(corrupted)).hexdigest(), certs["releasekey"])
            for certificate, message in (
                (corrupted, "not strict Base64"),
                (" " + release_pem, "each marker alone on its line"),
            ):
                invalid_store = _otacerts(("releasekey.x509.pem", certificate))
                invalid_boot = _boot_image(("vendor_ramdisk00", "", _ramdisk(invalid_store)))
                write_signed(invalid_boot, invalid_store)
                with zipfile.ZipFile(images, "w") as archive:
                    archive.writestr("vbmeta.img", vbmeta_img)
                    archive.writestr("boot.img", boot_img)
                    archive.writestr("vendor_boot.img", invalid_boot)
                stderr = io.StringIO()
                with self.subTest(message=message), mock.patch.dict(os.environ, env_patch), \
                        mock.patch.object(sys, "stderr", stderr):
                    self.assertEqual(SIGN.main([
                        "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                        "--source-root", str(source), "--output", str(out_dir),
                    ]), 1)
                    self.assertIn(message, stderr.getvalue())
            write_signed()
            with zipfile.ZipFile(images, "w") as archive:
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img)
                archive.writestr("vendor_boot.img", vendor_boot_img)

            # Both modes require the ramdisk tools; --check does not.
            (source / "out/host/linux-x86/bin/unpack_bootimg").unlink()
            stderr = io.StringIO()
            with mock.patch.dict(os.environ, env_patch), mock.patch.object(sys, "stderr", stderr):
                self.assertEqual(SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 1)
            self.assertIn("Missing AOSP host tools (build them with `m otatools`): unpack_bootimg", stderr.getvalue())
            with mock.patch.object(sys, "stdout", io.StringIO()):
                self.assertEqual(SIGN.main([
                    "--check", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                ]), 0)
            _install_fake_tools(source)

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
            write_signed()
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

    def test_verify_only_records_arb_metadata_and_enforces_previous_release_signing(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            source = base / "src"
            (source / DEV).mkdir(parents=True)
            _install_fake_tools(source)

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
            boot_img = _vbmeta(avb_pub, footer=True, rollback_index=200)
            vbmeta_img = _vbmeta(avb_pub, chains=[("boot", avb_pub)], rollback_index=201)
            otacerts_buf = io.BytesIO()
            with zipfile.ZipFile(otacerts_buf, "w") as otacerts:
                otacerts.writestr("releasekey.x509.pem", (keys / "releasekey.x509.pem").read_text())
            vendor_store = "VENDOR_BOOT/RAMDISK/" + SIGN.RAMDISK_OTACERTS
            vendor_boot_img = _boot_image(("vendor_ramdisk00", "", _ramdisk(otacerts_buf.getvalue())))

            out_dir = base / "out"
            out_dir.mkdir()
            with zipfile.ZipFile(out_dir / "signed-target_files.zip", "w") as archive:
                archive.writestr("SYSTEM/build.prop", "ro.build.tags=release-keys\nro.build.version.security_patch=2026-12-01\n")
                archive.writestr("VENDOR/build.prop", "ro.vendor.build.security_patch=2026-10-05\n")
                archive.writestr("OTA/android-info.txt", "require board=tokay\nrequire version-bootloader=ripcurrent-15.5-99999999\n")
                archive.writestr("SYSTEM/etc/security/otacerts.zip", otacerts_buf.getvalue())
                archive.writestr(vendor_store, otacerts_buf.getvalue())
                archive.writestr("SYSTEM/framework/framework-res.apk", b"framework")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAgent/TakuAgent.apk", b"agent")
                archive.writestr("SYSTEM_EXT/app/TakuInputMethod/TakuInputMethod.apk", b"ime")
                archive.writestr("SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk", b"assistant")
                archive.writestr("IMAGES/vbmeta.img", vbmeta_img)
                archive.writestr("IMAGES/boot.img", boot_img)
                archive.writestr("IMAGES/vendor_boot.img", vendor_boot_img)
            _write_ota(
                out_dir / "signed-full-ota.zip",
                "ota-type=AB\npost-build=Taku/x/tokay:17/ID/1:userdebug/release-keys\n",
                (keys / "releasekey.x509.pem").read_text(),
            )
            with zipfile.ZipFile(out_dir / "signed-img.zip", "w") as archive:
                archive.writestr("vbmeta.img", vbmeta_img)
                archive.writestr("boot.img", boot_img)
                archive.writestr("vendor_boot.img", vendor_boot_img)

            prev_path = base / "prev-release-signing.json"
            prev_ok = {
                "platformSecurityPatch": "2026-10-01",
                "vendorSecurityPatch": "2026-08-05",
                "bootloaderVersion": "ripcurrent-15.4-12345678",
                "avbRollbackIndices": {"boot": 199, "vbmeta": 201},
                "avb": {
                    "nodes": [
                        {"partition": "boot", "rollbackIndex": 199},
                        {"partition": "vbmeta", "rollbackIndex": 201},
                    ]
                },
            }
            prev_path.write_text(json.dumps(prev_ok))
            env_patch = {
                "TAKU_SIGN_TEST_RELEASE_SHA": certs["releasekey"],
                "TAKU_SIGN_TEST_PLATFORM_SHA": certs["platform"],
                "TAKU_SIGN_TEST_IME_SHA": certs["ime"],
            }
            with mock.patch.dict(os.environ, env_patch):
                rc = SIGN.main([
                    "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                    "--source-root", str(source), "--output", str(out_dir),
                    "--previous-release-signing", str(prev_path),
                ])
            self.assertEqual(rc, 0)
            evidence = json.loads((out_dir / "release-signing.json").read_text())
            self.assertEqual(evidence["platformSecurityPatch"], "2026-12-01")
            self.assertEqual(evidence["vendorSecurityPatch"], "2026-10-05")
            self.assertEqual(evidence["bootloaderVersion"], "ripcurrent-15.5-99999999")
            self.assertEqual(evidence["avbRollbackIndices"], {"boot": 200, "vbmeta": 201})
            self.assertTrue(evidence["arbVerification"]["monotonic"])

            for label, bad_prev, needle in (
                ("spl-regressed", {**prev_ok, "platformSecurityPatch": "2026-12-05"}, "platformSecurityPatch regressed"),
                ("vspl-regressed", {**prev_ok, "vendorSecurityPatch": "2026-11-05"}, "vendorSecurityPatch regressed"),
                ("rb-regressed", {**prev_ok, "avbRollbackIndices": {"boot": 201, "vbmeta": 201},
                                  "avb": {"nodes": [{"partition": "boot", "rollbackIndex": 201}, {"partition": "vbmeta", "rollbackIndex": 201}]}},
                 "rollbackIndex decreased"),
                ("dropped-part", {**prev_ok, "avbRollbackIndices": {"boot": 100, "pvmfw": 1, "vbmeta": 201},
                                  "avb": {"nodes": [{"partition": "boot", "rollbackIndex": 100}, {"partition": "pvmfw", "rollbackIndex": 1}, {"partition": "vbmeta", "rollbackIndex": 201}]}},
                 "dropped AVB partitions"),
                ("missing-vspl", {k: v for k, v in prev_ok.items() if k != "vendorSecurityPatch"}, "vendorSecurityPatch"),
                ("mismatch-maps", {**prev_ok, "avbRollbackIndices": {"boot": 1, "vbmeta": 201}}, "disagrees with avb.nodes"),
            ):
                with self.subTest(case=label):
                    (out_dir / "release-signing.json").unlink(missing_ok=True)
                    prev_path.write_text(json.dumps(bad_prev))
                    stderr = io.StringIO()
                    with mock.patch.dict(os.environ, env_patch), mock.patch.object(sys, "stderr", stderr):
                        rc = SIGN.main([
                            "--verify-only", "--target-files", str(unsigned), "--keys", str(keys),
                            "--source-root", str(source), "--output", str(out_dir),
                            "--previous-release-signing", str(prev_path),
                        ])
                    self.assertEqual(rc, 1)
                    self.assertIn(needle, stderr.getvalue())
                    self.assertFalse((out_dir / "release-signing.json").exists())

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



# Throwaway self-signed P-256 certificates (their private keys were discarded at creation).
RELEASE_PEM = """-----BEGIN CERTIFICATE-----
MIIBqzCCAVCgAwIBAgIUTBZCvOl5cVgOXrgB5l3TNJ/44rwwCgYIKoZIzj0EAwIw
OzEaMBgGA1UECgwRVGFrdSB0ZXN0IGZpeHR1cmUxHTAbBgNVBAMMFFRha3UgZml4
dHVyZSByZWxlYXNlMB4XDTI2MTIyMjAzMjgyOFoXDTM2MTIxOTAzMjgyOFowOzEa
MBgGA1UECgwRVGFrdSB0ZXN0IGZpeHR1cmUxHTAbBgNVBAMMFFRha3UgZml4dHVy
ZSByZWxlYXNlMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEghgcMIKALgLB4ZxB
V9GT+7tkb9CDY67crAQOPPXbl33hdInFVDsJn5U08amfHBfMhiT2l1fI2vZDeSQm
litpmqMyMDAwHQYDVR0OBBYEFBMJd+KWG8Ap9xs3PfeyP66cMjMmMA8GA1UdEwEB
/wQFMAMBAf8wCgYIKoZIzj0EAwIDSQAwRgIhAM824qHJ4YnEnIsn9uM8nzV5C5v+
CECJIx+9nRZffNODAiEAlVlMz2z1pxlOoNER1tM0YWSxqDQItXdUk4Ofsq+aaDg=
-----END CERTIFICATE-----
"""
LINEAGE_PEM = """-----BEGIN CERTIFICATE-----
MIIBqjCCAVCgAwIBAgIUATs0QVOM8d7D6dnuXK6oALRGVSQwCgYIKoZIzj0EAwIw
OzEaMBgGA1UECgwRVGFrdSB0ZXN0IGZpeHR1cmUxHTAbBgNVBAMMFFRha3UgZml4
dHVyZSBsaW5lYWdlMB4XDTI2MTIyMjAzMjgyOFoXDTM2MTIxOTAzMjgyOFowOzEa
MBgGA1UECgwRVGFrdSB0ZXN0IGZpeHR1cmUxHTAbBgNVBAMMFFRha3UgZml4dHVy
ZSBsaW5lYWdlMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDFBBxvYcTNdb4/m2
KHU4tIXrWMjNdv45kQDMaf+N3EKi33qQRN9QSX/WijqqXHfjbO9JMzpR7ebdbNCG
UnTFsKMyMDAwHQYDVR0OBBYEFOhSt1TKbT/gBek2najYqdNVkeuMMA8GA1UdEwEB
/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIgNkGJ7zjUBCDfC5eG2N7xJ0bmh9F4
CG3y+z32b3SaHOECIQCl+04SciJsNASQ6hNX/zf1H1AQwPAWC6CbTaIEwK/4Xg==
-----END CERTIFICATE-----
"""
RELEASE_SHA = hashlib.sha256(ssl.PEM_cert_to_DER_cert(RELEASE_PEM)).hexdigest()
VENDOR_STORE = "VENDOR_BOOT/RAMDISK/" + SIGN.RAMDISK_OTACERTS
FRAGMENT_STORE = "VENDOR_BOOT/RAMDISK_FRAGMENTS/recovery/RAMDISK/" + SIGN.RAMDISK_OTACERTS


class RecoveryTrustStoreTests(unittest.TestCase):
    """The P0 sideload failure: recovery refused otacerts.zip with a repeated releasekey entry."""

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.tools = _install_fake_tools(self.base / "src")
        self.good = _otacerts(("releasekey.x509.pem", RELEASE_PEM))

    def target(self, stores: dict[str, bytes], images: dict[str, bytes] | None = None) -> Path:
        path = self.base / "signed-target_files.zip"
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in {**stores, **{"IMAGES/" + k: v for k, v in (images or {}).items()}}.items():
                archive.writestr(name, data)
        return path

    def stores(self, path: Path) -> dict[str, list[str]]:
        with zipfile.ZipFile(path) as archive:
            return SIGN.verify_otacerts_stores(archive, archive.namelist(), RELEASE_SHA)

    def ramdisks(self, path: Path, unsigned_recovery_images: list[str] | None = None) -> dict[str, object]:
        return SIGN.verify_recovery_ramdisks(path, unsigned_recovery_images or [], RELEASE_SHA,
                                             self.tools["unpack_bootimg"], self.tools["lz4"], self.base, {})

    def test_extra_trust_keys_are_refused_before_signing(self) -> None:
        for field, keys in (("extra_recovery_keys", ["vendor/lineage/build/target/product/security/lineage"]),
                            ("extra_recovery_keys", ["vendor/a/x", "vendor/b/y"]),
                            ("extra_ota_keys", ["vendor/acme/ota"])):
            with self.subTest(field=field, keys=keys):
                result = SIGN.required_keys(SIGN.parse_records(APKCERTS), SIGN.parse_records(APEXKEYS),
                                            SIGN.parse_properties(MISC + f"{field}={' '.join(keys)}\n"))
                [problem] = [p for p in result["problems"] if field in p]
                self.assertIn(" ".join(keys), problem)
                self.assertNotIn("extraRecoveryKeys", result)
        both = SIGN.required_keys(SIGN.parse_records(APKCERTS), SIGN.parse_records(APEXKEYS), SIGN.parse_properties(
            MISC + "extra_recovery_keys=vendor/lineage/r\nextra_ota_keys=vendor/lineage/o\n"))
        self.assertEqual(len(both["problems"]), 2)
        self.assertEqual(plan()["problems"], [])
        self.assertNotIn("-k", SIGN.sign_arguments(Path("/keys"), plan()))

    def test_extra_trust_keys_stop_check_and_signing(self) -> None:
        target = self.base / "unsigned.zip"
        with zipfile.ZipFile(target, "w") as archive:
            archive.writestr("META/apkcerts.txt", APKCERTS)
            archive.writestr("META/apexkeys.txt", APEXKEYS)
            archive.writestr("META/misc_info.txt", MISC + "extra_recovery_keys=vendor/lineage/build/target/product/security/lineage\n")
        for mode in (["--check"], []):
            stderr = io.StringIO()
            with self.subTest(mode=mode), mock.patch.object(sys, "stderr", stderr):
                self.assertEqual(SIGN.main([*mode, "--target-files", str(target), "--keys", str(self.base / "keys"),
                                            "--source-root", str(self.base / "src"), "--output", str(self.base / "out")]), 1)
                self.assertIn("extra_recovery_keys declares vendor/lineage/build/target/product/security/lineage",
                              stderr.getvalue())
        self.assertFalse((self.base / "out").exists())

    def test_every_store_must_trust_exactly_the_release_key(self) -> None:
        self.assertEqual(SIGN.certificate_sha256(RELEASE_PEM), RELEASE_SHA)
        self.assertEqual(self.stores(self.target({SIGN.SYSTEM_OTACERTS: self.good, VENDOR_STORE: self.good,
                                                  FRAGMENT_STORE: self.good})),
                         {SIGN.SYSTEM_OTACERTS: [RELEASE_SHA], VENDOR_STORE: [RELEASE_SHA], FRAGMENT_STORE: [RELEASE_SHA]})
        cases = {
            # The field failure: system is fine, the vendor_boot recovery store repeats releasekey.
            "duplicate entries": _otacerts(("releasekey.x509.pem", RELEASE_PEM), ("releasekey.x509.pem", RELEASE_PEM)),
            "exactly the release key once": _otacerts(("releasekey.x509.pem", RELEASE_PEM), ("copy.x509.pem", RELEASE_PEM)),
            "non-certificate entry": _otacerts(("releasekey.x509.pem", RELEASE_PEM), ("README", "x")),
            "holds no certificates": _otacerts(),
            "invalid PEM": _otacerts(("releasekey.x509.pem", "not a certificate")),
        }
        for message, store in {**cases, "trusts": _otacerts(("releasekey.x509.pem", RELEASE_PEM),
                                                            ("lineage.x509.pem", LINEAGE_PEM))}.items():
            for path in (VENDOR_STORE, FRAGMENT_STORE, "BOOT/RAMDISK/" + SIGN.RAMDISK_OTACERTS,
                         "RECOVERY/RAMDISK/" + SIGN.RAMDISK_OTACERTS, SIGN.SYSTEM_OTACERTS):
                with self.subTest(message=message, path=path):
                    stores = {SIGN.SYSTEM_OTACERTS: self.good, VENDOR_STORE: self.good, path: store}
                    with self.assertRaisesRegex(SIGN.SigningError, message):
                        self.stores(self.target(stores))
        with self.assertRaisesRegex(SIGN.SigningError, "Missing OTA certificates"):
            self.stores(self.target({VENDOR_STORE: self.good}))

    def test_certificates_are_parsed_as_strictly_as_recovery(self) -> None:
        # Recovery loads each entry with BoringSSL PEM_read_bio_X509; anything it refuses must be refused here.
        der = ssl.PEM_cert_to_DER_cert(RELEASE_PEM)

        def pem(data: bytes) -> str:
            return ssl.DER_cert_to_PEM_cert(data)

        invalid_character = RELEASE_PEM.replace("\nMIIB", "\n!MIIB", 1)
        self.assertEqual(hashlib.sha256(ssl.PEM_cert_to_DER_cert(invalid_character)).hexdigest(), RELEASE_SHA)
        cases = {
            "not strict Base64": invalid_character,
            "not an X.509 certificate.*overruns": pem(b"RELEASE"),
            "not an X.509 certificate.*single DER SEQUENCE": pem(der + b"\0"),
            "not an X.509 certificate.*tbsCertificate, signatureAlgorithm": pem(b"\x30\x03\x02\x01\x00"),
            "exactly one CERTIFICATE block": RELEASE_PEM + LINEAGE_PEM,
            "exactly one CERTIFICATE block ": RELEASE_PEM + "trailing",
            "empty line": RELEASE_PEM.replace("\nMIIB", "\n\nMIIB", 1),
        }
        for message, certificate in cases.items():
            with self.subTest(message=message):
                with self.assertRaisesRegex(SIGN.SigningError, message.strip()):
                    SIGN.certificate_sha256(certificate)
                with self.assertRaisesRegex(SIGN.SigningError, "invalid PEM certificate releasekey.x509.pem"):
                    self.stores(self.target({SIGN.SYSTEM_OTACERTS: self.good,
                                             VENDOR_STORE: _otacerts(("releasekey.x509.pem", certificate))}))

    def test_certificate_markers_must_be_alone_on_their_lines(self) -> None:
        begin, end = SIGN.PEM_CERTIFICATE_BEGIN, SIGN.PEM_CERTIFICATE_END
        for blank in (" ", "\t"):
            for certificate in (
                RELEASE_PEM.replace(begin, blank + begin),
                RELEASE_PEM.replace(begin, begin + blank),
                RELEASE_PEM.replace(end, blank + end),
                RELEASE_PEM.replace(end, end + blank),
                blank + "\n" + RELEASE_PEM,
                RELEASE_PEM + blank + "\n",
                RELEASE_PEM + blank,
            ):
                for text in (certificate, certificate.replace("\n", "\r\n")):
                    with self.subTest(certificate=text):
                        with self.assertRaisesRegex(SIGN.SigningError, "exactly one CERTIFICATE block"):
                            SIGN.certificate_der(text)
        with self.assertRaisesRegex(SIGN.SigningError, "exactly one CERTIFICATE block"):
            SIGN.certificate_der("\r" + RELEASE_PEM)
        for text in (RELEASE_PEM, RELEASE_PEM.rstrip("\n"), "\n" + RELEASE_PEM + "\n"):
            for certificate in (text, text.replace("\n", "\r\n")):
                with self.subTest(certificate=certificate):
                    self.assertEqual(SIGN.certificate_sha256(certificate), RELEASE_SHA)

    def test_certificate_base64_must_be_canonical(self) -> None:
        # RELEASE_PEM ends in "aDg=": one padding character, two unused bits that must be zero.
        for tail in ("aDg==", "aDg===", "aDh="):
            with self.subTest(tail=tail):
                with self.assertRaisesRegex(SIGN.SigningError, "not strict Base64"):
                    SIGN.certificate_der(RELEASE_PEM.replace("aDg=\n", tail + "\n"))

    def test_vendor_boot_without_a_trust_store_is_refused(self) -> None:
        for extra in ({"VENDOR_BOOT/RAMDISK/init": b"init"}, {"IMAGES/vendor_boot.img": b"image"}):
            with self.subTest(extra=sorted(extra)):
                with self.assertRaisesRegex(SIGN.SigningError, "vendor_boot carries no otacerts.zip"):
                    self.stores(self.target({SIGN.SYSTEM_OTACERTS: self.good, **extra}))
        with self.assertRaisesRegex(SIGN.SigningError, "vendor_boot.img ramdisks carry no"):
            self.ramdisks(self.target({SIGN.SYSTEM_OTACERTS: self.good},
                                      {"vendor_boot.img": _boot_image(("vendor_ramdisk00", "", _ramdisk()))}))

    def test_recovery_store_without_its_signed_image_is_refused(self) -> None:
        for image, tree in SIGN.RECOVERY_IMAGE_TREES.items():
            store = f"{tree}/RAMDISK/{SIGN.RAMDISK_OTACERTS}"
            for case, stores, unsigned in (("signed store", {store: self.good}, []),
                                           ("unsigned input only", {}, [image])):
                with self.subTest(image=image, case=case):
                    path = self.target({SIGN.SYSTEM_OTACERTS: self.good, **stores})
                    self.stores(path)
                    with mock.patch.object(SIGN.BOOT_RAMDISK, "unpack_ramdisks") as unpack, \
                            self.assertRaisesRegex(SIGN.SigningError, f"Signed target-files lacks IMAGES/{image};"):
                        self.ramdisks(path, unsigned)
                    unpack.assert_not_called()

    def test_tokay_contract_requires_vendor_boot_without_any_trace_of_it(self) -> None:
        for name, properties in (("SYSTEM/build.prop", "ro.product.device=tokay\n"),
                                 ("PRODUCT/etc/build.prop", "ro.product.product.device=tokay\n"),
                                 ("VENDOR/build.prop", "ro.product.vendor.device=tokay\n")):
            with self.subTest(name=name):
                path = self.target({SIGN.SYSTEM_OTACERTS: self.good, name: properties.encode()})
                with self.assertRaisesRegex(SIGN.SigningError, "Signed target-files lacks IMAGES/vendor_boot.img;"):
                    self.ramdisks(path)
                with self.assertRaisesRegex(SIGN.SigningError, "vendor_boot carries no otacerts.zip"):
                    self.stores(path)

    def test_device_without_recovery_images_needs_none(self) -> None:
        path = self.target({SIGN.SYSTEM_OTACERTS: self.good,
                            "SYSTEM/build.prop": b"ro.product.system.device=generic\n",
                            "PRODUCT/etc/build.prop": b"ro.product.product.device=taku_emu64a\n"},
                           {"boot.img": b"boot without a recovery store"})
        self.assertEqual(self.stores(path), {SIGN.SYSTEM_OTACERTS: [RELEASE_SHA]})
        self.assertEqual(self.ramdisks(path), {"images": []})

    def test_missing_vendor_boot_stops_signing_and_verify_only(self) -> None:
        if shutil.which("openssl") is None:
            self.skipTest("openssl not installed")
        source, unsigned, keys = self.base / "src", self.base / "unsigned.zip", self.base / "keys"
        metadata = {"META/apkcerts.txt": APKCERTS, "META/apexkeys.txt": APEXKEYS, "META/misc_info.txt": MISC}
        tokay = {"PRODUCT/etc/build.prop": "ro.product.product.device=tokay\n"}
        with zipfile.ZipFile(unsigned, "w") as archive:
            for name, data in metadata.items():
                archive.writestr(name, data)
        self.assertEqual(KEYS.main([str(keys), "--target-files", str(unsigned), "--bits", "2048"]), 0)
        good = _otacerts(("releasekey.x509.pem", (keys / "releasekey.x509.pem").read_text()))
        prepared = self.base / "prepared"
        prepared.mkdir()
        for name in ("signed-full-ota.zip", "signed-img.zip"):
            (prepared / name).write_bytes(b"not reached")
        cases = {
            "signed store": ({}, {VENDOR_STORE: good}),
            "unsigned tree": ({VENDOR_STORE: good}, {}),
            "unsigned image": ({"IMAGES/vendor_boot.img": b"image"}, {}),
            "tokay unsigned input": (tokay, {}),
            "tokay signed package": ({}, tokay),
        }
        for number, (case, (unsigned_extra, signed_extra)) in enumerate(cases.items()):
            with zipfile.ZipFile(unsigned, "w") as archive:
                for name, data in {**metadata, **unsigned_extra}.items():
                    archive.writestr(name, data)
            with zipfile.ZipFile(prepared / "signed-target_files.zip", "w") as archive:
                for name, data in {SIGN.SYSTEM_OTACERTS: good, **signed_extra}.items():
                    archive.writestr(name, data)
            output = self.base / f"out-{number}"
            # The first run signs; the second verifies exactly what it left behind.
            for mode in ([], ["--verify-only"]):
                stderr = io.StringIO()
                with self.subTest(case=case, mode=mode), mock.patch.object(sys, "stderr", stderr), \
                        mock.patch.dict(os.environ, {"TAKU_SIGN_TEST_PREPARED": str(prepared)}):
                    self.assertEqual(SIGN.main([*mode, "--target-files", str(unsigned), "--keys", str(keys),
                                                "--source-root", str(source), "--output", str(output)]), 1)
                    self.assertIn("Signed target-files lacks IMAGES/vendor_boot.img;", stderr.getvalue())
                    self.assertFalse((output / "release-signing.json").exists())

    def test_multi_fragment_vendor_boot_is_verified_by_table_name(self) -> None:
        image = _boot_image(("vendor_ramdisk00", "", _ramdisk(compression="gzip")),
                            ("vendor_ramdisk01", "recovery", _ramdisk(self.good)),
                            ("vendor_ramdisk02", "dlkm", b""))
        result = self.ramdisks(self.target({SIGN.SYSTEM_OTACERTS: self.good, FRAGMENT_STORE: self.good},
                                           {"vendor_boot.img": image}))
        [record] = result["images"]
        self.assertEqual(record["sha256"], hashlib.sha256(image).hexdigest())
        self.assertEqual(record["otacerts"], [{"ramdisk": "vendor_ramdisk01", "fragment": "recovery",
                                               "sha256": hashlib.sha256(self.good).hexdigest(),
                                               "targetFiles": FRAGMENT_STORE}])
        self.assertFalse(list(self.base.glob("taku-ramdisk-verify-*")))

        # boot.img / recovery.img are checked when their tree carries a store; v3 vendor_ramdisk and raw cpio work.
        result = self.ramdisks(self.target(
            {SIGN.SYSTEM_OTACERTS: self.good, VENDOR_STORE: self.good, "BOOT/RAMDISK/" + SIGN.RAMDISK_OTACERTS: self.good},
            {"vendor_boot.img": _boot_image(("vendor_ramdisk", None, _ramdisk(self.good, compression="raw"))),
             "boot.img": _boot_image(("ramdisk", None, _ramdisk(self.good))),
             "recovery.img": _boot_image(("ramdisk", None, _ramdisk()))}))
        self.assertEqual([r["file"] for r in result["images"]], ["vendor_boot.img", "boot.img"])

    def test_image_ramdisk_store_must_match_target_files(self) -> None:
        stores = {SIGN.SYSTEM_OTACERTS: self.good, VENDOR_STORE: self.good}
        duplicate = _otacerts(("releasekey.x509.pem", RELEASE_PEM), ("releasekey.x509.pem", RELEASE_PEM))
        with self.assertRaisesRegex(SIGN.SigningError, "differs from " + VENDOR_STORE):
            self.ramdisks(self.target(stores, {"vendor_boot.img": _boot_image(("vendor_ramdisk00", "", _ramdisk(duplicate)))}))
        # A valid store is still refused when the image was not built from this target-files tree.
        renamed = _otacerts(("tmp/releasekey.x509.pem", RELEASE_PEM))
        with self.assertRaisesRegex(SIGN.SigningError, "differs from " + VENDOR_STORE):
            self.ramdisks(self.target(stores, {"vendor_boot.img": _boot_image(("vendor_ramdisk00", "", _ramdisk(renamed)))}))
        # Even a store identical to target-files is re-checked strictly.
        with self.assertRaisesRegex(SIGN.SigningError, "duplicate entries"):
            self.ramdisks(self.target({**stores, VENDOR_STORE: duplicate},
                                      {"vendor_boot.img": _boot_image(("vendor_ramdisk00", "", _ramdisk(duplicate)))}))
        with self.assertRaisesRegex(SIGN.SigningError, "no single target-files counterpart"):
            self.ramdisks(self.target(stores, {"vendor_boot.img": _boot_image(
                ("vendor_ramdisk00", "other", _ramdisk(self.good)))}))
        with self.assertRaisesRegex(SIGN.SigningError, "lack target-files trust stores"):
            self.ramdisks(self.target({**stores, FRAGMENT_STORE: self.good}, {"vendor_boot.img": _boot_image(
                ("vendor_ramdisk00", "", _ramdisk(self.good)), ("vendor_ramdisk01", "recovery", _ramdisk()))}))

    def test_ramdisks_are_parsed_strictly(self) -> None:
        stores = {SIGN.SYSTEM_OTACERTS: self.good, VENDOR_STORE: self.good}
        raw = _ramdisk(self.good, compression="raw")
        cases = {
            "duplicate cpio member": SIGN.BOOT_RAMDISK.LZ4_FRAME_MAGIC + _cpio(
                [(SIGN.RAMDISK_OTACERTS, 0o100644, self.good), ("./" + SIGN.RAMDISK_OTACERTS, 0o100644, self.good)]),
            "truncated cpio header": raw[:200].rstrip(b"\0") + b"0707",
            "unexpected data after the cpio trailer": raw + b"070701",
            "Unsupported ramdisk compression": b"BZh91AY&SY" + raw,
            "is not a regular file": _cpio([(SIGN.RAMDISK_OTACERTS, 0o120777, b"../x")]),
            "Corrupt gzip": b"\x1f\x8b\x08\x00broken",
            "escapes the root": _cpio([("../etc/x", 0o100644, b"")]),
        }
        for message, ramdisk in cases.items():
            with self.subTest(message=message):
                with self.assertRaisesRegex(SIGN.BOOT_RAMDISK.RamdiskError, message):
                    self.ramdisks(self.target(stores, {"vendor_boot.img": _boot_image(("vendor_ramdisk00", "", ramdisk))}))
        with self.assertRaisesRegex(SIGN.BOOT_RAMDISK.RamdiskError, "truncated cpio header"):
            SIGN.BOOT_RAMDISK.parse_cpio(_cpio([("init", 0o100750, b"x")], trailer=False).rstrip(b"\0"), "fixture")


if __name__ == "__main__":
    unittest.main()
