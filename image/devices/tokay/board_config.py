#!/usr/bin/env python3
"""Manage Pixel 9 (tokay) board and product configuration settings and gates.

Partition reservation (tokay/BoardConfig.mk): LineageOS's BoardConfigReservedSize.mk
adds 1,313 MiB of empty reserved blocks across product (1,133 MiB), system (90 MiB),
and system_ext (90 MiB) unless WITHOUT_RESERVED_SIZE or WITH_GMS is true. Taku OS
bundles MindTheGapps at build time and ships AVB-verified partitions, so
recovery-sideload GApps padding is dead space that pushes tokay past
BOARD_SUPER_PARTITION_SIZE.

Recovery trust (lineage_tokay.mk): vendor/lineage/config/common.mk adds Lineage's
public key to PRODUCT_EXTRA_RECOVERY_KEYS. Release signing trusts only releasekey,
and sign_target_files_apks maps every extra recovery key onto it, which writes
releasekey.x509.pem twice into the vendor_boot recovery otacerts.zip; recovery's
libziparchive then rejects the store (kDuplicateEntry) and sideload fails to load
keys. PRODUCT_EXTRA_RECOVERY_KEYS is an inheritable product list, so only an
assignment in the top product node after its last inherit-product clears it
(``:=`` drops the inherit markers) while every other inherited value stays.
Recovery trust stays local to the Pixel product. Core edits only the statistics overlay in vendor/lineage.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

TARGET_REL = Path("device/google/caimito/tokay/BoardConfig.mk")
ANCHOR = "include $(DEVICE_PATH)/BoardConfigCommon.mk"
BLOCK_BEGIN = "# BEGIN Taku tokay board config (image/devices/tokay/board_config.py; do not edit)"
BLOCK_END = "# END Taku tokay board config"
WITHOUT_RESERVED_LINE = "WITHOUT_RESERVED_SIZE := true"

PRODUCT_REL = Path("device/google/caimito/lineage_tokay.mk")
PRODUCT_BLOCK_BEGIN = "# BEGIN Taku tokay recovery trust (image/devices/tokay/board_config.py; do not edit)"
PRODUCT_BLOCK_END = "# END Taku tokay recovery trust"
CLEAR_RECOVERY_KEYS_LINE = "PRODUCT_EXTRA_RECOVERY_KEYS :="
EXTRA_TRUST_KEY_BUILD_VARS = ("PRODUCT_EXTRA_RECOVERY_KEYS", "PRODUCT_EXTRA_OTA_KEYS")
_INHERIT_RE = re.compile(r"^[ \t]*\$\(call\s+inherit-product(?:-if-exists)?\s*,", re.MULTILINE)
_EXTRA_TRUST_KEY_RE = re.compile(
    r"^[ \t]*(?:export\s+|override\s+)?(?:PRODUCT_EXTRA_RECOVERY_KEYS|PRODUCT_EXTRA_OTA_KEYS)\s*(?:[:?+!]{0,2}=)",
    re.MULTILINE,
)

EXPECTED_SUPER_SIZE = 8531214336
EXPECTED_SUPER_ERROR_LIMIT = 8006926336
FORBIDDEN_RESERVED_BUILD_VARS = (
    "BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE",
    "BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE",
    "BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE",
)
FORBIDDEN_MISC_RESERVED_KEYS = (
    "product_reserved_size",
    "system_reserved_size",
    "system_ext_reserved_size",
)
_CONFLICT_RE = re.compile(
    r"^\s*(?:export\s+|override\s+)?(?:"
    r"WITHOUT_RESERVED_SIZE|"
    r"BOARD_(?:PRODUCT|SYSTEM|SYSTEM_EXT)IMAGE_PARTITION_RESERVED_SIZE"
    r")\s*(?:[:?+!]{0,2}=)",
    re.MULTILINE,
)


def managed_block() -> str:
    return "\n".join((
        BLOCK_BEGIN,
        "# Taku OS bundles MindTheGapps at build time with AVB-verified partitions;",
        "# skip LineageOS recovery-sideload GApps empty partition padding (1,313 MiB).",
        WITHOUT_RESERVED_LINE,
        BLOCK_END,
    )) + "\n"


def _anchor_line_indices(lines: list[str]) -> list[int]:
    return [idx for idx, line in enumerate(lines) if line.strip() == ANCHOR]


def _strip_existing_block(text: str, begin: str = BLOCK_BEGIN, end_marker: str = BLOCK_END,
                          where: str = "Taku tokay board config block in BoardConfig.mk") -> tuple[str, bool]:
    begins = text.count(begin)
    ends = text.count(end_marker)
    if begins != ends or begins > 1:
        raise ValueError(f"Malformed {where}")
    if begins == 0:
        return text, False
    start = text.index(begin)
    end = text.index(end_marker, start) + len(end_marker)
    after = text[end:]
    if after.startswith("\n"):
        after = after[1:]
    before = text[:start]
    if before.endswith("\n\n") and after.startswith("\n"):
        after = after[1:]
    return before + after, True


def apply_board_config(text: str) -> str:
    """Return tokay/BoardConfig.mk with WITHOUT_RESERVED_SIZE := true before BoardConfigCommon.mk."""
    cleaned, _ = _strip_existing_block(text)
    conflict = _CONFLICT_RE.search(cleaned)
    if conflict:
        raise ValueError(f"Conflicting reserved-size assignment in BoardConfig.mk: {conflict.group(0).strip()!r}")
    lines = cleaned.splitlines(keepends=True)
    anchors = _anchor_line_indices(lines)
    if len(anchors) != 1:
        raise ValueError(f"Expected exactly 1 anchor {ANCHOR!r} in BoardConfig.mk, found {len(anchors)}")
    idx = anchors[0]
    prefix = "".join(lines[:idx])
    suffix = "".join(lines[idx:])
    if prefix and not prefix.endswith("\n"):
        prefix += "\n"
    if prefix and not prefix.endswith("\n\n"):
        prefix += "\n"
    return prefix + managed_block() + "\n" + suffix


def verify_board_config(text: str) -> None:
    """Read-only verification that tokay/BoardConfig.mk carries the exact managed block before the anchor."""
    begins = text.count(BLOCK_BEGIN)
    ends = text.count(BLOCK_END)
    if begins != 1 or ends != 1:
        raise ValueError(f"Missing or duplicate Taku tokay board config block in BoardConfig.mk (begins={begins}, ends={ends})")
    start = text.index(BLOCK_BEGIN)
    end = text.index(BLOCK_END, start) + len(BLOCK_END)
    block = text[start:end]
    expected_block = managed_block().rstrip("\n")
    if block != expected_block:
        raise ValueError("Taku tokay board config block differs from expected managed block")
    cleaned, _ = _strip_existing_block(text)
    conflict = _CONFLICT_RE.search(cleaned)
    if conflict:
        raise ValueError(f"Conflicting reserved-size assignment in BoardConfig.mk: {conflict.group(0).strip()!r}")
    anchors = _anchor_line_indices(text.splitlines(keepends=True))
    if len(anchors) != 1:
        raise ValueError(f"Expected exactly 1 anchor {ANCHOR!r} in BoardConfig.mk, found {len(anchors)}")
    anchor_pos = text.index(ANCHOR)
    if end > anchor_pos:
        raise ValueError("Taku tokay board config block must appear before BoardConfigCommon.mk include")


def managed_product_block() -> str:
    return "\n".join((
        PRODUCT_BLOCK_BEGIN,
        "# Release signing trusts only releasekey; an inherited extra recovery key is mapped",
        "# onto it twice and recovery rejects the duplicate otacerts.zip entry. Must stay",
        "# after the last inherit-product.",
        CLEAR_RECOVERY_KEYS_LINE,
        PRODUCT_BLOCK_END,
    )) + "\n"


def _strip_product_block(text: str) -> str:
    cleaned, _ = _strip_existing_block(text, PRODUCT_BLOCK_BEGIN, PRODUCT_BLOCK_END,
                                       "Taku tokay recovery trust block in lineage_tokay.mk")
    conflict = _EXTRA_TRUST_KEY_RE.search(cleaned)
    if conflict:
        raise ValueError(f"Conflicting extra trust key assignment in lineage_tokay.mk: {conflict.group(0).strip()!r}")
    return cleaned


def _last_inherit_end(text: str) -> int:
    matches = list(_INHERIT_RE.finditer(text))
    if not matches:
        raise ValueError("lineage_tokay.mk has no inherit-product statement to clear extra recovery keys after")
    # A Make statement continues over backslash-terminated lines.
    position = matches[-1].start()
    while True:
        line_end = text.find("\n", position)
        if line_end < 0:
            return len(text)
        if not text[position:line_end].rstrip().endswith("\\"):
            return line_end + 1
        position = line_end + 1


def apply_product_config(text: str) -> str:
    """Return lineage_tokay.mk with PRODUCT_EXTRA_RECOVERY_KEYS cleared right after the last inherit-product."""
    cleaned = _strip_product_block(text)
    position = _last_inherit_end(cleaned)
    prefix, suffix = cleaned[:position], cleaned[position:]
    if not prefix.endswith("\n"):
        prefix += "\n"
    return prefix + managed_product_block() + suffix


def verify_product_config(text: str) -> None:
    """Read-only verification that the exact recovery trust block follows the last inherit-product."""
    begins = text.count(PRODUCT_BLOCK_BEGIN)
    ends = text.count(PRODUCT_BLOCK_END)
    if begins != 1 or ends != 1:
        raise ValueError(f"Missing or duplicate Taku tokay recovery trust block in lineage_tokay.mk (begins={begins}, ends={ends})")
    start = text.index(PRODUCT_BLOCK_BEGIN)
    end = text.index(PRODUCT_BLOCK_END, start) + len(PRODUCT_BLOCK_END)
    if text[start:end] != managed_product_block().rstrip("\n"):
        raise ValueError("Taku tokay recovery trust block differs from expected managed block")
    _strip_product_block(text)
    if start < _last_inherit_end(text):
        raise ValueError("Taku tokay recovery trust block must appear after the last inherit-product")


def check_build_vars(values: dict[str, str]) -> dict[str, object]:
    """Validate resolved Kati/Make build variables after lunch."""
    errors: list[str] = []
    if (values.get("WITHOUT_RESERVED_SIZE") or "").strip() != "true":
        errors.append(f"WITHOUT_RESERVED_SIZE must resolve to 'true', got {values.get('WITHOUT_RESERVED_SIZE')!r}")
    for var in FORBIDDEN_RESERVED_BUILD_VARS:
        val = (values.get(var) or "").strip()
        if val:
            errors.append(f"{var} must be empty when WITHOUT_RESERVED_SIZE=true, got {val!r}")
    if (values.get("BOARD_SUPER_PARTITION_SIZE") or "").strip() != str(EXPECTED_SUPER_SIZE):
        errors.append(
            f"BOARD_SUPER_PARTITION_SIZE must stay {EXPECTED_SUPER_SIZE}, "
            f"got {values.get('BOARD_SUPER_PARTITION_SIZE')!r}"
        )
    if (values.get("BOARD_SUPER_PARTITION_ERROR_LIMIT") or "").strip() != str(EXPECTED_SUPER_ERROR_LIMIT):
        errors.append(
            f"BOARD_SUPER_PARTITION_ERROR_LIMIT must stay {EXPECTED_SUPER_ERROR_LIMIT}, "
            f"got {values.get('BOARD_SUPER_PARTITION_ERROR_LIMIT')!r}"
        )
    for var in EXTRA_TRUST_KEY_BUILD_VARS:
        if var not in values:
            errors.append(f"{var} was not measured")
        elif values[var].strip():
            errors.append(f"{var} must resolve empty (release signing trusts only releasekey), got {values[var]!r}")
    if errors:
        raise ValueError("; ".join(errors))
    return {
        "schema": "taku.tokay-board-config/1",
        "withoutReservedSize": True,
        "extraTrustKeysCleared": True,
        "superPartitionSize": EXPECTED_SUPER_SIZE,
        "superPartitionErrorLimit": EXPECTED_SUPER_ERROR_LIMIT,
        "buildVars": dict(sorted(values.items())),
    }


def verify_target_files_misc_info(misc_info: dict[str, str]) -> dict[str, object]:
    """Verify generated target-files META/misc_info.txt carries no Lineage GApps reserved padding."""
    errors: list[str] = []
    for key in FORBIDDEN_MISC_RESERVED_KEYS:
        val = (misc_info.get(key) or "").strip()
        if val:
            errors.append(f"Unexpected reserved size in target-files META/misc_info.txt: {key}={val!r}")
    super_size = (misc_info.get("super_partition_size") or "").strip()
    if super_size and super_size != str(EXPECTED_SUPER_SIZE):
        errors.append(f"Unexpected super_partition_size={super_size!r} (expected {EXPECTED_SUPER_SIZE})")
    error_limit = (misc_info.get("super_partition_error_limit") or "").strip()
    if error_limit and error_limit != str(EXPECTED_SUPER_ERROR_LIMIT):
        errors.append(f"Unexpected super_partition_error_limit={error_limit!r} (expected {EXPECTED_SUPER_ERROR_LIMIT})")
    if errors:
        raise ValueError("; ".join(errors))
    return {
        "withoutReservedSize": True,
        "reservedKeys": {key: misc_info.get(key) for key in FORBIDDEN_MISC_RESERVED_KEYS if key in misc_info},
        "superPartitionSize": int(super_size) if super_size.isdigit() else None,
        "superPartitionErrorLimit": int(error_limit) if error_limit.isdigit() else None,
    }


SOURCE_CONFIGS = (
    (TARGET_REL, apply_board_config, verify_board_config),
    (PRODUCT_REL, apply_product_config, verify_product_config),
)


def _parse_vars(items: list[str]) -> dict[str, str]:
    parsed: dict[str, str] = {}
    for item in items:
        if "=" not in item:
            raise ValueError(f"Expected NAME=VALUE for --var, got {item!r}")
        name, val = item.split("=", 1)
        if not name:
            raise ValueError(f"Empty variable name in --var {item!r}")
        parsed[name] = val
    return parsed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    p_apply = sub.add_parser("apply", help="Idempotently patch tokay/BoardConfig.mk and lineage_tokay.mk")
    p_apply.add_argument("--source-root", type=Path, required=True)

    p_verify = sub.add_parser("verify-source", help="Read-only check of tokay/BoardConfig.mk and lineage_tokay.mk")
    p_verify.add_argument("--source-root", type=Path, required=True)

    p_vars = sub.add_parser("check-build-vars", help="Gate resolved get_build_var outputs after lunch")
    p_vars.add_argument("--var", action="append", default=[], dest="vars")
    p_vars.add_argument("--output", type=Path)

    args = parser.parse_args(argv)
    try:
        if args.command == "apply":
            for relative, apply, verify in SOURCE_CONFIGS:
                target = args.source_root / relative
                original = target.read_text(encoding="utf-8")
                updated = apply(original)
                if updated != original:
                    target.write_text(updated, encoding="utf-8")
                verify(target.read_text(encoding="utf-8"))
        elif args.command == "verify-source":
            for relative, _apply, verify in SOURCE_CONFIGS:
                verify((args.source_root / relative).read_text(encoding="utf-8"))
        elif args.command == "check-build-vars":
            report = check_build_vars(_parse_vars(args.vars))
            text = json.dumps(report, indent=2) + "\n"
            if args.output:
                tmp = args.output.with_suffix(".tmp")
                tmp.write_text(text, encoding="utf-8")
                tmp.replace(args.output)
            else:
                sys.stdout.write(text)
    except (OSError, ValueError) as exc:
        print(f"tokay board_config {args.command} failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
