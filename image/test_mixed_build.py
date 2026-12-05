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


class BoardContractTest(unittest.TestCase):
    def check(self, f=None, v=None, fc=None, vc=None):
        with archive(f or fixture()) as framework, archive(v or fixture()) as vendor:
            return contract.check(framework, vendor, fc or capture_fixture(), vc or capture_fixture(), PACK)

    def test_five_contracts_and_partial_framework(self):
        files = fixture()
        with archive(files) as target:
            owners, _ = mixed.classify(target, PACK)
        framework = {n: b for n, b in files.items() if owners.get(n) in ("framework", "shared")}
        result = self.check(f=framework)
        self.assertEqual(set(result), {"filesystems", "vbmetaSystem", "dynamicLayout", "selinux", "pageSize"})

    def test_each_board_mismatch_rejected(self):
        for old, new, message in (
            ("system_fs_type=erofs", "system_fs_type=ext4", "filesystem"),
            ("avb_vbmeta_system_algorithm=SHA256_RSA4096", "avb_vbmeta_system_algorithm=SHA256_RSA2048", "vbmeta_system"),
        ):
            files = fixture()
            files["META/misc_info.txt"] = files["META/misc_info.txt"].replace(old, new)
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                self.check(f=files)
        files = fixture()
        files["META/dynamic_partitions_info.txt"] = files["META/dynamic_partitions_info.txt"].replace("100000", "200000")
        with self.assertRaisesRegex(ValueError, "dynamic layout"):
            self.check(f=files)
        for key, value, message in (("PLATFORM_SEPOLICY_VERSION", "202704", "SELinux"), ("TARGET_MAX_PAGE_SIZE_SUPPORTED", "4096", "page size")):
            cap = capture_fixture()
            cap["variables"][key] = value
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, message):
                self.check(vc=cap)

    def test_upstream_cow_default_is_equivalent_but_versions_must_match(self):
        files = fixture()
        files["META/dynamic_partitions_info.txt"] += "\nvabc_cow_version=2\n"
        self.assertEqual(self.check(f=files)["dynamicLayout"]["vabc_cow_version"], "2")
        files["META/dynamic_partitions_info.txt"] = files["META/dynamic_partitions_info.txt"].replace(
            "vabc_cow_version=2", "vabc_cow_version=3")
        with self.assertRaisesRegex(ValueError, "dynamic layout"):
            self.check(f=files)

    def test_missing_fs_not_silently_equal(self):
        files = fixture()
        files["META/misc_info.txt"] = files["META/misc_info.txt"].replace("system_fs_type=erofs", "other_fs_type=erofs")
        with self.assertRaisesRegex(ValueError, "missing.*filesystem"):
            self.check(f=files, v=files)

    def test_gsi_is_not_framework(self):
        files = fixture()
        del files["IMAGES/product.img"]
        with self.assertRaisesRegex(ValueError, "separate product"):
            self.check(f=files)

    def test_mapping_and_page_unknown_rejected(self):
        files = fixture()
        files["VENDOR/etc/selinux/plat_sepolicy_vers.txt"] = "202504"
        with self.assertRaisesRegex(ValueError, "split mapping"):
            self.check(v=files)
        cap = capture_fixture()
        cap["variables"]["TARGET_MAX_PAGE_SIZE_SUPPORTED"] = ""
        with self.assertRaisesRegex(ValueError, "TARGET_MAX_PAGE"):
            self.check(fc=cap)

    def test_capture_binds_exact_archive_without_shell_evaluation(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            target, variables = root / "target.zip", root / "vars.txt"
            target.write_bytes(b"archive")
            variables.write_text("\n".join(f"{k}='{v}'" for k, v in capture_fixture()["variables"].items()))
            result = contract.capture(target, variables)
            path = root / "contract.json"
            path.write_text(json.dumps(result))
            self.assertEqual(contract.load_capture(path, target), result)
            target.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "not bound"):
                contract.load_capture(path, target)
            variables.write_text("TARGET_PRODUCT='x'; touch injected")
            with self.assertRaisesRegex(ValueError, "variable"):
                contract.capture(target, variables)

    def test_second_device_uses_its_own_pack(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp) / "sample" / "mixed-build"
            shutil.copytree(PACK["directory"], directory)
            config = json.loads((directory / "device.json").read_text())
            config["productLine"] = "sample"
            config["dynamicErrorLimitBytes"] = 1
            (directory / "device.json").write_text(json.dumps(config))
            with patch.object(mixed, "DEVICES", Path(temp)):
                pack = mixed.load_device("sample")
                with archive(fixture()) as target, self.assertRaisesRegex(ValueError, "exceeds error limit"):
                    mixed.audit(target, pack)
                with self.assertRaisesRegex(ValueError, "invalid device"):
                    mixed.load_device("../tokay")


