#!/usr/bin/env python3
"""Sign a Taku OS target-files package with private release keys.

Run after `m target-files-package bacon`, inside the builder container, with the release key
directory mounted read-only from outside the source tree and this repository (see
image/README.md). Preview builds are signed with the public AOSP test keys, so any app
signed with those keys is trusted as a platform component; this step replaces them.

The tool:
1. reads META/apkcerts.txt, META/apexkeys.txt and META/misc_info.txt and checks that the key
   directory covers every APK key, every APEX payload/container key and the AVB key; a target
   that declares extra OTA or recovery trust keys is refused (only releasekey may be trusted);
2. re-signs TakuAgent, which the build imports presigned with the development platform key, with
   the release platform key (its trust is a signature match with the platform);
3. runs AOSP sign_target_files_apks, ota_from_target_files and img_from_target_files;
4. verifies the result (release-keys fingerprint, no development keys left, every otacerts.zip,
   including the copies inside the signed boot/vendor_boot/recovery image ramdisks; an image the
   device contract or either target-files package calls for must be present) and
   writes public-only evidence. Private key material is never read beyond passing paths to the
   AOSP tools, and never printed or copied.
"""
from __future__ import annotations

import argparse
import base64
import binascii
import datetime
import hashlib
import importlib.util
import io
import json
import os
import re
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEV_KEY_DIR = "build/make/target/product/security/"
DEV_APEX_APK_KEYS = ("testkey", "devkey", "media", "shared", "platform", "networkstack", "sdk_sandbox", "bluetooth", "nfc")
# Imported presigned with the development platform key, but must carry the platform signature:
# AGENT_CLIENT, the Permission Center and the gateway trust it by signature match.
PLATFORM_PRESIGNED = ("TakuAgent.apk",)
CORE = json.loads((ROOT / "image/core/core-artifacts.json").read_text())
INDEPENDENT_PRESIGNED = {module + ".apk": key for module, key in CORE["independentPresignedModules"].items()}
AVB_KEY = "avb.pem"
AVB_ALGORITHM = "SHA256_RSA4096"
# AOSP host tools from `m otatools`, all resolved from out/host/linux-x86/bin. scripts/nightly_pipeline.py
# REQUIRED_OTA_HOST_TOOLS lists the same tools (plus avbtool and aapt2, which a plan may need).
SIGNING_TOOLS = ("sign_target_files_apks", "ota_from_target_files", "img_from_target_files")
VERIFICATION_TOOLS = ("apksigner", "check_ota_package_signature", "unpack_bootimg", "lz4")
# sign_target_files_apks maps each extra key onto releasekey and writes both into otacerts.zip;
# recovery's libziparchive rejects the duplicate entry (kDuplicateEntry) and cannot load keys.
EXTRA_TRUST_KEY_FIELDS = ("extra_recovery_keys", "extra_ota_keys")
SYSTEM_OTACERTS = "SYSTEM/etc/security/otacerts.zip"
RAMDISK_OTACERTS = "system/etc/security/otacerts.zip"
# Images whose ramdisk recovery loads its OTA trust store from, with their target-files tree.
RECOVERY_IMAGE_TREES = {"vendor_boot.img": "VENDOR_BOOT", "boot.img": "BOOT", "recovery.img": "RECOVERY"}
PEM_CERTIFICATE_BEGIN = "-----BEGIN CERTIFICATE-----"
PEM_CERTIFICATE_END = "-----END CERTIFICATE-----"
DER_INTEGER, DER_BIT_STRING, DER_SEQUENCE = 0x02, 0x03, 0x30
TBS_VERSION = 0xA0
# Optional tbsCertificate fields after subjectPublicKeyInfo, in their required order (RFC 5280 section 4.1):
# issuerUniqueID, subjectUniqueID, extensions.
TBS_OPTIONAL_TRAILING_FIELDS = (0x81, 0x82, 0xA3)
# Lineage's reusable system partition calls itself generic; product and vendor name the device.
DEVICE_PROPERTY_FILES = ("SYSTEM/build.prop", "PRODUCT/etc/build.prop", "VENDOR/build.prop")
DEVICE_PROPERTY = re.compile(r"ro\.product\.(?:[a-z_]+\.)?device")


