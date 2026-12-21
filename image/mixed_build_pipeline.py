"""Fail-closed Linux merge, VINTF, signing, AVB and OTA/fastboot delivery."""

from contextlib import contextmanager
import importlib.util
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

import mixed_build as mixed
import mixed_build_contract as contract
import mixed_build_signing as signing

TOOLS = ("merge_target_files", "check_target_files_vintf", "checkvintf",
         "sign_target_files_apks", "avbtool", "apksigner", "ota_from_target_files",
         "img_from_target_files", "check_ota_package_signature")
POLICY_REBUILDS = {
    part + "/etc/selinux/" + name for part in ("VENDOR", "ODM")
    for name in ("precompiled_sepolicy", "precompiled_sepolicy.plat_sepolicy_and_mapping.sha256",
                 "precompiled_sepolicy.system_ext_sepolicy_and_mapping.sha256",
                 "precompiled_sepolicy.product_sepolicy_and_mapping.sha256")
}


def audit_merged(merged, framework, vendor, pack):
    report, owners, layout, misc = mixed.audit(merged, pack)
    mixed.require(contract.normalized_layout(merged) == contract.normalized_layout(vendor), "merged dynamic layout changed")
    expected_ab = mixed.read_small(vendor, "META/ab_partitions.txt").decode().split()
    mixed.require(report["ab_partitions"] == sorted(expected_ab), "merged A/B inventory changed")
    framework_misc = mixed.properties(framework, "misc_info.txt")
    vendor_misc = mixed.properties(vendor, "misc_info.txt")
    keys = set(mixed.manifest(mixed.KEYS, pack))
    for key in set(misc) | set(framework_misc) | set(vendor_misc):
        if key.startswith("avb_"):
            source = framework_misc if key in keys and key in framework_misc else vendor_misc
            mixed.require(misc.get(key) == source.get(key), "merged AVB metadata changed: " + key)
        elif key in keys and key.endswith(("_reserved_size", "_extfs_inode_count")):
            mixed.require(
                misc.get(key) == framework_misc.get(key),
                f"merged framework partition sizing metadata changed or backfilled from vendor: {key} "
                f"(framework={framework_misc.get(key)!r}, merged={misc.get(key)!r})",
            )
    rebuilt = {"IMAGES/vendor.img", "IMAGES/odm.img", "IMAGES/vbmeta_vendor.img"} | POLICY_REBUILDS
    verified = 0
    for source, side in ((framework, "framework"), (vendor, "vendor")):
        original, _ = mixed.classify(source, pack, complete=False)
        for name, owner in original.items():
            if owner != side:
                continue
            mixed.require(owners.get(name) == side, "merged package lost input: " + name)
            if name not in rebuilt:
                # Releasetools sorts this key/value file during merge. Preserve
                # every selected action/value, while allowing only reordering.
                unchanged = (mixed.properties(merged, "postinstall_config.txt") ==
                             mixed.properties(source, "postinstall_config.txt")) if name == "META/postinstall_config.txt" else (
                                 mixed.digest(merged, name) == mixed.digest(source, name))
                mixed.require(unchanged,
                              "frozen input SHA-256 mismatch: " + name)
                verified += 1
    for name, owner in owners.items():
        if owner in ("framework", "vendor") and name not in rebuilt:
            source = framework if owner == "framework" else vendor
            mixed.require(name in source.namelist(), "unexpected merged member: " + name)
    mixed.require(any(name.endswith("/precompiled_sepolicy") for name in owners),
                  "merge did not produce rebuilt SELinux policy")
    report["verifiedInputMembers"] = verified
    return report


class Commands:
    def __init__(self, args, root):
        self.args, self.root, self.records = args, root, []
        self.bin = args.otatools.resolve() / "bin"
        self.env = dict(os.environ)
        search = [str(self.bin)]
        if self.env.get("JAVA_HOME"):
            java_bin = Path(self.env["JAVA_HOME"]) / "bin"
            mixed.require(java_bin.is_absolute() and os.access(java_bin / "java", os.X_OK),
                          "JAVA_HOME must contain an executable bin/java")
            search.append(str(java_bin))
        self.env["PATH"] = os.pathsep.join([*search, os.defpath])
        self.env["TMPDIR"] = str(root / "tmp")
        (root / "tmp").mkdir()
        (root / "logs").mkdir()
        for key in ("PYTHONPATH", "PYTHONHOME", "PYTHONOPTIMIZE", "LD_PRELOAD"):
            self.env.pop(key, None)

    def __call__(self, tool, *args):
        return self.command([str(self.bin / tool), *map(str, args)])

    def command(self, argv):
        log = self.root / "logs" / f"{len(self.records):04d}-{Path(argv[0]).name}.log"
        with log.open("wb") as stream:
            result = subprocess.run(argv, cwd=self.args.source_root, env=self.env,
                                    stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT)
        self.records.append({"tool": Path(argv[0]).name, "argv": argv, "exitCode": result.returncode,
                             "log": str(log.relative_to(self.root)), "logSha256": contract.sha256(log)})
        mixed.require(result.returncode == 0, "gate failed: " + Path(argv[0]).name + "; see " + str(log))
        return log.read_text(errors="replace")


