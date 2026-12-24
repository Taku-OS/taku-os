#!/usr/bin/env python3
"""Device-scoped target-files audits and the Mixed Build release pipeline."""

import argparse
from collections import Counter
from fnmatch import fnmatchcase
import hashlib
import json
import re
from pathlib import Path
import struct
import subprocess
import sys
import zipfile

DEVICES = Path(__file__).resolve().parent / "devices"
FRAMEWORK = "framework-item-list.txt"
VENDOR = "vendor-item-list.txt"
KEYS = "framework-misc-info-keys.txt"
SHARED = {
    "ab_partitions.txt", "apkcerts.txt", "apexkeys.txt", "dynamic_partitions_info.txt",
    "file_contexts.bin", "framework_file_contexts.bin", "vendor_file_contexts.bin",
    "misc_info.txt", "update_engine_config.txt",
}
SHARED = {f"META/{name}" for name in SHARED}
DERIVED = {
    "IMAGES/super_empty.img", "IMAGES/unsparse_super_empty.img", "IMAGES/userdata.img",
    "IMAGES/vbmeta.img", "IMAGES/vbmeta_system.img",
    "META/apex_info.pb", "META/care_map.pb", "META/vbmeta_digest.txt",
    "META/combined_sepolicy", "META/shareduid_violation_modules.json",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load_device(device):
    require(re.fullmatch(r"[a-z0-9][a-z0-9_-]*", device), "invalid device name")
    directory = DEVICES / device / "mixed-build"
    config = json.loads((directory / "device.json").read_text())
    require(config["schema"] == "taku.mixed-device/1", "unsupported device pack")
    config["directory"] = directory
    config["device"] = device
    for key in ("systemPartitions", "dynamicPartitions", "vendorProtectedPartitions"):
        values = config[key]
        require(isinstance(values, list) and (values or key == "vendorProtectedPartitions") and len(set(values)) == len(values)
                and all(re.fullmatch(r"[a-z][a-z0-9_]*", p) for p in values),
                "invalid device partitions: " + key)
    require(set(config["systemPartitions"]) <= set(config["dynamicPartitions"]),
            "system partitions must be dynamic")
    require(isinstance(config["dynamicErrorLimitBytes"], int) and config["dynamicErrorLimitBytes"] > 0,
            "invalid dynamic partition limit")
    return config


def manifest(name, pack):
    lines = (pack["directory"] / name).read_text().splitlines()
    require(all(lines) and len(set(lines)) == len(lines), f"invalid manifest: {name}")
    return lines


def classify(archive, pack, *, complete=True):
    framework, vendor = manifest(FRAMEWORK, pack), manifest(VENDOR, pack)
    owners = {}
    directories = set()
    seen = set()
    for entry in archive.infolist():
        name = entry.filename
        path = name.removesuffix("/")
        require(name not in seen and not set(path.split("/")) & {"", ".", ".."}
                and "\\" not in name, f"duplicate or invalid ZIP member: {name}")
        seen.add(name)
        if entry.is_dir():
            directories.add(path)
            continue
        candidates = [
            side for side, patterns in (("framework", framework), ("vendor", vendor))
            if any(fnmatchcase(name, pattern) for pattern in patterns)
        ]
        if name in DERIVED:
            candidates.append("derived")
        if name in SHARED:
            candidates.append("shared")
        require(candidates, f"unclassified member: {name}")
        require(len(candidates) == 1, f"ownership overlap: {name}")
        owners[name] = candidates[0]
    known_dirs = {"META", "IMAGES"}
    for pattern in framework + vendor:
        if pattern.endswith("/*"):
            known_dirs.add(pattern[:-2])
    for name in owners:
        known_dirs.update(str(parent) for parent in Path(name).parents)
    for name in directories:
        require(name not in owners and (name in known_dirs or any(
            fnmatchcase(name + "/", pattern) for pattern in framework + vendor
        )), f"unclassified directory: {name}")
    for partition in pack["vendorProtectedPartitions"]:
        protected = [f"IMAGES/{partition}.img"] + [
            name for name in owners if name.startswith(partition.upper() + "/")
        ]
        require((not complete or len(protected) > 1) and all(
            owners.get(name) == "vendor" for name in protected if complete or name in owners),
                f"{partition} must remain on the Vendor side")
    return owners, len(directories)


def read_small(archive, name, limit=1024 * 1024):
    require(archive.getinfo(name).file_size <= limit, f"oversized metadata: {name}")
    return archive.read(name)


def properties(archive, name):
    result = {}
    for line in read_small(archive, "META/" + name).decode().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, value = line.split("=", 1)
        require(key and key not in result, f"invalid or repeated key in {name}: {key}")
        result[key] = value
    return result


def image_path(partition):
    return f"IMAGES/{partition}.img"


def expanded_size(archive, partition):
    name = image_path(partition)
    size = archive.getinfo(name).file_size
    with archive.open(name) as stream:
        header = stream.read(28)
    require(size > 0, f"empty image: {name}")
    if header[:4] != bytes.fromhex("3aff26ed"):
        return size
    require(len(header) == 28, f"truncated sparse header: {name}")
    _, major, _, file_header, chunk_header, block_size, blocks, chunks, _ = (
        struct.unpack("<I4H4I", header)
    )
    require(major == 1 and file_header >= 28 and chunk_header >= 12
            and block_size > 0 and block_size % 4 == 0 and blocks > 0
            and 0 < chunks <= (size - file_header) // chunk_header,
            f"invalid sparse header: {name}")
    return block_size * blocks


def _parse_positive_int(raw, label):
    require(raw is not None and re.fullmatch(r"[0-9]+", str(raw).strip()) is not None,
            f"invalid {label}: {raw!r}")
    value = int(str(raw).strip())
    require(value > 0, f"non-positive {label}: {value}")
    return value


def _round_up_alignment(size, alignment):
    if alignment <= 1:
        return size
    return ((size + alignment - 1) // alignment) * alignment


def super_capacity_summary(archive, layout, misc, pack, *, dynamic_sizes=None):
    """Compute factory super capacity matching AOSP check_partition_sizes.py.

    On launch Virtual A/B devices (virtual_ab=true and virtual_ab_retrofit!=true),
    factory OTA allocates space on super for system_other as well as dynamic partitions.
    """
    dynamic = sorted(pack["dynamicPartitions"])
    sizes = dict(dynamic_sizes) if dynamic_sizes is not None else {
        part: expanded_size(archive, part) for part in dynamic
    }
    raw_alignment = layout.get("super_partition_alignment")
    if raw_alignment is None:
        raw_alignment = misc.get("super_partition_alignment")
    alignment = _parse_positive_int(raw_alignment, "super_partition_alignment") if raw_alignment is not None else 1

    virtual_ab = (layout.get("virtual_ab") or misc.get("virtual_ab")) == "true"
    vab_retrofit = (layout.get("virtual_ab_retrofit") or misc.get("virtual_ab_retrofit")) == "true"
    has_system_other = image_path("system_other") in archive.namelist()
    if virtual_ab and not vab_retrofit and misc.get("building_system_other_image") == "true":
        require(has_system_other, "missing IMAGES/system_other.img for Virtual A/B target-files")
    include_system_other = virtual_ab and not vab_retrofit and has_system_other
    factory_parts = list(dynamic)
    if include_system_other:
        sizes["system_other"] = expanded_size(archive, "system_other")
        factory_parts.append("system_other")

    aligned_sizes = {part: _round_up_alignment(sizes[part], alignment) for part in factory_parts}
    aligned_dynamic_total = sum(aligned_sizes[part] for part in dynamic)
    factory_total = sum(aligned_sizes.values())
    error_limit = min(int(layout["super_partition_error_limit"]), pack["dynamicErrorLimitBytes"])
    super_size = int(layout["super_partition_size"])
    return {
        "partitions": factory_parts,
        "expandedBytes": sizes,
        "alignedBytes": aligned_sizes,
        "alignmentBytes": alignment,
        "includesSystemOther": include_system_other,
        "dynamicAlignedBytes": aligned_dynamic_total,
        "factorySuperUsedBytes": factory_total,
        "errorLimitBytes": error_limit,
        "superSizeBytes": super_size,
        "headroomToErrorLimitBytes": error_limit - factory_total,
        "headroomDynamicToErrorLimitBytes": error_limit - aligned_dynamic_total,
        "headroomToSuperBytes": super_size - factory_total,
    }


def dynamic_layout(archive, misc, pack):
    dynamic = set(pack["dynamicPartitions"])
    layout = properties(archive, "dynamic_partitions_info.txt")
    require(layout.get("use_dynamic_partitions") == "true", "dynamic partitions disabled")
    require(set(layout["dynamic_partition_list"].split()) == dynamic,
            "unexpected device dynamic partitions")
    sizes = {part: expanded_size(archive, part) for part in sorted(dynamic)}
    factory = super_capacity_summary(archive, layout, misc, pack, dynamic_sizes=sizes)
    alignment = factory["alignmentBytes"]
    groups = layout["super_partition_groups"].split()
    require(groups and len(set(groups)) == len(groups), "invalid dynamic groups")
    assigned = set()
    for group in groups:
        prefix = f"super_{group}"
        partitions = layout[f"{prefix}_partition_list"].split()
        members = set(partitions)
        require(members and len(members) == len(partitions)
                and members <= dynamic and not members & assigned,
                f"invalid dynamic group membership: {group}")
        group_used = sum(_round_up_alignment(sizes[part], alignment) for part in members)
        require(group_used <= int(layout[f"{prefix}_group_size"]),
                f"expanded images exceed dynamic group size: {group}")
        assigned.update(members)
    require(assigned == dynamic, "dynamic groups omit partitions")
    for key, value in layout.items():
        if key in misc:
            require(misc[key] == value or (
                key.endswith("partition_list") and sorted(misc[key].split()) == sorted(value.split())
            ), f"dynamic metadata disagrees on {key}")
    total = sum(sizes.values())
    limit = factory["errorLimitBytes"]
    super_size = factory["superSizeBytes"]
    aligned_dynamic = factory["dynamicAlignedBytes"]
    require(total <= aligned_dynamic <= limit <= super_size,
            f"expanded dynamic size {total} (aligned {aligned_dynamic}) exceeds error limit {limit} or super capacity")
    factory_total = factory["factorySuperUsedBytes"]
    require(factory_total <= limit <= super_size,
            f"factory super size {factory_total} (partitions={','.join(factory['partitions'])}) "
            f"exceeds error limit {limit} or super capacity {super_size}")
    return {
        key: " ".join(sorted(value.split())) if key.endswith("partition_list") else value
        for key, value in layout.items()
    }, total, limit, factory


def avb_descriptors(archive, partition):
    data = read_small(archive, image_path(partition))
    require(len(data) >= 256 and data[:4] == b"AVB0", f"invalid AVB header: {partition}")
    auth_size, aux_size = struct.unpack_from(">QQ", data, 12)
    algorithm = struct.unpack_from(">I", data, 28)[0]
    key_offset, key_size = struct.unpack_from(">QQ", data, 64)
    offset, length = struct.unpack_from(">QQ", data, 96)
    start = 256 + auth_size
    require(algorithm and auth_size and key_size and start + aux_size <= len(data)
            and key_offset + key_size <= aux_size and offset + length <= aux_size,
            f"invalid AVB metadata bounds: {partition}")
    public_key = data[start + key_offset:start + key_offset + key_size]
    descriptors = {}
    cursor, end = start + offset, start + offset + length
    while cursor < end:
        require(end - cursor >= 16, f"short AVB descriptor: {partition}")
        tag, size = struct.unpack_from(">QQ", data, cursor)
        cursor += 16
        require(size % 8 == 0 and cursor + size <= end, f"invalid AVB descriptor: {partition}")
        body = data[cursor:cursor + size]
        cursor += size
        if tag in (1, 2, 4):
            name_offset, length_offset = {1: (164, 88), 2: (116, 40), 4: (76, 4)}[tag]
            require(len(body) >= name_offset, f"short AVB partition descriptor: {partition}")
            name_size = struct.unpack_from(">I", body, length_offset)[0]
            require(0 < name_size <= len(body) - name_offset,
                    f"invalid AVB partition name: {partition}")
            name = body[name_offset:name_offset + name_size].decode("ascii")
            require((tag, name) not in descriptors, f"repeated AVB descriptor: {name}")
            descriptors[tag, name] = body
    return public_key, descriptors


def check_avb(archive, misc, pack):
    avb = pack["avb"]
    root_chain, root_hashes = set(avb["rootChains"]), set(avb["rootHashes"])
    require(misc["avb_enable"] == "true"
            and all(set(misc["avb_" + name].split()) == set(parts)
                    for name, parts in avb["chains"].items()), "unexpected device AVB metadata")
    _, root = avb_descriptors(archive, "vbmeta")
    require(set(root) == ({(4, part) for part in root_chain}
                         | {(2, part) for part in root_hashes}
                         | {(1, part) for part in avb["rootHashtrees"]}), "incorrect vbmeta root descriptors")
    locations = set()
    for part in root_chain:
        body = root[4, part]
        location, name_size, key_size = struct.unpack_from(">III", body)
        require(location == int(misc[f"avb_{part}_rollback_index_location"])
                and location > 0 and location not in locations
                and 0 < key_size <= len(body) - 76 - name_size,
                f"invalid AVB chain key or rollback location: {part}")
        locations.add(location)
        if part in avb["chains"]:
            key, descriptors = avb_descriptors(archive, part)
            expected = set(avb["chains"][part])
            require(set(descriptors) == {(1, name) for name in expected},
                    f"incomplete AVB chain: {part}")
            require(key == body[76 + name_size:76 + name_size + key_size],
                    f"AVB chain key mismatch: {part}")


def audit(archive, pack):
    owners, directories = classify(archive, pack)
    dynamic = set(pack["dynamicPartitions"])
    root_chain = set(pack["avb"]["rootChains"])
    root_hashes = set(pack["avb"]["rootHashes"])
    misc = properties(archive, "misc_info.txt")
    require(misc["ab_update"] == "true" and misc["default_system_dev_certificate"],
            "missing A/B or system certificate metadata")
    ab = read_small(archive, "META/ab_partitions.txt").decode().split()
    radio = {Path(name).stem for name in owners if name.startswith("RADIO/")
             and name.endswith(".img")}
    expected = dynamic | root_chain | root_hashes | {"vbmeta"}
    require(len(set(ab)) == len(ab) and set(ab) == expected | radio,
            "unexpected or repeated A/B partitions")
    for part in expected:
        require(image_path(part) in owners, f"missing A/B image: {part}")
    for name in manifest(FRAMEWORK, pack) + manifest(VENDOR, pack):
        if name.startswith("IMAGES/"):
            require(name in owners, f"missing required image: {name}")
    version = read_small(archive, "VENDOR/etc/selinux/plat_sepolicy_vers.txt").decode().strip()
    require(version and all(piece.isascii() and piece.isdecimal() for piece in version.split("."))
            and f"SYSTEM/etc/selinux/mapping/{version}.cil" in owners,
            f"missing framework SELinux mapping for vendor policy {version!r}")
    for part in ("SYSTEM_EXT", "PRODUCT"):
        prefix = f"{part}/etc/selinux/mapping/"
        require(not any(name.startswith(prefix) for name in owners)
                or f"{prefix}{version}.cil" in owners,
                f"missing {part} SELinux mapping for vendor policy {version}")
    layout, total, limit, factory = dynamic_layout(archive, misc, pack)
    check_avb(archive, misc, pack)
    return {
        "members": len(owners), "directories": directories, "ownership": dict(Counter(owners.values())),
        "expanded_dynamic_bytes": total, "dynamic_error_limit_bytes": limit,
        "factory_super_used_bytes": factory["factorySuperUsedBytes"],
        "factory_super_partitions": factory["partitions"],
        "factory_super_alignment_bytes": factory["alignmentBytes"],
        "ab_partitions": sorted(ab), "selinux_version": version,
        "avb_images": ["vbmeta", *sorted(pack["avb"]["chains"])],
    }, owners, layout, misc


def digest(archive, name):
    checksum = hashlib.sha256()
    with archive.open(name) as stream:
        for chunk in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            checksum.update(chunk)
    return checksum.digest()


def merge_command(args, output, pack):
    return [
        str(args.otatools.resolve() / "bin" / "merge_target_files"),
        "--framework-target-files", str(args.framework.resolve()),
        "--vendor-target-files", str(args.vendor.resolve()),
        "--framework-item-list", str(pack["directory"] / FRAMEWORK),
        "--vendor-item-list", str(pack["directory"] / VENDOR),
        "--framework-misc-info-keys", str(pack["directory"] / KEYS),
        "--rebuild-sepolicy",
        "--output-target-files", str(output),
    ]


def main():
    # Keep archive auditing usable without Linux host tools or private keys.
    from mixed_build_pipeline import add_commands, execute
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    check = commands.add_parser("audit")
    check.add_argument("--device", required=True)
    check.add_argument("target_files", type=Path)
    add_commands(commands)
    args = parser.parse_args()
    try:
        if args.command == "audit":
            with zipfile.ZipFile(args.target_files) as archive:
                result = audit(archive, load_device(args.device))[0]
        else:
            result = execute(args)
        print(json.dumps(result, indent=2, sort_keys=True))
    except (OSError, ValueError, KeyError, struct.error, zipfile.BadZipFile,
            subprocess.CalledProcessError) as error:
        parser.exit(1, f"mixed build: {error}\n")


if __name__ == "__main__":
    main()
