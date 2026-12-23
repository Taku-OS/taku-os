#!/usr/bin/env python3
"""Read the files packed into Android boot, vendor_boot and recovery image ramdisks.

AOSP unpack_bootimg (system/tools/mkbootimg) splits an image into its ramdisks:
``ramdisk`` for boot/recovery, ``vendor_ramdisk`` for a v3 vendor_boot and
``vendor_ramdiskNN`` for each v4 vendor_boot table entry, with every entry also
linked from ``vendor-ramdisk-by-name/ramdisk_<name>`` (an empty name is the
platform ramdisk). Each ramdisk is an LZ4 (legacy or frame), gzip or raw cpio
newc archive. Parsing is strict: a malformed or ambiguous ramdisk is rejected,
because the bootloader and init would read it differently from a lenient tool.
"""
from __future__ import annotations

import gzip
import os
import posixpath
import re
import subprocess
import zlib
from pathlib import Path

LZ4_LEGACY_MAGIC = b"\x02\x21\x4c\x18"
LZ4_FRAME_MAGIC = b"\x04\x22\x4d\x18"
GZIP_MAGIC = b"\x1f\x8b"
CPIO_NEWC = b"070701"
CPIO_NEWC_CRC = b"070702"
CPIO_HEADER_BYTES = 110
CPIO_TRAILER = "TRAILER!!!"
RAMDISK_FILE = re.compile(r"ramdisk|vendor_ramdisk(?:\d{2,})?")
BY_NAME_DIR = "vendor-ramdisk-by-name"
BY_NAME_PREFIX = "ramdisk_"
FILE_TYPE_MASK = 0o170000
REGULAR_FILE = 0o100000


class RamdiskError(ValueError):
    pass


def require(condition: object, message: str) -> None:
    if not condition:
        raise RamdiskError(message)


def unpack_ramdisks(image: Path, out: Path, unpack_bootimg: Path,
                    env: dict[str, str]) -> list[tuple[str, str | None, Path]]:
    """Unpack ``image``; return (ramdisk file, table name or None, path) for every non-empty ramdisk."""
    require(not out.exists(), f"Unpack directory already exists: {out}")
    subprocess.run([str(unpack_bootimg), "--boot_img", str(image), "--out", str(out)],
                   env=env, check=True, capture_output=True, text=True)
    ramdisks = {path.name: path for path in sorted(out.iterdir())
                if RAMDISK_FILE.fullmatch(path.name) and not path.is_symlink() and path.is_file()}
    names: dict[str, str | None] = {}
    by_name = out / BY_NAME_DIR
    if by_name.is_dir() and not by_name.is_symlink():
        for link in sorted(by_name.iterdir()):
            require(link.is_symlink() and link.name.startswith(BY_NAME_PREFIX),
                    f"Unexpected entry in {BY_NAME_DIR}: {link.name}")
            target = os.readlink(link)
            require(posixpath.dirname(target) == ".." and posixpath.basename(target) in ramdisks,
                    f"{BY_NAME_DIR}/{link.name} does not name an unpacked ramdisk: {target}")
            ramdisk = posixpath.basename(target)
            require(ramdisk not in names, f"Ramdisk {ramdisk} has more than one table name")
            names[ramdisk] = link.name[len(BY_NAME_PREFIX):] or None
    return [(name, names.get(name), path) for name, path in ramdisks.items() if path.stat().st_size]


def decompress(path: Path, lz4: Path, env: dict[str, str]) -> bytes:
    """The cpio archive held by one ramdisk file, chosen by its magic number."""
    with path.open("rb") as stream:
        head = stream.read(len(CPIO_NEWC))
    if head.startswith((LZ4_LEGACY_MAGIC, LZ4_FRAME_MAGIC)):
        return subprocess.run([str(lz4), "-d", "-c", str(path)], env=env, check=True,
                              capture_output=True).stdout
    if head.startswith(GZIP_MAGIC):
        try:
            return gzip.decompress(path.read_bytes())
        except (OSError, EOFError, zlib.error) as error:
            raise RamdiskError(f"Corrupt gzip ramdisk {path.name}: {error}") from error
    if head in (CPIO_NEWC, CPIO_NEWC_CRC):
        return path.read_bytes()
    raise RamdiskError(f"Unsupported ramdisk compression in {path.name} (magic {head[:4].hex()})")


def _align4(offset: int) -> int:
    return (offset + 3) & ~3


def parse_cpio(data: bytes, label: str) -> dict[str, tuple[int, bytes]]:
    """Every member of a cpio newc archive by normalized path: (mode, contents)."""
    entries: dict[str, tuple[int, bytes]] = {}
    offset = 0
    while True:
        header_end = offset + CPIO_HEADER_BYTES
        require(header_end <= len(data), f"{label}: truncated cpio header at byte {offset}")
        magic = data[offset:offset + 6]
        require(magic in (CPIO_NEWC, CPIO_NEWC_CRC), f"{label}: bad cpio magic at byte {offset}")
        fields_raw = data[offset + 6:header_end]
        require(re.fullmatch(rb"[0-9A-Fa-f]{104}", fields_raw) is not None,
                f"{label}: malformed cpio header at byte {offset}")
        fields = [int(fields_raw[i:i + 8], 16) for i in range(0, 104, 8)]
        mode, file_size, name_size, checksum = fields[1], fields[6], fields[11], fields[12]
        name_end = header_end + name_size
        require(name_size >= 2 and name_end <= len(data) and data[name_end - 1] == 0,
                f"{label}: cpio name exceeds the archive at byte {offset}")
        raw_name = data[header_end:name_end - 1]
        require(b"\0" not in raw_name, f"{label}: cpio name contains NUL at byte {offset}")
        try:
            name = raw_name.decode("utf-8")
        except UnicodeDecodeError as error:
            raise RamdiskError(f"{label}: cpio name is not UTF-8 at byte {offset}") from error
        data_start = _align4(name_end)
        data_end = data_start + file_size
        require(data_end <= len(data), f"{label}: cpio member {name} exceeds the archive")
        require(not any(data[name_end:data_start]), f"{label}: non-zero cpio name padding for {name}")
        if name == CPIO_TRAILER:
            require(file_size == 0 and not any(data[data_end:]),
                    f"{label}: unexpected data after the cpio trailer")
            return entries
        path = posixpath.normpath(name.lstrip("/"))
        require(path != ".." and not path.startswith("../"), f"{label}: cpio member escapes the root: {name}")
        require(path not in entries, f"{label}: duplicate cpio member {path}")
        contents = data[data_start:data_end]
        if magic == CPIO_NEWC_CRC:
            require(sum(contents) & 0xFFFFFFFF == checksum, f"{label}: cpio checksum mismatch for {path}")
        entries[path] = (mode, contents)
        next_offset = _align4(data_end)
        require(not any(data[data_end:next_offset]), f"{label}: non-zero cpio data padding for {path}")
        offset = next_offset


def regular_file(entries: dict[str, tuple[int, bytes]], path: str, label: str) -> bytes | None:
    """Contents of ``path`` if the ramdisk has it; anything but a regular file there is rejected."""
    if path not in entries:
        return None
    mode, contents = entries[path]
    require(mode & FILE_TYPE_MASK == REGULAR_FILE, f"{label}: {path} is not a regular file")
    return contents
