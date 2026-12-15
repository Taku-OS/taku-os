"""Explicit APK/APEX mappings; verify the resulting bytes, not signing metadata."""

import gzip
import re
import shlex
import shutil
import zipfile
from pathlib import Path

from core import signing_keys
import ime_signer
import mixed_build as mixed

SPECIAL = {"PRESIGNED", "EXTERNAL"}


def records(archive, name):
    result = {}
    for line in mixed.read_small(archive, "META/" + name).decode().splitlines():
        if not line.strip():
            continue
        fields = {}
        for field in shlex.split(line):
            key, value = field.split("=", 1)
            mixed.require(key not in fields, "duplicate signing field: " + key)
            fields[key] = value
        key = fields["name"]
        if key in result:
            # Android may install the same APK in system and product. Its signing
            # identity must agree across both records; partition is not a key.
            identity = lambda value: {k: v for k, v in value.items() if k != "partition"}
            mixed.require(identity(result[key]) == identity(fields), "duplicate signing record: " + key)
            continue
        result[key] = fields
    return result


def key_file(key_dir, relative, suffix=""):
    path = (key_dir / (relative + suffix)).resolve()
    mixed.require(path.is_relative_to(key_dir) and path.is_file(),
                  "missing product-line signing key: " + relative + suffix)
    return path


def avb_arguments(archive, pack, plan, variant, key_dir):
    """Never silently inherit source-tree AVB test keys during release signing."""
    info = mixed.properties(archive, "misc_info.txt")
    required = {"vbmeta", *pack["avb"]["rootChains"]}
    required |= {key[4:-9] for key, value in info.items()
                 if key.startswith("avb_") and key.endswith("_key_path") and value}
    mappings = plan.get("avbKeys", {})
    mixed.require(isinstance(mappings, dict) and set(mappings) <= required,
                  "unknown AVB signing partition")
    if variant == "release":
        mixed.require(set(mappings) == required, "unmapped AVB signing keys: " +
                      ", ".join(sorted(required - set(mappings))))
    standard = {"vbmeta", "boot", "init_boot", "dtbo", "recovery", "system",
                "system_other", "vendor", "vbmeta_system", "vbmeta_vendor"}
    custom = set(info.get("avb_custom_images_partition_list", "").split())
    args = []
    for partition, spec in sorted(mappings.items()):
        mixed.require(partition in standard | custom, "unsupported AVB signing partition: " + partition)
        algorithm = spec["algorithm"]
        mixed.require(re.fullmatch(r"SHA(?:256|512)_RSA(?:2048|4096|8192)", algorithm),
                      "invalid AVB signing algorithm: " + partition)
        # Key rotation must not silently alter the device's Board contract.
        mixed.require(algorithm == info.get("avb_" + partition + "_algorithm"),
                      "AVB signing algorithm differs from Board contract: " + partition)
        path = key_file(key_dir, spec["key"])
        if partition in standard:
            args += ["--avb_" + partition + "_key", str(path),
                     "--avb_" + partition + "_algorithm", algorithm]
        else:
            args += ["--avb_extra_custom_image_key", partition + "=" + str(path),
                     "--avb_extra_custom_image_algorithm", partition + "=" + algorithm]
    return args


