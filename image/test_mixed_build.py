"""Small target-files fixtures for tokay ownership and metadata checks."""

from contextlib import contextmanager
from io import BytesIO
from pathlib import Path
import shlex
import copy
import json
import hashlib
import shutil
import os
import sys
import struct
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import mixed_build as mixed
import mixed_build_contract as contract
import mixed_build_pipeline as pipeline
import mixed_build_signing as signing

PACK = mixed.load_device("tokay")
DYNAMIC = set(PACK["dynamicPartitions"])
SYSTEM_CHAIN = set(PACK["avb"]["chains"]["vbmeta_system"])
ROOT_CHAIN = set(PACK["avb"]["rootChains"])
ROOT_HASHES = set(PACK["avb"]["rootHashes"])


def descriptor(tag, name, location=0, key=b""):
    name = name.encode()
    size, length_offset = {1: (164, 88), 2: (116, 40), 4: (76, 4)}[tag]
    body = bytearray(size)
    struct.pack_into(">I", body, length_offset, len(name))
    if tag == 4:
        struct.pack_into(">I", body, 0, location)
        struct.pack_into(">I", body, 8, len(key))
    body.extend(name + key)
    body.extend(bytes(-len(body) % 8))
    return struct.pack(">QQ", tag, len(body)) + body


def vbmeta(key, descriptors):
    header = bytearray(256)
    header[:4] = b"AVB0"
    struct.pack_into(">QQI", header, 12, 64, len(key) + len(descriptors), 1)
    struct.pack_into(">QQ", header, 48, 0, 32)
    struct.pack_into(">QQ", header, 64, 0, len(key))
    struct.pack_into(">QQ", header, 96, len(key), len(descriptors))
    return header + bytes(64) + key + descriptors


def fixture():
    locations = dict(boot=2, init_boot=4, vbmeta_system=1, vbmeta_vendor=3)
    keys = {name: name.encode() for name in locations}
    layout = {
        "dynamic_partition_list": " ".join(sorted(DYNAMIC)),
        "use_dynamic_partitions": "true",
        "super_partition_groups": "group",
        "super_group_group_size": "100000",
        "super_partition_size": "100000",
        "super_partition_error_limit": "90000",
    }
    layout["super_group_partition_list"] = layout["dynamic_partition_list"]
    misc = layout | {
        "ab_update": "true", "default_system_dev_certificate": "testkey",
        "avb_enable": "true", "avb_vbmeta_vendor": "vendor",
        "avb_vbmeta_system": " ".join(sorted(SYSTEM_CHAIN)),
        "avb_vbmeta_system_algorithm": "SHA256_RSA4096",
        "vintf_enforce": "true",
        **{p + "_fs_type": "erofs" for p in PACK["systemPartitions"]},
    } | {f"avb_{name}_rollback_index_location": value for name, value in locations.items()}
    ab = DYNAMIC | ROOT_CHAIN | ROOT_HASHES | {"vbmeta"}
    files = {mixed.image_path(part): b"raw image" for part in ab | {"system_other"}}
    root = b"".join(descriptor(4, name, location, keys[name])
                    for name, location in locations.items())
    root += b"".join(descriptor(2, name) for name in sorted(ROOT_HASHES))
    root += descriptor(1, "vendor_dlkm")
    files.update({
        "IMAGES/boot.img": vbmeta(keys["boot"], b""),
        "IMAGES/init_boot.img": vbmeta(keys["init_boot"], b""),
        "IMAGES/vbmeta.img": vbmeta(b"root", root),
        "IMAGES/vbmeta_system.img": vbmeta(keys["vbmeta_system"], b"".join(
            descriptor(1, name) for name in sorted(SYSTEM_CHAIN)
        )),
        "IMAGES/vbmeta_vendor.img": vbmeta(keys["vbmeta_vendor"], descriptor(1, "vendor")),
        "META/ab_partitions.txt": "\n".join(sorted(ab)),
        "META/dynamic_partitions_info.txt": "\n".join(f"{k}={v}" for k, v in layout.items()),
        "META/misc_info.txt": "\n".join(f"{k}={v}" for k, v in misc.items()),
        "SYSTEM/etc/selinux/mapping/202604.cil": b"mapping",
        "SYSTEM_EXT/build.prop": b"ro.product.name=fixture",
        "PRODUCT/build.prop": b"ro.product.name=fixture",
        "VENDOR/etc/selinux/precompiled_sepolicy": b"policy",
        "VENDOR/etc/selinux/plat_sepolicy_vers.txt": b"202604\n",
        "PVMFW/pvmfw": b"firmware",
        "SYSTEM_DLKM/lib/modules/test.ko": b"module",
        "SYSTEM/": b"",
    })
    return files


