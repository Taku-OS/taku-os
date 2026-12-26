#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Taku OS Nightly automated build, R2 release, and GitHub Pre-Release sync pipeline.

Compatible with Python 3.10+ using the standard library only (runs both on
Ubuntu 22.04 build hosts and Ubuntu 24.04 GitHub Actions runners).
"""
from __future__ import annotations

import argparse
import codecs
import collections
import collections.abc
from contextlib import ExitStack, contextmanager
import datetime
import errno
import fcntl
import hashlib
import hmac
import http.client
import importlib.util
import json
import os
from pathlib import Path, PurePosixPath
import re
import runpy
import shutil
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]

PROJECT = "diesel-ally-502307-h5"
ZONE = "asia-east1-a"
INSTANCE = "taku-os-builder"
INSTANCE_ID = "8380192091917522630"
COMPUTE_BASE = f"https://compute.googleapis.com/compute/v1/projects/{PROJECT}"
INSTANCE_PATH = f"/zones/{ZONE}/instances/{INSTANCE}"

DEFAULT_BUCKET = "taku-os-nightly"
DEFAULT_PUBLIC_URL = "https://nightly.taku.ai"
PUBLIC_USER_AGENT = "taku-nightly/1.0 (+https://github.com/Taku-OS/taku-os)"
DEFAULT_BUILDER_IMAGE = "sha256:18ff84bfc1ef1bb13e4e8bfb708cc433c082a5f806711510594cc38d1b99ff3a"
SOURCE_BASE_DIR = Path("/mnt/taku-build/source")
DEFAULT_KEYS_DIR = Path("/mnt/taku-build/nightly-keys")
DEFAULT_BASE_DIR = Path("/mnt/taku-build/nightly")
AUDIO_SDK_DIR = Path("/mnt/taku-build/audio-sdk")
AUDIO_BUILD_TOOLS = AUDIO_SDK_DIR / "build-tools/36.0.0"
DEFAULT_JAVA_HOME = Path("/usr/lib/jvm/java-17-openjdk-amd64")
HOST_GOOGLE_SERVICES_DIR = Path("/mnt/taku-build/google-services")
HOST_BUILD_TOOLS_ZIP = Path("/mnt/taku-build/build-tools_r36_linux.zip")
HOST_KOTLIN_ZIP = Path("/mnt/taku-build/kotlin-compiler-2.3.20.zip")
HOST_ANDROID_36_JAR = SOURCE_BASE_DIR / "prebuilts/sdk/36/public/android.jar"
HOST_AOSP_JDK21 = SOURCE_BASE_DIR / "prebuilts/jdk/jdk21/linux-x86"
HOST_AOSP_TEST_SECURITY = SOURCE_BASE_DIR / "build/make/target/product/security"
WORKER_LOCK_PATH = Path("/mnt/taku-build/worker.lock")

ANDROID_NDK_R27D_URL = "https://dl.google.com/android/repository/android-ndk-r27d-linux.zip"
ANDROID_NDK_R27D_BYTES = 663956036
ANDROID_NDK_R27D_SHA256 = "601246087a682d1944e1e16dd85bc6e49560fe8b6d61255be2829178c8ed15d9"
ANDROID_SDK_LICENSE_HASH = "24333f8a63b6825ea9c5514f83c2829b004d1fee"
PIXEL_CAMERA_CALIBRATION_REL = "system/camera-pipeline/pixel/integration/tokay-calibration.properties"

VALID_TARGETS = ("tokay", "emu64a", "emu64x", "gsi_arm64")
KEEP_BUILDS = 7
DEFAULT_MIN_FREE_GIB = 30.0
SIGN_TMPFS_SIZE_GIB = 48
SIGN_TMPFS_MIN_AVAIL_RAM_GIB = 64.0
SIGN_NVME_MIN_FREE_GIB = 28.0
SIGN_TMPFS_NVME_MIN_FREE_GIB = 8.0
MULTIPART_THRESHOLD_BYTES = 64 * 1024 * 1024
MULTIPART_PART_BYTES = 64 * 1024 * 1024
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
BUILD_ID_RE = re.compile(r"^\d{14}-[0-9a-f]{7}$")
BUILD_NUMBER_RE = re.compile(r"^\d{14}$")
RUN_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
KEY_SEGMENT_RE = re.compile(r"^[A-Za-z0-9._-]+$")
# Every host tool image/sign-release.py may run (its SIGNING_TOOLS, VERIFICATION_TOOLS, avbtool, aapt2).
REQUIRED_OTA_HOST_TOOLS = (
    "sign_target_files_apks",
    "ota_from_target_files",
    "img_from_target_files",
    "apksigner",
    "check_ota_package_signature",
    "unpack_bootimg",
    "lz4",
    "avbtool",
    "aapt2",
)
PATCHED_AOSP_REPOS_COMMON = (
    "packages/apps/Updater",
    "packages/apps/Settings",
    "packages/services/Telephony",
    "packages/apps/Launcher3",
    "packages/apps/Aperture",
    "packages/modules/Permission",
    "frameworks/base",
    "external/bash",
    "device/google/caimito",
    "vendor/google/tokay",
)
PATCHED_AOSP_REPOS_WITH_AV = (*PATCHED_AOSP_REPOS_COMMON, "frameworks/av")
BUILD_WORKAROUND_REPOS = ("build/soong", "build/blueprint")
LOCAL_DEVICE_REPOS = (
    "device/google/zumapro",
    "device/google/caimito-kernels",
    "device/google/tokay",
    "device/google/caimito",
    "vendor/google/tokay",
)
PRE_SYNC_RESET_REPOS = tuple(dict.fromkeys((
    *PATCHED_AOSP_REPOS_WITH_AV,
    *BUILD_WORKAROUND_REPOS,
    *LOCAL_DEVICE_REPOS,
)))


class NightlyError(RuntimeError):
    """Raised when an invariant or external pipeline operation fails."""

    def __init__(self, message: str, *, public_message: str | None = None) -> None:
        super().__init__(message)
        self.public_message = public_message


def require(condition: object, message: str, *, public_message: str | None = None) -> None:
    if not condition:
        raise NightlyError(message, public_message=public_message)


def utc_now() -> datetime.datetime:
    return datetime.datetime.now(datetime.timezone.utc)


def sha256_bytes(data: bytes | bytearray | memoryview) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(8 * 1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _ensure_file_digest() -> None:
    """Polyfill Python 3.11+ hashlib.file_digest for Python 3.10 build hosts."""
    if hasattr(hashlib, "file_digest"):
        return

    def _file_digest(fileobj, digest, /):
        hasher = hashlib.new(digest) if isinstance(digest, str) else digest()
        for chunk in iter(lambda: fileobj.read(1024 * 1024), b""):
            hasher.update(chunk)
        return hasher

    hashlib.file_digest = _file_digest  # type: ignore[attr-defined]


SECRET_ENV_VARS = (
    "TAKU_NIGHTLY_R2_ACCESS_KEY_ID",
    "TAKU_NIGHTLY_R2_SECRET_ACCESS_KEY",
    "LARK_WEBHOOK_URL",
    "GOOGLE_ACCESS_TOKEN",
)

_PEM_BEGIN_RE = re.compile(
    r"-----BEGIN (?:[^\r\n-]*PRIVATE KEY[^\r\n-]*|(?:RSA|DSA|EC|OPENSSH|ENCRYPTED|PGP) [^\r\n-]*KEY[^\r\n-]*)-----"
)
_PEM_END_RE = re.compile(r"-----END [^\r\n-]*KEY[^\r\n-]*-----")
_INLINE_REDACT_PATTERNS: tuple[tuple[re.Pattern[str], str], ...] = (
    (
        re.compile(
            r"(?i)(Authorization\s*:\s*)(?:AWS4-HMAC-SHA256\s+[^\r\n]+|Bearer\s+\S+|Basic\s+\S+|Token\s+\S+|\S+)"
        ),
        r"\1[REDACTED]",
    ),
    (re.compile(r"(?i)\b(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}"), r"\1[REDACTED]"),
    (re.compile(r"(?i)(Credential=)[^,\s&\"']+"), r"\1[REDACTED]"),
    (re.compile(r"(?i)(Signature=)[0-9a-f]{16,}"), r"\1[REDACTED]"),
    (
        re.compile(r"(?i)(X-Amz-(?:Signature|Credential|Security-Token)=)[^&\s\"'<>]+"),
        r"\1[REDACTED]",
    ),
    (re.compile(r"(https?://)([^/\s:@]+):([^/\s@]+)@"), r"\1[REDACTED]@"),
    (
        re.compile(
            r"(?i)([?&](?:token|access_token|id_token|api_key|apikey|key|secret|sig|signature|auth|password|passwd|x-amz-signature|x-amz-credential|x-amz-security-token)=)([^&\s\"'<>]+)"
        ),
        r"\1[REDACTED]",
    ),
    (
        re.compile(r"https://open\.(?:larksuite\.com|feishu\.cn)/open-apis/bot/v2/hook/[A-Za-z0-9_-]+"),
        "https://[REDACTED_WEBHOOK]",
    ),
    (re.compile(r"\bya29\.[A-Za-z0-9._-]{16,}"), "[REDACTED_TOKEN]"),
    (re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"), "[REDACTED_TOKEN]"),
    (re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}"), "[REDACTED_TOKEN]"),
    (
        re.compile(
            r"(?i)\b((?:TAKU_NIGHTLY_R2_ACCESS_KEY_ID|TAKU_NIGHTLY_R2_SECRET_ACCESS_KEY|"
            r"LARK_WEBHOOK_URL|GOOGLE_ACCESS_TOKEN|GITHUB_TOKEN|GH_TOKEN|"
            r"AWS_SECRET_ACCESS_KEY|AWS_SESSION_TOKEN)\s*[=:]\s*)([^\s\"'`]+)"
        ),
        r"\1[REDACTED]",
    ),
)
_MAX_PENDING_LINE_CHARS = 65536
_PENDING_OVERLAP_CHARS = 512
_AOSP_ERROR_LOG_MAX_BYTES = 64 * 1024
_AOSP_ERROR_LOG_STREAM_CAP_BYTES = 16 * 1024 * 1024
_BUILD_LOG_STREAM_CAP_BYTES = 128 * 1024 * 1024


def _collect_secret_values(extra: collections.abc.Iterable[str] = ()) -> tuple[str, ...]:
    raw: list[str] = []
    for key in SECRET_ENV_VARS:
        val = os.environ.get(key, "")
        if val:
            raw.append(val)
    for val in extra:
        if val:
            raw.append(str(val))
    expanded: set[str] = set()
    for item in raw:
        stripped = item.strip()
        if len(stripped) >= 4:
            expanded.add(stripped)
            quoted = urllib.parse.quote(stripped, safe="")
            if len(quoted) >= 4 and quoted != stripped:
                expanded.add(quoted)
    return tuple(sorted(expanded, key=len, reverse=True))


class PublicLogRedactor:
    """Stateful cross-chunk and multi-line redactor for public R2 build logs."""

    def __init__(self, *, secret_values: collections.abc.Iterable[str] = ()) -> None:
        self._secrets = _collect_secret_values(secret_values)
        self._overlap = max([_PENDING_OVERLAP_CHARS, *(len(s) + 64 for s in self._secrets)])
        self._pending = ""
        self._in_pem = False
        self._suppress_until_newline = False

    def _redact_inline(self, text: str) -> str:
        out = text
        for secret in self._secrets:
            if secret in out:
                out = out.replace(secret, "[REDACTED]")
        for pattern, repl in _INLINE_REDACT_PATTERNS:
            out = pattern.sub(repl, out)
        return out

    def _process_segment(self, segment: str) -> str:
        if not segment:
            return ""
        has_nl = segment.endswith("\n")
        if self._suppress_until_newline:
            if has_nl:
                self._suppress_until_newline = False
                return "\n"
            return ""
        body = segment[:-1] if has_nl else segment
        out_parts: list[str] = []
        cursor = body
        while cursor or self._in_pem:
            if self._in_pem:
                end_match = _PEM_END_RE.search(cursor)
                if end_match is None:
                    return "".join(out_parts)
                self._in_pem = False
                cursor = cursor[end_match.end():]
                if not cursor:
                    return "".join(out_parts)
                continue
            begin_match = _PEM_BEGIN_RE.search(cursor)
            if begin_match is None:
                out_parts.append(self._redact_inline(cursor))
                break
            if begin_match.start() > 0:
                out_parts.append(self._redact_inline(cursor[:begin_match.start()]))
            out_parts.append("[REDACTED_PEM_BLOCK]")
            after_begin = cursor[begin_match.end():]
            end_match = _PEM_END_RE.search(after_begin)
            if end_match is None:
                self._in_pem = True
                if has_nl:
                    out_parts.append("\n")
                return "".join(out_parts)
            cursor = after_begin[end_match.end():]
        if has_nl:
            out_parts.append("\n")
        return "".join(out_parts)

    def feed(self, chunk: str) -> str:
        if not chunk:
            return ""
        self._pending += chunk
        emitted: list[str] = []
        while "\n" in self._pending:
            line, self._pending = self._pending.split("\n", 1)
            emitted.append(self._process_segment(line + "\n"))
        max_buf = max(_MAX_PENDING_LINE_CHARS, self._overlap * 2)
        if len(self._pending) > max_buf:
            if self._suppress_until_newline:
                self._pending = ""
            elif self._in_pem:
                end_match = _PEM_END_RE.search(self._pending)
                if end_match is None:
                    self._pending = self._pending[-self._overlap:]
                else:
                    self._in_pem = False
                    self._pending = self._pending[end_match.end():]
            else:
                begin_match = _PEM_BEGIN_RE.search(self._pending)
                if begin_match is not None:
                    emitted.append(self._process_segment(self._pending))
                    self._pending = ""
                else:
                    # Redact the full buffered segment BEFORE slicing so secrets
                    # spanning the flush cut cannot escape either side.
                    redacted = self._redact_inline(self._pending)
                    if redacted != self._pending:
                        prefix = redacted[:-self._overlap] if len(redacted) > self._overlap else ""
                        emitted.append(prefix + "[REDACTED_LONG_LINE]")
                        self._suppress_until_newline = True
                        self._pending = ""
                    else:
                        cut = len(redacted) - self._overlap
                        emitted.append(redacted[:cut])
                        self._pending = redacted[cut:]
        return "".join(emitted)

    def finalize(self) -> str:
        if self._suppress_until_newline:
            self._suppress_until_newline = False
            self._pending = ""
            return ""
        if not self._pending:
            return ""
        pending = self._pending
        self._pending = ""
        return self._process_segment(pending)


def redact_public_text(text: str, *, secret_values: collections.abc.Iterable[str] = ()) -> str:
    redactor = PublicLogRedactor(secret_values=secret_values)
    return redactor.feed(text) + redactor.finalize()


def public_error_summary(exc: BaseException, *, secret_values: collections.abc.Iterable[str] = ()) -> str:
    if isinstance(exc, NightlyError):
        raw = exc.public_message if exc.public_message is not None else str(exc)
        clean = redact_public_text(raw, secret_values=secret_values).strip()
        return f"{type(exc).__name__}: {clean}" if clean else type(exc).__name__
    return f"Internal pipeline error ({type(exc).__name__}); inspect VM journald for details"


def _regular_file_signature(path: Path) -> tuple[int, int, int, int] | None:
    try:
        st = os.lstat(path)
    except OSError:
        return None
    if not stat.S_ISREG(st.st_mode):
        return None
    return (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns)


def _read_redacted_error_log(
    path: Path,
    *,
    max_stream_bytes: int = _AOSP_ERROR_LOG_STREAM_CAP_BYTES,
    max_output_chars: int = _AOSP_ERROR_LOG_MAX_BYTES,
    secret_values: collections.abc.Iterable[str] = (),
) -> str | None:
    """Stream-redact a regular non-symlink AOSP error.log from byte 0 before bounding size."""
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError:
        return None
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_size <= 0:
            return None
        decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        redactor = PublicLogRedactor(secret_values=secret_values)
        half = max(1024, max_output_chars // 2)
        head_parts: list[str] = []
        head_len = 0
        tail_buf = ""
        truncated_output = False
        stream_capped = False
        bytes_read = 0

        def _ingest(clean: str) -> None:
            nonlocal head_len, tail_buf, truncated_output
            if not clean:
                return
            if not truncated_output:
                if head_len + len(clean) <= max_output_chars:
                    head_parts.append(clean)
                    head_len += len(clean)
                    return
                combined = "".join(head_parts) + clean
                head_parts[:] = [combined[:half]]
                head_len = len(head_parts[0])
                tail_buf = combined[-half:]
                truncated_output = True
                return
            tail_buf = (tail_buf + clean)[-half:]

        with os.fdopen(fd, "rb") as stream:
            fd = -1
            while bytes_read < max_stream_bytes:
                raw = stream.read(min(65536, max_stream_bytes - bytes_read))
                if not raw:
                    break
                bytes_read += len(raw)
                _ingest(redactor.feed(decoder.decode(raw, final=False)))
            if bytes_read >= max_stream_bytes and stream.read(1):
                stream_capped = True
        _ingest(redactor.feed(decoder.decode(b"", final=True)))
        _ingest(redactor.finalize())
        if stream_capped:
            return "".join(head_parts) + "\n...[truncated after scan limit; inspect local VM error.log]..."
        if truncated_output:
            return "".join(head_parts) + "\n...[truncated]...\n" + tail_buf
        return "".join(head_parts)
    finally:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass


def _extract_failure_headline(text: str) -> str | None:
    if not text:
        return None
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if not lines:
        return None
    # Prioritize AOSP super / dynamic partition overflow diagnostics.
    for idx, line in enumerate(lines):
        if "sum of sizes of" in line and (
            "BOARD_SUPER_PARTITION_SIZE" in line
            or "super_partition" in line
            or "error_limit" in line.lower()
            or "group_size" in line
        ):
            detail = line
            if idx + 1 < len(lines) and (">" in lines[idx + 1] or "==" in lines[idx + 1]):
                detail = f"{line} {lines[idx + 1]}"
            return detail[:400]
    failed_line = next((line for line in lines if line.startswith("FAILED:")), None)
    reason_line = next(
        (
            line
            for line in lines
            if line.startswith(("RuntimeError:", "ValueError:", "AssertionError:", "SystemExit:", "error:", "ERROR:"))
            or ": error:" in line
        ),
        None,
    )
    if failed_line and reason_line and reason_line != failed_line:
        return f"{failed_line} | {reason_line}"[:400]
    if reason_line:
        return reason_line[:400]
    if failed_line:
        return failed_line[:400]
    return None


def _scan_redacted_build_log(
    log_path: Path,
    start_offset: int,
    *,
    max_stream_bytes: int = _BUILD_LOG_STREAM_CAP_BYTES,
    max_output_chars: int = 3000,
    max_tail_chars: int = 4000,
    secret_values: collections.abc.Iterable[str] = (),
) -> tuple[str, str]:
    """Stream-redact log_path from start_offset and return sanitized (failed_context, tail)."""
    sig = _regular_file_signature(log_path)
    if sig is None:
        return "", ""
    size = sig[2]
    offset = max(0, min(start_offset, size))
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(log_path, flags)
    except OSError:
        return "", ""
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            return "", ""
        decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        redactor = PublicLogRedactor(secret_values=secret_values)
        tail_buf = ""
        line_carry = ""
        blocks: list[str] = []
        current_block: list[str] | None = None
        remaining_ctx_lines = 0
        total_block_chars = 0
        stream_capped = False
        bytes_read = 0

        def _flush_block() -> None:
            nonlocal current_block, total_block_chars
            if not current_block:
                current_block = None
                return
            snippet = "\n".join(current_block)
            if total_block_chars < max_output_chars:
                blocks.append(snippet)
                total_block_chars += len(snippet) + 5
            current_block = None

        def _ingest_clean(clean: str, *, final: bool = False) -> None:
            nonlocal tail_buf, line_carry, current_block, remaining_ctx_lines
            if clean:
                tail_buf = (tail_buf + clean)[-max_tail_chars:]
                line_carry += clean
            while "\n" in line_carry:
                line, line_carry = line_carry.split("\n", 1)
                _inspect_line(line)
            if final and line_carry:
                _inspect_line(line_carry)
                line_carry = ""
            if final:
                _flush_block()

        def _inspect_line(line: str) -> None:
            nonlocal current_block, remaining_ctx_lines
            if current_block is not None:
                if remaining_ctx_lines > 0:
                    current_block.append(line)
                    remaining_ctx_lines -= 1
                    if remaining_ctx_lines == 0:
                        _flush_block()
                    return
                _flush_block()
            if total_block_chars < max_output_chars and line.lstrip().startswith("FAILED:"):
                current_block = [line]
                remaining_ctx_lines = 7

        with os.fdopen(fd, "rb") as stream:
            fd = -1
            stream.seek(offset)
            while bytes_read < max_stream_bytes:
                raw = stream.read(min(65536, max_stream_bytes - bytes_read))
                if not raw:
                    break
                bytes_read += len(raw)
                _ingest_clean(redactor.feed(decoder.decode(raw, final=False)))
            if bytes_read >= max_stream_bytes and stream.read(1):
                stream_capped = True
        _ingest_clean(redactor.feed(decoder.decode(b"", final=True)))
        _ingest_clean(redactor.finalize(), final=True)
        if stream_capped:
            tail_buf = (tail_buf + "\n...[log scan limit reached; inspect local VM log]...")[-max_tail_chars:]
        return "\n---\n".join(blocks)[:max_output_chars], tail_buf
    finally:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass


@contextmanager
def python310_subprocess_env(base_env: dict[str, str] | None = None):
    """Yield a credential-stripped env dict with a Python 3.10 hashlib.file_digest shim."""
    with tempfile.TemporaryDirectory(prefix="taku-py310-compat-") as compat_dir:
        compat = Path(compat_dir)
        (compat / "sitecustomize.py").write_text(
            "import hashlib\n"
            "if not hasattr(hashlib, 'file_digest'):\n"
            "    def _file_digest(fileobj, digest, /):\n"
            "        h = hashlib.new(digest) if isinstance(digest, str) else digest()\n"
            "        for chunk in iter(lambda: fileobj.read(1048576), b''):\n"
            "            h.update(chunk)\n"
            "        return h\n"
            "    hashlib.file_digest = _file_digest\n",
            encoding="utf-8",
        )
        env = dict(os.environ if base_env is None else base_env)
        for key in SECRET_ENV_VARS:
            env.pop(key, None)
        existing = env.get("PYTHONPATH", "")
        env["PYTHONPATH"] = f"{compat}{os.pathsep}{existing}" if existing else str(compat)
        yield env


def atomic_write_bytes(path: Path, data: bytes, mode: int | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data)
        tmp.flush()
        os.fsync(tmp.fileno())
        tmp_path = Path(tmp.name)
    try:
        if mode is not None:
            tmp_path.chmod(mode)
        tmp_path.replace(path)
    finally:
        tmp_path.unlink(missing_ok=True)


def atomic_write_json(path: Path, payload: object, mode: int | None = None) -> None:
    atomic_write_bytes(path, (json.dumps(payload, indent=2) + "\n").encode("utf-8"), mode=mode)


def validate_targets(raw: str | list[str]) -> list[str]:
    if isinstance(raw, str):
        items = [part.strip() for part in raw.split(",") if part.strip()]
    elif isinstance(raw, list):
        items = [str(part).strip() for part in raw if str(part).strip()]
    else:
        raise NightlyError("Invalid targets specification")
    require(bool(items), "At least one build target must be requested")
    ordered: list[str] = []
    seen: set[str] = set()
    for target in items:
        require(target in VALID_TARGETS, f"Unsupported nightly target: {target}")
        if target not in seen:
            seen.add(target)
            ordered.append(target)
    return ordered


def validate_object_key(key: str) -> str:
    require(bool(key) and not key.startswith("/") and not key.endswith("/"), f"Invalid R2 key: {key!r}")
    parts = key.split("/")
    for seg in parts:
        require(seg not in (".", "..") and KEY_SEGMENT_RE.fullmatch(seg) is not None, f"Unsafe R2 key segment: {key!r}")
    return key


def parse_r2_endpoint(endpoint: str) -> tuple[str, str, int, bool]:
    parsed = urllib.parse.urlsplit((endpoint or "").strip().rstrip("/"))
    require(parsed.scheme in ("https", "http"), "R2 endpoint must use https:// (or http:// for tests)")
    require(bool(parsed.hostname) and not parsed.path and not parsed.query and not parsed.fragment,
            "R2 endpoint must be a bare scheme://host[:port] URL")
    if parsed.scheme == "http":
        require(parsed.hostname in ("127.0.0.1", "localhost", "::1"),
                "Plain HTTP R2 endpoint is only allowed for localhost unit tests")
    use_tls = parsed.scheme == "https"
    port = parsed.port or (443 if use_tls else 80)
    assert parsed.hostname is not None
    return parsed.netloc, parsed.hostname, port, use_tls


class R2Client:
    """Minimal stdlib AWS SigV4 client for Cloudflare R2 S3 API."""

    def __init__(self, *, endpoint: str, bucket: str, access_key: str, secret_key: str,
                 timeout: int = 120) -> None:
        self.netloc, self.host, self.port, self.use_tls = parse_r2_endpoint(endpoint)
        require(bool(bucket) and KEY_SEGMENT_RE.fullmatch(bucket) is not None, f"Invalid R2 bucket: {bucket!r}")
        require(bool(access_key) and "\n" not in access_key, "Missing R2 access key ID")
        require(bool(secret_key) and "\n" not in secret_key, "Missing R2 secret access key")
        self.bucket = bucket
        self.access_key = access_key
        self.secret_key = secret_key
        self.timeout = timeout

    @classmethod
    def from_env(cls, env: dict[str, str] | os._Environ[str] | None = None) -> "R2Client":
        src = os.environ if env is None else env
        return cls(
            endpoint=src.get("TAKU_NIGHTLY_R2_ENDPOINT", ""),
            bucket=src.get("TAKU_NIGHTLY_R2_BUCKET", DEFAULT_BUCKET) or DEFAULT_BUCKET,
            access_key=src.get("TAKU_NIGHTLY_R2_ACCESS_KEY_ID", ""),
            secret_key=src.get("TAKU_NIGHTLY_R2_SECRET_ACCESS_KEY", ""),
        )

    @staticmethod
    def _quote(value: str) -> str:
        return urllib.parse.quote(value, safe="-._~")

    def _canonical_uri(self, key: str) -> str:
        clean = validate_object_key(key)
        return "/" + "/".join([self._quote(self.bucket), *(self._quote(p) for p in clean.split("/"))])

    def _canonical_query(self, query_params: list[tuple[str, str]]) -> tuple[str, str]:
        if not query_params:
            return "", ""
        encoded = sorted((self._quote(k), self._quote(v)) for k, v in query_params)
        canonical_qs = "&".join(f"{ek}={ev}" for ek, ev in encoded)
        wire_qs = "&".join(f"{ek}={ev}" if ev else ek for ek, ev in encoded)
        return canonical_qs, wire_qs

    def _signed_headers(
        self,
        *,
        method: str,
        canonical_uri: str,
        canonical_qs: str,
        payload_sha256: str,
        now: datetime.datetime | None = None,
    ) -> dict[str, str]:
        ts = (now or utc_now()).astimezone(datetime.timezone.utc)
        amz_date = ts.strftime("%Y%m%dT%H%M%SZ")
        date_stamp = amz_date[:8]
        canon_hdrs = (
            f"host:{self.netloc}\n"
            f"x-amz-content-sha256:{payload_sha256}\n"
            f"x-amz-date:{amz_date}\n"
        )
        signed_hdrs = "host;x-amz-content-sha256;x-amz-date"
        canonical_request = "\n".join((
            method,
            canonical_uri,
            canonical_qs,
            canon_hdrs,
            signed_hdrs,
            payload_sha256,
        ))
        scope = f"{date_stamp}/auto/s3/aws4_request"
        string_to_sign = "\n".join((
            "AWS4-HMAC-SHA256",
            amz_date,
            scope,
            sha256_bytes(canonical_request.encode("utf-8")),
        ))

        def sign(key: bytes, msg: str) -> bytes:
            return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()

        k_date = sign(("AWS4" + self.secret_key).encode("utf-8"), date_stamp)
        k_region = sign(k_date, "auto")
        k_service = sign(k_region, "s3")
        k_signing = sign(k_service, "aws4_request")
        signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

        return {
            "Host": self.netloc,
            "x-amz-date": amz_date,
            "x-amz-content-sha256": payload_sha256,
            "Authorization": (
                f"AWS4-HMAC-SHA256 Credential={self.access_key}/{scope}, "
                f"SignedHeaders={signed_hdrs}, Signature={signature}"
            ),
        }

    def _request(
        self,
        method: str,
        key: str | None,
        *,
        query_params: list[tuple[str, str]] | None = None,
        body: bytes = b"",
        extra_headers: dict[str, str] | None = None,
        max_attempts: int = 3,
    ) -> tuple[int, dict[str, str], bytes]:
        canonical_uri = f"/{self._quote(self.bucket)}" if key is None else self._canonical_uri(key)
        canonical_qs, wire_qs = self._canonical_query(query_params or [])
        request_target = f"{canonical_uri}?{wire_qs}" if wire_qs else canonical_uri
        payload_hash = sha256_bytes(body)

        last_err: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            headers = self._signed_headers(
                method=method,
                canonical_uri=canonical_uri,
                canonical_qs=canonical_qs,
                payload_sha256=payload_hash,
            )
            if extra_headers:
                headers.update(extra_headers)
            if body or method in ("PUT", "POST"):
                headers["Content-Length"] = str(len(body))
            conn: http.client.HTTPConnection | None = None
            try:
                if self.use_tls:
                    ctx = ssl.create_default_context()
                    conn = http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout, context=ctx)
                else:
                    conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
                conn.request(method, request_target, body=body if body else None, headers=headers)
                resp = conn.getresponse()
                resp_body = resp.read()
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if resp.status >= 500 and attempt < max_attempts:
                    time.sleep(min(2 ** attempt, 8))
                    continue
                return resp.status, resp_headers, resp_body
            except (OSError, http.client.HTTPException) as exc:
                last_err = exc
                if attempt < max_attempts:
                    time.sleep(min(2 ** attempt, 8))
                    continue
                raise NightlyError(f"R2 {method} {key or self.bucket} failed: {type(exc).__name__}") from None
            finally:
                if conn is not None:
                    try:
                        conn.close()
                    except OSError:
                        pass
        raise NightlyError(
            f"R2 request failed after retries: {type(last_err).__name__ if last_err else 'unknown'}"
        )

    def get_bytes(self, key: str) -> bytes | None:
        status, _hdrs, body = self._request("GET", key)
        if status == 404:
            return None
        require(status == 200, f"R2 GET {key} returned HTTP {status}")
        return body

    def object_sha256(self, key: str, max_attempts: int = 3) -> tuple[int, str] | None:
        """Stream the stored object and return its (size, SHA-256), or None when it does not exist."""
        canonical_uri = self._canonical_uri(key)
        last_err: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            headers = self._signed_headers(method="GET", canonical_uri=canonical_uri, canonical_qs="",
                                           payload_sha256=sha256_bytes(b""))
            conn: http.client.HTTPConnection | None = None
            try:
                if self.use_tls:
                    conn = http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout,
                                                       context=ssl.create_default_context())
                else:
                    conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
                conn.request("GET", canonical_uri, headers=headers)
                resp = conn.getresponse()
                if resp.status >= 500 and attempt < max_attempts:
                    resp.read()
                    time.sleep(min(2 ** attempt, 8))
                    continue
                if resp.status == 404:
                    return None
                require(resp.status == 200, f"R2 GET {key} returned HTTP {resp.status}")
                digest = hashlib.sha256()
                size = 0
                while chunk := resp.read(1024 * 1024):
                    digest.update(chunk)
                    size += len(chunk)
                return size, digest.hexdigest()
            except (OSError, http.client.HTTPException) as exc:
                last_err = exc
                if attempt < max_attempts:
                    time.sleep(min(2 ** attempt, 8))
                    continue
                raise NightlyError(f"R2 GET {key} failed: {type(exc).__name__}") from None
            finally:
                if conn is not None:
                    try:
                        conn.close()
                    except OSError:
                        pass
        raise NightlyError(f"R2 request failed after retries: {last_err}")

    def head_object(self, key: str) -> dict[str, str] | None:
        status, hdrs, _body = self._request("HEAD", key)
        if status == 404:
            return None
        require(status == 200, f"R2 HEAD {key} returned HTTP {status}")
        return hdrs

    def put_bytes(self, key: str, data: bytes, *, content_type: str = "application/octet-stream",
                  cache_control: str | None = None) -> None:
        extra = {"Content-Type": content_type}
        if cache_control:
            extra["Cache-Control"] = cache_control
        status, _hdrs, body = self._request("PUT", key, body=data, extra_headers=extra)
        require(
            status in (200, 204),
            f"R2 PUT {key} returned HTTP {status}: {body[:200].decode('utf-8', 'replace')}",
            public_message=f"R2 PUT {key} returned HTTP {status}",
        )

    def put_file(self, key: str, path: Path, *, content_type: str = "application/octet-stream",
                 cache_control: str | None = None) -> None:
        size = path.stat().st_size
        if size <= MULTIPART_THRESHOLD_BYTES:
            self.put_bytes(key, path.read_bytes(), content_type=content_type, cache_control=cache_control)
            return

        extra = {"Content-Type": content_type}
        if cache_control:
            extra["Cache-Control"] = cache_control
        status, _hdrs, body = self._request("POST", key, query_params=[("uploads", "")], extra_headers=extra)
        require(status == 200, f"R2 InitiateMultipartUpload {key} returned HTTP {status}")
        root = ET.fromstring(body)
        upload_id = next((el.text for el in root.iter() if el.tag.endswith("UploadId") and el.text), None)
        require(bool(upload_id), f"Missing UploadId initiating multipart upload for {key}")
        assert upload_id is not None

        parts: list[tuple[int, str]] = []
        try:
            with path.open("rb") as stream:
                part_no = 1
                while True:
                    chunk = stream.read(MULTIPART_PART_BYTES)
                    if not chunk:
                        break
                    p_status, p_hdrs, p_body = self._request(
                        "PUT",
                        key,
                        query_params=[("partNumber", str(part_no)), ("uploadId", upload_id)],
                        body=chunk,
                    )
                    require(
                        p_status == 200 and "etag" in p_hdrs,
                        f"R2 UploadPart {key}#{part_no} returned HTTP {p_status}: "
                        f"{p_body[:160].decode('utf-8', 'replace')}",
                        public_message=f"R2 UploadPart {key}#{part_no} returned HTTP {p_status}",
                    )
                    parts.append((part_no, p_hdrs["etag"]))
                    part_no += 1

            xml_parts = "".join(
                f"<Part><PartNumber>{num}</PartNumber><ETag>{etag}</ETag></Part>"
                for num, etag in parts
            )
            complete_body = f"<CompleteMultipartUpload>{xml_parts}</CompleteMultipartUpload>".encode("utf-8")
            c_status, _c_hdrs, c_resp = self._request(
                "POST",
                key,
                query_params=[("uploadId", upload_id)],
                body=complete_body,
                extra_headers={"Content-Type": "application/xml"},
            )
            require(
                c_status == 200 and b"<Error>" not in c_resp,
                f"R2 CompleteMultipartUpload {key} returned HTTP {c_status}",
            )
        except Exception:
            try:
                self._request("DELETE", key, query_params=[("uploadId", upload_id)], max_attempts=2)
            except Exception:
                pass
            raise

    def delete_object(self, key: str) -> None:
        status, _hdrs, _body = self._request("DELETE", key)
        require(status in (200, 204, 404), f"R2 DELETE {key} returned HTTP {status}")

    def list_prefix(self, prefix: str) -> list[str]:
        keys: list[str] = []
        token: str | None = None
        while True:
            params = [("list-type", "2"), ("prefix", prefix)]
            if token:
                params.append(("continuation-token", token))
            status, _hdrs, body = self._request("GET", None, query_params=params)
            require(status == 200, f"R2 ListObjectsV2 prefix={prefix!r} returned HTTP {status}")
            root = ET.fromstring(body)
            for content in root.iter():
                if content.tag.endswith("Contents"):
                    key_text = next(
                        (child.text for child in content if child.tag.endswith("Key") and child.text),
                        None,
                    )
                    if key_text:
                        keys.append(key_text)
            truncated = next(
                (el.text for el in root.iter() if el.tag.endswith("IsTruncated") and el.text),
                "false",
            )
            if truncated.lower() != "true":
                break
            token = next(
                (el.text for el in root.iter() if el.tag.endswith("NextContinuationToken") and el.text),
                None,
            )
            require(bool(token), "R2 ListObjectsV2 returned IsTruncated=true without NextContinuationToken")
        return keys


def _no_redirect_opener() -> urllib.request.OpenerDirector:
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            raise NightlyError("HTTP redirects are not permitted on Compute API calls")

    return urllib.request.build_opener(NoRedirect)


def compute_api_call(
    token: str,
    method: str,
    path: str,
    *,
    query: dict[str, str] | None = None,
    opener: urllib.request.OpenerDirector | None = None,
) -> dict[str, object]:
    require(bool(token) and "\n" not in token, "Missing GCP access token")
    require(path in (INSTANCE_PATH, INSTANCE_PATH + "/start"), f"Unexpected Compute API path: {path}")
    url = COMPUTE_BASE + path
    if query:
        url += "?" + urllib.parse.urlencode(query)
    req = urllib.request.Request(
        url,
        data=b"{}" if method == "POST" else None,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
        },
    )
    client = opener or _no_redirect_opener()
    try:
        with client.open(req, timeout=45) as resp:
            data = json.loads(resp.read(2 * 1024 * 1024).decode("utf-8"))
    except urllib.error.HTTPError as err:
        raise NightlyError(f"Compute API {method} {path} returned HTTP {err.code}") from None
    require(isinstance(data, dict), "Unexpected Compute API payload")
    return data


def public_get_json(url: str, *, allow_404: bool = False) -> dict[str, object] | None:
    req = urllib.request.Request(
        url,
        headers={"Cache-Control": "no-cache", "User-Agent": PUBLIC_USER_AGENT},
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read(16 * 1024 * 1024).decode("utf-8"))
    except urllib.error.HTTPError as err:
        if allow_404 and err.code == 404:
            return None
        raise NightlyError(f"GET {url} returned HTTP {err.code}") from None


def public_head_ok(url: str) -> bool:
    req = urllib.request.Request(
        url,
        method="HEAD",
        headers={"Cache-Control": "no-cache", "User-Agent": PUBLIC_USER_AGENT},
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return 200 <= resp.status < 300
    except urllib.error.HTTPError as err:
        if err.code == 404:
            return False
        raise NightlyError(f"HEAD {url} returned HTTP {err.code}") from None


def write_step_summary(markdown: str) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with Path(summary_path).open("a", encoding="utf-8") as handle:
            handle.write(markdown + ("\n" if not markdown.endswith("\n") else ""))


def _validate_vm_identity(vm: dict[str, object]) -> str:
    require(str(vm.get("id")) == INSTANCE_ID and vm.get("name") == INSTANCE,
            "Cloud instance identity differs from pinned taku-os-builder")
    status = str(vm.get("status", ""))
    require(
        status in ("PROVISIONING", "STAGING", "RUNNING", "STOPPING", "SUSPENDING",
                   "SUSPENDED", "TERMINATED", "REPAIRING"),
        f"Unknown GCE VM status: {status!r}",
    )
    return status


def trigger_build(
    *,
    commit: str,
    ref: str,
    targets: list[str],
    force: bool,
    run_id: str,
    triggered_by: str,
    public_url: str,
    r2: R2Client,
    token: str,
    api_call=compute_api_call,
) -> dict[str, object]:
    require(COMMIT_RE.fullmatch(commit) is not None, f"Expected 40-char commit SHA, got {commit!r}")
    require(RUN_ID_RE.fullmatch(run_id) is not None, f"Invalid runId: {run_id!r}")
    targets = validate_targets(targets)

    latest_raw = r2.get_bytes("latest.json")
    if not force and latest_raw is not None:
        latest = json.loads(latest_raw.decode("utf-8"))
        latest_targets = latest.get("targets") or {}
        if isinstance(latest_targets, dict) and all(
            t in latest_targets and (
                (latest_targets[t].get("sourceCommit") or latest.get("sourceCommit"))
                if isinstance(latest_targets[t], dict)
                else latest.get("sourceCommit")
            ) == commit
            for t in targets
        ):
            msg = f"Skipped: commit {commit[:12]} already built for targets {', '.join(targets)} (buildId={latest.get('buildId')})."
            print(msg)
            write_step_summary(f"### Taku OS Nightly\n- {msg}\n")
            return {"action": "skipped-unchanged", "commit": commit, "targets": targets,
                    "existingBuildId": latest.get("buildId")}

    vm = api_call(token, "GET", INSTANCE_PATH, query={"fields": "id,name,status"})
    status = _validate_vm_identity(vm)
    if status != "TERMINATED":
        msg = f"Skipped: builder VM {INSTANCE} is currently {status}; refusing to interrupt active work."
        print(msg)
        write_step_summary(f"### Taku OS Nightly\n- {msg}\n")
        return {"action": "skipped-busy", "vmStatus": status, "commit": commit, "targets": targets}

    issued_at = utc_now().isoformat()
    job = {
        "schema": "taku.nightly-job/1",
        "runId": run_id,
        "issuedAt": issued_at,
        "commit": commit,
        "ref": ref,
        "targets": targets,
        "force": force,
        "triggeredBy": triggered_by,
    }
    status_doc = {
        "schema": "taku.nightly-status/1",
        "phase": "starting",
        "runId": run_id,
        "commit": commit,
        "targets": targets,
        "updatedAt": issued_at,
    }
    r2.put_bytes(
        "control/pending-job.json",
        (json.dumps(job, indent=2) + "\n").encode("utf-8"),
        content_type="application/json",
        cache_control="no-store",
    )
    r2.put_bytes(
        "control/status.json",
        (json.dumps(status_doc, indent=2) + "\n").encode("utf-8"),
        content_type="application/json",
        cache_control="no-store",
    )

    request_uuid = str(uuid.uuid5(uuid.NAMESPACE_URL, f"taku-nightly:{run_id}:{commit}"))
    try:
        op = api_call(
            token,
            "POST",
            INSTANCE_PATH + "/start",
            query={
                "requestId": request_uuid,
                "fields": "name,targetId,operationType,status,error,httpErrorStatusCode",
            },
        )
        require(str(op.get("targetId")) == INSTANCE_ID and op.get("operationType") == "start",
                "Unexpected start operation identity")
        require(not op.get("error") and not op.get("httpErrorStatusCode"),
                f"GCE start returned error: {op.get('error') or op.get('httpErrorStatusCode')}")
    except Exception as exc:
        if _cleanup_pending_job_if_owned(r2, run_id):
            try:
                r2.put_bytes(
                    "control/status.json",
                    (json.dumps({**status_doc, "phase": "trigger-failed", "error": public_error_summary(exc)[:800],
                                 "updatedAt": utc_now().isoformat()}, indent=2) + "\n").encode("utf-8"),
                    content_type="application/json",
                    cache_control="no-store",
                )
            except Exception:
                pass
        raise
    op_name = str(op.get("name", ""))
    public_base = public_url.rstrip("/")
    print(f"Started {INSTANCE} (op={op_name}) for runId={run_id} commit={commit[:12]} targets={','.join(targets)}")
    write_step_summary(
        f"### Taku OS Nightly Triggered\n"
        f"- **Run ID**: `{run_id}`\n"
        f"- **Commit**: `{commit}` (`{ref}`)\n"
        f"- **Targets**: `{', '.join(targets)}`\n"
        f"- **GCE Operation**: `{op_name}`\n"
        f"- **Live Status**: {public_base}/control/status.json\n"
    )
    return {"action": "started", "operation": op_name, "runId": run_id, "commit": commit, "targets": targets}


def show_status(*, public_url: str) -> dict[str, object]:
    base = public_url.rstrip("/")
    status_doc = public_get_json(f"{base}/control/status.json?cb={int(time.time())}", allow_404=True)
    latest_doc = public_get_json(f"{base}/latest.json?cb={int(time.time())}", allow_404=True)
    result = {"controlStatus": status_doc, "latest": latest_doc}
    print(json.dumps(result, indent=2))
    phase = (status_doc or {}).get("phase", "none")
    latest_id = (latest_doc or {}).get("buildId", "none")
    write_step_summary(
        f"### Taku OS Nightly Status\n"
        f"- **Control Phase**: `{phase}`\n"
        f"- **Latest Build ID**: `{latest_id}`\n"
        f"- **Latest JSON**: {base}/latest.json\n"
    )
    return result


# ---------------------------------------------------------------------------
# Builder-side host helpers & target execution (run on taku-os-builder VM)
# ---------------------------------------------------------------------------

def _iter_locked_assets(repo: Path) -> list[dict[str, object]]:
    """Collect every locked non-git binary/model input needed by snapshots."""
    items: list[dict[str, object]] = []
    for lock_rel in (
        "image/runtime-assets.lock.json",
        "system/assistant/markdown-dependencies.json",
        "system/memory/vector-dependencies.json",
        "system/audio-engine/rom-input-lock.json",
    ):
        lock_path = repo / lock_rel
        if lock_path.is_file():
            for entry in json.loads(lock_path.read_text(encoding="utf-8")).get("assets", []):
                items.append(dict(entry))

    ime_path = repo / "system/inputmethod/rom-input-lock.json"
    if ime_path.is_file():
        ime = json.loads(ime_path.read_text(encoding="utf-8"))
        items.append({"path": ime["path"], "sha256": ime["sha256"], "bytes": ime["bytes"]})
        items.extend(dict(entry) for entry in ime.get("jni", []))

    flclash_path = repo / "adapters/network-client/rom-jni-lock.json"
    if flclash_path.is_file():
        fl = json.loads(flclash_path.read_text(encoding="utf-8"))
        if "apk" in fl and "apkSha256" in fl:
            items.append({"path": fl["apk"], "sha256": fl["apkSha256"], "bytes": fl.get("apkBytes")})
        items.extend(dict(entry) for entry in fl.get("jni", []))

    appkit_path = repo / "tooling/app-kit/toolchain.lock.json"
    if appkit_path.is_file():
        arch = json.loads(appkit_path.read_text(encoding="utf-8")).get("archive", {})
        rel = arch.get("githubRelease", {}).get("asset")
        if rel:
            items.append({"path": f"out/app-kit/{rel}", "sha256": arch["sha256"], "bytes": arch.get("bytes")})
    return items


def _matches_asset(path: Path, expected_sha: str, expected_bytes: int | None) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    if expected_bytes is not None and path.stat().st_size != expected_bytes:
        return False
    return sha256_file(path) == expected_sha


def discover_cache_roots(asset_cache: Path) -> list[Path]:
    roots = [asset_cache]
    vendor_taku = SOURCE_BASE_DIR / "vendor/taku"
    if vendor_taku.is_dir():
        roots.append(vendor_taku)
    runs_dir = Path("/mnt/taku-build/runs")
    if runs_dir.is_dir():
        candidates = sorted(
            [p / "input" for p in runs_dir.iterdir() if (p / "input").is_dir()],
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        roots.extend(candidates[:15])
    return roots


def seed_and_persist_assets(repo: Path, asset_cache: Path, *, persist: bool = False) -> None:
    cache_roots = discover_cache_roots(asset_cache)
    for item in _iter_locked_assets(repo):
        rel = str(item["path"])
        p_rel = PurePosixPath(rel)
        if p_rel.is_absolute() or ".." in p_rel.parts:
            continue
        expected_sha = str(item["sha256"])
        expected_bytes = item.get("bytes")
        expected_len = int(expected_bytes) if isinstance(expected_bytes, int) else None
        dest = repo / rel

        if not _matches_asset(dest, expected_sha, expected_len):
            for root in cache_roots:
                cand = root / rel
                if _matches_asset(cand, expected_sha, expected_len):
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(cand, dest)
                    if item.get("executable"):
                        dest.chmod(0o755)
                    break

        if persist and _matches_asset(dest, expected_sha, expected_len):
            cached = asset_cache / rel
            if not _matches_asset(cached, expected_sha, expected_len):
                cached.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(dest, cached)
                if item.get("executable"):
                    cached.chmod(0o755)


def _agent_ui_needs_rebuild(repo: Path) -> bool:
    agent_ui = runpy.run_path(str(repo / "image/agent_ui.py"))
    lock = agent_ui["load_lock"](repo)
    app = agent_ui["config"](repo)
    if lock.get("versionCode") != app["android"]["versionCode"] or lock.get("versionName") != app["version"]:
        return True
    return lock.get("sourceInputs") != agent_ui["source_inputs"](repo)


def _cleanup_pending_job_if_owned(r2: R2Client, run_id: str) -> bool:
    """Delete control/pending-job.json only if its runId matches run_id."""
    try:
        existing_raw = r2.get_bytes("control/pending-job.json")
        existing_job = json.loads(existing_raw.decode("utf-8")) if existing_raw else None
        if isinstance(existing_job, dict) and existing_job.get("runId") == run_id:
            r2.delete_object("control/pending-job.json")
            return True
    except Exception:
        pass
    return False


def _run_host_cmd(cmd: list[str], *, cwd: Path | None = None, env: dict[str, str] | None = None) -> None:
    print(f"[nightly] $ {' '.join(cmd)}", flush=True)
    safe_tail: collections.deque[str] = collections.deque(maxlen=30)
    redactor = PublicLogRedactor()
    with subprocess.Popen(
        cmd,
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    ) as proc:
        assert proc.stdout is not None
        for line in proc.stdout:
            sys.stdout.write(line)
            clean = redactor.feed(line)
            if clean:
                safe_tail.append(clean)
        final_clean = redactor.finalize()
        if final_clean:
            safe_tail.append(final_clean)
        sys.stdout.flush()
        returncode = proc.wait()
    if returncode != 0:
        safe_cmd = redact_public_text(" ".join(cmd))
        safe_snippet = "".join(safe_tail).strip()[-1200:]
        safe_suffix = f"\n{safe_snippet}" if safe_snippet else ""
        public_msg = f"Command failed ({returncode}): {safe_cmd}{safe_suffix}"
        raise NightlyError(public_msg, public_message=public_msg)


def _git_commit_file(repo: Path, rel_path: str, message: str, env: dict[str, str]) -> None:
    _run_host_cmd(
        ["git", "-c", "user.name=Taku Nightly", "-c", "user.email=nightly@taku.ai", "add", rel_path],
        cwd=repo,
        env=env,
    )
    _run_host_cmd(
        ["git", "-c", "user.name=Taku Nightly", "-c", "user.email=nightly@taku.ai", "commit", "-m", message],
        cwd=repo,
        env=env,
    )


def _copy_dir_files(src_dir: Path, dst_dir: Path) -> None:
    """Copy regular non-symlink files from src_dir to dst_dir when missing at dst_dir."""
    if not src_dir.is_dir():
        return
    for entry in src_dir.iterdir():
        if entry.is_symlink() or not entry.is_file():
            continue
        dest = dst_dir / entry.name
        if not dest.exists():
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(entry, dest)


def _extract_zip_with_modes(zip_path: Path, dest_dir: Path) -> None:
    dest_root = dest_dir.resolve()
    dest_root.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path) as archive:
        infos = archive.infolist()
        symlinks: list[tuple[Path, str]] = []
        regular: list[zipfile.ZipInfo] = []
        for info in infos:
            rel = PurePosixPath(info.filename)
            if rel.is_absolute() or ".." in rel.parts:
                raise NightlyError(f"Unsafe zip member {info.filename!r} in {zip_path}")
            target = (dest_root / info.filename).resolve()
            if target != dest_root and not target.is_relative_to(dest_root):
                raise NightlyError(f"Zip slip detected for {info.filename!r} in {zip_path}")
            unix_mode = info.external_attr >> 16
            if stat.S_ISLNK(unix_mode):
                link_target = archive.read(info).decode("utf-8")
                if os.path.isabs(link_target):
                    raise NightlyError(f"Unsafe absolute zip symlink {info.filename!r} -> {link_target!r}")
                resolved_link = (target.parent / link_target).resolve()
                if resolved_link != dest_root and not resolved_link.is_relative_to(dest_root):
                    raise NightlyError(f"Zip symlink escapes destination: {info.filename!r} -> {link_target!r}")
                symlinks.append((dest_root / info.filename, link_target))
            else:
                regular.append(info)
        for info in regular:
            archive.extract(info, dest_root)
            if info.is_dir():
                continue
            target = dest_root / info.filename
            if target.is_symlink() or not target.exists():
                continue
            mode = (info.external_attr >> 16) & 0o777
            if mode:
                target.chmod(mode)
        for link_path, link_target in symlinks:
            link_path.parent.mkdir(parents=True, exist_ok=True)
            if link_path.exists() or link_path.is_symlink():
                link_path.unlink()
            os.symlink(link_target, link_path)


def _prepare_audio_build_tools(base_dir: Path, base_env: dict[str, str]) -> dict[str, str]:
    tools_root = base_dir / "audio-tools"
    sdk_dir = tools_root / "sdk"
    jar_dst = sdk_dir / "platforms/android-36/android.jar"
    if not jar_dst.is_file() and HOST_ANDROID_36_JAR.is_file():
        jar_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(HOST_ANDROID_36_JAR, jar_dst)

    bt_36 = sdk_dir / "build-tools/36.0.0"
    if not (bt_36 / "aapt2").is_file() and HOST_BUILD_TOOLS_ZIP.is_file():
        bt_parent = sdk_dir / "build-tools"
        _extract_zip_with_modes(HOST_BUILD_TOOLS_ZIP, bt_parent)
        if (bt_parent / "android-16").is_dir() and not bt_36.exists():
            (bt_parent / "android-16").rename(bt_36)

    if not (jar_dst.is_file() and (bt_36 / "aapt2").is_file()):
        if (AUDIO_SDK_DIR / "platforms/android-36/android.jar").is_file() and (AUDIO_BUILD_TOOLS / "aapt2").is_file():
            sdk_dir = AUDIO_SDK_DIR

    kotlin_dir = tools_root / "kotlin"
    kotlinc = kotlin_dir / "kotlinc/bin/kotlinc"
    if not kotlinc.is_file() and HOST_KOTLIN_ZIP.is_file():
        _extract_zip_with_modes(HOST_KOTLIN_ZIP, kotlin_dir)

    jdk_dir = HOST_AOSP_JDK21 if (HOST_AOSP_JDK21 / "bin/javac").is_file() else DEFAULT_JAVA_HOME
    audio_env = {
        **base_env,
        "ANDROID_SDK_ROOT": str(sdk_dir),
        "ANDROID_HOME": str(sdk_dir),
        "JAVA_HOME": str(jdk_dir),
        "PATH": f"{jdk_dir / 'bin'}:{base_env.get('PATH', os.defpath)}",
    }
    if kotlinc.is_file():
        audio_env["TAKU_KOTLINC"] = str(kotlinc)
    return audio_env


def _ensure_audio_engine_inputs(repo: Path, base_dir: Path, upstream_commit: str,
                                tool_env: dict[str, str]) -> bool:
    """Validate locked Audio Engine inputs or rebuild and align them from source."""
    audio_root = repo / "system/audio-engine"
    lock_file = audio_root / "rom-input-lock.json"
    if not lock_file.is_file():
        return False

    audio_mod = runpy.run_path(str(audio_root / "prepare-rom.py"))
    try:
        manifest_path = audio_root / "prebuilt/models/manifest.json"
        if not manifest_path.is_file():
            raise ValueError("Missing cached prebuilt/models/manifest.json")
        model_manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        model_names = sorted([a["path"] for a in model_manifest["files"]] + ["manifest.json"])
        atomic_write_bytes(audio_root / "models/rom-files.mk", audio_mod["model_makefile"](model_names).encode("utf-8"))
        atomic_write_bytes(audio_root / "prebuilt/Android.bp", audio_mod["voice_blueprint"](model_names).encode("utf-8"))
        audio_lock = json.loads(lock_file.read_text(encoding="utf-8"))
        audio_mod["validate_inputs"](repo, audio_lock)
        return False
    except (ValueError, OSError, KeyError, json.JSONDecodeError) as exc:
        print(f"[nightly] TakuAudioEngine prebuilt/lock missing or drifted ({exc}); rebuilding from source...")

    shutil.rmtree(audio_root / "prebuilt", ignore_errors=True)
    audio_cache = base_dir / "audio-cache"
    _copy_dir_files(audio_cache / "downloads", audio_root / "out/downloads")
    _copy_dir_files(audio_cache / "network", audio_root / "out/network")

    dev_signing = repo / "out/development-signing"
    for key_name in ("platform.pk8", "platform.x509.pem"):
        src_key = HOST_AOSP_TEST_SECURITY / key_name
        dst_key = dev_signing / key_name
        if src_key.is_file() and not dst_key.exists():
            dst_key.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src_key, dst_key)

    audio_env = _prepare_audio_build_tools(base_dir, tool_env)
    _run_host_cmd(["bash", "system/audio-engine/build.sh", "--with-tts"], cwd=repo, env=audio_env)
    _run_host_cmd([sys.executable, "-B", "system/audio-engine/prepare-rom.py", "--write-lock"], cwd=repo, env=audio_env)
    _run_host_cmd([sys.executable, "-B", "system/audio-engine/prepare-rom.py"], cwd=repo, env=audio_env)

    _copy_dir_files(audio_root / "out/downloads", audio_cache / "downloads")
    _copy_dir_files(audio_root / "out/network", audio_cache / "network")

    dirty = subprocess.check_output(
        ["git", "status", "--porcelain", "--", "system/audio-engine/rom-input-lock.json"],
        cwd=repo,
        text=True,
    ).strip()
    if dirty:
        _git_commit_file(
            repo,
            "system/audio-engine/rom-input-lock.json",
            f"nightly: align TakuAudioEngine for {upstream_commit[:12]}",
            tool_env,
        )
    return True


def prepare_repo_workspace(repo: Path, base_dir: Path, upstream_commit: str,
                           sub_env: dict[str, str]) -> dict[str, object]:
    """Prepare npm deps, runtime assets, vector/appkit packs, and align drifted APKs."""
    asset_cache = base_dir / "asset-cache"
    npm_cache = base_dir / "npm-cache"
    gradle_home = base_dir / "gradle-home"
    asset_cache.mkdir(parents=True, exist_ok=True)
    npm_cache.mkdir(parents=True, exist_ok=True)
    gradle_home.mkdir(parents=True, exist_ok=True)

    host_path = f"/usr/local/bin:{sub_env.get('PATH', os.defpath)}"
    tool_env = {**sub_env, "PATH": host_path}

    seed_and_persist_assets(repo, asset_cache, persist=False)

    agent_app_dir = repo / "system/agent-app"
    _run_host_cmd(
        ["npm", "ci", "--ignore-scripts", "--no-fund", "--no-audit", "--cache", str(npm_cache)],
        cwd=agent_app_dir,
        env=tool_env,
    )
    if (agent_app_dir / "node_modules/react-native-enriched-markdown").is_dir():
        _run_host_cmd(["npm", "rebuild", "react-native-enriched-markdown"], cwd=agent_app_dir, env=tool_env)
    _run_host_cmd(["npm", "run", "patch:markdown"], cwd=agent_app_dir, env=tool_env)
    _run_host_cmd(["npm", "run", "prepare:feed-assets"], cwd=agent_app_dir, env=tool_env)

    aligned = False
    if _agent_ui_needs_rebuild(repo):
        print("[nightly] TakuAgent source drifted from runtime-assets.lock.json; rebuilding APK...")
        lock_assets = json.loads((repo / "image/runtime-assets.lock.json").read_text(encoding="utf-8"))["assets"]
        for item in lock_assets:
            if item["path"] != "system/agent-app/out/TakuAgent.apk":
                _run_host_cmd([sys.executable, "-B", "scripts/prepare-image-assets.py", "--asset", item["path"]],
                              cwd=repo, env=tool_env)
        android_env = {
            **tool_env,
            "ANDROID_HOME": str(AUDIO_SDK_DIR),
            "ANDROID_SDK_ROOT": str(AUDIO_SDK_DIR),
            "JAVA_HOME": str(DEFAULT_JAVA_HOME),
            "GRADLE_USER_HOME": str(gradle_home),
            "TAKU_AGENT_ARCHITECTURES": "arm64-v8a",
        }
        _run_host_cmd(["bash", "system/agent-app/scripts/build-android.sh"], cwd=repo, env=android_env)
        _run_host_cmd(
            [sys.executable, "-B", "image/agent_ui.py", "pin", "--local", "--tools", str(AUDIO_BUILD_TOOLS)],
            cwd=repo,
            env=tool_env,
        )
        _git_commit_file(
            repo,
            "image/runtime-assets.lock.json",
            f"nightly: align TakuAgent.apk for {upstream_commit[:12]}",
            tool_env,
        )
        aligned = True

    _run_host_cmd([sys.executable, "-B", "scripts/prepare-image-assets.py"], cwd=repo, env=tool_env)
    _run_host_cmd([sys.executable, "-B", "image/agent_ui.py", "check"], cwd=repo, env=tool_env)
    _run_host_cmd([sys.executable, "-B", "scripts/prepare-memory-vectors.py"], cwd=repo, env=tool_env)
    _run_host_cmd([sys.executable, "-B", "scripts/prepare-image-assets.py", "--app-kit-archive"],
                  cwd=repo, env=tool_env)

    audio_aligned = _ensure_audio_engine_inputs(repo, base_dir, upstream_commit, tool_env)

    seed_and_persist_assets(repo, asset_cache, persist=True)

    appkit_lock = json.loads((repo / "tooling/app-kit/toolchain.lock.json").read_text(encoding="utf-8"))
    appkit_name = appkit_lock["archive"]["githubRelease"]["asset"]
    appkit_archive = asset_cache / f"out/app-kit/{appkit_name}"
    if not appkit_archive.is_file():
        appkit_archive = repo / f"out/app-kit/{appkit_name}"

    return {
        "aligned": aligned,
        "audioAligned": audio_aligned,
        "alignedCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(),
        "assetCache": str(asset_cache),
        "appKitArchive": str(appkit_archive) if appkit_archive.is_file() else "",
    }


def resolve_builder_image(repo: Path) -> str:
    cfg = json.loads((repo / "image/build-config.json").read_text(encoding="utf-8"))
    preferred = str(cfg.get("builderImage", ""))
    override = os.environ.get("TAKU_NIGHTLY_BUILDER_IMAGE", DEFAULT_BUILDER_IMAGE)
    for image in (preferred, override, "taku-rom-builder:rom-20261118"):
        if not image:
            continue
        res = subprocess.run(["docker", "image", "inspect", "--format={{.Id}}", image],
                             capture_output=True, text=True)
        if res.returncode == 0 and res.stdout.strip():
            return res.stdout.strip()
    raise NightlyError("No compatible builder Docker image found on host")


@contextmanager
def overlay_mount(base_dir: Path, name: str):
    """Mount an OverlayFS over read-only /mnt/taku-build/source with guaranteed cleanup."""
    root = base_dir / name
    upper = root / "upper"
    work = root / "work"
    merged = root / "merged"
    for d in (upper, merged):
        d.mkdir(parents=True, exist_ok=True)
    # Unmount leftover mount from an aborted previous run before cleaning workdir.
    if subprocess.run(["mountpoint", "-q", str(merged)], stderr=subprocess.DEVNULL).returncode == 0:
        subprocess.run(["umount", str(merged)], check=False)
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True, exist_ok=True)

    opts = f"lowerdir={SOURCE_BASE_DIR},upperdir={upper},workdir={work},redirect_dir=on,metacopy=on"
    subprocess.run(["mount", "-t", "overlay", "overlay", "-o", opts, str(merged)], check=True)
    try:
        yield merged
    finally:
        for cid in subprocess.check_output(
            ["docker", "ps", "-aq", "--filter", f"name=^taku-nightly-{name}"],
            text=True,
        ).split():
            subprocess.run(["docker", "rm", "-f", cid], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if subprocess.run(["mountpoint", "-q", str(merged)], stderr=subprocess.DEVNULL).returncode == 0:
            if subprocess.run(["umount", str(merged)]).returncode != 0:
                subprocess.run(["umount", "-l", str(merged)], check=False)


def _read_mem_available_gib() -> float | None:
    """Return Linux MemAvailable in GiB, or None when unavailable."""
    meminfo = Path("/proc/meminfo")
    try:
        for line in meminfo.read_text(encoding="utf-8").splitlines():
            if line.startswith("MemAvailable:"):
                parts = line.split()
                if len(parts) >= 2:
                    return int(parts[1]) / (1024.0 * 1024.0)
    except (OSError, ValueError):
        return None
    return None


def _resolve_min_free_gib() -> float:
    raw = os.environ.get("TAKU_NIGHTLY_MIN_FREE_GIB", "").strip()
    if not raw:
        return DEFAULT_MIN_FREE_GIB
    try:
        val = float(raw)
    except ValueError as exc:
        raise NightlyError(f"Invalid TAKU_NIGHTLY_MIN_FREE_GIB: {raw!r}") from exc
    require(val >= 0.0, f"Invalid negative TAKU_NIGHTLY_MIN_FREE_GIB: {raw!r}")
    return val


def _check_disk_headroom(path: Path, *, min_free_gib: float, stage: str) -> float:
    """Log filesystem free space and fail fast if below min_free_gib."""
    usage = shutil.disk_usage(path)
    gib = float(1024 ** 3)
    free_gib = usage.free / gib
    total_gib = usage.total / gib
    print(
        f"[nightly] Disk {path} ({stage}): {free_gib:.1f} GiB free / {total_gib:.1f} GiB total",
        flush=True,
    )
    if min_free_gib > 0.0 and free_gib < min_free_gib:
        local_msg = (
            f"Insufficient disk space on {path} before {stage}: "
            f"{free_gib:.1f} GiB free < {min_free_gib:.1f} GiB required"
        )
        public_msg = (
            f"Insufficient disk space before {stage}: "
            f"{free_gib:.1f} GiB free < {min_free_gib:.1f} GiB required"
        )
        raise NightlyError(local_msg, public_message=public_msg)
    return free_gib


def _private_stage_log_path(base_dir: Path, build_number: str, stage: str) -> Path:
    """Return a root-only 0600 log path under base_dir/private-logs outside work_dir."""
    require(KEY_SEGMENT_RE.fullmatch(stage) is not None, f"Invalid sensitive stage name: {stage!r}")
    private_dir = base_dir / "private-logs"
    private_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(private_dir, 0o700)
    return private_dir / f"{build_number}-{stage}.log"


def _prune_private_logs(base_dir: Path, *, keep_count: int = KEEP_BUILDS * 4) -> None:
    """Retain only the newest private-logs entries so local sensitive logs stay bounded."""
    private_dir = base_dir / "private-logs"
    if not private_dir.is_dir():
        return
    entries = sorted(
        (p for p in private_dir.glob("*.log") if p.is_file() and not p.is_symlink()),
        key=lambda p: (p.name, p.stat().st_mtime),
        reverse=True,
    )
    for stale in entries[keep_count:]:
        stale.unlink(missing_ok=True)


def _move_file_atomic(src: Path, dst: Path) -> None:
    """Atomically move src to dst, falling back to stream copy + rename across filesystems (EXDEV)."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    try:
        src.replace(dst)
        return
    except OSError as exc:
        if exc.errno != errno.EXDEV:
            raise
    tmp_dst = dst.with_name(f".{dst.name}.{os.getpid()}.tmp")
    try:
        with src.open("rb") as reader, tmp_dst.open("wb") as writer:
            shutil.copyfileobj(reader, writer, 8 * 1024 * 1024)
            writer.flush()
            os.fsync(writer.fileno())
        os.replace(tmp_dst, dst)
    except Exception:
        tmp_dst.unlink(missing_ok=True)
        raise
    src.unlink(missing_ok=True)