def prepare(archive, pack, plan, variant):
    mixed.require(plan["schema"] == "taku.mixed-signing/1"
                  and plan["productLine"] == pack["productLine"], "wrong signing product line")
    try:
        resolved = signing_keys.resolve(pack["productLine"], variant)
    except signing_keys.SigningBoundaryError as error:
        raise ValueError(str(error)) from error
    # Both dev and release paths are made absolute by the pipeline's source-root cwd.
    key_dir = Path(resolved["keyDir"]).resolve()
    apk = records(archive, "apkcerts.txt")
    apex = records(archive, "apexkeys.txt")
    mappings = plan.get("keyMappings", {})
    payloads = plan.get("apexPayloadKeys", {})
    args, expected = ["-o", "-d", str(key_dir)], {}
    if variant == "dev":
        args += ["--tag_changes", "+test-keys,-release-keys"]
    certs = set()
    for record in apk.values():
        certs.add(record["certificate"])
    for record in apex.values():
        certs.add(record["container_certificate"])
    misc = mixed.properties(archive, "misc_info.txt")
    certs.update(mixed.read_small(archive, "META/otakeys.txt").decode().split())
    for field in ("extra_ota_keys", "extra_recovery_keys"):
        certs.update(key + ".x509.pem" for key in misc.get(field, "").split())
    mixed.require(misc.get("default_system_dev_certificate"), "missing default OTA signing key")
    certs.add(misc["default_system_dev_certificate"] + ".x509.pem")
    key_map = {}
    public = set(signing_keys.load()["publicTestCertificateSha256"])
    for cert in sorted(certs - SPECIAL):
        mixed.require(cert.endswith(".x509.pem"), "invalid signing certificate: " + cert)
        old = cert.removesuffix(".x509.pem")
        short = Path(old).name
        default = "releasekey" if short in ("testkey", "devkey") and variant == "release" else short
        # Unknown certificates require a reviewed mapping; never fall back to their old private key.
        new = mappings.get(old, default if default in set(signing_keys.load()["releaseKeyNames"]) - {"ime"}
                           or variant == "dev" and default == "testkey" else None)
        mixed.require(isinstance(new, str) and new, "unmapped APK/APEX certificate: " + old)
        certificate = key_file(key_dir, new, ".x509.pem")
        key_file(key_dir, new, ".pk8")
        fingerprint = signing_keys.certificate_sha256(certificate)
        mixed.require(short != "platform" or fingerprint == resolved["platformCertificateSha256"],
                      "platform mapping crosses the product-line signing boundary")
        mixed.require(variant != "release" or fingerprint not in public,
                      "release mapping uses a public test certificate: " + new)
        mixed.require(variant != "release" or fingerprint != resolved["imeCertificateSha256"],
                      "dedicated ime key cannot be mapped to general APK/APEX certificates")
        key_map[cert] = (str(certificate).removesuffix(".x509.pem"), fingerprint)
        args += ["-k", old + "=" + key_map[cert][0]]
    for name, record in apk.items():
        cert = record["certificate"]
        mixed.require(cert != "EXTERNAL", "EXTERNAL APK requires a concrete signing key: " + name)
        expected[name] = {"certificate": None if cert == "PRESIGNED" else key_map[cert][1]}
    boundary = signing_keys.module_boundary()
    for module in boundary["platformSignedModules"]:
        name = module + ".apk"
        if name in expected:
            mixed.require(expected[name]["certificate"] == resolved["platformCertificateSha256"],
                          "core module is not signed by the product-line platform key: " + name)
    platform_key_base = str(key_file(key_dir, "platform", ".x509.pem")).removesuffix(".x509.pem")
    key_file(key_dir, "platform", ".pk8")
    for module in boundary["platformPresignedModules"]:
        name = module + ".apk"
        if name in expected:
            # Matching image/sign-release.py: TakuAgent.apk is imported presigned with the dev
            # platform key and must be re-signed with the product-line release platform key.
            if expected[name]["certificate"] is None:
                args += ["-e", name + "=" + platform_key_base]
                expected[name] = {"certificate": resolved["platformCertificateSha256"]}
            else:
                mixed.require(expected[name]["certificate"] == resolved["platformCertificateSha256"],
                              "platform-presigned core module must use product-line platform key: " + name)
    for module, key in boundary["independentPresignedModules"].items():
        name = module + ".apk"
        if name not in expected and variant == "dev":
            continue
        mixed.require(name in expected and expected[name]["certificate"] is None,
                      "missing or non-presigned independent module: " + name)
        if variant == "release":
            certificate = key_file(key_dir, key, ".x509.pem")
            key_file(key_dir, key, ".pk8")
            args += ["-e", name + "=" + str(certificate).removesuffix(".x509.pem")]
            expected[name]["certificate"] = resolved["imeCertificateSha256"]
            mixed.require("TakuAssistant.apk" in expected, "missing TakuAssistant signing record")
            expected["TakuAssistant.apk"]["imeSignerSha256"] = resolved["imeCertificateSha256"]
    for module in boundary["presignedModules"]:
        name = module + ".apk"
        if name in expected:
            mixed.require(expected[name]["certificate"] is None, "core presigned boundary changed: " + name)
    for name, record in apex.items():
        cert, payload = record["container_certificate"], record["private_key"]
        mixed.require((cert == "PRESIGNED") == (payload == "PRESIGNED"),
                      "APEX container/payload signing disagree: " + name)
        mixed.require(cert != "EXTERNAL" and payload != "EXTERNAL", "EXTERNAL APEX: " + name)
        if cert == "PRESIGNED":
            expected[name] = {"certificate": None}
            continue
        mixed.require(name in payloads, "unmapped APEX payload key: " + name)
        payload_path = key_file(key_dir, payloads[name])
        # Some pinned releasetools pass the APK-name map to GetApexKeys rather
        # than the certificate map. Explicit container overrides work in both.
        args += ["-e", name + "=" + key_map[cert][0]]
        args += ["--extra_apex_payload_key", name + "=" + str(payload_path)]
        expected[name] = {"certificate": key_map[cert][1], "payloadKey": str(payload_path)}
    mixed.require(expected, "empty APK/APEX signing inventory")
    args += avb_arguments(archive, pack, plan, variant, key_dir)
    return args, expected, resolved