def _load_image_module(name: str, relative: str):
    # make-release-keys.py loads this file by path, so the modules it needs are loaded by path too.
    spec = importlib.util.spec_from_file_location(name, Path(__file__).parent / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


IME_SIGNER = _load_image_module("ime_signer", "ime_signer.py")
BOOT_RAMDISK = _load_image_module("boot_ramdisk", "boot_ramdisk.py")
TOKAY_GATE = _load_image_module("tokay_device_gate", "devices/tokay/verify-device-artifacts.py")
# Recovery-bearing images a device always ships, whatever its target-files package happens to hold.
DEVICE_RECOVERY_IMAGES = {TOKAY_GATE.DEVICE: tuple(f"{name}.img" for name in TOKAY_GATE.RECOVERY_TRUST_IMAGES)}
DEVELOPMENT_IME_CERT_SHA256 = IME_SIGNER.DEVELOPMENT_IME_CERT_SHA256


class SigningError(Exception):
    pass


def require(condition: object, message: str) -> None:
    if not condition:
        raise SigningError(message)


def parse_records(text: str) -> list[dict[str, str]]:
    """apkcerts.txt / apexkeys.txt: one record per line of key="value" pairs."""
    records = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        fields = dict(re.findall(r'([A-Za-z_]+)="([^"]*)"', line))
        require("name" in fields, f"Malformed signing metadata line: {line}")
        records.append(fields)
    return records


def parse_properties(text: str) -> dict[str, str]:
    values = {}
    for line in text.splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def apex_base(name: str) -> str:
    for suffix in (".apex", ".capex"):
        if name.endswith(suffix):
            return name[: -len(suffix)]
    return name


def required_keys(apkcerts: list[dict[str, str]], apexkeys: list[dict[str, str]],
                  misc_info: dict[str, str], installed_apks: set[str] | None = None) -> dict[str, object]:
    """Which release keys a target needs, derived only from its signing metadata."""
    names = {"releasekey"}
    presigned = []
    independent_presigned: dict[str, str] = {}
    problems = []
    records = []
    for record in apkcerts:
        cert = record.get("certificate", "")
        cert_base = (cert[len(DEV_KEY_DIR):-len(".x509.pem")]
                     if cert.startswith(DEV_KEY_DIR) and cert.endswith(".x509.pem") else "")
        if installed_apks is None or record["name"] in installed_apks or (apexkeys and cert_base in DEV_APEX_APK_KEYS):
            records.append(record)
    seen = {record["name"] for record in records}
    installed_independent = set(INDEPENDENT_PRESIGNED).intersection(installed_apks or ())
    for wanted in (*PLATFORM_PRESIGNED, *sorted(installed_independent)):
        if wanted not in seen:
            problems.append(f"{wanted} is missing from META/apkcerts.txt")
    for record in records:
        name, certificate = record["name"], record.get("certificate", "")
        if name in PLATFORM_PRESIGNED:
            names.add("platform")
        elif name in INDEPENDENT_PRESIGNED:
            key_name = INDEPENDENT_PRESIGNED[name]
            names.add(key_name)
            independent_presigned[name] = key_name
        elif certificate in ("PRESIGNED", "EXTERNAL"):
            presigned.append(name)
        elif certificate.startswith(DEV_KEY_DIR) and certificate.endswith(".x509.pem"):
            base = certificate[len(DEV_KEY_DIR):-len(".x509.pem")]
            names.add("releasekey" if base == "testkey" else base)
        else:
            problems.append(f"{name} uses a key outside {DEV_KEY_DIR} ({certificate}); "
                            "add a release mapping for it before signing")
    apex = []
    for record in apexkeys:
        if record.get("private_key") == "PRESIGNED" and record.get("container_private_key") == "PRESIGNED":
            presigned.append(record["name"])
            continue
        apex.append(record["name"])
    avb_partitions = []
    if misc_info.get("avb_enable") == "true":
        avb_partitions = sorted(match.group(1) for key in misc_info
                                if (match := re.fullmatch(r"avb_([a-z0-9_]+)_key_path", key)))
    for field in EXTRA_TRUST_KEY_FIELDS:
        extra = misc_info.get(field, "").split()
        if extra:
            problems.append(f"META/misc_info.txt {field} declares {' '.join(extra)}; release signing "
                            "trusts only releasekey, so the build must not add OTA/recovery trust keys")
    return {"keys": sorted(names), "apex": sorted(apex), "avbPartitions": avb_partitions,
            "presigned": sorted(presigned),
            "independentPresigned": dict(sorted(independent_presigned.items())), "problems": problems}


def key_files(plan: dict[str, object]) -> list[str]:
    files = []
    for name in plan["keys"]:
        files += [f"{name}.x509.pem", f"{name}.pk8"]
    for name in plan["apex"]:
        base = apex_base(name)
        files += [f"apex/{base}.pem", f"apex/{base}.x509.pem", f"apex/{base}.pk8"]
    if plan["avbPartitions"]:
        files.append(AVB_KEY)
    return files


def check_key_directory(keys: Path, forbidden_roots: list[Path], plan: dict[str, object]) -> None:
    require(keys.is_absolute(), "The key directory must be an absolute path")
    require(keys.is_dir() and not keys.is_symlink(), f"Key directory not found: {keys}")
    resolved = keys.resolve()
    for root in forbidden_roots:
        root = root.resolve()
        require(resolved != root and root not in resolved.parents,
                f"Release keys must live outside {root}; never in the repository or source tree")
    require(stat.S_IMODE(keys.stat().st_mode) & 0o077 == 0,
            "The key directory must not be readable by group or others (chmod 700)")
    missing = [name for name in key_files(plan) if not (keys / name).is_file()]
    require(not missing, "Missing release keys: " + ", ".join(missing))
    for name in key_files(plan):
        if name.endswith((".pk8", ".pem")) and not name.endswith(".x509.pem"):
            require(stat.S_IMODE((keys / name).stat().st_mode) & 0o077 == 0,
                    f"Private key {name} must not be readable by group or others (chmod 600)")


def der_element(data: bytes, offset: int, end: int) -> tuple[int, int, int]:
    """(tag, content start, content end) of the DER element at offset, which must end by end."""
    require(offset + 2 <= end, "truncated DER element")
    tag, length, start = data[offset], data[offset + 1], offset + 2
    require(tag & 0x1F != 0x1F, "multi-byte DER tags do not occur in X.509")
    if length & 0x80:
        count = length & 0x7F
        require(1 <= count <= 4 and start + count <= end, "indefinite or oversized DER length")
        length = int.from_bytes(data[start:start + count], "big")
        require(data[start] != 0 and length >= 0x80, "non-minimal DER length")
        start += count
    require(start + length <= end, "DER element overruns its container")
    return tag, start, start + length


def der_children(data: bytes, start: int, end: int) -> list[tuple[int, int, int]]:
    children = []
    while start < end:
        children.append(der_element(data, start, end))
        start = children[-1][2]
    return children


def check_x509_structure(der: bytes) -> None:
    """Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue BIT STRING }, nothing after."""
    tag, start, end = der_element(der, 0, len(der))
    require(tag == DER_SEQUENCE and end == len(der), "not a single DER SEQUENCE")
    fields = der_children(der, start, end)
    require([field[0] for field in fields] == [DER_SEQUENCE, DER_SEQUENCE, DER_BIT_STRING],
            "not tbsCertificate, signatureAlgorithm and signatureValue")
    tbs, algorithm, signature = fields
    require(signature[2] > signature[1] and der[signature[1]] == 0, "signatureValue is not a whole-byte BIT STRING")
    tbs_fields = der_children(der, tbs[1], tbs[2])
    if tbs_fields and tbs_fields[0][0] == TBS_VERSION:
        tbs_fields = tbs_fields[1:]
    tags = [field[0] for field in tbs_fields]
    # serialNumber, signature, issuer, validity, subject, subjectPublicKeyInfo
    require(tags[:6] == [DER_INTEGER] + [DER_SEQUENCE] * 5, "tbsCertificate lacks its required fields")
    trailing = tags[6:]
    require(set(trailing) <= set(TBS_OPTIONAL_TRAILING_FIELDS) and trailing == sorted(set(trailing)),
            "tbsCertificate has unexpected trailing fields")
    tbs_algorithm = tbs_fields[1]
    require(der[tbs_algorithm[1]:tbs_algorithm[2]] == der[algorithm[1]:algorithm[2]],
            "tbsCertificate signature algorithm differs from signatureAlgorithm")


def certificate_der(pem: str) -> bytes:
    """DER of a PEM text that is exactly one X.509 certificate.

    Recovery loads otacerts.zip with BoringSSL PEM_read_bio_X509, which refuses malformed Base64
    and non-certificate DER. ssl.PEM_cert_to_DER_cert skips invalid Base64 characters and never
    parses the DER, so a store recovery cannot load would still yield a matching digest.
    """
    # OpenSSL and BoringSSL only recognise a marker that starts its line, so no line may be stripped of blanks.
    lines = [line.removesuffix("\r") for line in pem.split("\n")]
    require(lines.count(PEM_CERTIFICATE_BEGIN) == 1 and lines.count(PEM_CERTIFICATE_END) == 1,
            "PEM must be exactly one CERTIFICATE block with each marker alone on its line")
    begin, end = lines.index(PEM_CERTIFICATE_BEGIN), lines.index(PEM_CERTIFICATE_END)
    require(not any(lines[:begin] + lines[end + 1:]),
            "PEM must be exactly one CERTIFICATE block with only empty lines around it")
    body = lines[begin + 1:end]
    require(body and all(body), "PEM certificate body is empty or has an empty line")
    encoded = "".join(body)
    try:
        der = base64.b64decode(encoded, validate=True)
    except (binascii.Error, ValueError) as error:
        raise SigningError(f"PEM certificate body is not strict Base64: {error}") from error
    # validate=True accepts non-zero trailing bits, and on Python 3.9 also excess padding.
    require(base64.b64encode(der).decode("ascii") == encoded, "PEM certificate body is not strict Base64: not canonical")
    try:
        check_x509_structure(der)
    except SigningError as error:
        raise SigningError(f"PEM certificate is not an X.509 certificate: {error}") from error
    return der


def certificate_sha256(pem: str) -> str:
    return hashlib.sha256(certificate_der(pem)).hexdigest()


def check_not_development_keys(keys: Path, source_root: Path, plan: dict[str, object]) -> dict[str, str]:
    """Release certificates, refusing any that equal the source tree's public development key."""
    certificates = {}
    for name in plan["keys"]:
        digest = certificate_sha256((keys / f"{name}.x509.pem").read_text())
        development = source_root / DEV_KEY_DIR / f"{'testkey' if name == 'releasekey' else name}.x509.pem"
        if development.is_file():
            require(digest != certificate_sha256(development.read_text()),
                    f"{name} is the public AOSP development key; generate private keys "
                    "with scripts/make-release-keys.py")
        certificates[name] = digest
    if "ime" in certificates:
        require(certificates["ime"] != DEVELOPMENT_IME_CERT_SHA256,
                "ime is the public development IME certificate; generate a private release key with scripts/make-release-keys.py")
        require(certificates["ime"] != certificates.get("platform"),
                "ime key must be distinct from the platform key")
        require(certificates["ime"] != certificates.get("releasekey"),
                "ime key must be distinct from releasekey")
    return certificates


def stage_keys_for_aosp(keys: Path, staging: Path, plan: dict[str, object]) -> None:
    """Copy public certificates and symlink private keys so AOSP can chmod/utime certs on :ro mounts."""
    os.chmod(staging, 0o700)
    if plan["apex"]:
        (staging / "apex").mkdir(mode=0o700, exist_ok=True)
    for rel in key_files(plan):
        src = keys / rel
        dst = staging / rel
        if rel.endswith(".x509.pem"):
            shutil.copyfile(src, dst)
            os.chmod(dst, 0o644)
        else:
            os.symlink(src, dst)


def sign_arguments(keys: Path, plan: dict[str, object]) -> list[str]:
    arguments = ["-o", "-d", str(keys)]
    for name in PLATFORM_PRESIGNED:
        arguments += ["--extra_apks", f"{name}={keys}/platform"]
    for name, key_name in sorted(plan.get("independentPresigned", {}).items()):
        arguments += ["--extra_apks", f"{name}={keys}/{key_name}"]
    for name in plan["apex"]:
        base = apex_base(name)
        arguments += ["--extra_apks", f"{name}={keys}/apex/{base}",
                      "--extra_apex_payload_key", f"{name}={keys}/apex/{base}.pem"]
    for partition in plan["avbPartitions"]:
        arguments += [f"--avb_{partition}_key", str(keys / AVB_KEY), f"--avb_{partition}_algorithm", AVB_ALGORITHM]
    return arguments


def zip_text(archive: zipfile.ZipFile, name: str) -> str:
    require(name in archive.namelist(), f"Missing {name}")
    return archive.read(name).decode("utf-8")


def apk_signers(apksigner: Path, apk: Path, env: dict[str, str]) -> list[str]:
    output = subprocess.run([str(apksigner), "verify", "--print-certs", str(apk)], env=env, check=True,
                            capture_output=True, text=True).stdout
    return re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", output)


def jar_signers(apk: Path, env: dict[str, str]) -> list[str]:
    keytool = str(Path(env["JAVA_HOME"]) / "bin/keytool") if "JAVA_HOME" in env else "keytool"
    output = subprocess.run([keytool, "-printcert", "-jarfile", str(apk)], env=env, check=True,
                            capture_output=True, text=True).stdout
    return [digest.replace(":", "").lower() for digest in re.findall(r"SHA256:\s*([0-9A-Fa-f:]+)", output)]


def development_certificates(source_root: Path) -> set[str]:
    directory = source_root / DEV_KEY_DIR
    certs = {certificate_sha256(path.read_text()) for path in directory.glob("*.x509.pem")} if directory.is_dir() else set()
    certs.add(DEVELOPMENT_IME_CERT_SHA256)
    return certs


def otacerts_digests(data: bytes, label: str) -> list[str]:
    """Certificate DER SHA-256s of an otacerts.zip in entry order, refusing what recovery would."""
    with zipfile.ZipFile(io.BytesIO(data)) as otacerts:
        entries = otacerts.infolist()
        names = [entry.filename for entry in entries]
        duplicates = sorted({name for name in names if names.count(name) > 1})
        require(not duplicates, f"{label} has duplicate entries {duplicates}; recovery rejects it (kDuplicateEntry)")
        require(entries, f"{label} holds no certificates")
        digests = []
        for entry in entries:
            require(not entry.is_dir() and entry.filename.endswith(".x509.pem"),
                    f"{label} holds a non-certificate entry: {entry.filename}")
            try:
                digests.append(certificate_sha256(otacerts.read(entry).decode("ascii")))
            except (UnicodeDecodeError, SigningError) as error:
                raise SigningError(f"{label} holds an invalid PEM certificate {entry.filename}: {error}") from error
    return digests


def require_release_only(digests: list[str], release: str, label: str) -> None:
    # A list, not a set: the same certificate under two names is a duplicate trust entry too.
    require(digests == [release], f"{label} must trust exactly the release key once; trusts {digests}")


def tree_stores(names: list[str], image: str) -> list[str]:
    """The otacerts.zip entries in the target-files tree that image is built from."""
    return sorted(name for name in names
                  if name.startswith(RECOVERY_IMAGE_TREES[image] + "/") and name.endswith("/otacerts.zip"))


def required_recovery_images(archive: zipfile.ZipFile) -> list[str]:
    """Images whose ramdisk trust store must be verified, by device contract and package contents.

    The AOSP build puts an otacerts.zip into a recovery tree only when it builds that tree's image,
    so a store without its image is a broken package. Any vendor_boot must carry a store.
    """
    names = archive.namelist()
    devices = {value for path in DEVICE_PROPERTY_FILES if path in names
               for key, value in parse_properties(zip_text(archive, path)).items() if DEVICE_PROPERTY.fullmatch(key)}
    required = {image for device in devices for image in DEVICE_RECOVERY_IMAGES.get(device, ())}
    required.update(image for image in RECOVERY_IMAGE_TREES if tree_stores(names, image))
    if "IMAGES/vendor_boot.img" in names or any(name.startswith("VENDOR_BOOT/") for name in names):
        required.add("vendor_boot.img")
    return sorted(required)


def verify_otacerts_stores(archive: zipfile.ZipFile, names: list[str], release: str) -> dict[str, list[str]]:
    """Every otacerts.zip in a signed target-files package (system and each recovery ramdisk tree)."""
    stores = sorted(name for name in names if name.endswith("/otacerts.zip"))
    require(SYSTEM_OTACERTS in stores, "Missing OTA certificates")
    for image in required_recovery_images(archive):
        require(tree_stores(names, image),
                f"{image.removesuffix('.img')} carries no otacerts.zip; recovery could not load OTA keys")
    evidence = {}
    for store in stores:
        digests = otacerts_digests(archive.read(store), store)
        require_release_only(digests, release, store)
        evidence[store] = digests
    return evidence


def ramdisk_store(tree: str, fragment: str | None) -> str:
    """The target-files otacerts.zip a ramdisk is built from (named vendor_boot v4 fragments have their own tree)."""
    root = f"{tree}/RAMDISK" if fragment is None else f"{tree}/RAMDISK_FRAGMENTS/{fragment}/RAMDISK"
    return f"{root}/{RAMDISK_OTACERTS}"


def verify_recovery_ramdisks(signed_target_files: Path, unsigned_recovery_images: list[str], release: str,
                             unpack_bootimg: Path, lz4: Path, work_root: Path,
                             env: dict[str, str]) -> dict[str, object]:
    """Unpack the signed recovery-bearing images and check the trust stores recovery really loads.

    Every image required_recovery_images finds for the unsigned input or the signed package must be
    present. Each ramdisk copy must equal its target-files entry byte-for-byte. Images are
    unpacked in a new directory under work_root, so nothing already there is touched.
    """
    with tempfile.TemporaryDirectory(prefix="taku-ramdisk-verify-", dir=work_root) as scratch_dir:
        scratch = Path(scratch_dir)
        with zipfile.ZipFile(signed_target_files) as archive:
            names = set(archive.namelist())
            stores = {name: archive.read(name) for name in names if name.endswith("/otacerts.zip")}
            images = sorted({*unsigned_recovery_images, *required_recovery_images(archive)},
                            key=list(RECOVERY_IMAGE_TREES).index)
            missing = [f"IMAGES/{image}" for image in images if f"IMAGES/{image}" not in names]
            require(not missing, f"Signed target-files lacks {', '.join(missing)}; "
                                 "the recovery trust store it must carry cannot be verified")
            for image in images:
                with archive.open(f"IMAGES/{image}") as src, (scratch / image).open("wb") as dst:
                    shutil.copyfileobj(src, dst, 8 * 1024 * 1024)
        evidence = []
        for image in images:
            tree = RECOVERY_IMAGE_TREES[image]
            expected = tree_stores(list(stores), image)
            found: dict[str, dict[str, object]] = {}
            for ramdisk, fragment, path in BOOT_RAMDISK.unpack_ramdisks(
                    scratch / image, scratch / f"{image}.unpacked", unpack_bootimg, env):
                label = f"IMAGES/{image} {ramdisk}"
                entries = BOOT_RAMDISK.parse_cpio(BOOT_RAMDISK.decompress(path, lz4, env), label)
                data = BOOT_RAMDISK.regular_file(entries, RAMDISK_OTACERTS, label)
                if data is None:
                    continue
                store = ramdisk_store(tree, fragment)
                require(store in stores and store not in found,
                        f"{label} trust store has no single target-files counterpart ({store})")
                require(data == stores[store], f"{label} {RAMDISK_OTACERTS} differs from {store}")
                require_release_only(otacerts_digests(data, label), release, label)
                found[store] = {"ramdisk": ramdisk, "fragment": fragment, "sha256": hashlib.sha256(data).hexdigest()}
            require(found, f"IMAGES/{image} ramdisks carry no {RAMDISK_OTACERTS}; recovery could not load OTA keys")
            require(sorted(found) == expected,
                    f"IMAGES/{image} ramdisks lack target-files trust stores: {sorted(set(expected) - set(found))}")
            evidence.append(file_record(scratch / image) | {"otacerts": [found[store] | {"targetFiles": store}
                                                                          for store in expected]})
        return {"images": evidence}


def verify_signed_target_files(path: Path, certificates: dict[str, str], development: set[str],
                               apksigner: Path, scratch: Path, env: dict[str, str],
                               presigned: set[str] | None = None,
                               independent_presigned: dict[str, str] | None = None,
                               aapt2: Path | None = None) -> dict[str, object]:
    """Checks the real APK signatures: none may carry a development certificate."""
    checked = 0
    presigned_set = set(presigned or ())
    independent_map = dict(independent_presigned or {})
    forbidden_dev = set(development) | {DEVELOPMENT_IME_CERT_SHA256}
    v2_stripped_presigned: list[str] = []
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate target-files entries")
        build = parse_properties(zip_text(archive, "SYSTEM/build.prop"))
        require(build.get("ro.build.tags") == "release-keys", "Signed system does not report release-keys")
        ota_stores = verify_otacerts_stores(archive, names, certificates["releasekey"])
        platform_apks = {name: None for name in ("framework-res.apk", *PLATFORM_PRESIGNED)}
        independent_apks = {name: None for name in independent_map}
        assistant_ime_signers: list[str] | None = None
        scratch.mkdir(parents=True, exist_ok=True)
        apk = scratch / "check.apk"
        try:
            for name in names:
                if not name.endswith(".apk") or not name.split("/", 1)[0].isupper():
                    continue
                apk.write_bytes(archive.read(name))
                base = name.rsplit("/", 1)[-1]
                try:
                    signers = apk_signers(apksigner, apk, env)
                except subprocess.CalledProcessError as err:
                    combined = (err.stderr or "") + (err.stdout or "")
                    if base in presigned_set and base not in platform_apks and base not in independent_apks and "Signature stripped?" in combined:
                        signers = jar_signers(apk, env)
                        v2_stripped_presigned.append(name)
                    else:
                        raise
                require(signers, f"{name} has no signer")
                leaked = forbidden_dev.intersection(signers)
                require(not leaked, f"{name} is still signed with a development key")
                if base in ("TakuWebPreview.apk", "TakuNshGenUi.apk"):
                    require(certificates["platform"] not in signers,
                            f"{base[:-4]} must not be signed with the release platform key")
                if base in platform_apks:
                    platform_apks[base] = signers
                if base in independent_apks:
                    require(signers == [certificates[independent_map[base]]],
                            f"{base} is not signed with the release {independent_map[base]} key")
                    independent_apks[base] = signers
                if base == "TakuAssistant.apk" and "TakuInputMethod.apk" in independent_map:
                    require(aapt2 is not None, "Missing aapt2 tool to verify TakuAssistant ime_reply_signers")
                    current = IME_SIGNER.inspect_apk_ime_signers(apk, aapt2, env)
                    require(assistant_ime_signers is None or assistant_ime_signers == current,
                            "TakuAssistant copies have different IME signers")
                    assistant_ime_signers = current
                checked += 1
        finally:
            apk.unlink(missing_ok=True)
            shutil.rmtree(scratch, ignore_errors=True)
        for base, signers in platform_apks.items():
            require(signers == [certificates["platform"]], f"{base} is not signed with the release platform key")
        for apk_name, key_name in sorted(independent_map.items()):
            require(independent_apks[apk_name] == [certificates[key_name]],
                    f"{apk_name} is not signed with the release {key_name} key")
        if "TakuInputMethod.apk" in independent_map:
            require(assistant_ime_signers is not None, "TakuAssistant.apk is missing from signed target-files")
            require(DEVELOPMENT_IME_CERT_SHA256 not in assistant_ime_signers,
                    "TakuAssistant.apk still trusts the public development IME certificate in ime_reply_signers")
            require(assistant_ime_signers == [certificates["ime"]],
                    "TakuAssistant.apk ime_reply_signers does not match the release ime signing key; rebuild with TAKU_IME_SIGNER_SHA256")
    return {
        "buildTags": "release-keys",
        "trustedOtaCertificates": ota_stores[SYSTEM_OTACERTS],
        "otaCertificateStores": ota_stores,
        "apksChecked": checked,
        "presignedV2Stripped": v2_stripped_presigned,
        "independentPresigned": independent_map,
        "assistantImeReplySigners": assistant_ime_signers,
    }


def stream_sha256(archive: zipfile.ZipFile, info: zipfile.ZipInfo) -> tuple[int, str]:
    """Stream an archive member to compute byte count and SHA-256 while checking its ZIP CRC."""
    digest = hashlib.sha256()
    total = 0
    with archive.open(info, "r") as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            digest.update(chunk)
            total += len(chunk)
    return total, digest.hexdigest()


def verify_ota(path: Path, certificates: dict[str, str], release_cert: Path,
               check_ota_tool: Path, env: dict[str, str]) -> dict[str, object]:
    """Verify OTA metadata, certificate, CrAU v2 payload bounds, and cryptographic signature layers."""
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate OTA entries")
        metadata = parse_properties(zip_text(archive, "META-INF/com/android/metadata"))
        require(metadata.get("post-build", "").endswith("/release-keys"), "Signed OTA fingerprint is not release-keys")
        require(metadata.get("ota-type") == "AB" and "pre-build" not in metadata and
                "pre-build-incremental" not in metadata, "Expected a full A/B OTA")
        signer = certificate_sha256(zip_text(archive, "META-INF/com/android/otacert"))
        require(signer == certificates["releasekey"], "OTA is not signed with the release key")
        require("payload.bin" in names, "Missing payload.bin in OTA")
        with archive.open("payload.bin") as stream:
            header = stream.read(24)
        require(len(header) == 24, "Truncated payload header")
        magic, version, metadata_size, signature_size = struct.unpack(">4sQQI", header)
        require(magic == b"CrAU" and version == 2 and metadata_size > 0 and signature_size > 0,
                "Missing signed v2 payload metadata")
        require(24 + metadata_size + signature_size < archive.getinfo("payload.bin").file_size,
                "Payload metadata extends beyond payload")
    completed = subprocess.run([str(check_ota_tool), str(release_cert), str(path)],
                               env=env, check=True, capture_output=True, text=True)
    output = (completed.stdout or "") + "\n" + (completed.stderr or "")
    require("Whole package signature VERIFIED" in output and "Payload signatures VERIFIED" in output,
            "OTA checker did not confirm both signature layers")
    return {
        "postBuild": metadata["post-build"],
        "signerCertificateSha256": signer,
        "otaType": metadata["ota-type"],
        "metadataSignatureBytes": signature_size,
        "signatureVerified": True,
    }


def avb_node(path: Path) -> dict[str, object]:
    """Read bounded AVB metadata and chain descriptors without trusting image signatures."""
    with path.open("rb") as stream:
        size = path.stat().st_size
        require(size >= 256, "Truncated AVB image: " + path.name)
        require(stream.read(4) != b"\x3a\xff\x26\xed", "Sparse chain VBMeta image is unsupported: " + path.name)
        offset, limit = 0, size
        # Match avbtool: a valid footer wins even when the image also begins with AVB0.
        stream.seek(-64, os.SEEK_END)
        footer = stream.read(64)
        if footer[:4] == b"AVBf":
            offset, limit = struct.unpack_from(">QQ", footer, 20)
            require(offset + limit <= size - 64 and limit >= 256, "Invalid AVB footer extent")
        stream.seek(offset)
        header = stream.read(256)
        require(header[:4] == b"AVB0", "Missing VBMeta header: " + path.name)
        auth, aux, algorithm = struct.unpack_from(">QQI", header, 12)
        fields = struct.unpack_from(">11Q", header, 32)
        signature_offset, signature_size = fields[2:4]
        key_offset, key_size = fields[4:6]
        descriptors_offset, descriptors_size = fields[8:10]
        require(algorithm != 0 and key_size > 0 and signature_size > 0, "Unsigned AVB node: " + path.name)
        require(256 + auth + aux <= limit and aux <= 16 * 1024 * 1024 and
                signature_offset + signature_size <= auth and key_offset + key_size <= aux and
                descriptors_offset + descriptors_size <= aux, "Invalid VBMeta data bounds")
        stream.seek(offset + 256 + auth)
        auxiliary = stream.read(aux)
        require(len(auxiliary) == aux, "Truncated VBMeta auxiliary block")
    public_key = auxiliary[key_offset:key_offset + key_size]
    require(public_key and any(public_key), "Empty AVB public key: " + path.name)
    descriptors = auxiliary[descriptors_offset:descriptors_offset + descriptors_size]
    chains, cursor = [], 0
    while cursor < len(descriptors):
        require(cursor + 16 <= len(descriptors), "Truncated AVB descriptor")
        tag, following = struct.unpack_from(">QQ", descriptors, cursor)
        end = cursor + 16 + following
        require(end <= len(descriptors) and following % 8 == 0, "Invalid AVB descriptor bounds")
        if tag == 4:
            require(following >= 76, "Truncated chain descriptor")
            rollback_slot, name_size, chain_key_size, chain_flags = struct.unpack_from(">4I", descriptors, cursor + 16)
            data_offset = cursor + 92
            require(name_size > 0 and chain_key_size > 0 and data_offset + name_size + chain_key_size <= end,
                    "Empty or invalid AVB chain public key")
            name = descriptors[data_offset:data_offset + name_size].decode("ascii")
            require(re.fullmatch(r"[A-Za-z0-9_]+", name) is not None, "Invalid AVB chain partition name")
            key = descriptors[data_offset + name_size:data_offset + name_size + chain_key_size]
            require(any(key), "Empty AVB chain public key")
            require(name not in [c["partition"] for c in chains], "Duplicate AVB chain partition")
            chains.append({"partition": name, "rollbackIndexLocation": rollback_slot,
                           "flags": chain_flags, "publicKey": key})
        cursor = end
    flags, location = struct.unpack_from(">II", header, 120)
    return {"algorithmId": algorithm, "flags": flags, "rollbackIndex": fields[10],
            "rollbackIndexLocation": location, "publicKey": public_key, "chains": chains}


def verify_avb(signed_target_files: Path, avb_key: Path, avbtool: Path,
               scratch: Path, env: dict[str, str]) -> dict[str, object]:
    """Cryptographically verify vbmeta and its chained AVB partitions via avbtool."""
    scratch.mkdir(parents=True, exist_ok=True)
    try:
        expected = scratch / "expected-root.avbpubkey"
        subprocess.run([str(avbtool), "extract_public_key", "--key", str(avb_key), "--output", str(expected)],
                       env=env, check=True, capture_output=True, text=True)
        root_public_key = expected.read_bytes()
        require(root_public_key and any(root_public_key), "Empty expected AVB root public key")
        with zipfile.ZipFile(signed_target_files) as archive:
            names = archive.namelist()
            require(len(names) == len(set(names)), "Duplicate target-files entries")
            for entry in archive.infolist():
                parts = Path(entry.filename).parts
                if len(parts) != 2 or parts[0] not in ("IMAGES", "RADIO") or entry.is_dir():
                    continue
                require(re.fullmatch(r"[A-Za-z0-9_.-]+", parts[1]) is not None and parts[1] not in (".", ".."),
                        f"Invalid image archive path: {entry.filename}")
                out_path = scratch / parts[0] / parts[1]
                out_path.parent.mkdir(exist_ok=True)
                with archive.open(entry) as src, out_path.open("wb") as dst:
                    shutil.copyfileobj(src, dst, 8 * 1024 * 1024)
        images = scratch / "IMAGES"
        images.mkdir(exist_ok=True)
        radio = scratch / "RADIO"
        if radio.exists():
            for path in radio.iterdir():
                if not (images / path.name).exists():
                    (images / path.name).symlink_to(path)
        nodes: dict[str, dict[str, object]] = {}
        active: set[str] = set()

        def visit(name: str, expected_key: bytes) -> None:
            require(name not in active, "Cycle in AVB chain")
            path = images / f"{name}.img"
            require(path.is_file(), f"Missing AVB image: {path.name}")
            node = avb_node(path)
            require(node["publicKey"] == expected_key, f"AVB parent/root public key mismatch: {name}")
            if name in nodes:
                return
            active.add(name)
            args = [str(avbtool), "verify_image", "--image", str(path)]
            chains = []
            for chain in node["chains"]:
                key_file = scratch / f"chain-{name}-{chain['partition']}.avbpubkey"
                key_file.write_bytes(chain["publicKey"])
                args += ["--expected_chain_partition",
                         f"{chain['partition']}:{chain['rollbackIndexLocation']}:{key_file}"]
                visit(chain["partition"], chain["publicKey"])
                chains.append({k: v for k, v in chain.items() if k != "publicKey"} |
                              {"publicKeySha256": hashlib.sha256(chain["publicKey"]).hexdigest()})
            completed = subprocess.run(args, env=env, check=True, capture_output=True, text=True)
            output = (completed.stdout or "") + "\n" + (completed.stderr or "")
            require("Successfully verified" in output, f"AVB tool did not confirm signature verification: {name}")
            nodes[name] = {k: v for k, v in node.items() if k not in ("publicKey", "chains")} | {
                "partition": name,
                "publicKeySha256": hashlib.sha256(node["publicKey"]).hexdigest(),
                "chains": chains,
            }
            active.remove(name)

        visit("vbmeta", root_public_key)
        digest_cmd = subprocess.run(
            [str(avbtool), "calculate_vbmeta_digest", "--image", str(images / "vbmeta.img"), "--hash_algorithm", "sha256"],
            env=env, check=True, capture_output=True, text=True,
        )
        digest = digest_cmd.stdout.strip()
        require(re.fullmatch(r"[0-9a-f]{64}", digest) is not None, f"Invalid calculated VBMeta digest: {digest}")
        return {
            "expectedRootPublicKeySha256": hashlib.sha256(root_public_key).hexdigest(),
            "nodes": [nodes[name] for name in sorted(nodes)],
            "vbmetaDigestSha256": digest,
        }
    finally:
        shutil.rmtree(scratch, ignore_errors=True)


def verify_signed_images(signed_target_files: Path, images_zip: Path,
                         expected_images: set[str] | None = None) -> dict[str, object]:
    """Verify signed-img.zip entries match IMAGES/RADIO in signed-target_files.zip byte-for-byte."""
    with zipfile.ZipFile(signed_target_files) as tgt_archive, zipfile.ZipFile(images_zip) as img_archive:
        tgt_names = tgt_archive.namelist()
        require(len(tgt_names) == len(set(tgt_names)), "Duplicate target-files entries")
        img_names = img_archive.namelist()
        require(len(img_names) == len(set(img_names)), "Duplicate signed-img entries")
        target_images: dict[str, zipfile.ZipInfo] = {}
        images_dir_names: set[str] = set()
        for prefix in ("RADIO/", "IMAGES/"):
            for entry in tgt_archive.infolist():
                if entry.is_dir() or not entry.filename.startswith(prefix):
                    continue
                rel = entry.filename[len(prefix):]
                require(re.fullmatch(r"[A-Za-z0-9_.-]+", rel) is not None and rel not in (".", ".."),
                        f"Invalid target-files image path: {entry.filename}")
                target_images[rel] = entry
                if prefix == "IMAGES/":
                    images_dir_names.add(rel)
        matched: list[str] = []
        for entry in img_archive.infolist():
            if entry.is_dir():
                continue
            name = entry.filename
            require(re.fullmatch(r"[A-Za-z0-9_.-]+", name) is not None and name not in (".", ".."),
                    f"Invalid signed-img entry path: {name}")
            img_size, img_hash = stream_sha256(img_archive, entry)
            if name.endswith(".img"):
                target_info = target_images.get(name)
                require(target_info is not None, f"signed-img.zip contains unexpected image: {name}")
                tgt_size, tgt_hash = stream_sha256(tgt_archive, target_info)
                require(img_size == tgt_size and img_hash == tgt_hash,
                        f"signed-img.zip image differs from signed target-files: {name}")
                matched.append(name)
        require(matched, "signed-img.zip contains no partition images")
        matched_set = set(matched)
        for name in sorted(expected_images or ()):
            if name in images_dir_names:
                require(name in matched_set, f"signed-img.zip is missing verified AVB image: {name}")
    return {"imagesChecked": len(matched), "images": sorted(matched)}


def file_record(path: Path) -> dict[str, object]:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            digest.update(chunk)
    return {"file": path.name, "bytes": path.stat().st_size, "sha256": digest.hexdigest()}


def read_plan(target_files: Path) -> dict[str, object]:
    with zipfile.ZipFile(target_files) as archive:
        names = set(archive.namelist())
        apexkeys = zip_text(archive, "META/apexkeys.txt") if "META/apexkeys.txt" in names else ""
        installed_apks = {
            name.rsplit("/", 1)[-1]
            for name in names
            if name.endswith(".apk") and name.split("/", 1)[0].isupper()
        }
        plan = required_keys(parse_records(zip_text(archive, "META/apkcerts.txt")), parse_records(apexkeys),
                             parse_properties(zip_text(archive, "META/misc_info.txt")),
                             installed_apks or None)
        return plan | {"recoveryImages": required_recovery_images(archive)}


def parse_security_patch(value: object, label: str) -> str:
    require(isinstance(value, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", value) is not None,
            f"Missing or invalid {label}: {value!r}")
    try:
        datetime.date.fromisoformat(value)
    except ValueError as error:
        raise SigningError(f"Invalid calendar date for {label}: {value!r}") from error
    return value


def extract_bootloader_version(android_info: str | None, misc_info: dict[str, str],
                               vendor_props: dict[str, str]) -> str | None:
    if android_info:
        for line in android_info.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            match = re.fullmatch(r"(?:require\s+)?version-bootloader\s*=\s*(.+)", stripped)
            if match:
                value = match.group(1).strip()
                if value:
                    return value
    for candidate in (
        misc_info.get("bootloader_version"),
        vendor_props.get("ro.build.expect.bootloader"),
        vendor_props.get("ro.bootloader"),
    ):
        if isinstance(candidate, str) and candidate.strip():
            return candidate.strip()
    return None


def extract_build_metadata(signed_target_files: Path, images_zip: Path | None = None) -> dict[str, str | None]:
    with zipfile.ZipFile(signed_target_files) as archive:
        names = set(archive.namelist())
        system_props = parse_properties(zip_text(archive, "SYSTEM/build.prop")) if "SYSTEM/build.prop" in names else {}
        vendor_props = parse_properties(zip_text(archive, "VENDOR/build.prop")) if "VENDOR/build.prop" in names else {}
        misc_info = parse_properties(zip_text(archive, "META/misc_info.txt")) if "META/misc_info.txt" in names else {}
        android_info = zip_text(archive, "OTA/android-info.txt") if "OTA/android-info.txt" in names else None
    if android_info is None and images_zip is not None and images_zip.is_file():
        with zipfile.ZipFile(images_zip) as img_archive:
            if "android-info.txt" in img_archive.namelist():
                android_info = img_archive.read("android-info.txt").decode("utf-8", errors="replace")

    def _clean(value: str | None) -> str | None:
        return value.strip() if isinstance(value, str) and value.strip() else None

    return {
        "platformSecurityPatch": _clean(system_props.get("ro.build.version.security_patch")),
        "vendorSecurityPatch": _clean(vendor_props.get("ro.vendor.build.security_patch")),
        "bootloaderVersion": extract_bootloader_version(android_info, misc_info, vendor_props),
    }


def extract_avb_rollback_indices(avb_evidence: dict[str, object] | None) -> dict[str, int]:
    if not isinstance(avb_evidence, dict):
        return {}
    nodes = avb_evidence.get("nodes")
    if not isinstance(nodes, list):
        return {}
    indices: dict[str, int] = {}
    for node in nodes:
        require(isinstance(node, dict), "Malformed AVB node entry")
        name = node.get("partition")
        rollback = node.get("rollbackIndex")
        require(isinstance(name, str) and bool(name), f"Invalid AVB partition name: {name!r}")
        require(type(rollback) is int and rollback >= 0,
                f"Missing or invalid AVB rollbackIndex for {name}: {rollback!r}")
        require(name not in indices, f"Duplicate AVB rollbackIndex entry: {name}")
        indices[name] = rollback
    return dict(sorted(indices.items()))


def _read_rollback_map(record: dict[str, object], label: str) -> dict[str, int]:
    nodes_map: dict[str, int] | None = None
    explicit_map: dict[str, int] | None = None
    if "avb" in record and record["avb"] is not None:
        avb = record["avb"]
        require(isinstance(avb, dict) and isinstance(avb.get("nodes"), list) and len(avb["nodes"]) > 0,
                f"{label} is missing avb.nodes for ARB check")
        nodes_map = extract_avb_rollback_indices(avb)
        require(bool(nodes_map), f"{label} has empty avb.nodes for ARB check")
    if "avbRollbackIndices" in record and record["avbRollbackIndices"] is not None:
        raw_map = record["avbRollbackIndices"]
        require(isinstance(raw_map, dict) and len(raw_map) > 0,
                f"{label} has invalid or empty avbRollbackIndices for ARB check")
        explicit_map = {}
        for name, rollback in raw_map.items():
            require(isinstance(name, str) and bool(name), f"{label} has invalid AVB partition name: {name!r}")
            require(type(rollback) is int and rollback >= 0,
                    f"{label} has invalid avbRollbackIndices[{name}]: {rollback!r}")
            explicit_map[name] = rollback
        explicit_map = dict(sorted(explicit_map.items()))
    if nodes_map is not None and explicit_map is not None:
        require(nodes_map == explicit_map, f"{label} avbRollbackIndices disagrees with avb.nodes")
    result = nodes_map if nodes_map is not None else explicit_map
    require(bool(result), f"{label} is missing AVB rollback indices for ARB check")
    assert result is not None
    return result


def verify_arb_monotonicity(previous_path: Path, current: dict[str, object]) -> dict[str, object]:
    """Fail-closed anti-rollback verification against a previous release-signing.json."""
    require(previous_path.is_file(), f"Previous release-signing.json not found: {previous_path}")
    previous_bytes = previous_path.read_bytes()
    try:
        previous = json.loads(previous_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise SigningError(f"Invalid previous release-signing.json: {error}") from error
    require(isinstance(previous, dict), "Previous release-signing.json must be a JSON object")

    prev_spl = parse_security_patch(previous.get("platformSecurityPatch"), "previous platformSecurityPatch")
    curr_spl = parse_security_patch(current.get("platformSecurityPatch"), "current platformSecurityPatch")
    require(curr_spl >= prev_spl,
            f"ARB violation: platformSecurityPatch regressed ({prev_spl} -> {curr_spl})")

    prev_vspl = parse_security_patch(previous.get("vendorSecurityPatch"), "previous vendorSecurityPatch")
    curr_vspl = parse_security_patch(current.get("vendorSecurityPatch"), "current vendorSecurityPatch")
    require(curr_vspl >= prev_vspl,
            f"ARB violation: vendorSecurityPatch regressed ({prev_vspl} -> {curr_vspl})")

    prev_rb = _read_rollback_map(previous, "previous release-signing.json")
    curr_rb = _read_rollback_map(current, "current release-signing.json")
    missing_parts = sorted(set(prev_rb) - set(curr_rb))
    require(not missing_parts,
            f"ARB violation: current build dropped AVB partitions: {', '.join(missing_parts)}")
    for name in sorted(prev_rb):
        require(curr_rb[name] >= prev_rb[name],
                f"ARB violation: AVB rollbackIndex decreased for {name} ({prev_rb[name]} -> {curr_rb[name]})")

    return {
        "previousReleaseSigningPath": str(previous_path),
        "previousReleaseSigningSha256": hashlib.sha256(previous_bytes).hexdigest(),
        "previousPlatformSecurityPatch": prev_spl,
        "platformSecurityPatch": curr_spl,
        "previousVendorSecurityPatch": prev_vspl,
        "vendorSecurityPatch": curr_vspl,
        "previousBootloaderVersion": previous.get("bootloaderVersion"),
        "bootloaderVersion": current.get("bootloaderVersion"),
        "avbPartitionsChecked": sorted(prev_rb),
        "addedAvbPartitions": sorted(set(curr_rb) - set(prev_rb)),
        "monotonic": True,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--target-files", type=Path, required=True, help="Unsigned *-target_files*.zip from the build")
    parser.add_argument("--keys", type=Path, required=True, help="Release key directory (outside the repository)")
    parser.add_argument("--source-root", type=Path, default=Path("/src"), help="Android source tree with out/host tools")
    parser.add_argument("--output", type=Path, required=True, help="Directory for signed outputs and evidence")
    parser.add_argument("--check", action="store_true", help="Only check key coverage; sign nothing")
    parser.add_argument("--verify-only", action="store_true",
                        help="Verify already-signed outputs in --output and write release-signing.json without re-signing")
    parser.add_argument("--previous-release-signing", type=Path,
                        help="Previous release-signing.json for fail-closed ARB monotonicity verification")
    args = parser.parse_args(argv)
    try:
        require(args.target_files.is_file(), f"Target files not found: {args.target_files}")
        plan = read_plan(args.target_files)
        require(not plan["problems"], "Cannot sign this target:\n  " + "\n  ".join(plan["problems"]))
        check_key_directory(args.keys, [ROOT, args.source_root, args.output], plan)
        certificates = check_not_development_keys(args.keys, args.source_root, plan)
        if args.check:
            print(json.dumps({"ok": True, "plan": plan, "certificates": certificates}, indent=2))
            return 0
        host = args.source_root / "out/host/linux-x86"
        needed = [*VERIFICATION_TOOLS] if args.verify_only else [*SIGNING_TOOLS, *VERIFICATION_TOOLS]
        if plan["avbPartitions"]:
            needed.append("avbtool")
        if "TakuInputMethod.apk" in plan.get("independentPresigned", {}):
            needed.append("aapt2")
        tools = {name: host / "bin" / name for name in needed}
        missing = [name for name, path in tools.items() if not os.access(path, os.X_OK)]
        require(not missing, "Missing AOSP host tools (build them with `m otatools`): " + ", ".join(missing))
        env = dict(os.environ)
        java = args.source_root / "prebuilts/jdk/jdk21/linux-x86"
        env["JAVA_HOME"] = str(java)
        env["PATH"] = os.pathsep.join([str(java / "bin"), str(host / "bin"), env.get("PATH", os.defpath)])
        args.output.mkdir(parents=True, exist_ok=True)
        signed = args.output / "signed-target_files.zip"
        ota = args.output / "signed-full-ota.zip"
        images = args.output / "signed-img.zip"
        if args.verify_only:
            for path in (signed, ota, images):
                require(path.is_file(), f"Missing signed artifact for --verify-only: {path}")
        else:
            for path in (signed, ota, images):
                require(not path.exists(), f"Refusing to overwrite {path}")
            with tempfile.TemporaryDirectory(prefix="taku-sign-keys-") as staging_dir:
                staging = Path(staging_dir)
                stage_keys_for_aosp(args.keys, staging, plan)
                subprocess.run([str(tools["sign_target_files_apks"]), "-p", str(host), "--threads", "16",
                                *sign_arguments(staging, plan),
                                str(args.target_files), str(signed)], cwd=args.source_root, env=env, check=True)
                subprocess.run([str(tools["ota_from_target_files"]), "-p", str(host), "-k", str(staging / "releasekey"),
                                str(signed), str(ota)], env=env, check=True)
            subprocess.run([str(tools["img_from_target_files"]), str(signed), str(images)], env=env, check=True)
        # Before AVB: avbtool fails on a missing image too, but without naming the cause.
        recovery_evidence = verify_recovery_ramdisks(signed, plan["recoveryImages"], certificates["releasekey"],
                                                     tools["unpack_bootimg"], tools["lz4"], args.output, env)
        avb_evidence = (
            verify_avb(signed, args.keys / AVB_KEY, tools["avbtool"], args.output / "avb-scratch", env)
            if plan["avbPartitions"]
            else None
        )
        expected_avb_images = (
            {f"{node['partition']}.img" for node in avb_evidence["nodes"]}
            if avb_evidence
            else set()
        )
        build_metadata = extract_build_metadata(signed, images)
        avb_rollback_indices = extract_avb_rollback_indices(avb_evidence)
        evidence = {
            "schema": "taku.release-signing/1",
            "verifyOnly": args.verify_only,
            "input": file_record(args.target_files),
            "outputs": [file_record(path) for path in (signed, ota, images)],
            "platformSecurityPatch": build_metadata["platformSecurityPatch"],
            "vendorSecurityPatch": build_metadata["vendorSecurityPatch"],
            "bootloaderVersion": build_metadata["bootloaderVersion"],
            "avbRollbackIndices": avb_rollback_indices,
            "releaseCertificates": certificates,
            "presigned": plan["presigned"],
            "independentPresigned": plan.get("independentPresigned", {}),
            "apex": plan["apex"],
            "avbPartitions": plan["avbPartitions"],
            "avbAlgorithm": AVB_ALGORITHM if plan["avbPartitions"] else None,
            "targetFiles": verify_signed_target_files(signed, certificates, development_certificates(args.source_root),
                                                      tools["apksigner"], args.output / "scratch", env,
                                                      presigned=set(plan["presigned"]),
                                                      independent_presigned=plan.get("independentPresigned", {}),
                                                      aapt2=tools.get("aapt2")),
            "recoveryRamdisks": recovery_evidence,
            "ota": verify_ota(ota, certificates, args.keys / "releasekey.x509.pem",
                              tools["check_ota_package_signature"], env),
            "avb": avb_evidence,
            "images": verify_signed_images(signed, images, expected_images=expected_avb_images),
            "physicalDeviceVerified": False,
        }
        if args.previous_release_signing is not None:
            evidence["arbVerification"] = verify_arb_monotonicity(args.previous_release_signing, evidence)
        (args.output / "release-signing.json").write_text(json.dumps(evidence, indent=2) + "\n")
        print(json.dumps({"ok": True, "evidence": str(args.output / "release-signing.json")}))
        return 0
    except (SigningError, subprocess.CalledProcessError, zipfile.BadZipFile, ValueError, KeyError) as error:
        print(f"sign-release: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
