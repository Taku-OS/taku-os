"""Board contracts captured from a completed, lunch-selected Android build."""

import hashlib
import json
from pathlib import Path
import shlex

import mixed_build as mixed

BUILD_VARS = (
    "TARGET_PRODUCT", "TARGET_ARCH", "PLATFORM_SEPOLICY_VERSION",
    "BOARD_SEPOLICY_VERS", "TARGET_MAX_PAGE_SIZE_SUPPORTED",
    "TARGET_NO_BIONIC_PAGE_SIZE_MACRO",
)
FALLBACK = ("Build device framework target-files with image/core/taku-core.mk and "
            "image/core/integrate.py; do not use a GSI or bypass the contract.")


def sha256(path):
    result = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(8 * 1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def capture(target, variables):
    """Parse soong_ui --dumpvars-mode output without evaluating shell input."""
    values = {}
    for line in Path(variables).read_text().splitlines():
        if not line.strip():
            continue
        fields = shlex.split(line)
        mixed.require(len(fields) == 1 and "=" in fields[0], "invalid build variable line")
        key, value = fields[0].split("=", 1)
        mixed.require(key in BUILD_VARS and key not in values, "unexpected build variable: " + key)
        values[key] = value
    mixed.require(set(values) == set(BUILD_VARS), "missing build variables: " +
                  ", ".join(sorted(set(BUILD_VARS) - set(values))))
    # The build system uses an empty make boolean for false. Record it explicitly.
    if values["TARGET_NO_BIONIC_PAGE_SIZE_MACRO"] == "":
        values["TARGET_NO_BIONIC_PAGE_SIZE_MACRO"] = "false"
    validate_variables(values)
    return {"schema": "taku.mixed-board/1", "targetFilesSha256": sha256(target),
            "buildVariablesSha256": sha256(variables), "variables": values}


def validate_variables(values):
    mixed.require(values["TARGET_PRODUCT"] and values["TARGET_ARCH"] == "arm64",
                  "Mixed Build requires a lunch-selected ARM64 product")
    for name in ("PLATFORM_SEPOLICY_VERSION", "BOARD_SEPOLICY_VERS"):
        mixed.require(values[name] and all(part.isascii() and part.isdecimal()
                      for part in values[name].split(".")), "invalid build variable: " + name)
    mixed.require(values["TARGET_MAX_PAGE_SIZE_SUPPORTED"] in ("4096", "16384", "65536"),
                  "missing/unsupported TARGET_MAX_PAGE_SIZE_SUPPORTED")
    mixed.require(values["TARGET_NO_BIONIC_PAGE_SIZE_MACRO"] in ("true", "false"),
                  "invalid TARGET_NO_BIONIC_PAGE_SIZE_MACRO")


def load_capture(path, target):
    value = json.loads(Path(path).read_text())
    mixed.require(value["schema"] == "taku.mixed-board/1"
                  and value["targetFilesSha256"] == sha256(target),
                  "Board capture is not bound to this target-files archive")
    validate_variables(value["variables"])
    return value


def normalized_layout(archive):
    layout = mixed.properties(archive, "dynamic_partitions_info.txt")
    # ota_from_target_files adds this payload transport option after the build.
    # It is preserved separately when generating the OTA, not partition geometry.
    if "disable_ublk" in layout:
        mixed.require(layout.pop("disable_ublk") in ("true", "false"), "invalid disable_ublk option")
    # common.MergeDynamicPartitionInfoDicts materializes version 2 when either
    # input omits this key. Compare that explicit upstream default, not spelling.
    layout.setdefault("vabc_cow_version", "2")
    mixed.require(layout["vabc_cow_version"] in ("2", "3"), "unsupported VABC COW version")
    mixed.require(layout.get("use_dynamic_partitions") == "true", "dynamic partitions disabled")
    for field in ("dynamic_partition_list", "super_partition_groups", "super_partition_size"):
        mixed.require(layout.get(field), "missing dynamic layout field: " + field)
    for group in layout["super_partition_groups"].split():
        for suffix in ("partition_list", "group_size"):
            mixed.require(layout.get(f"super_{group}_{suffix}"), "incomplete dynamic group: " + group)
    return {key: " ".join(sorted(value.split())) if key.endswith("partition_list")
            or key == "super_partition_groups" else value for key, value in layout.items()}


def check(framework, vendor, framework_capture, vendor_capture, pack):
    """Reject mismatches and unknowns before running any external merge/sign tool."""
    fowners, _ = mixed.classify(framework, pack, complete=False)
    mixed.classify(vendor, pack, complete=False)
    f = mixed.properties(framework, "misc_info.txt")
    v = mixed.properties(vendor, "misc_info.txt")
    variables = [c["variables"] for c in (framework_capture, vendor_capture)]
    for vals in variables:
        validate_variables(vals)

    def same(label, left, right):
        mixed.require(left == right, f"Board contract {label} differs: {left!r} != {right!r}. {FALLBACK}")
        return left

    partitions = pack["systemPartitions"]
    for part in partitions:
        mixed.require(mixed.image_path(part) in fowners and any(
            n.startswith(part.upper() + "/") for n in fowners),
            "Framework must contain separate " + part + " tree and image. " + FALLBACK)
    filesystems = {}
    for part in partitions:
        key = part + "_fs_type"
        mixed.require(f.get(key) in ("ext4", "erofs") and v.get(key) in ("ext4", "erofs"),
                      "missing or unsupported filesystem contract: " + key)
        filesystems[part] = same("filesystem/" + part, f[key], v[key])

    avb_keys = {"avb_enable", "avb_vbmeta_system", "avb_vbmeta_system_algorithm",
                "avb_vbmeta_system_rollback_index_location"}
    avb_keys |= {k for info in (f, v) for k in info if k.startswith("avb_vbmeta_system_")
                 and k != "avb_vbmeta_system_key_path"}
    avb = {}
    for key in sorted(avb_keys):
        mixed.require(key in f and key in v, "missing AVB contract: " + key)
        left, right = f[key], v[key]
        if key == "avb_vbmeta_system":
            left, right = sorted(left.split()), sorted(right.split())
        avb[key] = same("vbmeta_system/" + key, left, right)
    mixed.require(f["avb_enable"] == "true", "AVB must be enabled")
    layout = same("dynamic layout", normalized_layout(framework), normalized_layout(vendor))
    mixed.require(set(layout["dynamic_partition_list"].split()) == set(pack["dynamicPartitions"]),
                  "dynamic partitions do not match the Device Pack")
    # Detect contradictory copies instead of silently trusting one META file.
    for info in (f, v):
        for key, value in layout.items():
            if key in info:
                actual = " ".join(sorted(info[key].split())) if key.endswith("partition_list") or key == "super_partition_groups" else info[key]
                same("dynamic metadata/" + key, value, actual)

    policy = {}
    for key in ("PLATFORM_SEPOLICY_VERSION", "BOARD_SEPOLICY_VERS"):
        policy[key] = same("SELinux/" + key, variables[0][key], variables[1][key])
    version = mixed.read_small(vendor, "VENDOR/etc/selinux/plat_sepolicy_vers.txt").decode().strip()
    same("vendor split mapping", policy["BOARD_SEPOLICY_VERS"], version)
    for part in ("SYSTEM", "SYSTEM_EXT", "PRODUCT"):
        prefix = part + "/etc/selinux/mapping/"
        if part == "SYSTEM" or any(name.startswith(prefix) for name in fowners):
            mixed.require(prefix + version + ".cil" in fowners, "missing SELinux mapping: " + prefix + version)
    pages = {key: same("page size/" + key, variables[0][key], variables[1][key])
             for key in ("TARGET_MAX_PAGE_SIZE_SUPPORTED", "TARGET_NO_BIONIC_PAGE_SIZE_MACRO")}
    mixed.require(int(pages["TARGET_MAX_PAGE_SIZE_SUPPORTED"]) >= 16384,
                  "Framework must support the project's 16 KB baseline")
    return {"filesystems": filesystems, "vbmetaSystem": avb, "dynamicLayout": layout,
            "selinux": policy, "pageSize": pages}