def _prepare_exclusive_private_dir(path: Path) -> Path:
    """Create a fresh, non-symlink 0700 directory exclusively, rejecting symlink traversal."""
    require(not path.is_symlink(), f"Refusing symlink directory: {path}")
    if path.exists():
        require(path.is_dir() and not path.is_symlink(), f"Expected directory path: {path}")
        shutil.rmtree(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.mkdir(mode=0o700, exist_ok=False)
    os.chmod(path, 0o700)
    return path


@contextmanager
def tmpfs_mount(mount_path: Path, *, fallback_dir: Path, size_gib: int = SIGN_TMPFS_SIZE_GIB):
    """Mount a private RAM tmpfs for transient signing outputs, with safe NVMe fallback."""
    mem_avail = _read_mem_available_gib()
    min_ram = max(float(size_gib) + 16.0, SIGN_TMPFS_MIN_AVAIL_RAM_GIB)
    if os.geteuid() != 0 or mem_avail is None or mem_avail < min_ram:
        yield _prepare_exclusive_private_dir(fallback_dir), False
        return

    require(not mount_path.is_symlink(), f"Refusing symlink mount path: {mount_path}")
    mount_path.mkdir(parents=True, exist_ok=True)
    if subprocess.run(["mountpoint", "-q", str(mount_path)], stderr=subprocess.DEVNULL).returncode == 0:
        unmount_stale = subprocess.run(["umount", str(mount_path)], capture_output=True, text=True)
        if unmount_stale.returncode != 0:
            err = (unmount_stale.stderr or unmount_stale.stdout or f"exit {unmount_stale.returncode}").strip()
            print(
                f"[nightly] Warning: stale tmpfs mount busy ({err[:160]}); falling back to NVMe signing dir",
                flush=True,
            )
            yield _prepare_exclusive_private_dir(fallback_dir), False
            return

    res = subprocess.run(
        ["mount", "-t", "tmpfs", "-o", f"size={size_gib}G,mode=0700", "tmpfs", str(mount_path)],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        err = (res.stderr or res.stdout or f"exit {res.returncode}").strip()
        print(f"[nightly] Warning: tmpfs mount unavailable ({err[:160]}); falling back to NVMe signing dir", flush=True)
        if not mount_path.is_symlink():
            shutil.rmtree(mount_path, ignore_errors=True)
        yield _prepare_exclusive_private_dir(fallback_dir), False
        return

    try:
        yield mount_path, True
    finally:
        if subprocess.run(["mountpoint", "-q", str(mount_path)], stderr=subprocess.DEVNULL).returncode == 0:
            if subprocess.run(["umount", str(mount_path)]).returncode != 0:
                subprocess.run(["umount", "-l", str(mount_path)], check=False)
        if (
            not mount_path.is_symlink()
            and subprocess.run(["mountpoint", "-q", str(mount_path)], stderr=subprocess.DEVNULL).returncode != 0
        ):
            shutil.rmtree(mount_path, ignore_errors=True)


def _inspect_tokay_super_capacity(target_files_zip: Path, repo: Path) -> dict[str, object]:
    """Read 7-partition VAB super capacity metrics from a tokay target-files ZIP."""
    mb_path = repo / "image/mixed_build.py"
    spec = importlib.util.spec_from_file_location("taku_mixed_build_inspect", mb_path)
    assert spec and spec.loader
    mb = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mb)
    pack = mb.load_device("tokay")
    with zipfile.ZipFile(target_files_zip) as archive:
        misc = mb.properties(archive, "misc_info.txt")
        layout = mb.properties(archive, "dynamic_partitions_info.txt")
        summary = dict(mb.super_capacity_summary(archive, layout, misc, pack))
    summary["disableSparse"] = {
        part: misc.get(f"{part}_disable_sparse")
        for part in ("system", "system_ext", "product", "system_other")
        if f"{part}_disable_sparse" in misc
    }
    return summary


def _format_super_capacity_line(label: str, cap: dict[str, object]) -> str:
    mib = 1024.0 * 1024.0
    parts = cap.get("partitions") or []
    aligned = cap.get("alignedBytes") or {}
    assert isinstance(parts, list) and isinstance(aligned, dict)
    breakdown = " ".join(f"{p}={int(aligned[p]) / mib:.1f}" for p in parts if p in aligned)
    return (
        f"[nightly] tokay super capacity ({label}): "
        f"{len(parts)} parts={int(cap['factorySuperUsedBytes']) / mib:.1f}/{int(cap['superSizeBytes']) / mib:.1f} MiB super "
        f"(+{int(cap['headroomToSuperBytes']) / mib:.1f} MiB free), "
        f"error_limit={int(cap['factorySuperUsedBytes']) / mib:.1f}/{int(cap['errorLimitBytes']) / mib:.1f} MiB "
        f"(+{int(cap['headroomToErrorLimitBytes']) / mib:.1f} MiB free) [{breakdown}]"
    )


def docker_run_checked(
    *,
    container_name: str,
    image: str,
    mounts: list[tuple[Path, str, bool]],
    env: dict[str, str],
    cmd: list[str],
    log_path: Path,
    network: str = "none",
    cpus: int = 56,
    memory_gib: int = 210,
    swap_gib: int = 230,
    aosp_error_log: Path | None = None,
    sensitive_stage: str | None = None,
) -> None:
    subprocess.run(["docker", "rm", "-f", container_name], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    docker_cmd = [
        "docker", "run", "--rm",
        "--name", container_name,
        "--platform", "linux/amd64",
        f"--network={network}",
        f"--cpus={cpus}",
        f"--memory={memory_gib}g",
        f"--memory-swap={swap_gib}g",
        "--tmpfs", "/tmp:rw,exec,size=64g",
        "-e", "TMPDIR=/tmp",
    ]
    for src, dst, readonly in mounts:
        spec = f"type=bind,source={src},target={dst}" + (",readonly" if readonly else "")
        docker_cmd.extend(["--mount", spec])
    for key, val in env.items():
        docker_cmd.extend(["-e", f"{key}={val}"])
    docker_cmd.append(image)
    docker_cmd.extend(cmd)

    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_sig_before = _regular_file_signature(log_path)
    log_start_offset = log_sig_before[2] if log_sig_before is not None else 0
    err_sig_before = _regular_file_signature(aosp_error_log) if (aosp_error_log and not sensitive_stage) else None
    try:
        if sensitive_stage:
            fd = os.open(str(log_path), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            os.chmod(log_path, 0o600)
            with os.fdopen(fd, "ab") as log_file:
                proc = subprocess.run(docker_cmd, stdout=log_file, stderr=subprocess.STDOUT)
        else:
            with log_path.open("ab") as log_file:
                proc = subprocess.run(docker_cmd, stdout=log_file, stderr=subprocess.STDOUT)
        if proc.returncode != 0:
            if sensitive_stage:
                safe_msg = (
                    f"Sensitive stage {sensitive_stage} ({container_name}) failed "
                    f"(exit {proc.returncode}); inspect local VM log ({log_path.name})"
                )
                local_msg = (
                    f"Sensitive stage {sensitive_stage} ({container_name}) failed "
                    f"(exit {proc.returncode}); see {log_path}"
                )
                print(f"[nightly] {safe_msg}", file=sys.stderr)
                raise NightlyError(local_msg, public_message=safe_msg)

            aosp_err_text: str | None = None
            failed_ctx = ""
            tail = ""
            headline: str | None = None
            try:
                if aosp_error_log is not None:
                    err_sig_after = _regular_file_signature(aosp_error_log)
                    if err_sig_after is not None and err_sig_after != err_sig_before and err_sig_after[2] > 0:
                        aosp_err_text = _read_redacted_error_log(aosp_error_log)
                failed_ctx, tail = _scan_redacted_build_log(log_path, log_start_offset)
                headline = (
                    _extract_failure_headline(aosp_err_text or "")
                    or _extract_failure_headline(failed_ctx)
                    or _extract_failure_headline(tail)
                )
            except Exception as diag_exc:
                print(
                    f"[nightly] Warning: diagnostic extraction failed for {container_name} ({type(diag_exc).__name__})",
                    file=sys.stderr,
                )

            if aosp_err_text and aosp_err_text.strip():
                print(
                    f"[nightly] Container {container_name} AOSP error.log:\n{aosp_err_text.strip()[:4000]}",
                    file=sys.stderr,
                )
            if failed_ctx.strip() and failed_ctx.strip() not in tail:
                print(
                    f"[nightly] Container {container_name} FAILED context:\n{failed_ctx.strip()[:3000]}",
                    file=sys.stderr,
                )
            if tail.strip():
                print(f"[nightly] Container {container_name} error tail:\n{tail.strip()}", file=sys.stderr)

            summary_parts: list[str] = []
            if headline:
                summary_parts.append(headline)
            if aosp_err_text and aosp_err_text.strip():
                summary_parts.append(aosp_err_text.strip()[:1200])
            elif failed_ctx.strip():
                summary_parts.append(failed_ctx.strip()[:1200])
            elif tail.strip():
                summary_parts.append(tail.strip()[-3000:])
            detail = "\n".join(summary_parts)
            local_msg = f"Container {container_name} failed ({proc.returncode}):" + (f"\n{detail}" if detail else "")
            if headline:
                public_msg = redact_public_text(f"Container {container_name} failed ({proc.returncode}): {headline}")
            else:
                # All components of `detail` were stream-redacted from byte 0 / log_start_offset
                # before truncation, so slicing tail here cannot expose a detached PEM body.
                public_msg = redact_public_text(local_msg[:1200])
            raise NightlyError(local_msg, public_message=public_msg)
    finally:
        subprocess.run(["docker", "rm", "-f", container_name], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def _reset_patched_aosp_repos(
    *,
    merged: Path,
    builder_image: str,
    container_name: str,
    results_dir: Path,
    repos: tuple[str, ...],
) -> None:
    """Reset Taku-patched AOSP subprojects inside OverlayFS /src before integration."""
    if not repos:
        return
    print(f"[nightly] Resetting {len(repos)} patched AOSP subrepos via {container_name}...", flush=True)
    reset_script = (
        "set -euo pipefail\n"
        "cd /src\n"
        "for sub in \"$@\"; do\n"
        "  if [ -e \"$sub/.git\" ]; then\n"
        "    echo \"[nightly] resetting $sub\"\n"
        "    git -c safe.directory='*' -C \"$sub\" reset --hard HEAD\n"
        "    git -c safe.directory='*' -C \"$sub\" clean -fdx\n"
        "  fi\n"
        "done\n"
    )
    docker_run_checked(
        container_name=container_name,
        image=builder_image,
        mounts=[(merged, "/src", False)],
        env={},
        cmd=["bash", "-c", reset_script, "reset-aosp", *repos],
        log_path=results_dir / "reset-aosp.log",
        network="none",
        cpus=8,
        memory_gib=16,
        swap_gib=16,
    )


def _load_platform_manifest_pins(repo: Path) -> tuple[str, dict[str, str]]:
    """Read and validate the pinned LineageOS platform manifest commit and project revisions."""
    lock_path = repo / "image/source-lock.json"
    manifest_path = repo / "image/manifests/platform.xml"
    require(lock_path.is_file() and not lock_path.is_symlink(), f"Missing source lock: {lock_path}")
    require(manifest_path.is_file() and not manifest_path.is_symlink(), f"Missing platform manifest: {manifest_path}")
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    manifest_commit = str(lock.get("manifestCommit", ""))
    require(COMMIT_RE.fullmatch(manifest_commit) is not None,
            f"Invalid manifestCommit in source-lock.json: {manifest_commit!r}")
    expected_sha = str(lock.get("platformManifestSha256", ""))
    require(SHA256_RE.fullmatch(expected_sha) is not None,
            f"Invalid platformManifestSha256 in source-lock.json: {expected_sha!r}")
    require(sha256_file(manifest_path) == expected_sha,
            "image/manifests/platform.xml does not match image/source-lock.json")
    projects: dict[str, str] = {}
    for elem in ET.parse(manifest_path).getroot().findall("project"):
        raw_path = elem.attrib.get("path") or elem.attrib.get("name") or ""
        rel = PurePosixPath(raw_path)
        require(bool(raw_path) and not rel.is_absolute() and ".." not in rel.parts,
                f"Unsafe project path in platform.xml: {raw_path!r}")
        rev = elem.attrib.get("revision", "")
        require(COMMIT_RE.fullmatch(rev) is not None,
                f"Unpinned revision for {raw_path!r} in platform.xml: {rev!r}")
        projects[rel.as_posix()] = rev
    require(bool(projects), "image/manifests/platform.xml contains no projects")
    return manifest_commit, projects


def _read_repo_project_head(source_root: Path, rel_path: str) -> str | None:
    """Read a repo project's detached HEAD commit SHA strictly inside source_root."""
    root = source_root.resolve()
    repo_dir = root / rel_path
    try:
        resolved_repo = repo_dir.resolve()
    except OSError:
        return None
    if not resolved_repo.is_relative_to(root):
        return None
    git_entry = resolved_repo / ".git"
    try:
        if git_entry.is_dir():
            gitdir = git_entry.resolve()
        elif git_entry.is_file():
            if not git_entry.resolve().is_relative_to(root):
                return None
            first_line = git_entry.read_text(encoding="utf-8", errors="replace").splitlines()
            if not first_line or not first_line[0].startswith("gitdir:"):
                return None
            raw_gitdir = first_line[0].split(":", 1)[1].strip()
            gitdir = (resolved_repo / raw_gitdir).resolve()
        else:
            return None
        if not gitdir.is_relative_to(root):
            return None
        head_file = gitdir / "HEAD"
        if head_file.is_symlink() or not head_file.is_file():
            return None
        if not head_file.resolve().is_relative_to(root):
            return None
        head = head_file.read_text(encoding="utf-8", errors="replace").strip()
    except OSError:
        return None
    return head if COMMIT_RE.fullmatch(head) else None


def _find_platform_manifest_drift(source_root: Path, projects: dict[str, str]) -> list[tuple[str, str | None, str]]:
    """Return [(path, actual_head, expected_rev)] for every platform.xml project not at its pin."""
    drift: list[tuple[str, str | None, str]] = []
    for rel_path, expected_rev in sorted(projects.items()):
        actual = _read_repo_project_head(source_root, rel_path)
        if actual != expected_rev:
            drift.append((rel_path, actual, expected_rev))
    return drift


def _sync_platform_source_if_needed(
    *,
    target: str,
    repo: Path,
    merged: Path,
    input_dir: Path,
    base_dir: Path,
    results_dir: Path,
    build_number: str,
    builder_image: str,
    status_cb,
) -> bool:
    """Sync a non-tokay OverlayFS checkout to the pinned platform.xml whenever its HEADs drift."""
    manifest_commit, projects = _load_platform_manifest_pins(repo)
    drift = _find_platform_manifest_drift(merged, projects)
    if not drift:
        print(f"[nightly] {target} platform source matches pinned manifest ({len(projects)} projects)", flush=True)
        return False

    sample = ", ".join(
        f"{p} ({(actual or 'missing')[:12]}!={expected[:12]})"
        for p, actual, expected in drift[:3]
    )
    print(
        f"[nightly] {target} platform source drifted ({len(drift)}/{len(projects)} projects: {sample}); "
        f"syncing to {manifest_commit[:12]}...",
        flush=True,
    )
    status_cb(f"syncing:{target}")
    empty_ref = base_dir / "empty-ref"
    empty_ref.mkdir(parents=True, exist_ok=True)
    sync_script = (
        "set -euo pipefail\n"
        "cd /src\n"
        "export GIT_TERMINAL_PROMPT=0\n"
        "git config --global --add safe.directory '*'\n"
        "git config --global user.name 'Taku Image Builder'\n"
        "git config --global user.email 'taku-image@example.invalid'\n"
        "git config --global credential.helper ''\n"
        "git config --global http.version HTTP/1.1\n"
        "git config --global http.lowSpeedLimit 1024\n"
        "git config --global http.lowSpeedTime 60\n"
        "for sub in \"$@\"; do\n"
        "  if [ -e \"$sub/.git\" ]; then\n"
        "    echo \"[nightly] pre-sync reset $sub\"\n"
        "    git -C \"$sub\" reset --hard HEAD\n"
        "    git -C \"$sub\" clean -fdx\n"
        "  fi\n"
        "done\n"
        "rm -f .repo/local_manifests/taku-devices.xml\n"
        "manifest_commit=$(python3 - <<'PY'\n"
        "import hashlib, json, pathlib, re\n"
        "root = pathlib.Path('/taku/image')\n"
        "lock = json.loads((root / 'source-lock.json').read_text())\n"
        "if not re.fullmatch('[0-9a-f]{40}', lock['manifestCommit']):\n"
        "    raise SystemExit('Manifest commit must be pinned')\n"
        "if hashlib.sha256((root / 'manifests/platform.xml').read_bytes()).hexdigest() != lock['platformManifestSha256']:\n"
        "    raise SystemExit('Platform manifest does not match source lock')\n"
        "print(lock['manifestCommit'])\n"
        "PY\n"
        ")\n"
        "python3 /taku/image/init-source-manifest.py --source-root /src \\\n"
        "    --url https://github.com/LineageOS/android.git --commit \"$manifest_commit\" \\\n"
        "    --manifest /taku/image/manifests/platform.xml\n"
        "python3 /taku/image/prepare-reference-cache.py --source-root /src \\\n"
        "    --reference-root /previous --empty-reference-parent /previous\n"
        "repo sync --detach --force-sync -c -j4 --optimized-fetch --no-clone-bundle\n"
        "repo manifest -r -o /results/resolved-manifest.xml\n"
    )
    docker_run_checked(
        container_name=f"taku-nightly-{target}-sync-{build_number}",
        image=builder_image,
        mounts=[
            (merged, "/src", False),
            (input_dir, "/taku", True),
            (results_dir, "/results", False),
            (empty_ref, "/previous", True),
        ],
        env={},
        cmd=["bash", "-c", sync_script, "sync-platform", *PRE_SYNC_RESET_REPOS],
        log_path=results_dir / "sync.log",
        network="bridge",
        cpus=16,
        memory_gib=32,
        swap_gib=32,
    )
    post_drift = _find_platform_manifest_drift(merged, projects)
    if post_drift:
        post_sample = ", ".join(
            f"{p} ({(actual or 'missing')[:12]}!={expected[:12]})"
            for p, actual, expected in post_drift[:5]
        )
        raise NightlyError(
            f"{target} platform source still drifted after repo sync "
            f"({len(post_drift)}/{len(projects)} projects: {post_sample})"
        )
    print(f"[nightly] {target} platform source synced and verified ({len(projects)} projects)", flush=True)
    return True


def resolve_google_services_mount(repo: Path, asset_cache: Path, sub_env: dict[str, str]) -> tuple[Path, dict[str, object]]:
    gms_mod = runpy.run_path(str(repo / "image/google_services.py"))
    lock, lock_sha = gms_mod["load_lock"](repo / "image/google-services.lock.json")
    candidates = [HOST_GOOGLE_SERVICES_DIR, asset_cache / f"google-services/vendor_gapps-{lock['commit']}"]
    for cand in candidates:
        if cand.is_dir():
            try:
                gms_mod["verify_source"](cand, lock)
                return cand, {"commit": lock["commit"], "lockSha256": lock_sha,
                              "mountPath": "/src/vendor/gapps", "readOnly": True}
            except ValueError:
                pass
    _run_host_cmd([sys.executable, "-B", "scripts/google-services.py", "fetch"], cwd=repo, env=sub_env)
    fetched = gms_mod["cache_path"](repo, lock)
    gms_mod["verify_source"](fetched, lock)
    return fetched, {"commit": lock["commit"], "lockSha256": lock_sha,
                     "mountPath": "/src/vendor/gapps", "readOnly": True}


def cert_der_sha256(cert_path: Path) -> str:
    return sha256_bytes(ssl.PEM_cert_to_DER_cert(cert_path.read_text(encoding="ascii")))


def seal_tokay_extra_inputs(repo: Path, snapshot_dir: Path) -> str:
    """Seal gitignored audio makefiles/blueprints and memory assets into a tokay snapshot."""
    extra_rels: list[str] = [
        "system/audio-engine/models/rom-files.mk",
        "system/audio-engine/prebuilt/Android.bp",
    ]
    vec_lock_path = repo / "system/memory/vector-dependencies.json"
    if vec_lock_path.is_file():
        for entry in json.loads(vec_lock_path.read_text(encoding="utf-8")).get("assets", []):
            rel = str(entry.get("path", ""))
            if rel.endswith((".aar", ".jar")):
                extra_rels.append(rel)
    mem_assets_dir = repo / "system/memory/downloads/assets"
    if mem_assets_dir.is_dir():
        for p in sorted(mem_assets_dir.rglob("*")):
            if p.is_file() and not p.is_symlink():
                extra_rels.append(p.relative_to(repo).as_posix())

    manifest_path = snapshot_dir / "input-manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    by_path: dict[str, dict[str, str]] = {
        str(item["path"]): {"path": str(item["path"]), "sha256": str(item["sha256"])}
        for item in manifest.get("files", [])
    }

    for rel in sorted(set(extra_rels)):
        src = repo / rel
        require(src.is_file() and not src.is_symlink(), f"Missing required tokay extra input: {src}")
        dest = snapshot_dir / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dest)
        by_path[rel] = {"path": rel, "sha256": sha256_file(dest)}

    records = [by_path[name] for name in sorted(by_path)]
    digest = sha256_bytes(json.dumps(records, sort_keys=True).encode("utf-8"))
    manifest["files"] = records
    manifest["digest"] = digest
    atomic_write_json(manifest_path, manifest)
    return digest


def _apk_has_abi(apk_path: Path, abi: str) -> bool:
    if not apk_path.is_file():
        return False
    prefix = f"lib/{abi}/"
    with zipfile.ZipFile(apk_path) as archive:
        return any(name.startswith(prefix) and name.endswith(".so") for name in archive.namelist())


def _prepare_x86_64_agent_build(repo: Path, work_dir: Path, base_dir: Path,
                                sub_env: dict[str, str]) -> Path:
    """Build an isolated dual-ABI TakuAgent.apk for x86_64 without altering ARM64 repo state."""
    agent_dir = work_dir / "agent-build-x86_64"
    shutil.rmtree(agent_dir, ignore_errors=True)
    shutil.copytree(
        repo,
        agent_dir,
        symlinks=True,
        ignore=shutil.ignore_patterns("out"),
    )
    tool_env = {
        **sub_env,
        "PATH": f"/usr/local/bin:{sub_env.get('PATH', os.defpath)}",
        "ANDROID_HOME": str(AUDIO_SDK_DIR),
        "ANDROID_SDK_ROOT": str(AUDIO_SDK_DIR),
        "JAVA_HOME": str(DEFAULT_JAVA_HOME),
        "GRADLE_USER_HOME": str(base_dir / "gradle-home"),
        "TAKU_AGENT_ARCHITECTURES": "arm64-v8a,x86_64",
    }
    _run_host_cmd(["bash", "system/agent-app/scripts/build-android.sh"], cwd=agent_dir, env=tool_env)
    apk = agent_dir / "system/agent-app/out/TakuAgent.apk"
    require(_apk_has_abi(apk, "x86_64"), f"Rebuilt dual-ABI APK lacks x86_64 native libraries: {apk}")
    return agent_dir


def publish_acp_downloads(r2: R2Client, stage: Path) -> None:
    """Publish the exact sealed inputs before exposing any image that pins them."""
    pins = (stage / "downloads.txt").read_text().splitlines()
    names = [row.partition(" ")[0] for row in pins]
    legacy = ["node", "modules.tar.gz", "claude"]
    require(names in (legacy, legacy + ["opencode"]), "Missing ACP download pins")
    for name, row in zip(names, pins):
        if name == "claude":  # Vendor-hosted. Never mirror the Claude binary.
            continue
        path = stage / name
        digest = sha256_file(path)
        size = path.stat().st_size
        key = f"runtimes/sha256/{digest}/{name}"
        require(row == f"{name} {digest} {size} {DEFAULT_PUBLIC_URL}/{key}", f"Bad ACP pin for {name}")
        # Devices check the pinned SHA-256: hash what the store serves, reused or just uploaded.
        # A wrong object stops publication; its immutable key must be deleted before a rerun.
        stored = r2.object_sha256(key)
        if stored is None:
            r2.put_file(key, path, cache_control="public, max-age=31536000, immutable")
            stored = r2.object_sha256(key)
        require(stored is not None, f"Missing ACP object: {name}")
        require(stored == (size, digest),
                f"ACP object {key} does not match its pin (stored {stored[0]} bytes, SHA-256 {stored[1]}); delete it and rerun")


def verify_delivered_recovery_images(recovery_images: list[dict[str, object]], signing_evidence: Path) -> None:
    """Bind the recovery images delivered from the OTA payload to the signed images whose ramdisk
    trust stores image/sign-release.py unpacked and verified (release-signing.json)."""
    require(signing_evidence.is_file(), f"Missing release signing evidence: {signing_evidence}")
    evidence = json.loads(signing_evidence.read_text(encoding="utf-8"))
    verified = {str(record["file"]): str(record["sha256"])
                for record in (evidence.get("recoveryRamdisks") or {}).get("images", [])}
    delivered = {str(record["file"]): str(record["sha256"]) for record in recovery_images}
    require("vendor_boot.img" in verified,
            "Release signing evidence lacks the verified vendor_boot.img recovery trust store")
    require("vendor_boot.img" in delivered, "Packaged recovery images lack vendor_boot.img")
    for name in sorted(set(verified) & set(delivered)):
        require(delivered[name] == verified[name],
                f"Delivered {name} differs from the signed image whose recovery trust store was verified")


def _ndk_has_arm64_clang(ndk_dir: Path) -> bool:
    bin_dir = ndk_dir / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    clang = bin_dir / "clang"
    return (
        (bin_dir / "aarch64-linux-android30-clang").is_file()
        and (bin_dir / "llvm-strip").is_file()
        and (not clang.exists() or clang.is_symlink() or clang.read_bytes().startswith(b"\x7fELF"))
    )


def _ensure_android_ndk(base_dir: Path, tool_env: dict[str, str]) -> Path:
    """Locate or download and SHA-256 verify Android NDK r27d for libtakulut.so."""
    for candidate in (
        Path(tool_env["ANDROID_NDK_HOME"]) if tool_env.get("ANDROID_NDK_HOME") else None,
        base_dir / "camera-tools/android-ndk-r27d",
        Path("/mnt/taku-build/android-ndk-r27d"),
    ):
        if candidate is not None and _ndk_has_arm64_clang(candidate):
            return candidate

    tools_dir = base_dir / "camera-tools"
    tools_dir.mkdir(parents=True, exist_ok=True)
    archive = tools_dir / "android-ndk-r27d-linux.zip"
    if not _matches_asset(archive, ANDROID_NDK_R27D_SHA256, ANDROID_NDK_R27D_BYTES):
        tmp = archive.with_suffix(".zip.download")
        tmp.unlink(missing_ok=True)
        _run_host_cmd(
            [
                "curl", "--fail", "--silent", "--show-error", "--location",
                "--retry", "3", "--max-time", "300",
                ANDROID_NDK_R27D_URL, "--output", str(tmp),
            ],
            env=tool_env,
        )
        require(
            _matches_asset(tmp, ANDROID_NDK_R27D_SHA256, ANDROID_NDK_R27D_BYTES),
            "Downloaded android-ndk-r27d-linux.zip differs from pinned SHA-256/size",
        )
        tmp.replace(archive)

    ndk_dir = tools_dir / "android-ndk-r27d"
    if not _ndk_has_arm64_clang(ndk_dir):
        shutil.rmtree(ndk_dir, ignore_errors=True)
        _extract_zip_with_modes(archive, tools_dir)
    require(_ndk_has_arm64_clang(ndk_dir), f"Android NDK missing ARM64 clang toolchain: {ndk_dir}")
    return ndk_dir


def _prepare_camera_sdk_dir(base_dir: Path, tool_env: dict[str, str]) -> Path:
    """Return an Android SDK root ready for AGP 8.13.2 (SDK 36 / build-tools 36.0.0)."""
    for env_key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        raw = tool_env.get(env_key, "").strip()
        if raw:
            cand = Path(raw)
            if (cand / "platforms/android-36/source.properties").is_file() and (
                cand / "build-tools/36.0.0/source.properties"
            ).is_file():
                return cand
    if (AUDIO_SDK_DIR / "platforms/android-36/source.properties").is_file() and (
        AUDIO_SDK_DIR / "build-tools/36.0.0/source.properties"
    ).is_file():
        return AUDIO_SDK_DIR

    sdk_dir = base_dir / "camera-tools/sdk"
    (sdk_dir / "licenses").mkdir(parents=True, exist_ok=True)
    license_file = sdk_dir / "licenses/android-sdk-license"
    existing = license_file.read_text(encoding="utf-8") if license_file.is_file() else ""
    if ANDROID_SDK_LICENSE_HASH not in existing:
        license_file.write_text(existing + f"\n{ANDROID_SDK_LICENSE_HASH}\n", encoding="utf-8")
    bt_36 = sdk_dir / "build-tools/36.0.0"
    if not (bt_36 / "aapt2").is_file() and HOST_BUILD_TOOLS_ZIP.is_file():
        bt_parent = sdk_dir / "build-tools"
        _extract_zip_with_modes(HOST_BUILD_TOOLS_ZIP, bt_parent)
        if (bt_parent / "android-16").is_dir() and not bt_36.exists():
            (bt_parent / "android-16").rename(bt_36)
    return sdk_dir


def _ensure_tokay_tryon_inputs(
    repo: Path,
    base_dir: Path,
    asset_cache: Path,
    tool_env: dict[str, str],
) -> bool:
    """Download, verify, and stage locked TakuTryOn Soong archives for tokay Nightly."""
    helper = repo / "system/tryon/app/prepare-native-deps.py"
    lock_path = repo / "system/tryon/app/dependencies.lock.json"
    if not helper.is_file() or not lock_path.is_file():
        return False

    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    tryon_stage = base_dir / "tryon-deps"
    stage_downloads = tryon_stage / "downloads"
    stage_downloads.mkdir(parents=True, exist_ok=True)
    cache_roots = discover_cache_roots(asset_cache)

    for artifact in lock.get("artifacts", []):
        name = str(artifact["file"])
        expected_sha = str(artifact["sha256"])
        expected_bytes = int(artifact["bytes"])
        target = stage_downloads / name
        if _matches_asset(target, expected_sha, expected_bytes):
            continue
        for root in cache_roots:
            for rel in (f"system/tryon/app/downloads/{name}", f"tryon-deps/downloads/{name}"):
                cand = root / rel
                if _matches_asset(cand, expected_sha, expected_bytes):
                    shutil.copy2(cand, target)
                    break
            if _matches_asset(target, expected_sha, expected_bytes):
                break

    _run_host_cmd(
        [sys.executable, "-B", str(helper), "--download", "--soong", "--output", str(tryon_stage)],
        cwd=repo,
        env=tool_env,
    )
    soong_mod = runpy.run_path(str(helper))
    staged = soong_mod["soong_inputs"](repo)
    require(bool(staged), "TakuTryOn Soong inputs empty after prepare-native-deps.py --soong")

    cache_downloads = asset_cache / "system/tryon/app/downloads"
    cache_downloads.mkdir(parents=True, exist_ok=True)
    for rel in staged:
        src = repo / rel
        dst = cache_downloads / Path(rel).name
        if not dst.is_file() or sha256_file(dst) != sha256_file(src):
            shutil.copy2(src, dst)
    return True


def _ensure_tokay_camera_runtime(
    repo: Path,
    base_dir: Path,
    tool_env: dict[str, str],
) -> bool:
    """Build or reuse the source-matched Pixel 9 camera runtime payload for tokay Nightly."""
    runtime_py = repo / "system/camera-pipeline/pixel/integration/runtime.py"
    cal_path = repo / PIXEL_CAMERA_CALIBRATION_REL
    if not runtime_py.is_file() or not cal_path.is_file():
        return False

    runtime_mod = runpy.run_path(str(runtime_py))
    repo_runtime = repo / "out/pixel-camera-runtime"
    camera_cache = base_dir / "camera-cache"
    cached_runtime = camera_cache / "pixel-camera-runtime"

    def _valid_runtime(directory: Path) -> bool:
        if not (directory / "runtime-manifest.json").is_file():
            return False
        try:
            runtime_mod["package_files"](directory)
            return True
        except (SystemExit, OSError, ValueError, KeyError, json.JSONDecodeError):
            return False

    if _valid_runtime(repo_runtime):
        return True
    if _valid_runtime(cached_runtime):
        shutil.rmtree(repo_runtime, ignore_errors=True)
        shutil.copytree(cached_runtime, repo_runtime)
        require(_valid_runtime(repo_runtime), "Cached Pixel camera runtime failed validation after copy")
        return True

    print("[nightly] Pixel 9 camera runtime missing or drifted; building from source...", flush=True)
    deps_dir = camera_cache / "deps-mlkit"
    build_dir = camera_cache / "service-mlkit"
    gradle_home = base_dir / "gradle-home"
    deps_dir.mkdir(parents=True, exist_ok=True)
    gradle_home.mkdir(parents=True, exist_ok=True)

    fetch_cmd = [
        sys.executable, "-B", "system/camera-pipeline/ai-effect/fetch-dependencies.py",
        "--engine", "mlkit", "--output", str(deps_dir),
    ]
    modules_cache = gradle_home / "caches/modules-2/files-2.1"
    if modules_cache.is_dir():
        fetch_cmd.extend(["--gradle-cache", str(modules_cache)])
    _run_host_cmd(fetch_cmd, cwd=repo, env=tool_env)

    camera_env = _prepare_audio_build_tools(base_dir, tool_env)
    sdk_dir = _prepare_camera_sdk_dir(base_dir, tool_env)
    camera_env["ANDROID_SDK_ROOT"] = str(sdk_dir)
    camera_env["ANDROID_HOME"] = str(sdk_dir)
    camera_env["GRADLE_USER_HOME"] = str(gradle_home)
    if not camera_env.get("TAKU_LUT_CC") and not camera_env.get("TAKU_LUT_TOOLCHAIN"):
        camera_env["ANDROID_NDK_HOME"] = str(_ensure_android_ndk(base_dir, camera_env))

    agp_marker = gradle_home / "caches/modules-2/files-2.1/com.android.tools.build/gradle/8.13.2"
    sdk_ready = (sdk_dir / "platforms/android-36/source.properties").is_file() and (
        sdk_dir / "build-tools/36.0.0/source.properties"
    ).is_file()
    if not agp_marker.is_dir() or not sdk_ready:
        gradle_root = camera_cache / "gradle-toolchain"
        gradle_bin = gradle_root / "gradle-8.13/bin/gradle"
        if not gradle_bin.is_file():
            gradle_root.mkdir(parents=True, exist_ok=True)
            _extract_zip_with_modes(deps_dir / "gradle-8.13-bin.zip", gradle_root)
            gradle_bin.chmod(0o755)
        warm_build = camera_cache / "gradle-warm-build"
        warm_native = camera_cache / "gradle-warm-native"
        warm_native.mkdir(parents=True, exist_ok=True)
        _run_host_cmd(
            [
                str(gradle_bin), "-p", "system/camera-pipeline/ai-effect/mlkit-runtime",
                "--no-daemon", "--console=plain",
                "--project-cache-dir", str(gradle_home / "runtime-project-cache"),
                f"-PtakuMlkitDeps={deps_dir}",
                f"-PtakuMlkitBuild={warm_build}",
                f"-PtakuLutNativeDirectory={warm_native}",
                "assembleRelease",
            ],
            cwd=repo,
            env=camera_env,
        )

    _run_host_cmd(
        [
            sys.executable, "-B", "system/camera-pipeline/ai-effect/build-service.py",
            "--engine", "mlkit", "--deps", str(deps_dir), "--output", str(build_dir),
        ],
        cwd=repo,
        env=camera_env,
    )
    shutil.rmtree(repo_runtime, ignore_errors=True)
    _run_host_cmd(
        [
            sys.executable, "-B", "system/camera-pipeline/pixel/integration/runtime.py",
            "stage", "--build", str(build_dir), "--config", str(cal_path),
        ],
        cwd=repo,
        env=camera_env,
    )
    require(_valid_runtime(repo_runtime), "Staged Pixel 9 camera runtime failed verification")
    tmp_cache = camera_cache / ".pixel-camera-runtime.staging"
    shutil.rmtree(tmp_cache, ignore_errors=True)
    shutil.copytree(repo_runtime, tmp_cache)
    shutil.rmtree(cached_runtime, ignore_errors=True)
    tmp_cache.replace(cached_runtime)
    return True


def build_tokay_target(
    *,
    repo: Path,
    base_dir: Path,
    work_dir: Path,
    keys_dir: Path,
    build_number: str,
    builder_image: str,
    asset_cache: Path,
    appkit_archive: str,
    sub_env: dict[str, str],
    status_cb,
) -> dict[str, object]:
    status_cb("preparing:tokay")
    _ensure_file_digest()
    target_work = work_dir / "tokay"
    results_dir = target_work / "results"
    results_dir.mkdir(parents=True, exist_ok=True)
    snapshot_dir = target_work / "input"
    if snapshot_dir.exists():
        shutil.rmtree(snapshot_dir)

    snap_env = dict(sub_env)
    snap_env["PATH"] = f"/usr/local/bin:{snap_env.get('PATH', os.defpath)}"
    if appkit_archive:
        snap_env["TAKU_APP_KIT_ARCHIVE"] = appkit_archive

    tryon_enabled = _ensure_tokay_tryon_inputs(repo, base_dir, asset_cache, snap_env)
    camera_enabled = _ensure_tokay_camera_runtime(repo, base_dir, snap_env)

    snap_code = (
        "import json, sys\n"
        f"sys.path.insert(0, {str(repo / 'scripts')!r})\n"
        "import pixel9_image\n"
        f"snap, key = pixel9_image.snapshot(preinstall_tryon={tryon_enabled!r})\n"
        "print(json.dumps({'path': str(snap), 'digest': key}))\n"
    )
    if (repo / "scripts/pixel9-image.py").is_file() and not (repo / "scripts/pixel9_image.py").exists():
        snap_code = (
            "import json, runpy, sys\n"
            f"sys.path.insert(0, {str(repo / 'scripts')!r})\n"
            f"mod = runpy.run_path({str(repo / 'scripts/pixel9-image.py')!r})\n"
            f"snap, key = mod['snapshot'](preinstall_tryon={tryon_enabled!r})\n"
            "print(json.dumps({'path': str(snap), 'digest': key}))\n"
        )
    raw_snap = subprocess.check_output([sys.executable, "-B", "-c", snap_code], cwd=repo, env=snap_env, text=True)
    snap_info = json.loads(raw_snap.strip().splitlines()[-1])
    shutil.copytree(Path(snap_info["path"]), snapshot_dir)
    # Prevent unbounded accumulation of per-run snapshots inside persistent repo dir.
    shutil.rmtree(repo / "out/pixel9-android17/snapshots", ignore_errors=True)
    snap_digest = seal_tokay_extra_inputs(repo, snapshot_dir)
    snap_manifest = json.loads((snapshot_dir / "input-manifest.json").read_text(encoding="utf-8"))
    if tryon_enabled:
        require(snap_manifest.get("tryonPreinstall") is True, "Tokay snapshot missing tryonPreinstall marker")
    if camera_enabled:
        require(
            (snapshot_dir / "out/pixel-camera-runtime/runtime-manifest.json").is_file(),
            "Tokay snapshot missing sealed out/pixel-camera-runtime/runtime-manifest.json",
        )

    gms_path, gms_binding = resolve_google_services_mount(repo, asset_cache, snap_env)
    ime_sha = cert_der_sha256(keys_dir / "ime.x509.pem")
    carrier = None
    if (snapshot_dir / "image/carrier-defaults/manifest.json").is_file():
        carrier = runpy.run_path(str(snapshot_dir / "image/carrier_defaults.py"))["declaration"]()
    source_lock = json.loads((repo / "image/source-lock.json").read_text(encoding="utf-8"))
    actual_commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()

    run_input: dict[str, object] = {
        "snapshotDigest": snap_digest,
        "snapshotPath": str(snapshot_dir),
        "sourceCommit": actual_commit,
        "sourceTreeDirty": False,
        "container": f"taku-nightly-tokay-{build_number}",
        "volume": "taku-nightly-tokay-overlay",
        "referenceVolume": "none",
        "previousSourceVolume": "none",
        "builderImage": builder_image,
        "resumeCompile": False,
        "verifyOnly": False,
        "incrementalIntegration": False,
        "machineProfile": "n4-standard-64",
        "ninjaJobs": 48,
        "cpuQuota": 56,
        "memoryGiB": 210,
        "memoryAndSwapGiB": 230,
        "r8SerialGc": True,
        "soongGoMemoryLimitGiB": 64,
        "soongGoMaxProcs": 24,
        "platform": source_lock["platform"],
        "buildNumber": build_number,
        "buildVariant": "userdebug",
        "releaseHardened": False,
        "acpPreinstall": False,
        "imeSignerSha256": ime_sha,
        "googleServices": gms_binding,
    }
    if tryon_enabled:
        run_input["tryonPreinstall"] = True
    if camera_enabled:
        run_input["pixelCameraRuntime"] = True
    if any(item["path"] == "system/agent-app/out/TakuAgent.apk" for item in snap_manifest["files"]):
        ui_mod = runpy.run_path(str(repo / "image/agent_ui.py"))
        run_input["agentUi"] = ui_mod["input_identity"](ui_mod["validate_inputs"](snapshot_dir))
    if (snapshot_dir / "system/audio-engine/rom-input-lock.json").is_file():
        run_input["audioIntegration"] = {"lockSha256": sha256_file(snapshot_dir / "system/audio-engine/rom-input-lock.json")}
    if snap_manifest.get("integrationProfile"):
        run_input["integrationProfile"] = snap_manifest["integrationProfile"]
    if carrier:
        run_input["carrierDefaults"] = carrier

    atomic_write_json(results_dir / "run-input.json", run_input)
    atomic_write_json(results_dir / "status.json", {
        "phase": "initialize",
        "updatedAt": utc_now().isoformat(),
        "romBuilt": False,
        "physicalDeviceVerified": False,
    })

    checkpoint_dir = base_dir / "tokay/checkpoint"
    checkpoint_files = ("resolved-manifest.xml", "resolved-kernel-manifest.xml", "kernel-artifacts.json")
    empty_ref = base_dir / "empty-ref"
    kernel_cache = base_dir / "kernel-cache"
    empty_ref.mkdir(parents=True, exist_ok=True)
    kernel_cache.mkdir(parents=True, exist_ok=True)

    unsigned_capacity: dict[str, object] | None = None
    signed_capacity: dict[str, object] | None = None
    sign_check_log = _private_stage_log_path(base_dir, build_number, "sign-check")
    keys_add_log = _private_stage_log_path(base_dir, build_number, "keys-add-missing")
    sign_recheck_log = _private_stage_log_path(base_dir, build_number, "sign-recheck")
    sign_log = _private_stage_log_path(base_dir, build_number, "sign-release")

    with ExitStack() as sign_stack:
        with overlay_mount(base_dir, "tokay") as merged:
            incremental = False
            if all((checkpoint_dir / name).is_file() for name in checkpoint_files):
                for name in checkpoint_files:
                    shutil.copy2(checkpoint_dir / name, results_dir / name)
                try:
                    docker_run_checked(
                        container_name=f"taku-nightly-tokay-chk-{build_number}",
                        image=builder_image,
                        mounts=[(merged, "/src", True), (snapshot_dir, "/taku", True), (results_dir, "/results", False)],
                        env={},
                        cmd=["python3", "/taku/image/check-incremental.py"],
                        log_path=results_dir / "incremental-preflight.log",
                        network="none",
                        cpus=8,
                        memory_gib=16,
                        swap_gib=16,
                    )
                    incremental = True
                except NightlyError as exc:
                    print(f"[nightly] tokay incremental preflight fell back to full sync: {exc}")
                    for name in (*checkpoint_files, "incremental-check.json"):
                        (results_dir / name).unlink(missing_ok=True)

            run_input["incrementalIntegration"] = incremental
            atomic_write_json(results_dir / "run-input.json", run_input)

            _reset_patched_aosp_repos(
                merged=merged,
                builder_image=builder_image,
                container_name=f"taku-nightly-tokay-reset-{build_number}",
                results_dir=results_dir,
                repos=(
                    PATCHED_AOSP_REPOS_COMMON
                    if incremental
                    else (*PATCHED_AOSP_REPOS_WITH_AV, *BUILD_WORKAROUND_REPOS)
                ),
            )

            status_cb(f"building:tokay({'incremental' if incremental else 'full-sync'})")
            build_mounts = [
                (merged, "/src", False),
                (snapshot_dir, "/taku", True),
                (results_dir, "/results", False),
                (gms_path, "/src/vendor/gapps", True),
            ]
            build_env = {
                "TAKU_BUILD_VARIANT": "userdebug",
                "TAKU_RELEASE_HARDENED": "false",
                "TAKU_IME_SIGNER_SHA256": ime_sha,
            }
            if tryon_enabled:
                build_env["TAKU_PREINSTALL_TRYON"] = "true"
            if incremental:
                build_cmd = ["bash", "/taku/image/build.sh", "--incremental"]
                net_mode = "none"
            else:
                build_mounts.extend([
                    (empty_ref, "/reference", True),
                    (empty_ref, "/previous", True),
                    (kernel_cache, "/kernel-cache", False),
                ])
                build_env["TAKU_KERNEL_CACHE_DIR"] = "/kernel-cache"
                build_env["TAKU_KERNEL_BUILDER_IMAGE_ID"] = builder_image
                build_cmd = ["bash", "/taku/image/build.sh", "--kernel-cache-dir", "/kernel-cache"]
                net_mode = "bridge"

            docker_run_checked(
                container_name=f"taku-nightly-tokay-{build_number}",
                image=builder_image,
                mounts=build_mounts,
                env=build_env,
                cmd=build_cmd,
                log_path=results_dir / "build.log",
                network=net_mode,
                aosp_error_log=merged / "out/error.log",
            )

            # Save resolved manifests/kernel proof as checkpoint for future incremental runs.
            if all((results_dir / name).is_file() for name in checkpoint_files):
                checkpoint_dir.mkdir(parents=True, exist_ok=True)
                for name in checkpoint_files:
                    shutil.copy2(results_dir / name, checkpoint_dir / name)

            # Locate produced target-files package and collect unsigned super capacity before overlay unmount.
            tf_dir = merged / "out/target/product/tokay/obj/PACKAGING/target_files_intermediates"
            tf_zips = sorted(p for p in tf_dir.glob("*.zip") if p.is_file())
            require(len(tf_zips) == 1, f"Expected 1 tokay target-files ZIP in {tf_dir}, found {len(tf_zips)}")
            unsigned_capacity = _inspect_tokay_super_capacity(tf_zips[0], repo)
            print(_format_super_capacity_line("unsigned", unsigned_capacity), flush=True)
            container_tf = f"/src/out/target/product/tokay/obj/PACKAGING/target_files_intermediates/{tf_zips[0].name}"

            # Ensure otatools are present in /src/out/host/linux-x86/bin before signing.
            host_bin = merged / "out/host/linux-x86/bin"
            if any(not os.access(host_bin / tool, os.X_OK) for tool in REQUIRED_OTA_HOST_TOOLS):
                status_cb("building:tokay(otatools)")
                otatools_script = (
                    "set -eo pipefail; cd /src; export SOONG_NINJA=ninja GOMEMLIMIT=64GiB GOMAXPROCS=24 GODEBUG=asyncpreemptoff=1; "
                    "unset SOONG_UI_NINJA_ARGS; "
                    "source build/envsetup.sh; source vendor/lineage/vars/aosp_target_release; "
                    "lunch \"lineage_tokay-${aosp_target_release}-userdebug\"; m -j48 otatools"
                )
                docker_run_checked(
                    container_name=f"taku-nightly-tokay-ota-{build_number}",
                    image=builder_image,
                    mounts=[(merged, "/src", False), (gms_path, "/src/vendor/gapps", True)],
                    env={},
                    cmd=["bash", "-c", otatools_script],
                    log_path=results_dir / "otatools.log",
                    network="none",
                    aosp_error_log=merged / "out/error.log",
                )
                still_missing = [tool for tool in REQUIRED_OTA_HOST_TOOLS if not os.access(host_bin / tool, os.X_OK)]
                require(not still_missing, "m otatools did not provide host tools: " + ", ".join(still_missing))

            # Ensure nightly-keys covers any newly introduced APEX modules without leaking key diagnostics.
            check_cmd = [
                "docker", "run", "--rm", "--platform", "linux/amd64", "--network=none",
                "--mount", f"type=bind,source={keys_dir},target=/keys,readonly",
                "--mount", f"type=bind,source={merged},target=/src,readonly",
                "--mount", f"type=bind,source={snapshot_dir},target=/taku,readonly",
                "--mount", f"type=bind,source={results_dir},target=/results",
                builder_image,
                "python3", "/taku/image/sign-release.py", "--check",
                "--keys", "/keys", "--source-root", "/src",
                "--target-files", container_tf, "--output", "/results/signed",
            ]
            check_res = subprocess.run(check_cmd, capture_output=True, text=True)
            if check_res.returncode != 0:
                check_out = (check_res.stderr or "") + ("\n" + check_res.stdout if check_res.stdout else "")
                atomic_write_bytes(sign_check_log, check_out.encode("utf-8", errors="replace"), mode=0o600)
                require(
                    "Missing release keys:" in (check_res.stderr or ""),
                    f"sign-release --check failed ({check_res.returncode}); see {sign_check_log}",
                    public_message=(
                        f"Sensitive stage sign-release-check failed (exit {check_res.returncode}); "
                        f"inspect local VM log ({sign_check_log.name})"
                    ),
                )
                docker_run_checked(
                    container_name=f"taku-nightly-tokay-keys-{build_number}",
                    image=builder_image,
                    mounts=[
                        (keys_dir, "/keys", False),
                        (merged, "/src", True),
                        (repo, "/repo", True),
                    ],
                    env={},
                    cmd=[
                        "python3", "/repo/scripts/make-release-keys.py", "/keys", "--add-missing",
                        "--target-files", container_tf,
                        "--subject", "/C=US/O=Taku OS/OU=Nightly/CN=Taku OS Nightly",
                    ],
                    log_path=keys_add_log,
                    network="none",
                    cpus=8,
                    memory_gib=16,
                    swap_gib=16,
                    sensitive_stage="keys-add-missing",
                )
                recheck = subprocess.run(check_cmd, capture_output=True, text=True)
                if recheck.returncode != 0:
                    recheck_out = (recheck.stderr or "") + ("\n" + recheck.stdout if recheck.stdout else "")
                    atomic_write_bytes(
                        sign_recheck_log,
                        recheck_out.encode("utf-8", errors="replace"),
                        mode=0o600,
                    )
                require(
                    recheck.returncode == 0,
                    f"sign-release --check failed after adding missing keys ({recheck.returncode}); see {sign_recheck_log}",
                    public_message=(
                        f"Sensitive stage sign-release-recheck failed (exit {recheck.returncode}); "
                        f"inspect local VM log ({sign_recheck_log.name})"
                    ),
                )

            status_cb("signing:tokay")
            signed_dir, signed_on_tmpfs = sign_stack.enter_context(
                tmpfs_mount(
                    target_work / "signed-tmpfs",
                    fallback_dir=target_work / "signed-nvme",
                    size_gib=SIGN_TMPFS_SIZE_GIB,
                )
            )
            require(not signed_dir.is_symlink() and signed_dir.is_dir(), f"Invalid signing output dir: {signed_dir}")
            min_free = _resolve_min_free_gib()
            sign_min_free = (
                (min(min_free, SIGN_TMPFS_NVME_MIN_FREE_GIB) if signed_on_tmpfs else max(min_free, SIGN_NVME_MIN_FREE_GIB))
                if min_free > 0.0
                else 0.0
            )
            _check_disk_headroom(base_dir, min_free_gib=sign_min_free, stage="signing:tokay")
            print(
                f"[nightly] Signing tokay output dir: {'RAM tmpfs' if signed_on_tmpfs else 'NVMe fallback'}",
                flush=True,
            )
            for child in list(signed_dir.iterdir()):
                if child.is_dir() and not child.is_symlink():
                    shutil.rmtree(child)
                else:
                    child.unlink(missing_ok=True)
            docker_run_checked(
                container_name=f"taku-nightly-tokay-sign-{build_number}",
                image=builder_image,
                mounts=[
                    (keys_dir, "/keys", True),
                    (merged, "/src", False),
                    (snapshot_dir, "/taku", True),
                    (signed_dir, "/sign-out", False),
                ],
                env={},
                cmd=[
                    "python3", "/taku/image/sign-release.py",
                    "--keys", "/keys", "--source-root", "/src",
                    "--target-files", container_tf, "--output", "/sign-out",
                ],
                log_path=sign_log,
                network="none",
                sensitive_stage="sign-release",
            )

        signed_ota = signed_dir / "signed-full-ota.zip"
        require(signed_ota.is_file(), f"Missing signed OTA: {signed_ota}")

        branding = json.loads((repo / "image/product-branding.json").read_text(encoding="utf-8"))
        version = str(branding.get("productVersion", "1.4.4"))
        full_filename = f"TakuOS-nightly-tokay-{build_number}-full.zip"
        recovery_filename = f"TakuOS-nightly-tokay-{build_number}-recovery.zip"

        # Extract & cryptographically verify recovery boot stack from signed-full-ota.zip.
        pub_spec = importlib.util.spec_from_file_location("publish_rom_release", repo / "scripts/publish-rom-release.py")
        assert pub_spec and pub_spec.loader
        pub = importlib.util.module_from_spec(pub_spec)
        pub_spec.loader.exec_module(pub)

        full_bytes = signed_ota.stat().st_size
        full_sha256 = sha256_file(signed_ota)
        packaged = pub.package_release(
            full_url=f"https://worker.taku.ai/os-update/v1/download/taku-os/android/tokay/releases/{build_number}-{snap_digest[:16]}/{sha256_bytes(b'')}/full.zip",
            full_bytes=full_bytes,
            full_sha256=full_sha256,
            version=version,
            output_dir=target_work / "packaged",
            repo="Taku-OS/taku-os",
            local_full_zip=signed_ota,
            verify_full_sha256=True,
            include_full_ota=False,
        )
        verify_delivered_recovery_images(packaged["manifest"]["recoveryImages"],  # type: ignore[index]
                                         signed_dir / "release-signing.json")
        src_recovery = Path(packaged["recoveryZipPath"])  # type: ignore[arg-type]
        recovery_out = target_work / recovery_filename
        src_recovery.replace(recovery_out)

        with zipfile.ZipFile(signed_ota) as zf:
            meta = pub.parse_ota_metadata(zf.read("META-INF/com/android/metadata").decode("utf-8"))
        require(meta.get("post-build", "").endswith("/release-keys"), "Signed tokay OTA is not release-keys")
        post_timestamp = int(meta["post-timestamp"])

        signed_tf = signed_dir / "signed-target_files.zip"
        if signed_tf.is_file():
            signed_capacity = _inspect_tokay_super_capacity(signed_tf, repo)
            print(_format_super_capacity_line("signed", signed_capacity), flush=True)

        # Move signed OTA out of RAM tmpfs/signing dir and release giant intermediate zips immediately.
        full_out = target_work / full_filename
        _move_file_atomic(signed_ota, full_out)
        for extra in ("signed-target_files.zip", "signed-img.zip"):
            (signed_dir / extra).unlink(missing_ok=True)

    partition_capacity: dict[str, object] = {}
    if unsigned_capacity is not None:
        partition_capacity["unsigned"] = unsigned_capacity
    if signed_capacity is not None:
        partition_capacity["signed"] = signed_capacity

    return {
        "target": "tokay",
        "version": version,
        "buildNumber": build_number,
        "postTimestamp": post_timestamp,
        "buildFingerprint": meta.get("post-build", ""),
        "securityPatch": meta.get("post-security-patch-level", ""),
        "incremental": incremental,
        "partitionCapacity": partition_capacity,
        "files": {
            "fullOta": {
                "filename": full_filename,
                "localPath": str(full_out),
                "r2RelKey": "tokay/full.zip",
                "bytes": full_bytes,
                "sha256": full_sha256,
                "contentType": "application/zip",
            },
            "recovery": {
                "filename": recovery_filename,
                "localPath": str(recovery_out),
                "r2RelKey": "tokay/recovery.zip",
                "bytes": recovery_out.stat().st_size,
                "sha256": sha256_file(recovery_out),
                "contentType": "application/zip",
            },
        },
        "recoveryImages": packaged["manifest"]["recoveryImages"],  # type: ignore[index]
    }


def _seal_emulator_input(
    *,
    repo: Path,
    base_dir: Path,
    arch: str,
    input_dir: Path,
    asset_cache: Path,
    appkit_archive: str,
    sub_env: dict[str, str],
    agent_build: Path | None = None,
) -> Path:
    if input_dir.exists():
        return input_dir
    audio_env = _prepare_audio_build_tools(base_dir, sub_env)
    build_tools = Path(audio_env["ANDROID_SDK_ROOT"]) / "build-tools/36.0.0"
    if not (build_tools / "aapt2").is_file():
        build_tools = AUDIO_BUILD_TOOLS
    env = {**audio_env, "PATH": f"/usr/local/bin:{audio_env.get('PATH', os.defpath)}"}
    if appkit_archive and arch == "arm64":
        env["TAKU_APP_KIT_ARCHIVE"] = appkit_archive
    launcher = (
        "import hashlib, runpy, sys\n"
        "if not hasattr(hashlib, 'file_digest'):\n"
        "    def _fd(fileobj, digest, /):\n"
        "        h = hashlib.new(digest) if isinstance(digest, str) else digest()\n"
        "        for chunk in iter(lambda: fileobj.read(1048576), b''):\n"
        "            h.update(chunk)\n"
        "        return h\n"
        "    hashlib.file_digest = _fd\n"
        "sys.argv = sys.argv[1:]\n"
        "runpy.run_path(sys.argv[0], run_name='__main__')\n"
    )
    _run_host_cmd(
        [
            sys.executable, "-B", "-c", launcher,
            str(repo / "image/emulator/prepare-input.py"),
            "--arch", arch,
            "--source", str(repo),
            "--agent-build", str(agent_build or repo),
            "--tools", str(build_tools),
            "--cache", str(asset_cache),
            "--output", str(input_dir),
        ],
        cwd=repo,
        env=env,
    )
    return input_dir


def build_emulator_target(
    *,
    target: str,
    arch: str,
    repo: Path,
    base_dir: Path,
    work_dir: Path,
    build_number: str,
    builder_image: str,
    asset_cache: Path,
    appkit_archive: str,
    sub_env: dict[str, str],
    status_cb,
) -> dict[str, object]:
    status_cb(f"preparing:{target}")
    agent_build = repo
    if arch == "x86_64" and not _apk_has_abi(repo / "system/agent-app/out/TakuAgent.apk", "x86_64"):
        agent_build = _prepare_x86_64_agent_build(repo, work_dir, base_dir, sub_env)
    input_dir = _seal_emulator_input(
        repo=repo,
        base_dir=base_dir,
        arch=arch,
        input_dir=work_dir / f"emulator-input-{arch}",
        asset_cache=asset_cache,
        appkit_archive=appkit_archive,
        sub_env=sub_env,
        agent_build=agent_build,
    )
    results_dir = work_dir / target / "results"
    results_dir.mkdir(parents=True, exist_ok=True)

    with overlay_mount(base_dir, target) as merged:
        _sync_platform_source_if_needed(
            target=target,
            repo=repo,
            merged=merged,
            input_dir=input_dir,
            base_dir=base_dir,
            results_dir=results_dir,
            build_number=build_number,
            builder_image=builder_image,
            status_cb=status_cb,
        )
        status_cb(f"building:{target}")
        _reset_patched_aosp_repos(
            merged=merged,
            builder_image=builder_image,
            container_name=f"taku-nightly-{target}-reset-{build_number}",
            results_dir=results_dir,
            repos=PATCHED_AOSP_REPOS_WITH_AV,
        )
        docker_run_checked(
            container_name=f"taku-nightly-{target}-{build_number}",
            image=builder_image,
            mounts=[(merged, "/src", False), (input_dir, "/taku", True), (results_dir, "/results", False)],
            env={
                "TAKU_EMULATOR_ARCH": arch,
                "TAKU_INCLUDE_GOOGLE_APPS": "false",
                "TAKU_EMULATOR_JOBS": "48",
                "TAKU_EMULATOR_BUILD_NUMBER": build_number,
            },
            cmd=["bash", "/taku/image/devices/emu64a/build.sh"],
            log_path=results_dir / "build.log",
            network="none",
            aosp_error_log=merged / "out/error.log",
        )

    tar_path = results_dir / "images.tar.gz"
    meta_path = results_dir / "images.json"
    require(tar_path.is_file() and meta_path.is_file(), f"Missing {target} output files in {results_dir}")
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    return {
        "target": target,
        "arch": arch,
        "product": meta.get("product"),
        "distribution": meta.get("distribution", "open-source"),
        "files": {
            "imagesTarGz": {
                "filename": f"TakuOS-nightly-{target}-{build_number}-images.tar.gz",
                "localPath": str(tar_path),
                "r2RelKey": f"{target}/images.tar.gz",
                "bytes": tar_path.stat().st_size,
                "sha256": sha256_file(tar_path),
                "contentType": "application/gzip",
            },
            "imagesJson": {
                "filename": "images.json",
                "localPath": str(meta_path),
                "r2RelKey": f"{target}/images.json",
                "bytes": meta_path.stat().st_size,
                "sha256": sha256_file(meta_path),
                "contentType": "application/json",
            },
        },
    }


def build_gsi_target(
    *,
    repo: Path,
    base_dir: Path,
    work_dir: Path,
    build_number: str,
    builder_image: str,
    asset_cache: Path,
    appkit_archive: str,
    sub_env: dict[str, str],
    status_cb,
) -> dict[str, object]:
    status_cb("preparing:gsi_arm64")
    input_dir = _seal_emulator_input(
        repo=repo,
        base_dir=base_dir,
        arch="arm64",
        input_dir=work_dir / "emulator-input-arm64",
        asset_cache=asset_cache,
        appkit_archive=appkit_archive,
        sub_env=sub_env,
    )
    results_dir = work_dir / "gsi_arm64/results"
    results_dir.mkdir(parents=True, exist_ok=True)

    try:
        with overlay_mount(base_dir, "gsi_arm64") as merged:
            _sync_platform_source_if_needed(
                target="gsi_arm64",
                repo=repo,
                merged=merged,
                input_dir=input_dir,
                base_dir=base_dir,
                results_dir=results_dir,
                build_number=build_number,
                builder_image=builder_image,
                status_cb=status_cb,
            )
            status_cb("building:gsi_arm64")
            _reset_patched_aosp_repos(
                merged=merged,
                builder_image=builder_image,
                container_name=f"taku-nightly-gsi_arm64-reset-{build_number}",
                results_dir=results_dir,
                repos=PATCHED_AOSP_REPOS_WITH_AV,
            )
            docker_run_checked(
                container_name=f"taku-nightly-gsi_arm64-{build_number}",
                image=builder_image,
                mounts=[(merged, "/src", False), (input_dir, "/taku", True), (results_dir, "/results", False)],
                env={
                    "TAKU_GSI_BUILD_NUMBER": build_number,
                    "TAKU_GSI_JOBS": "48",
                    "TAKU_RELEASE_HARDENED": "false",
                    "TAKU_INCLUDE_GOOGLE_APPS": "false",
                    "GOMEMLIMIT": "80GiB",
                    "GOMAXPROCS": "24",
                    "GODEBUG": "asyncpreemptoff=1",
                },
                cmd=["bash", "/taku/image/gsi/build.sh"],
                log_path=results_dir / "build.log",
                network="none",
                aosp_error_log=merged / "out/error.log",
            )
    finally:
        # gsi_arm64 runs on-demand; clear persistent overlay dirs to avoid exhausting 1 TB NVMe.
        shutil.rmtree(base_dir / "gsi_arm64/upper", ignore_errors=True)
        shutil.rmtree(base_dir / "gsi_arm64/work", ignore_errors=True)

    dsu_dir = results_dir / "dsu"
    stem = f"taku-gsi-arm64-{build_number}"
    dsu_zip = dsu_dir / f"{stem}-dsu.zip"
    sys_gz = dsu_dir / f"{stem}.system.img.gz"
    dsu_manifest = dsu_dir / "dsu-manifest.json"
    dsu_sha = dsu_dir / "SHA256SUMS"
    require(dsu_zip.is_file() and sys_gz.is_file() and dsu_manifest.is_file() and dsu_sha.is_file(),
            f"Missing GSI outputs in {dsu_dir}")
    return {
        "target": "gsi_arm64",
        "arch": "arm64",
        "files": {
            "dsuZip": {
                "filename": dsu_zip.name,
                "localPath": str(dsu_zip),
                "r2RelKey": f"gsi_arm64/{dsu_zip.name}",
                "bytes": dsu_zip.stat().st_size,
                "sha256": sha256_file(dsu_zip),
                "contentType": "application/zip",
            },
            "systemImgGz": {
                "filename": sys_gz.name,
                "localPath": str(sys_gz),
                "r2RelKey": f"gsi_arm64/{sys_gz.name}",
                "bytes": sys_gz.stat().st_size,
                "sha256": sha256_file(sys_gz),
                "contentType": "application/gzip",
            },
            "dsuManifest": {
                "filename": dsu_manifest.name,
                "localPath": str(dsu_manifest),
                "r2RelKey": "gsi_arm64/dsu-manifest.json",
                "bytes": dsu_manifest.stat().st_size,
                "sha256": sha256_file(dsu_manifest),
                "contentType": "application/json",
            },
            "dsuSha256Sums": {
                "filename": dsu_sha.name,
                "localPath": str(dsu_sha),
                "r2RelKey": "gsi_arm64/SHA256SUMS",
                "bytes": dsu_sha.stat().st_size,
                "sha256": sha256_file(dsu_sha),
                "contentType": "text/plain; charset=utf-8",
            },
        },
    }


def prune_r2_builds(r2: R2Client, *, keep_count: int = KEEP_BUILDS, retain_id: str | None = None) -> list[str]:
    all_keys = r2.list_prefix("builds/")
    by_build: dict[str, list[str]] = {}
    for key in all_keys:
        parts = key.split("/")
        if len(parts) >= 3 and BUILD_ID_RE.fullmatch(parts[1]):
            by_build.setdefault(parts[1], []).append(key)

    ordered_ids = sorted(by_build.keys(), reverse=True)
    keep_ids = set(ordered_ids[:keep_count])
    if retain_id:
        keep_ids.add(retain_id)

    deleted: list[str] = []
    for bid, keys in sorted(by_build.items()):
        if bid in keep_ids:
            continue
        for key in keys:
            r2.delete_object(key)
            deleted.append(key)
    return deleted


def build_tokay_ota_feed(
    *,
    existing_feed: dict[str, object] | None,
    tokay_target: dict[str, object],
    active_build_ids: set[str],
    max_entries: int = KEEP_BUILDS,
) -> dict[str, object]:
    full = tokay_target["fullOta"]
    assert isinstance(full, dict)
    new_entry = {
        "datetime": int(tokay_target["postTimestamp"]),
        "filename": str(full["filename"]),
        "id": str(full["sha256"]),
        "romtype": "nightly",
        "size": int(full["bytes"]),
        "url": str(full["url"]),
        "version": str(tokay_target["version"]),
    }
    entries: list[dict[str, object]] = [new_entry]
    seen_ids = {new_entry["id"]}
    for old in (existing_feed or {}).get("response", []) if isinstance(existing_feed, dict) else []:
        if not isinstance(old, dict):
            continue
        oid = str(old.get("id", ""))
        url = str(old.get("url", ""))
        if not oid or oid in seen_ids:
            continue
        # Only retain prior entries whose R2 build directory was not pruned.
        m = re.search(r"/builds/([^/]+)/", url)
        if m and m.group(1) not in active_build_ids:
            continue
        entries.append(old)
        seen_ids.add(oid)
        if len(entries) >= max_entries:
            break
    return {"response": entries}


def _extract_target_build_ids(node: object) -> set[str]:
    found: set[str] = set()
    if isinstance(node, dict):
        for key, val in node.items():
            if key == "url" and isinstance(val, str):
                match = re.search(r"/builds/([^/]+)/", val)
                if match:
                    found.add(match.group(1))
            else:
                found.update(_extract_target_build_ids(val))
    elif isinstance(node, list):
        for item in node:
            found.update(_extract_target_build_ids(item))
    return found


def _merge_latest_targets(
    manifest_doc: dict[str, object],
    existing_latest: dict[str, object] | None,
    active_build_ids: set[str],
) -> dict[str, object]:
    """Carry forward active target entries absent from a partial/on-demand build."""
    current_targets = manifest_doc.get("targets") or {}
    assert isinstance(current_targets, dict)
    merged_targets: dict[str, object] = dict(current_targets)
    if isinstance(existing_latest, dict):
        prev_targets = existing_latest.get("targets") or {}
        prev_commit = existing_latest.get("sourceCommit")
        if isinstance(prev_targets, dict):
            for t_name, t_info in prev_targets.items():
                if t_name in merged_targets or not isinstance(t_info, dict):
                    continue
                build_ids = _extract_target_build_ids(t_info)
                if not build_ids or not build_ids.issubset(active_build_ids):
                    continue
                carried = dict(t_info)
                if not carried.get("sourceCommit") and prev_commit:
                    carried["sourceCommit"] = prev_commit
                merged_targets[t_name] = carried
    return {**manifest_doc, "targets": merged_targets}


def send_lark_notification(webhook_url: str, *, title: str, lines: list[str]) -> None:
    if not webhook_url:
        return
    payload = {
        "msg_type": "text",
        "content": {"text": f"{title}\n" + "\n".join(lines)},
    }
    req = urllib.request.Request(
        webhook_url,
        data=json.dumps(payload).encode("utf-8"),
        method="POST",
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            resp.read()
    except Exception as exc:
        # Never print webhook URL (contains secret hook token) and never fail the build.
        print(f"[nightly] Warning: Lark notification failed ({type(exc).__name__})", file=sys.stderr)


def run_build_job(*, job_file: Path) -> int:
    job = json.loads(job_file.read_text(encoding="utf-8"))
    require(job.get("schema") == "taku.nightly-job/1", "Invalid nightly job schema")
    commit = str(job["commit"])
    run_id = str(job["runId"])
    targets = validate_targets(list(job["targets"]))

    r2 = R2Client.from_env()
    public_url = (os.environ.get("TAKU_NIGHTLY_PUBLIC_URL")
                  or os.environ.get("TAKU_NIGHTLY_R2_PUBLIC_ORIGIN")
                  or DEFAULT_PUBLIC_URL).rstrip("/")
    base_dir = Path(os.environ.get("TAKU_NIGHTLY_BASE_DIR") or DEFAULT_BASE_DIR)
    keys_dir = Path(os.environ.get("TAKU_NIGHTLY_KEYS_DIR")
                    or os.environ.get("TAKU_NIGHTLY_KEY_DIR")
                    or DEFAULT_KEYS_DIR)
    repo = ROOT
    webhook_url = os.environ.get("LARK_WEBHOOK_URL", "").strip()

    now = utc_now()
    build_number = now.strftime("%Y%m%d%H%M%S")
    build_id = f"{build_number}-{commit[:7]}"
    log_dir = base_dir / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_file = log_dir / f"{build_id}.log"
    work_dir = base_dir / "work" / build_id
    work_dir.mkdir(parents=True, exist_ok=True)

    WORKER_LOCK_PATH.parent.mkdir(parents=True, exist_ok=True)
    lock_handle = WORKER_LOCK_PATH.open("a+")
    try:
        try:
            fcntl.flock(lock_handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            r2.put_bytes(
                "control/status.json",
                (json.dumps({
                    "schema": "taku.nightly-status/1",
                    "phase": "skipped-busy",
                    "runId": run_id,
                    "commit": commit,
                    "targets": targets,
                    "updatedAt": utc_now().isoformat(),
                }, indent=2) + "\n").encode("utf-8"),
                content_type="application/json",
                cache_control="no-store",
            )
            print("Worker lock held by another build; exiting safely")
            return 0

        running_taku = subprocess.check_output(
            ["docker", "ps", "--format", "{{.Names}}"], text=True
        ).splitlines()
        if any(name.startswith("taku-") for name in running_taku):
            r2.put_bytes(
                "control/status.json",
                (json.dumps({
                    "schema": "taku.nightly-status/1",
                    "phase": "skipped-busy",
                    "runId": run_id,
                    "commit": commit,
                    "targets": targets,
                    "updatedAt": utc_now().isoformat(),
                }, indent=2) + "\n").encode("utf-8"),
                content_type="application/json",
                cache_control="no-store",
            )
            print(f"Active taku-* container found ({running_taku}); exiting safely")
            return 0

        def status_cb(phase: str, **extra: object) -> None:
            payload: dict[str, object] = {
                "schema": "taku.nightly-status/1",
                "phase": phase,
                "buildId": build_id,
                "runId": run_id,
                "commit": commit,
                "targets": targets,
                "updatedAt": utc_now().isoformat(),
                **extra,
            }
            r2.put_bytes(
                "control/status.json",
                (json.dumps(payload, indent=2) + "\n").encode("utf-8"),
                content_type="application/json",
                cache_control="no-store",
            )

        started_mon = time.monotonic()
        orig_stdout, orig_stderr = sys.stdout, sys.stderr
        log_stream = log_file.open("a", encoding="utf-8")

        class _Tee:
            def __init__(self, primary, mirror, log_redactor: PublicLogRedactor) -> None:
                self._p, self._m, self._redactor = primary, mirror, log_redactor

            def write(self, data: str) -> int:
                self._p.write(data)
                redacted = self._redactor.feed(data)
                if redacted:
                    self._m.write(redacted)
                    self._m.flush()
                return len(data)

            def write_mirror_only(self, data: str) -> None:
                redacted = self._redactor.feed(data)
                if redacted:
                    self._m.write(redacted)
                    self._m.flush()

            def flush(self) -> None:
                self._p.flush()
                self._m.flush()

            def finalize(self) -> None:
                tail = self._redactor.finalize()
                if tail:
                    self._m.write(tail)
                self._m.flush()

        stdout_tee = _Tee(orig_stdout, log_stream, PublicLogRedactor())
        stderr_tee = _Tee(orig_stderr, log_stream, PublicLogRedactor())

        def _flush_public_log() -> None:
            stdout_tee.finalize()
            stderr_tee.finalize()
            log_stream.flush()

        sys.stdout = stdout_tee  # type: ignore[assignment]
        sys.stderr = stderr_tee  # type: ignore[assignment]
        try:
            with python310_subprocess_env() as sub_env:
                status_cb("preparing")
                _prune_private_logs(base_dir)
                _check_disk_headroom(base_dir, min_free_gib=_resolve_min_free_gib(), stage="preparing")
                prep = prepare_repo_workspace(repo, base_dir, commit, sub_env)
                asset_cache = Path(str(prep["assetCache"]))
                appkit_archive = str(prep["appKitArchive"])
                builder_image = resolve_builder_image(repo)

                built: dict[str, dict[str, object]] = {}
                for target in targets:
                    if target == "tokay":
                        built[target] = build_tokay_target(
                            repo=repo,
                            base_dir=base_dir,
                            work_dir=work_dir,
                            keys_dir=keys_dir,
                            build_number=build_number,
                            builder_image=builder_image,
                            asset_cache=asset_cache,
                            appkit_archive=appkit_archive,
                            sub_env=sub_env,
                            status_cb=status_cb,
                        )
                    elif target == "emu64a":
                        built[target] = build_emulator_target(
                            target="emu64a",
                            arch="arm64",
                            repo=repo,
                            base_dir=base_dir,
                            work_dir=work_dir,
                            build_number=build_number,
                            builder_image=builder_image,
                            asset_cache=asset_cache,
                            appkit_archive=appkit_archive,
                            sub_env=sub_env,
                            status_cb=status_cb,
                        )
                    elif target == "emu64x":
                        built[target] = build_emulator_target(
                            target="emu64x",
                            arch="x86_64",
                            repo=repo,
                            base_dir=base_dir,
                            work_dir=work_dir,
                            build_number=build_number,
                            builder_image=builder_image,
                            asset_cache=asset_cache,
                            appkit_archive=appkit_archive,
                            sub_env=sub_env,
                            status_cb=status_cb,
                        )
                    elif target == "gsi_arm64":
                        built[target] = build_gsi_target(
                            repo=repo,
                            base_dir=base_dir,
                            work_dir=work_dir,
                            build_number=build_number,
                            builder_image=builder_image,
                            asset_cache=asset_cache,
                            appkit_archive=appkit_archive,
                            sub_env=sub_env,
                            status_cb=status_cb,
                        )

            status_cb("uploading")
            if "tokay" in built:
                require(public_url == DEFAULT_PUBLIC_URL, "ACP pins require the production Nightly bucket")
                publish_acp_downloads(r2, work_dir / "tokay/input/adapters/multi-runtime/downloads/rom")
            published_targets: dict[str, dict[str, object]] = {}
            checksum_lines: list[str] = []
            uploaded_checks: list[tuple[str, int]] = []

            for target, info in built.items():
                files_map = info["files"]
                assert isinstance(files_map, dict)
                pub_entry: dict[str, object] = {k: v for k, v in info.items() if k != "files"}
                pub_entry["sourceCommit"] = commit
                for field_name, file_spec in files_map.items():
                    assert isinstance(file_spec, dict)
                    r2_key = f"builds/{build_id}/{file_spec['r2RelKey']}"
                    local_path = Path(str(file_spec["localPath"]))
                    expected_bytes = int(file_spec["bytes"])
                    r2.put_file(r2_key, local_path, content_type=str(file_spec["contentType"]))
                    uploaded_checks.append((r2_key, expected_bytes))
                    url = f"{public_url}/{r2_key}"
                    pub_entry[field_name] = {
                        "filename": file_spec["filename"],
                        "url": url,
                        "bytes": expected_bytes,
                        "sha256": file_spec["sha256"],
                    }
                    checksum_lines.append(f"{file_spec['sha256']}  {file_spec['r2RelKey']}")
                published_targets[target] = pub_entry

            sha256sums_bytes = ("\n".join(checksum_lines) + "\n").encode("utf-8")
            sha_key = f"builds/{build_id}/SHA256SUMS.txt"
            r2.put_bytes(sha_key, sha256sums_bytes, content_type="text/plain; charset=utf-8")
            uploaded_checks.append((sha_key, len(sha256sums_bytes)))

            published_at = utc_now().isoformat()
            manifest_doc = {
                "schema": "taku.nightly-latest/1",
                "buildId": build_id,
                "buildNumber": build_number,
                "publishedAt": published_at,
                "runId": run_id,
                "sourceCommit": commit,
                "agentUiAligned": bool(prep["aligned"]),
                "audioAligned": bool(prep.get("audioAligned", False)),
                "alignedCommit": str(prep["alignedCommit"]),
                "manifestUrl": f"{public_url}/builds/{build_id}/manifest.json",
                "sha256SumsUrl": f"{public_url}/{sha_key}",
                "logUrl": f"{public_url}/logs/{build_id}.log",
                "targets": published_targets,
            }
            manifest_bytes = (json.dumps(manifest_doc, indent=2) + "\n").encode("utf-8")
            manifest_key = f"builds/{build_id}/manifest.json"
            r2.put_bytes(manifest_key, manifest_bytes, content_type="application/json")
            uploaded_checks.append((manifest_key, len(manifest_bytes)))

            # Verify every artifact via R2 HEAD before updating mutable pointers.
            for r2_key, expected_bytes in uploaded_checks:
                hdrs = r2.head_object(r2_key)
                require(hdrs is not None and int(hdrs.get("content-length", -1)) == expected_bytes,
                        f"R2 readback size check failed for {r2_key}")
            require(public_head_ok(f"{public_url}/{manifest_key}"),
                    f"Public custom-domain HEAD check failed for {public_url}/{manifest_key}")

            # Prune old R2 builds (keep newest KEEP_BUILDS) and compute active build IDs.
            prune_r2_builds(r2, keep_count=KEEP_BUILDS, retain_id=build_id)
            active_ids = {
                key.split("/")[1]
                for key in r2.list_prefix("builds/")
                if len(key.split("/")) >= 3 and BUILD_ID_RE.fullmatch(key.split("/")[1])
            }

            # Flip mutable pointers AFTER artifact readback succeeds.
            existing_latest_raw = r2.get_bytes("latest.json")
            existing_latest = json.loads(existing_latest_raw.decode("utf-8")) if existing_latest_raw else None
            latest_doc = _merge_latest_targets(manifest_doc, existing_latest, active_ids)
            latest_bytes = (json.dumps(latest_doc, indent=2) + "\n").encode("utf-8")
            r2.put_bytes("latest.json", latest_bytes, content_type="application/json",
                         cache_control="no-cache, max-age=60")
            if "tokay" in published_targets:
                existing_raw = r2.get_bytes("tokay/ota-feed.json")
                existing_feed = json.loads(existing_raw.decode("utf-8")) if existing_raw else None
                ota_feed = build_tokay_ota_feed(
                    existing_feed=existing_feed,
                    tokay_target=published_targets["tokay"],
                    active_build_ids=active_ids,
                )
                r2.put_bytes(
                    "tokay/ota-feed.json",
                    (json.dumps(ota_feed, indent=2) + "\n").encode("utf-8"),
                    content_type="application/json",
                    cache_control="no-cache, max-age=60",
                )

            duration_min = round((time.monotonic() - started_mon) / 60.0, 1)
            print(f"[nightly] Completed {build_id} in {duration_min} min; published {public_url}/latest.json")
            _flush_public_log()
            log_uploaded = False
            try:
                r2.put_file(f"logs/{build_id}.log", log_file, content_type="text/plain; charset=utf-8")
                log_uploaded = True
            except Exception as log_exc:
                orig_stderr.write(f"[nightly] Warning: failed to upload success log ({type(log_exc).__name__})\n")
                orig_stderr.flush()
            success_extra: dict[str, object] = {
                "durationMinutes": duration_min,
                "latestUrl": f"{public_url}/latest.json",
            }
            if log_uploaded:
                success_extra["logUrl"] = f"{public_url}/logs/{build_id}.log"
            else:
                success_extra["logUploadError"] = True
            try:
                status_cb("succeeded", **success_extra)
            except Exception as status_exc:
                orig_stderr.write(
                    f"[nightly] Warning: failed to update succeeded status.json ({type(status_exc).__name__})\n"
                )
                orig_stderr.flush()

            send_lark_notification(
                webhook_url,
                title=f"[Taku OS Nightly] Build Succeeded: {build_id}",
                lines=[
                    f"Commit: {commit[:12]}",
                    f"Targets: {', '.join(targets)}",
                    f"Duration: {duration_min} min",
                    f"Latest: {public_url}/latest.json",
                ],
            )
            return 0

        except Exception as exc:
            raw_err = f"{type(exc).__name__}: {exc}"
            public_err = public_error_summary(exc)
            orig_stderr.write(f"[nightly] FAILED {build_id}: {raw_err}\n")
            orig_stderr.flush()
            stderr_tee.write_mirror_only(f"[nightly] FAILED {build_id}: {public_err}\n")
            _flush_public_log()
            log_uploaded = False
            try:
                if log_file.is_file():
                    r2.put_file(f"logs/{build_id}.log", log_file, content_type="text/plain; charset=utf-8")
                    log_uploaded = True
            except Exception as log_exc:
                orig_stderr.write(f"[nightly] Warning: failed to upload failure log ({type(log_exc).__name__})\n")
                orig_stderr.flush()
            try:
                status_extra: dict[str, object] = {"error": public_err[:800]}
                if log_uploaded:
                    status_extra["logUrl"] = f"{public_url}/logs/{build_id}.log"
                else:
                    status_extra["logUploadError"] = True
                status_cb("failed", **status_extra)
            except Exception as status_exc:
                orig_stderr.write(f"[nightly] Warning: failed to update failed status.json ({type(status_exc).__name__})\n")
                orig_stderr.flush()
            send_lark_notification(
                webhook_url,
                title=f"[Taku OS Nightly] Build FAILED: {build_id}",
                lines=[
                    f"Commit: {commit[:12]}",
                    f"Targets: {', '.join(targets)}",
                    f"Error: {public_err[:300]}",
                    f"Log: {public_url}/logs/{build_id}.log" if log_uploaded else "Log: upload failed (inspect VM journald)",
                ],
            )
            return 1
        finally:
            _cleanup_pending_job_if_owned(r2, run_id)
            sys.stdout = orig_stdout
            sys.stderr = orig_stderr
            log_stream.close()
            shutil.rmtree(work_dir, ignore_errors=True)
    finally:
        try:
            fcntl.flock(lock_handle.fileno(), fcntl.LOCK_UN)
        finally:
            lock_handle.close()


# ---------------------------------------------------------------------------
# GitHub Rolling Pre-Release Sync (`sync-release` job in GitHub Actions)
# ---------------------------------------------------------------------------

def render_nightly_release_notes(manifest: dict[str, object], repo: str) -> str:
    build_id = str(manifest["buildId"])
    commit = str(manifest["sourceCommit"])
    published_at = str(manifest["publishedAt"])
    targets = manifest.get("targets") or {}
    assert isinstance(targets, dict)

    rows: list[str] = []
    if "tokay" in targets and isinstance(targets["tokay"], dict):
        tokay = targets["tokay"]
        full = tokay.get("fullOta") or {}
        rec = tokay.get("recovery") or {}
        rows.append(
            f"| Pixel 9 (`tokay`) Full OTA | [`{full['filename']}`]({full['url']}) | "
            f"{int(full['bytes']) / (1000 ** 3):.2f} GB | `{full['sha256']}` |"
        )
        rows.append(
            f"| Pixel 9 (`tokay`) Recovery Stack | Attached: `TakuOS-nightly-tokay-recovery.zip` / [R2]({rec['url']}) | "
            f"{int(rec['bytes']) / (1000 ** 2):.1f} MB | `{rec['sha256']}` |"
        )
    for emu_name, label in (("emu64a", "Emulator ARM64 (`emu64a`)"), ("emu64x", "Emulator x86_64 (`emu64x`)")):
        if emu_name in targets and isinstance(targets[emu_name], dict):
            img = targets[emu_name].get("imagesTarGz") or {}
            rows.append(
                f"| {label} | [`{img['filename']}`]({img['url']}) | "
                f"{int(img['bytes']) / (1000 ** 3):.2f} GB | `{img['sha256']}` |"
            )
    gsi_notes = ""
    if "gsi_arm64" in targets and isinstance(targets["gsi_arm64"], dict):
        gsi = targets["gsi_arm64"]
        dsu = gsi.get("dsuZip") or {}
        if dsu:
            rows.append(
                f"| Generic System Image DSU ZIP (`gsi_arm64`) | [`{dsu['filename']}`]({dsu['url']}) | "
                f"{int(dsu['bytes']) / (1000 ** 2):.1f} MB | `{dsu['sha256']}` |"
            )
        img_gz = gsi.get("systemImgGz") or {}
        if img_gz:
            rows.append(
                f"| Generic System Image Raw GZ (`gsi_arm64`) | [`{img_gz['filename']}`]({img_gz['url']}) | "
                f"{int(img_gz['bytes']) / (1000 ** 2):.1f} MB | `{img_gz['sha256']}` |"
            )
        extra_links: list[str] = []
        dsu_mf = gsi.get("dsuManifest") or {}
        if dsu_mf:
            extra_links.append(f"[`dsu-manifest.json`]({dsu_mf['url']})")
        dsu_sums = gsi.get("dsuSha256Sums") or {}
        if dsu_sums:
            extra_links.append(f"[`SHA256SUMS`]({dsu_sums['url']})")
        if extra_links:
            gsi_notes = f"- **GSI / DSU Metadata**: {' · '.join(extra_links)}\n"

    table = "\n".join(rows)
    return (
        f"<!-- nightly-build-id: {build_id} -->\n"
        f"## Taku OS Nightly · `{build_id}`\n\n"
        f"> **Pre-release / 测试构建**：Daily automated Nightly build from [`{commit[:12]}`](https://github.com/{repo}/commit/{commit}) "
        f"(published `{published_at}`). For stable releases, see [latest release](https://github.com/{repo}/releases/latest).\n\n"
        f"| Target / Package | Download | Size | SHA-256 |\n"
        f"| --- | --- | --- | --- |\n"
        f"{table}\n\n"
        f"{gsi_notes}"
        f"- **Machine Manifest**: {manifest.get('manifestUrl', '')}\n"
        f"- **Checksums**: {manifest.get('sha256SumsUrl', '')}\n"
        f"- **Build Log**: {manifest.get('logUrl', '')}\n"
    )


def _download_checked(url: str, dest: Path, *, expected_bytes: int | None = None,
                      expected_sha256: str | None = None) -> None:
    req = urllib.request.Request(
        url,
        headers={"Cache-Control": "no-cache", "User-Agent": PUBLIC_USER_AGENT},
    )
    with urllib.request.urlopen(req, timeout=180) as resp, dest.open("wb") as out:
        for chunk in iter(lambda: resp.read(1024 * 1024), b""):
            out.write(chunk)
    if expected_bytes is not None:
        actual_size = dest.stat().st_size
        require(actual_size == expected_bytes,
                f"Downloaded {url} byte mismatch: {actual_size} != {expected_bytes}")
    if expected_sha256 is not None:
        actual_sha = sha256_file(dest)
        require(actual_sha == expected_sha256,
                f"Downloaded {url} SHA-256 mismatch: {actual_sha} != {expected_sha256}")


def sync_github_prerelease(
    *,
    repo: str,
    public_url: str,
    force: bool = False,
    runner=subprocess.run,
) -> dict[str, object]:
    base = public_url.rstrip("/")
    latest = public_get_json(f"{base}/latest.json?cb={int(time.time())}", allow_404=True)
    if latest is None:
        print("No nightly build published yet (latest.json HTTP 404); skipping sync.")
        return {"status": "no-nightly-build"}

    build_id = str(latest.get("buildId", ""))
    commit = str(latest.get("sourceCommit", ""))
    require(BUILD_ID_RE.fullmatch(build_id) is not None, f"Invalid latest.json buildId: {build_id!r}")
    require(COMMIT_RE.fullmatch(commit) is not None, f"Invalid latest.json sourceCommit: {commit!r}")

    view = runner(
        ["gh", "release", "view", "nightly", "-R", repo, "--json", "body,isPrerelease,assets"],
        capture_output=True,
        text=True,
    )
    release_exists = view.returncode == 0
    existing_assets: list[str] = []
    if release_exists:
        info = json.loads(view.stdout or "{}")
        existing_assets = [str(a.get("name", "")) for a in info.get("assets", []) if a.get("name")]
        marker = f"<!-- nightly-build-id: {build_id} -->"
        if not force and marker in str(info.get("body", "")) and info.get("isPrerelease") is True:
            print(f"GitHub Pre-Release 'nightly' already synced to {build_id}.")
            return {"status": "already-synced", "buildId": build_id}

    with tempfile.TemporaryDirectory(prefix="taku-nightly-sync-") as tmp:
        stage = Path(tmp)
        manifest_path = stage / "manifest.json"
        sha_path = stage / "SHA256SUMS.txt"
        notes_path = stage / "RELEASE_NOTES.md"
        _download_checked(f"{base}/builds/{build_id}/manifest.json?cb={int(time.time())}", manifest_path)
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        require(manifest.get("buildId") == build_id and manifest.get("sourceCommit") == commit,
                "Downloaded build manifest does not match latest.json")
        _download_checked(f"{base}/builds/{build_id}/SHA256SUMS.txt?cb={int(time.time())}", sha_path)

        effective_manifest: dict[str, object] = {
            **manifest,
            "targets": latest.get("targets") or manifest.get("targets") or {},
        }
        manifest_path.write_text(json.dumps(effective_manifest, indent=2) + "\n", encoding="utf-8")

        assets: list[Path] = [manifest_path, sha_path]
        effective_targets = effective_manifest.get("targets") or {}
        assert isinstance(effective_targets, dict)
        tokay = effective_targets.get("tokay")
        if isinstance(tokay, dict) and isinstance(tokay.get("recovery"), dict):
            rec = tokay["recovery"]
            rec_path = stage / "TakuOS-nightly-tokay-recovery.zip"
            _download_checked(
                str(rec["url"]),
                rec_path,
                expected_bytes=int(rec["bytes"]),
                expected_sha256=str(rec["sha256"]),
            )
            assets.append(rec_path)

        gsi = effective_targets.get("gsi_arm64")
        if isinstance(gsi, dict):
            for field, fname in (("dsuManifest", "dsu-manifest.json"), ("dsuSha256Sums", "SHA256SUMS")):
                spec = gsi.get(field)
                if isinstance(spec, dict) and spec.get("url"):
                    dst = stage / fname
                    _download_checked(
                        str(spec["url"]),
                        dst,
                        expected_bytes=int(spec["bytes"]),
                        expected_sha256=str(spec["sha256"]),
                    )
                    assets.append(dst)

        notes_path.write_text(render_nightly_release_notes(effective_manifest, repo), encoding="utf-8")
        title = f"Taku OS Nightly ({build_id})"

        if not release_exists:
            cmd = [
                "gh", "release", "create", "nightly", *(str(p) for p in assets),
                "-R", repo, "--prerelease", "--latest=false",
                "--target", commit, "--title", title, "--notes-file", str(notes_path),
            ]
            res = runner(cmd, capture_output=True, text=True)
            require(res.returncode == 0, f"gh release create nightly failed: {res.stderr}")
        else:
            patch_res = runner(
                ["gh", "api", "-X", "PATCH", f"repos/{repo}/git/refs/tags/nightly",
                 "-f", f"sha={commit}", "-F", "force=true"],
                capture_output=True,
                text=True,
            )
            if patch_res.returncode != 0:
                create_tag = runner(
                    ["gh", "api", "-X", "POST", f"repos/{repo}/git/refs",
                     "-f", "ref=refs/tags/nightly", "-f", f"sha={commit}"],
                    capture_output=True,
                    text=True,
                )
                require(create_tag.returncode == 0,
                        f"Failed updating nightly tag ref: {patch_res.stderr} / {create_tag.stderr}")

            desired_names = {p.name for p in assets}
            for old_asset in existing_assets:
                if old_asset not in desired_names:
                    runner(["gh", "release", "delete-asset", "nightly", old_asset, "-R", repo, "-y"],
                           capture_output=True, text=True)

            up_res = runner(
                ["gh", "release", "upload", "nightly", *(str(p) for p in assets), "--clobber", "-R", repo],
                capture_output=True,
                text=True,
            )
            require(up_res.returncode == 0, f"gh release upload nightly failed: {up_res.stderr}")

            edit_res = runner(
                ["gh", "release", "edit", "nightly", "-R", repo,
                 "--prerelease", "--latest=false", "--title", title, "--notes-file", str(notes_path)],
                capture_output=True,
                text=True,
            )
            require(edit_res.returncode == 0, f"gh release edit nightly failed: {edit_res.stderr}")

    write_step_summary(f"### Taku OS Nightly Pre-Release Synced\n- **Build ID**: `{build_id}`\n- **Commit**: `{commit}`\n")
    print(f"Synced GitHub Pre-Release 'nightly' to {build_id}")
    return {"status": "synced", "buildId": build_id, "sourceCommit": commit}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_trig = sub.add_parser("trigger", help="Dispatch pending-job.json and start builder VM")
    p_trig.add_argument("--commit", required=True)
    p_trig.add_argument("--ref", default="main")
    p_trig.add_argument("--targets", default="tokay,emu64a")
    p_trig.add_argument("--force", default="false")
    p_trig.add_argument("--run-id", required=True)
    p_trig.add_argument("--triggered-by", default="schedule")
    p_trig.add_argument("--public-url", default=os.environ.get("TAKU_NIGHTLY_PUBLIC_URL", DEFAULT_PUBLIC_URL))

    p_stat = sub.add_parser("status", help="Inspect control status and latest published Nightly metadata")
    p_stat.add_argument("--public-url", default=os.environ.get("TAKU_NIGHTLY_PUBLIC_URL", DEFAULT_PUBLIC_URL))

    p_run = sub.add_parser("run", help="Execute Nightly targets on builder host and publish to R2")
    p_run.add_argument("--job-file", type=Path, required=True)

    p_sync = sub.add_parser("sync-release", help="Sync rolling GitHub 'nightly' Pre-Release from R2")
    p_sync.add_argument("--repo", default="Taku-OS/taku-os")
    p_sync.add_argument("--public-url", default=os.environ.get("TAKU_NIGHTLY_PUBLIC_URL", DEFAULT_PUBLIC_URL))
    p_sync.add_argument("--force", default="false")

    args = parser.parse_args(argv)
    try:
        if args.command == "trigger":
            r2 = R2Client.from_env()
            token = os.environ.get("GOOGLE_ACCESS_TOKEN", "")
            result = trigger_build(
                commit=args.commit,
                ref=args.ref,
                targets=validate_targets(args.targets),
                force=str(args.force).lower() == "true",
                run_id=args.run_id,
                triggered_by=args.triggered_by,
                public_url=args.public_url,
                r2=r2,
                token=token,
            )
            print(json.dumps(result))
            return 0
        if args.command == "status":
            show_status(public_url=args.public_url)
            return 0
        if args.command == "run":
            return run_build_job(job_file=args.job_file)
        if args.command == "sync-release":
            sync_github_prerelease(
                repo=args.repo,
                public_url=args.public_url,
                force=str(args.force).lower() == "true",
            )
            return 0
        return 2
    except NightlyError as exc:
        print(f"taku-nightly: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