class PipelineTest(unittest.TestCase):
    def test_merge_preserves_inputs_except_rebuilt_policy(self):
        files = fixture()
        rebuilt = files | {"VENDOR/etc/selinux/precompiled_sepolicy": b"new policy", "IMAGES/vendor.img": b"new image"}
        with archive(files) as source, archive(rebuilt) as merged:
            self.assertGreater(pipeline.audit_merged(merged, source, source, PACK)["verifiedInputMembers"], 0)
        for name in ("IMAGES/pvmfw.img", "SYSTEM_DLKM/lib/modules/test.ko", "SYSTEM_EXT/build.prop"):
            with self.subTest(name=name), archive(files) as source, archive(rebuilt | {name: b"changed"}) as merged:
                with self.assertRaisesRegex(ValueError, "frozen input SHA-256 mismatch"):
                    pipeline.audit_merged(merged, source, source, PACK)

    def test_vintf_skip_is_failure(self):
        files = fixture()
        files["META/misc_info.txt"] = files["META/misc_info.txt"].replace("vintf_enforce=true", "vintf_enforce=false")
        with archive(files) as target, self.assertRaisesRegex(ValueError, "would skip"):
            pipeline.check_vintf(target, "archive.zip", lambda *args: "")
        with archive(fixture()) as target, self.assertRaisesRegex(ValueError, "skipped"):
            pipeline.check_vintf(target, "archive.zip", lambda *args: "Skipping checks")

    def test_merge_can_sort_postinstall_but_not_change_actions(self):
        files = fixture() | {"META/postinstall_config.txt": "RUN_POSTINSTALL_system=true\nPOSTINSTALL_PATH_system=bin/install\n"}
        reordered = "POSTINSTALL_PATH_system=bin/install\nRUN_POSTINSTALL_system=true\n"
        with archive(files) as source, archive(files | {"META/postinstall_config.txt": reordered}) as merged:
            pipeline.audit_merged(merged, source, source, PACK)
        with archive(files) as source, archive(files | {"META/postinstall_config.txt": reordered.replace("bin/install", "bin/other")}) as merged:
            with self.assertRaisesRegex(ValueError, "postinstall_config"):
                pipeline.audit_merged(merged, source, source, PACK)

    def test_presigned_bytes_and_certificate_mismatch(self):
        before = {"VENDOR/app/Sample.apk": b"presigned"}
        with tempfile.TemporaryDirectory() as temp, archive(before) as original:
            expected = {"Sample.apk": {"certificate": None}}
            with archive(before | {"VENDOR/app/Sample.apk": b"different"}) as changed:
                with self.assertRaisesRegex(ValueError, "PRESIGNED.*changed"):
                    signing.verify(original, changed, expected, lambda *a: "", Path(temp))
            expected = {"Sample.apk": {"certificate": "a" * 64}}
            with archive(before) as changed:
                with self.assertRaisesRegex(ValueError, "certificate mismatch"):
                    signing.verify(original, changed, expected, lambda *a: "Signer #1 certificate SHA-256 digest: " + "b" * 64, Path(temp))
                verified = signing.verify(original, changed, expected,
                    lambda *a: "V3.0 Signer: certificate SHA-256 digest: " + "a" * 64, Path(temp))
                self.assertEqual(verified[0]["certificateSha256"], "a" * 64)

    def test_unknown_signing_records_rejected(self):
        files = {"META/apkcerts.txt": 'name="a.apk" certificate="a" private_key="a"\nname="a.apk" certificate="b" private_key="b"'}
        with archive(files) as target, self.assertRaisesRegex(ValueError, "duplicate signing"):
            signing.records(target, "apkcerts.txt")

    def test_buildable_inventory_is_not_installed_inventory(self):
        files = {"SYSTEM/app/Installed.apk": b"presigned"}
        expected = {"Installed.apk": {"certificate": None},
                    "UninstalledTest.apk": {"certificate": "a" * 64}}
        with tempfile.TemporaryDirectory() as temp, archive(files) as before, archive(files) as after:
            checked = signing.verify(before, after, expected, lambda *a: "", Path(temp))
            self.assertEqual([r["path"] for r in checked], list(files))
            with self.assertRaisesRegex(ValueError, "unregistered"):
                signing.verify(before, after, {"UninstalledTest.apk": expected["UninstalledTest.apk"]},
                               lambda *a: "", Path(temp))

    def test_commands_find_java_from_explicit_java_home(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            java = root / "jdk/bin/java"
            java.parent.mkdir(parents=True)
            java.write_text('#!/bin/sh\nprintf "selected-java\\n"\n')
            java.chmod(0o755)
            args = SimpleNamespace(otatools=root, source_root=root)
            with patch.dict(os.environ, {"JAVA_HOME": str(root / "jdk")}):
                run = pipeline.Commands(args, root)
                self.assertEqual(run.command(["java", "-version"]), "selected-java\n")

    def test_same_apk_can_be_installed_in_multiple_partitions(self):
        record = 'name="Gms.apk" certificate="PRESIGNED" private_key=""'
        files = {"META/apkcerts.txt": record + ' partition="system"\n' + record + ' partition="product"'}
        with archive(files) as target:
            self.assertEqual(set(signing.records(target, "apkcerts.txt")), {"Gms.apk"})
        original = {"SYSTEM/app/Gms.apk": b"apk", "PRODUCT/app/Gms.apk": b"apk"}
        with tempfile.TemporaryDirectory() as temp, archive(original) as before, archive({"SYSTEM/app/Gms.apk": b"apk"}) as after:
            with self.assertRaisesRegex(ValueError, "changed package paths"):
                signing.verify(before, after, {"Gms.apk": {"certificate": None}}, lambda *a: "", Path(temp))

    def test_product_signing_maps_both_partition_keys_and_apex_payload(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name in ("platform.x509.pem", "platform.pk8", "media.x509.pem", "media.pk8", "apex.pem", "avb.pem"):
                (root / name).write_text("fixture, not a private key")
            files = {
                "META/apkcerts.txt": '\n'.join([
                    'name="TakuAssistant.apk" certificate="system/keys/platform.x509.pem" private_key="system/keys/platform.pk8"',
                    'name="VendorApp.apk" certificate="vendor/keys/platform.x509.pem" private_key="vendor/keys/platform.pk8"',
                    'name="TakuAgent.apk" certificate="PRESIGNED" private_key=""',
                    'name="TakuInputMethod.apk" certificate="PRESIGNED" private_key=""',
                ]),
                "META/apexkeys.txt": 'name="a.apex" private_key="source.pem" container_certificate="vendor/keys/platform.x509.pem"',
                "META/otakeys.txt": 'system/keys/platform.x509.pem',
                "META/misc_info.txt": 'default_system_dev_certificate=system/keys/platform\nextra_recovery_keys=extra/ota\n' + '\n'.join(
                    f"avb_{part}_algorithm=SHA256_RSA2048" for part in {"vbmeta", *PACK["avb"]["rootChains"]}),
            }
            plan = {"schema": "taku.mixed-signing/1", "productLine": "tokay", "apexPayloadKeys": {"a.apex": "apex.pem"},
                    "keyMappings": {"extra/ota": "platform"},
                    "avbKeys": {p: {"key": "avb.pem", "algorithm": "SHA256_RSA2048"}
                                for p in {"vbmeta", *PACK["avb"]["rootChains"]}}}
            resolution = {"keyDir": str(root), "platformCertificateSha256": "a" * 64}
            with patch.object(signing.signing_keys, "resolve", return_value=resolution), patch.object(
                signing.signing_keys, "certificate_sha256", side_effect=lambda p: "a" * 64 if Path(p).name == "platform.x509.pem" else "b" * 64
            ), archive(files) as target:
                args, expected, _ = signing.prepare(target, PACK, plan, "release")
                self.assertIn("system/keys/platform=" + str(root / "platform"), args)
                self.assertIn("vendor/keys/platform=" + str(root / "platform"), args)
                self.assertIn("extra/ota=" + str(root / "platform"), args)
                self.assertIn("TakuAgent.apk=" + str(root / "platform"), args)
                self.assertIn("a.apex=" + str(root / "apex.pem"), args)
                self.assertIn("a.apex=" + str(root / "platform"), args)
                self.assertIn("--avb_vbmeta_key", args)
                self.assertIn(str(root / "avb.pem"), args)
                self.assertEqual(expected["TakuAssistant.apk"], expected["VendorApp.apk"])
                self.assertEqual(expected["TakuAgent.apk"]["certificate"], "a" * 64)
                self.assertIsNone(expected["TakuInputMethod.apk"]["certificate"])
                with self.assertRaisesRegex(ValueError, "unmapped APEX"):
                    signing.prepare(target, PACK, plan | {"apexPayloadKeys": {}}, "release")
                with self.assertRaisesRegex(ValueError, "platform mapping crosses"):
                    signing.prepare(target, PACK, plan | {"keyMappings": plan["keyMappings"] | {"system/keys/platform": "media"}}, "release")
                with self.assertRaisesRegex(ValueError, "wrong signing product"):
                    signing.prepare(target, PACK, plan | {"productLine": "mt6897"}, "release")
                with self.assertRaisesRegex(ValueError, "unmapped AVB"):
                    signing.prepare(target, PACK, plan | {"avbKeys": {}}, "release")
                wrong = plan["avbKeys"] | {"vbmeta": {"key": "avb.pem", "algorithm": "NONE"}}
                with self.assertRaisesRegex(ValueError, "invalid AVB signing algorithm"):
                    signing.prepare(target, PACK, plan | {"avbKeys": wrong}, "release")
                outside = plan["avbKeys"] | {"vbmeta": {"key": "../outside.pem", "algorithm": "SHA256_RSA2048"}}
                with self.assertRaisesRegex(ValueError, "missing product-line signing key"):
                    signing.prepare(target, PACK, plan | {"avbKeys": outside}, "release")

    def test_post_sign_hardware_cannot_change(self):
        with archive(fixture()) as original, archive(fixture() | {"SYSTEM_DLKM/lib/modules/test.ko": b"changed"}) as signed:
            with self.assertRaisesRegex(ValueError, "changed frozen hardware"):
                pipeline.verify_frozen_hardware(signed, original, PACK)

    def test_gate_failure_never_publishes_and_retains_log(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "input.zip"
            with archive(fixture()) as target:
                source.write_bytes(target.fp.getvalue())
            cap = capture_fixture() | {"schema": "taku.mixed-board/1", "targetFilesSha256": contract.sha256(source)}
            (root / "contract.json").write_text(json.dumps(cap))
            (root / "sign.json").write_text("{}")
            (root / "bin").mkdir()
            for tool in pipeline.TOOLS:
                file = root / "bin" / tool
                file.write_text("#!/bin/sh\necho deliberate-tool-failure\nexit 8\n")
                file.chmod(0o700)
            args = SimpleNamespace(device="tokay", framework=source, vendor=source, otatools=root,
                                   source_root=root, output=root / "delivery", framework_contract=root / "contract.json",
                                   vendor_contract=root / "contract.json", signing_plan=root / "sign.json", dry_run=False)
            with self.assertRaisesRegex(ValueError, "failed evidence retained"):
                pipeline.pipeline(args)
            self.assertFalse(args.output.exists())
            reports = list(root.glob(".mixed-build-*/report.json"))
            self.assertEqual(len(reports), 1)
            result = json.loads(reports[0].read_text())
            self.assertEqual(result["status"], "failed")
            self.assertEqual(len(result["commands"]), 1)
            self.assertEqual(result["commands"][0]["exitCode"], 8)

    def run_fake_pipeline(self, root, failure=None, disable_ublk=False, vabc=False):
        source = root / "input.zip"
        files = fixture() | {"SYSTEM/app/Presigned.apk": b"presigned apk"}
        files["META/dynamic_partitions_info.txt"] += "\nvirtual_ab=true"
        if vabc:
            files["META/dynamic_partitions_info.txt"] += "\nvirtual_ab_compression=true"
        if disable_ublk:
            files["META/dynamic_partitions_info.txt"] += "\ndisable_ublk=true"
        with archive(files) as target:
            source.write_bytes(target.fp.getvalue())
        cap = capture_fixture() | {"schema": "taku.mixed-board/1", "targetFilesSha256": contract.sha256(source)}
        (root / "contract.json").write_text(json.dumps(cap))
        (root / "sign.json").write_text(json.dumps({"bootloaderPublicKeySha256": hashlib.sha256(b"root").hexdigest()}))
        (root / "bin").mkdir()
        script = '''import os,sys,shutil,zipfile,struct
from pathlib import Path
tool=Path(sys.argv[0]).name
if tool == os.environ.get('FAKE_FAIL_TOOL'): sys.exit(17)
if tool == 'merge_target_files':
    shutil.copyfile(sys.argv[sys.argv.index('--framework-target-files')+1], sys.argv[-1])
elif tool == 'sign_target_files_apks': shutil.copyfile(sys.argv[-2], sys.argv[-1])
elif tool == 'ota_from_target_files':
    with zipfile.ZipFile(sys.argv[-2]) as src:
        names = src.read('META/ab_partitions.txt').split()
        dynamic = dict(line.split('=',1) for line in src.read('META/dynamic_partitions_info.txt').decode().splitlines() if '=' in line)
    if os.environ.get('FAKE_FAIL_TOOL') == 'incomplete_payload': names = names[:-1]
    body = b''.join(bytes([106,len(n)+2,10,len(n)])+n for n in names)
    metadata = bytes([16,1])
    if dynamic.get('virtual_ab_compression') == 'true' and os.environ.get('FAKE_FAIL_TOOL') != 'lost_vabc':
        metadata += bytes([24,1])
        if '--disable_ublk' in sys.argv and os.environ.get('FAKE_FAIL_TOOL') != 'lost_ublk': metadata += bytes([64,1])
    body += bytes([122,len(metadata)]) + metadata
    with zipfile.ZipFile(sys.argv[-1],'w') as z:
        z.writestr('META-INF/com/android/metadata','ota-type=AB\\n')
        z.writestr('payload.bin',b'CrAU'+struct.pack('>QQI',2,len(body),0)+body)
        z.writestr('payload_properties.txt','fake')
elif tool == 'img_from_target_files':
    with zipfile.ZipFile(sys.argv[-2]) as src, zipfile.ZipFile(sys.argv[-1],'w') as z:
        z.writestr('android-info.txt','require board=tokay')
        for n in src.namelist():
            if n.startswith('IMAGES/') and n.endswith('.img'): z.writestr(Path(n).name,src.read(n))
elif tool == 'check_ota_package_signature':
    print('Whole package signature VERIFIED\\nPayload signatures VERIFIED')
elif tool == 'avbtool': print('Successfully verified')
else: print('COMPATIBLE')
'''
        for tool in pipeline.TOOLS:
            path = root / "bin" / tool
            path.write_text("#!" + sys.executable + "\n" + script)
            path.chmod(0o700)
        args = SimpleNamespace(device="tokay", framework=source, vendor=source, otatools=root,
                               source_root=root, output=root / "delivery", framework_contract=root / "contract.json",
                               vendor_contract=root / "contract.json", signing_plan=root / "sign.json",
                               dry_run=False, signing_variant="dev")
        with patch.object(signing, "prepare", return_value=([], {"Presigned.apk": {"certificate": None}}, {"keyDir": str(root)})), patch.dict(
            os.environ, {"FAKE_FAIL_TOOL": failure or ""}
        ):
            return pipeline.pipeline(args)

    def test_pipeline_gate_order_and_atomic_delivery(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            result = self.run_fake_pipeline(root)
            self.assertEqual(result["status"], "passed")
            self.assertFalse(result["physicalDeviceVerified"])
            names = [r["tool"] for r in result["commands"]]
            self.assertEqual(names[:4], ["merge_target_files", "check_target_files_vintf",
                                        "sign_target_files_apks", "check_target_files_vintf"])
            self.assertEqual(names[-3:], ["ota_from_target_files", "img_from_target_files", "check_ota_package_signature"])
            output = root / "delivery"
            self.assertTrue(output.is_symlink())
            self.assertEqual({p.name for p in output.iterdir()},
                             {"target-files.zip", "full-ota.zip", "fastboot.zip", "report.json", "logs"})
            for name, receipt in result["artifacts"].items():
                self.assertEqual(contract.sha256(output / name), receipt["sha256"])

    def test_each_external_gate_stops_delivery(self):
        for tool in ("check_target_files_vintf", "sign_target_files_apks", "avbtool",
                     "ota_from_target_files", "img_from_target_files", "check_ota_package_signature"):
            with self.subTest(tool=tool), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                with self.assertRaisesRegex(ValueError, "gate failed: " + tool):
                    self.run_fake_pipeline(root, tool)
                self.assertFalse((root / "delivery").exists())
                result = json.loads(next(root.glob(".mixed-build-*/report.json")).read_text())
                self.assertEqual(result["commands"][-1]["exitCode"], 17)
                self.assertEqual(result["status"], "failed")

    def test_ota_compatibility_option_is_separate_from_partition_geometry(self):
        original = fixture()
        adjusted = original | {"META/dynamic_partitions_info.txt": original["META/dynamic_partitions_info.txt"] + "\ndisable_ublk=true"}
        with archive(original) as framework, archive(adjusted) as vendor:
            self.assertEqual(contract.normalized_layout(framework), contract.normalized_layout(vendor))
        with tempfile.TemporaryDirectory() as temp:
            result = self.run_fake_pipeline(Path(temp), disable_ublk=True, vabc=True)
            self.assertTrue(result["packages"]["disableUblk"])
        with tempfile.TemporaryDirectory() as temp:
            result = self.run_fake_pipeline(Path(temp), disable_ublk=True)
            self.assertTrue(result["packages"]["snapshotEnabled"])
            self.assertFalse(result["packages"]["vabcEnabled"])
            self.assertFalse(result["packages"]["disableUblk"])
        with tempfile.TemporaryDirectory() as temp, self.assertRaisesRegex(ValueError, "payload partition inventory"):
            self.run_fake_pipeline(Path(temp), failure="incomplete_payload")

    def test_vabc_requires_ublk_flag_and_cannot_be_silently_disabled(self):
        for failure, message in (("lost_ublk", "disable_ublk compatibility"), ("lost_vabc", "snapshot mode")):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as temp:
                with self.assertRaisesRegex(ValueError, message):
                    self.run_fake_pipeline(Path(temp), failure=failure, disable_ublk=True, vabc=True)
                self.assertFalse((Path(temp) / "delivery").exists())

    def test_wrong_avb_root_pin_rejected_before_crypto(self):
        files = fixture()
        with tempfile.TemporaryDirectory() as temp, archive(files) as signed, archive(files) as vendor:
            with self.assertRaisesRegex(ValueError, "root.*pinned"):
                pipeline.verify_avb(signed, vendor, {"bootloaderPublicKeySha256": "0" * 64},
                                    lambda *args: self.fail("must not invoke crypto for untrusted root"), Path(temp))

    def test_missing_fastboot_partition_is_not_delivery(self):
        with tempfile.TemporaryDirectory() as temp, archive(fixture()) as signed:
            root = Path(temp)
            with zipfile.ZipFile(root / "ota.zip", "w") as ota:
                ota.writestr("META-INF/com/android/metadata", "ota-type=AB\n")
                ota.writestr("payload.bin", b"payload")
                ota.writestr("payload_properties.txt", "")
            with zipfile.ZipFile(root / "fastboot.zip", "w") as img:
                img.writestr("android-info.txt", "require board=tokay")
            with self.assertRaisesRegex(ValueError, "fastboot image missing"):
                pipeline.validate_packages(signed, root / "ota.zip", root / "fastboot.zip")


if __name__ == "__main__":
    unittest.main()