def copy_entry(archive, name, destination):
    with archive.open(name) as source, Path(destination).open("wb") as out:
        shutil.copyfileobj(source, out, 8 * 1024 * 1024)


def verify(before, after, expected, run, scratch):
    checked, seen = [], set()
    packages = lambda archive: {n for n in archive.namelist()
                                if n.endswith((".apk", ".apk.gz", ".apex", ".capex"))}
    mixed.require(packages(before) == packages(after), "signing changed package paths")

    def verify_certificate(file, certificate, name):
        output = run("apksigner", "verify", "--verbose", "--print-certs", file)
        actual = re.findall(r"(?:Signer #\d+|V\d+(?:\.\d+)? Signer(?: #\d+)?):? certificate SHA-256 digest: ([0-9a-fA-F]+)", output)
        mixed.require(actual and set(x.lower() for x in actual) == {certificate},
                      "APK/APEX certificate mismatch: " + name)

    for name in after.namelist():
        if not name.endswith((".apk", ".apk.gz", ".apex", ".capex")):
            continue
        package = Path(name).name.removesuffix(".gz").replace(".capex", ".apex")
        mixed.require(package in expected, "unsigned/unregistered package: " + name)
        spec = expected[package]
        seen.add(package)
        if spec["certificate"] is None:
            mixed.require(name in before.namelist() and mixed.digest(before, name) == mixed.digest(after, name),
                          "PRESIGNED package changed: " + name)
            checked.append({"path": name, "presignedUnchanged": True})
            continue
        file = scratch / ("package" + Path(name).suffix)
        copy_entry(after, name, file)
        if name.endswith(".apk.gz"):
            unpacked = scratch / "package.apk"
            with gzip.open(file, "rb") as source, unpacked.open("wb") as out:
                shutil.copyfileobj(source, out)
            file = unpacked
        if name.endswith(".capex"):
            verify_certificate(file, spec["certificate"], name)
            with zipfile.ZipFile(file) as compressed:
                mixed.require("original_apex" in compressed.namelist(), "invalid compressed APEX: " + name)
                copy_entry(compressed, "original_apex", scratch / "package.apex")
            file = scratch / "package.apex"
        verify_certificate(file, spec["certificate"], name)
        if "imeSignerSha256" in spec:
            signers = ime_signer.parse_aapt2_ime_reply_signers(run("aapt2", "dump", "resources", file))
            mixed.require(signers == [spec["imeSignerSha256"]],
                          "TakuAssistant ime_reply_signers must match the release ime key")
        if "payloadKey" in spec:
            with zipfile.ZipFile(file) as apex:
                copy_entry(apex, "apex_payload.img", scratch / "apex_payload.img")
                pubkey = mixed.read_small(apex, "apex_pubkey")
            run("avbtool", "extract_public_key", "--key", spec["payloadKey"],
                "--output", scratch / "apex.avbpubkey")
            mixed.require(pubkey == (scratch / "apex.avbpubkey").read_bytes(), "APEX public key mismatch: " + name)
            run("avbtool", "verify_image", "--image", scratch / "apex_payload.img", "--key", spec["payloadKey"])
        checked.append({"path": name, "certificateSha256": spec["certificate"],
                        "apexPayloadVerified": "payloadKey" in spec})
    # apkcerts.txt describes all buildable modules, including thousands of test
    # APKs that are not installed. The archive path comparison above detects
    # removed packages; every package actually present must have a known key.
    mixed.require(seen, "signed archive contains no packages")
    if "imeSignerSha256" in expected.get("TakuAssistant.apk", {}):
        mixed.require({"TakuAssistant.apk", "TakuInputMethod.apk"} <= seen,
                      "missing signed TakuAssistant or TakuInputMethod")
    return checked