@contextmanager
def archive(files):
    buffer = BytesIO()
    with zipfile.ZipFile(buffer, "w") as target:
        for name, data in files.items():
            target.writestr(name, data)
    with zipfile.ZipFile(buffer) as target:
        yield target


class MixedBuildTest(unittest.TestCase):
    def verify(self, files):
        with archive(files) as target:
            return mixed.audit(target, PACK)[0]

    def test_release_ime_and_assistant_must_agree(self):
        key_dir_env = signing.signing_keys.load()["productLines"][PACK["productLine"]]["releaseKeyDirEnv"]
        files = {
            "META/apkcerts.txt": 'name="TakuInputMethod.apk" certificate="PRESIGNED"\n'
                                 'name="TakuAssistant.apk" certificate="keys/platform.x509.pem"\n',
            "META/apexkeys.txt": b"", "META/otakeys.txt": b"",
            "META/misc_info.txt": "default_system_dev_certificate=keys/testkey\n",
            "SYSTEM_EXT/app/TakuInputMethod.apk": b"ime",
            "SYSTEM_EXT/priv-app/TakuAssistant.apk": b"assistant",
        }
        plan = {"schema": "taku.mixed-signing/1", "productLine": PACK["productLine"]}
        with tempfile.TemporaryDirectory() as tmp, archive(files) as target, \
                patch.dict(os.environ, {key_dir_env: tmp}), patch.object(signing, "avb_arguments", return_value=[]):
            root = Path(tmp).resolve()
            certs = {}
            for key in signing.signing_keys.load()["releaseKeyNames"]:
                (root / (key + ".pk8")).touch()
                (root / (key + ".x509.pem")).touch()
                certs[key] = hashlib.sha256(key.encode()).hexdigest()

            def fingerprint(path):
                return certs[path.name.split(".")[0]]

            dev = signing.ime_signer.DEVELOPMENT_IME_CERT_SHA256
            with patch.object(signing.signing_keys, "certificate_sha256", side_effect=fingerprint):
                args, expected, _ = signing.prepare(target, PACK, plan, "release")
                self.assertIn("TakuInputMethod.apk=" + str(root / "ime"), args)
                for bad in (dev, certs["platform"], certs["releasekey"]):
                    with patch.dict(certs, ime=bad), self.assertRaises(ValueError):
                        signing.prepare(target, PACK, plan, "release")

            def verify(ime, assistant):
                def run(tool, *args):
                    if tool == "aapt2":
                        return ('resource 0x7f010000 array/ime_reply_signers\n'
                                '  () (array) size=1\n  ["' + assistant + '"]\n')
                    self.assertEqual(tool, "apksigner")
                    signer = ime if args[-1].read_bytes() == b"ime" else certs["platform"]
                    return "Signer #1 certificate SHA-256 digest: " + signer
                return signing.verify(target, target, expected, run, root)

            self.assertEqual(len(verify(certs["ime"], certs["ime"])), 2)
            with self.assertRaisesRegex(ValueError, "certificate mismatch"):
                verify(dev, certs["ime"])
            with self.assertRaisesRegex(ValueError, "ime_reply_signers"):
                verify(certs["ime"], dev)

    def test_valid(self):
        files = fixture()
        report = self.verify(files)
        self.assertEqual(report["members"], len(files) - 1)
        self.assertEqual(report["directories"], 1)
        self.assertEqual(report["expanded_dynamic_bytes"], 54)

    def test_overlap(self):
        real = mixed.manifest
        with patch.object(mixed, "manifest", side_effect=lambda name, pack: real(name, pack) + (
            ["IMAGES/pvmfw.img"] if name == mixed.FRAMEWORK else []
        )):
            with self.assertRaisesRegex(ValueError, "ownership overlap"):
                self.verify(fixture())

    def test_unknown_file_or_directory(self):
        for name in ("META/unknown.txt", "UNKNOWN/"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "unclassified"):
                self.verify(fixture() | {name: b""})

    def test_vendor_partitions_cannot_move_to_framework(self):
        real = mixed.manifest
        for partition in ("pvmfw", "system_dlkm"):
            moved = [mixed.image_path(partition), f"{partition.upper()}/*"]
            with self.subTest(partition=partition), patch.object(
                mixed, "manifest", side_effect=lambda name, pack: (
                    real(name, pack) + moved if name == mixed.FRAMEWORK else
                    [item for item in real(name, pack) if item not in moved]
                )
            ):
                with self.assertRaisesRegex(ValueError, f"{partition} must remain"):
                    self.verify(fixture())

    def test_sparse_expansion_exceeds_threshold(self):
        sparse = struct.pack("<I4H4I", 0xED26FF3A, 1, 0, 28, 12, 4096, 23, 1, 0)
        sparse += struct.pack("<2H2I", 0xCAC3, 0, 23, 12)
        with self.assertRaisesRegex(ValueError, "exceeds error limit"):
            self.verify(fixture() | {"IMAGES/system.img": sparse})

    def test_ab_duplicates(self):
        files = fixture()
        files["META/ab_partitions.txt"] += "\nsystem\n"
        with self.assertRaisesRegex(ValueError, "repeated A/B"):
            self.verify(files)

    def test_missing_sepolicy_mapping(self):
        with self.assertRaisesRegex(ValueError, "SELinux mapping"):
            self.verify(fixture() | {"VENDOR/etc/selinux/plat_sepolicy_vers.txt": b"99.0"})

    def test_incomplete_avb_chain(self):
        image = vbmeta(b"vbmeta_system", b"".join(
            descriptor(1, name) for name in sorted(SYSTEM_CHAIN - {"system_dlkm"})
        ))
        with self.assertRaisesRegex(ValueError, "incomplete AVB chain"):
            self.verify(fixture() | {"IMAGES/vbmeta_system.img": image})

    def test_wrong_avb_chain_key(self):
        image = vbmeta(b"other key", descriptor(1, "vendor"))
        with self.assertRaisesRegex(ValueError, "AVB chain key mismatch"):
            self.verify(fixture() | {"IMAGES/vbmeta_vendor.img": image})

    def test_otatools_command(self):
        args = SimpleNamespace(
            framework=Path("framework input.zip"), vendor=Path("vendor input.zip"),
            otatools=Path("ota tools"),
        )
        output = Path("/tmp/output package.zip")
        command = mixed.merge_command(args, output, PACK)
        self.assertEqual(shlex.split(shlex.join(command)), command)
        self.assertIn("--rebuild-sepolicy", command)
        self.assertEqual(command[:command.index("--rebuild-sepolicy")][1::2], [
            "--framework-target-files", "--vendor-target-files", "--framework-item-list",
            "--vendor-item-list", "--framework-misc-info-keys",
        ])
        self.assertEqual(command[-1], str(output))


def capture_fixture():
    return {"variables": {
        "TARGET_PRODUCT": "taku_framework_arm64", "TARGET_ARCH": "arm64",
        "PLATFORM_SEPOLICY_VERSION": "202604", "BOARD_SEPOLICY_VERS": "202604",
        "TARGET_MAX_PAGE_SIZE_SUPPORTED": "16384",
        "TARGET_NO_BIONIC_PAGE_SIZE_MACRO": "true",
    }}




if __name__ == "__main__":
    unittest.main()