def check_vintf(archive, path, run):
    mixed.require(mixed.properties(archive, "misc_info.txt").get("vintf_enforce") == "true",
                  "VINTF enforcement missing; upstream checker would skip validation")
    output = run("check_target_files_vintf", path)
    mixed.require("skipping" not in output.lower(), "VINTF checker skipped validation")


def signature_module():
    spec = importlib.util.spec_from_file_location("image_signatures", Path(__file__).with_name("verify-signatures.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def verify_avb(signed, vendor, plan, run, root):
    module = signature_module()
    images = root / "images"
    images.mkdir()
    baseline = root / "baseline-images"
    baseline.mkdir()
    for archive, directory in ((signed, images), (vendor, baseline)):
        for name in archive.namelist():
            parts = name.split("/")
            if len(parts) == 2 and parts[0] in ("IMAGES", "RADIO") and name.endswith(".img"):
                path = directory / parts[1]
                if path.exists():
                    mixed.require(contract.sha256(path) == mixed.digest(archive, name).hex(),
                                  "conflicting RADIO/IMAGES member: " + name)
                else:
                    signing.copy_entry(archive, name, path)
    pin = plan["bootloaderPublicKeySha256"]
    mixed.require(re.fullmatch(r"[0-9a-f]{64}", pin), "missing bootloader public key pin")
    nodes, active = {}, set()

    def visit(name, expected_key=None):
        mixed.require(re.fullmatch(r"[a-zA-Z0-9_]+", name) and name not in active, "invalid/cyclic AVB chain")
        active.add(name)
        node = module.avb_node(images / (name + ".img"))
        old = module.avb_node(baseline / (name + ".img"))
        key_hash = hashlib.sha256(node["publicKey"]).hexdigest()
        if expected_key is None:
            mixed.require(key_hash == pin and node["publicKey"] == old["publicKey"],
                          "AVB root does not match the pinned Vendor Base/bootloader trust")
        else:
            mixed.require(node["publicKey"] == expected_key, "AVB child key mismatch: " + name)
        mixed.require(node["flags"] == 0 and node["rollbackIndex"] >= old["rollbackIndex"],
                      "AVB disabled or rollback index decreased: " + name)
        mixed.require(node["rollbackIndexLocation"] == old["rollbackIndexLocation"],
                      "AVB rollback location changed: " + name)
        old_chains = {c["partition"]: c for c in old["chains"]}
        mixed.require(set(old_chains) == {c["partition"] for c in node["chains"]}, "AVB chain layout changed")
        argv = ["verify_image", "--image", images / (name + ".img")]
        for child in node["chains"]:
            part = child["partition"]
            mixed.require(child["rollbackIndexLocation"] == old_chains[part]["rollbackIndexLocation"]
                          and child["flags"] == old_chains[part]["flags"], "AVB chain location/flags changed")
            key_file = images / ("expected-" + part + ".avbpubkey")
            key_file.write_bytes(child["publicKey"])
            argv += ["--expected_chain_partition", f"{part}:{child['rollbackIndexLocation']}:{key_file}"]
            visit(part, child["publicKey"])
        output = run("avbtool", *argv)
        mixed.require("Successfully verified" in output, "avbtool did not confirm verification: " + name)
        nodes[name] = {"publicKeySha256": key_hash, "rollbackIndex": node["rollbackIndex"], "flags": node["flags"]}
        active.remove(name)

    try:
        visit("vbmeta")
    except module.VerificationError as error:
        raise ValueError(str(error)) from error
    return nodes


def verify_frozen_hardware(signed, vendor, pack):
    """Signing may rebuild images, but must never alter firmware or kernel modules."""
    owners, _ = mixed.classify(vendor, pack, complete=False)
    checked = []
    for name, side in owners.items():
        if side != "vendor":
            continue
        if name.startswith(("RADIO/", "PREBUILT_IMAGES/")) or name.endswith(".ko"):
            mixed.require(name in signed.namelist() and mixed.digest(signed, name) == mixed.digest(vendor, name),
                          "signed output changed frozen hardware: " + name)
            checked.append(name)
    return checked


def validate_packages(signed, ota_path, fastboot_path, disable_ublk=False):
    with zipfile.ZipFile(ota_path) as ota:
        meta = dict(line.split("=", 1) for line in mixed.read_small(ota, "META-INF/com/android/metadata").decode().splitlines())
        mixed.require(meta.get("ota-type") == "AB" and not any(k.startswith("pre-build") for k in meta),
                      "expected a full A/B OTA")
        mixed.require({"payload.bin", "payload_properties.txt"} <= set(ota.namelist()), "missing A/B payload")
    ab = mixed.read_small(signed, "META/ab_partitions.txt").decode().split()
    with zipfile.ZipFile(fastboot_path) as fastboot:
        mixed.require(len(fastboot.namelist()) == len(set(fastboot.namelist()))
                      and "android-info.txt" in fastboot.namelist(), "invalid fastboot update package")
        checked = []
        # RADIO firmware is flashed separately by bootloader tooling; img_from_target_files
        # includes the complete OS image set, not a fabricated firmware flash script.
        for part in ab:
            source = mixed.image_path(part)
            if source not in signed.namelist():
                mixed.require("RADIO/" + part + ".img" in signed.namelist(), "missing A/B image: " + part)
                continue
            name = part + ".img"
            mixed.require(name in fastboot.namelist() and mixed.digest(fastboot, name) == mixed.digest(signed, source),
                          "fastboot image missing/different: " + name)
            checked.append(part)
    spec = importlib.util.spec_from_file_location("mixed_payload", Path(__file__).with_name("inspect-ota-payload.py"))
    inspector = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(inspector)
    payload = inspector.inspect(ota_path)
    parts = [part["name"] for part in payload["partitions"]]
    mixed.require(not payload["partialUpdate"] and len(parts) == len(set(parts)) and set(parts) == set(ab),
                  "full OTA payload partition inventory differs from target-files")
    dynamic = mixed.properties(signed, "dynamic_partitions_info.txt")
    mixed.require(payload["snapshotEnabled"] == (dynamic.get("virtual_ab") == "true")
                  and payload["vabcEnabled"] == (dynamic.get("virtual_ab_compression") == "true"),
                  "OTA snapshot mode differs from target-files")
    # delta_generator emits disable_ublk only for VABC. Kernel snapshots do not
    # use either userspace backend (UBLK/dm-user); don't require an inert flag.
    mixed.require(not disable_ublk or not payload["vabcEnabled"] or payload["disableUblk"],
                  "OTA lost Vendor Base disable_ublk compatibility")
    return {"otaType": "AB", "fullOta": True, "verifiedFastbootPartitions": checked,
            "payloadPartitions": parts, "disableUblk": payload["disableUblk"],
            "snapshotEnabled": payload["snapshotEnabled"], "vabcEnabled": payload["vabcEnabled"]}


@contextmanager
def source_directory(path):
    previous = Path.cwd()
    os.chdir(path)
    try:
        yield
    finally:
        os.chdir(previous)


def pipeline(args):
    pack = mixed.load_device(args.device)
    # Resolve before changing cwd to support relative CLI paths without ambiguity.
    for name in ("framework", "vendor", "otatools", "source_root", "framework_contract", "vendor_contract", "signing_plan"):
        setattr(args, name, getattr(args, name).resolve())
    args.output = Path(os.path.abspath(args.output))
    mixed.require(not os.path.lexists(args.output), "output directory already exists")
    fcap, vcap = contract.load_capture(args.framework_contract, args.framework), contract.load_capture(args.vendor_contract, args.vendor)
    plan = json.loads(args.signing_plan.read_text())
    with zipfile.ZipFile(args.framework) as framework, zipfile.ZipFile(args.vendor) as vendor:
        board = contract.check(framework, vendor, fcap, vcap, pack)
        disable_ublk = mixed.properties(vendor, "dynamic_partitions_info.txt").get("disable_ublk") == "true"
        if args.dry_run:
            return {"boardContracts": board, "mergeCommand": mixed.merge_command(args, args.output / "merged.zip", pack),
                    "executed": False, "remainingGates": ["merge/sepolicy", "VINTF", "signing", "AVB", "OTA/fastboot"]}
        mixed.require(sys.platform.startswith("linux"), "merge requires Linux otatools")
        tools = TOOLS + (("aapt2",) if args.signing_variant == "release" else ())
        for name in tools:
            mixed.require(os.access(args.otatools / "bin" / name, os.X_OK), "missing matching otatool: " + name)
        # A sibling staging directory retains failed evidence. Output appears only after all gates pass.
        root = Path(tempfile.mkdtemp(prefix=".mixed-build-", dir=args.output.parent))
        run = Commands(args, root)
        report = {"schema": "taku.mixed-build/1", "device": args.device, "status": "running",
                  "physicalDeviceVerified": False, "boardContracts": board,
                  "frameworkSha256": fcap["targetFilesSha256"], "vendorSha256": vcap["targetFilesSha256"],
                  "signingPlanSha256": contract.sha256(args.signing_plan), "commands": run.records,
                  "toolSha256": {name: contract.sha256(args.otatools / "bin" / name) for name in tools}}
        try:
            merged_path, signed_path = root / "merged.zip", root / "target-files.zip"
            run.command(mixed.merge_command(args, merged_path, pack))
            with zipfile.ZipFile(merged_path) as merged:
                report["merge"] = audit_merged(merged, framework, vendor, pack)
                check_vintf(merged, merged_path, run)
                with source_directory(args.source_root):
                    sign_args, expected, resolution = signing.prepare(merged, pack, plan, args.signing_variant)
                run("sign_target_files_apks", *sign_args, merged_path, signed_path)
                with zipfile.ZipFile(signed_path) as signed:
                    report["signedAudit"] = mixed.audit(signed, pack)[0]
                    mixed.require(report["signedAudit"]["ab_partitions"] == report["merge"]["ab_partitions"],
                                  "signing changed A/B partition inventory")
                    mixed.require(contract.normalized_layout(signed) == board["dynamicLayout"],
                                  "signing changed dynamic layout")
                    report["frozenHardware"] = verify_frozen_hardware(signed, vendor, pack)
                    check_vintf(signed, signed_path, run)
                    report["signing"] = signing.verify(merged, signed, expected, run, root / "tmp")
                    report["avb"] = verify_avb(signed, vendor, plan, run, root)
                    key_dir = Path(resolution["keyDir"])
                    if not key_dir.is_absolute():
                        key_dir = args.source_root / key_dir
                    ota_key = key_dir / ("releasekey" if args.signing_variant == "release" else "testkey")
                    ota, fastboot = root / "full-ota.zip", root / "fastboot.zip"
                    ota_options = ["--disable_ublk"] if disable_ublk else []
                    run("ota_from_target_files", *ota_options, "-k", ota_key, signed_path, ota)
                    run("img_from_target_files", signed_path, fastboot)
                    output = run("check_ota_package_signature", str(ota_key) + ".x509.pem", ota)
                    mixed.require("Whole package signature VERIFIED" in output and "Payload signatures VERIFIED" in output,
                                  "OTA signature checker did not verify both signature layers")
                    report["packages"] = validate_packages(signed, ota, fastboot, disable_ublk)
            mixed.require(contract.sha256(args.framework) == fcap["targetFilesSha256"]
                          and contract.sha256(args.vendor) == vcap["targetFilesSha256"], "input changed while building")
            report["artifacts"] = {name: {"sha256": contract.sha256(root / name), "bytes": (root / name).stat().st_size}
                                   for name in ("target-files.zip", "full-ota.zip", "fastboot.zip")}
            report["status"] = "passed"
            report["signingVariant"] = args.signing_variant
            (root / "report.json").write_text(json.dumps(report, indent=2) + "\n")
            delivery = root / "delivery"
            delivery.mkdir()
            for name in (*report["artifacts"], "report.json"):
                (delivery / name).hardlink_to(root / name)
            shutil.copytree(root / "logs", delivery / "logs")
            # Atomic creation refuses even an empty concurrently-created destination.
            # Only verified artifacts/reports are exposed, never signing scratch files.
            args.output.symlink_to(root.name + "/delivery", target_is_directory=True)
        except Exception as error:
            report["status"], report["error"] = "failed", str(error)
            (root / "report.json").write_text(json.dumps(report, indent=2) + "\n")
            raise ValueError(f"{error}; failed evidence retained at {root}") from error
    return report


def add_commands(commands):
    capture = commands.add_parser("capture-contract", help="bind completed target-files to build-time Board variables")
    capture.add_argument("--target-files", type=Path, required=True)
    capture.add_argument("--build-vars", type=Path, required=True)
    capture.add_argument("--output", type=Path, required=True)
    combine = commands.add_parser("merge")
    combine.add_argument("--device", required=True)
    for name in ("framework", "vendor", "otatools", "source-root", "output", "framework-contract", "vendor-contract", "signing-plan"):
        combine.add_argument("--" + name, type=Path, required=True)
    combine.add_argument("--signing-variant", choices=("dev", "release"), default="release")
    combine.add_argument("--dry-run", action="store_true", help="validate Board contracts only; no signing or delivery")


def execute(args):
    if args.command == "capture-contract":
        result = contract.capture(args.target_files, args.build_vars)
        with args.output.open("x") as stream:
            stream.write(json.dumps(result, indent=2) + "\n")
        return result
    return pipeline(args)
