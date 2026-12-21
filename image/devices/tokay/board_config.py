#!/usr/bin/env python3
"""Manage Pixel 9 (tokay) BoardConfig partition-reservation settings and gates.

LineageOS's BoardConfigReservedSize.mk adds 1,313 MiB of empty reserved blocks
across product (1,133 MiB), system (90 MiB), and system_ext (90 MiB) unless
WITHOUT_RESERVED_SIZE or WITH_GMS is true. Taku OS bundles MindTheGapps at
build time and ships AVB-verified partitions, so recovery-sideload GApps
padding is dead space that pushes tokay past BOARD_SUPER_PARTITION_SIZE.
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


def _strip_existing_block(text: str) -> tuple[str, bool]:
    begins = text.count(BLOCK_BEGIN)
    ends = text.count(BLOCK_END)
    if begins != ends or begins > 1:
        raise ValueError("Malformed Taku tokay board config block in BoardConfig.mk")
    if begins == 0:
        return text, False
    start = text.index(BLOCK_BEGIN)
    end = text.index(BLOCK_END, start) + len(BLOCK_END)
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
    if errors:
        raise ValueError("; ".join(errors))
    return {
        "schema": "taku.tokay-board-config/1",
        "withoutReservedSize": True,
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

    p_apply = sub.add_parser("apply", help="Idempotently patch tokay/BoardConfig.mk")
    p_apply.add_argument("--source-root", type=Path, required=True)

    p_verify = sub.add_parser("verify-source", help="Read-only check of tokay/BoardConfig.mk")
    p_verify.add_argument("--source-root", type=Path, required=True)

    p_vars = sub.add_parser("check-build-vars", help="Gate resolved get_build_var outputs after lunch")
    p_vars.add_argument("--var", action="append", default=[], dest="vars")
    p_vars.add_argument("--output", type=Path)

    args = parser.parse_args(argv)
    try:
        if args.command == "apply":
            target = args.source_root / TARGET_REL
            original = target.read_text(encoding="utf-8")
            updated = apply_board_config(original)
            if updated != original:
                target.write_text(updated, encoding="utf-8")
            verify_board_config(target.read_text(encoding="utf-8"))
        elif args.command == "verify-source":
            target = args.source_root / TARGET_REL
            verify_board_config(target.read_text(encoding="utf-8"))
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
