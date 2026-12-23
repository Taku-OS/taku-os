#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Taku AI Inc.
# SPDX-License-Identifier: Apache-2.0
"""Read-only upstream LineageOS / TheMuppets / kernel / adevtool tracker & lock draft generator.

Fetches public upstream metadata without credentials:
1. LineageOS official tokay Nightly API and resolved build-manifest.xml.
2. TheMuppets/proprietary_vendor_google_tokay lineage-24.0 HEAD commit.
3. LineageOS/android_kernel_google_gs-6.1_manifest lineage-24.0 HEAD and default.xml.
4. Optional GrapheneOS adevtool config/build-index/build-index-main.yml firmware comparison.

Scans all active Taku patch manifests (plus inline policy scripts and Pixel camera
framework upstream-lock.json) to report exact file overlaps and conflict preflight risk.
Supports --check (read-only, suitable for CI cron) and --write (writes draft lock/manifest
files to --draft-dir without mutating tracked image/ files by default).

Outbound transport policy (shared by HTTP fetches and Git smart-HTTP fallback paths):
- Only https:// URLs on port 443 with no userinfo/credentials, no whitespace/control chars,
  and no IPv6 zone identifiers are permitted.
- Every DNS A/AAAA record returned for the host (including IP literals) is validated as
  globally routable public space; RFC1918 private, loopback, link-local, CGNAT
  (100.64.0.0/10), multicast, reserved, unspecified, documentation/benchmark ranges, and
  IPv4-mapped non-public IPv6 addresses fail closed. If any resolved record is non-public,
  the entire lookup is rejected.
- Connections pin directly to a validated resolved IP address with no second DNS lookup,
  bypass environment HTTP(S) proxies, enforce TLS 1.2+ certificate verification with SNI
  and Host set to the original hostname, and bound response bodies to 16 MiB.
- Redirects (301/302/303/307/308, max 5 hops) re-run full URL validation, DNS validation,
  and IP pinning on every hop; scheme downgrades, credentials, non-443 ports, and
  non-public destinations abort immediately.
- Git fallback paths (branch HEAD, default branch symref, and kernel ref/tag resolution)
  use the same fetch_url_bytes transport against /info/refs?service=git-upload-pack instead
  of spawning git ls-remote with unvalidated redirects or user/system proxy config.
"""
from __future__ import annotations

import argparse
import ast
import datetime
import hashlib
import http.client
import ipaddress
import json
from pathlib import Path
import re
import socket
import ssl
import sys
from typing import Callable
import urllib.parse
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]

DEFAULT_DEVICE = "tokay"
DEFAULT_LINEAGE_VERSION = "24.0"
DEFAULT_LINEAGE_BRANCH = "lineage-24.0"
DEFAULT_LINEAGE_API = "https://download.lineageos.org/api/v2/devices/{device}/builds"
DEFAULT_VENDOR_REPO = "TheMuppets/proprietary_vendor_google_tokay"
DEFAULT_VENDOR_PATH = "vendor/google/tokay"
DEFAULT_KERNEL_MANIFEST_REPO = "LineageOS/android_kernel_google_gs-6.1_manifest"
DEFAULT_KERNEL_MANIFEST_XML_URL = (
    "https://raw.githubusercontent.com/{repo}/{revision}/default.xml"
)
DEFAULT_ADEVTOOL_REPO = "GrapheneOS/adevtool"
DEFAULT_ADEVTOOL_INDEX_PATH = "config/build-index/build-index-main.yml"
DEFAULT_ADEVTOOL_INDEX_URL = (
    f"https://raw.githubusercontent.com/{DEFAULT_ADEVTOOL_REPO}/17-qpr2/{DEFAULT_ADEVTOOL_INDEX_PATH}"
)
DEFAULT_DRAFT_DIR = ROOT / "out/lineage-lock-draft"

OFFICIAL_DEVICE_REPOS = frozenset({
    "LineageOS/android_device_google_zumapro",
    "LineageOS/android_device_google_caimito-kernels",
    "LineageOS/android_device_google_tokay",
    "LineageOS/android_device_google_caimito",
})
OBSOLETE_DEVICE_PATHS = frozenset({"device/google/gs-common"})

# Active image/*/manifest.json entries that omit an explicit "repository" field.
MANIFEST_DEFAULT_REPOS = {
    "image/aperture/manifest.json": "packages/apps/Aperture",
    "image/bash-getcwd/manifest.json": "external/bash",
    "image/display-audio/manifest.json": "frameworks/base",
    "image/display-power/manifest.json": "frameworks/base",
    "image/recents/manifest.json": "packages/apps/Launcher3",
    "image/system-uid-cli/manifest.json": "frameworks/base",
}
CAMERA_UPSTREAM_LOCK = "system/camera-pipeline/pixel/framework/upstream-lock.json"
INLINE_PATCH_SCRIPTS = (
    "image/apply-localapp-install-policy.py",
    "image/apply-vendor-exclusions.py",
)

SHA1_RE = re.compile(r"^[0-9a-f]{40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
BUILD_ID_RE = re.compile(r"\b(?P<series>[A-Z]{2}\d[A-Z])\.(?P<yymmdd>\d{6})\.(?P<rev>\d{3})(?:\.(?P<suffix>[A-Z0-9]+))?\b")
ISO_DATE_RE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b")
USER_AGENT = "taku-os-bump-lineage-lock/1"
MAX_REDIRECTS = 5
MAX_RESPONSE_BYTES = 16 * 1024 * 1024
REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10")
_DOWNLOAD_ARTIFACTS_RE = re.compile(r"download_artifacts_repo\((.*?)\)", re.DOTALL)
_MAKE_VAR_REF_RE = re.compile(r"\$\(([A-Za-z0-9_]+)\)")


class BumpLockError(ValueError):
    pass


def require(condition: object, message: str) -> None:
    if not condition:
        raise BumpLockError(message)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _validate_https_url(url: str) -> tuple[str, int, str]:
    require(isinstance(url, str) and bool(url), f"Refusing empty upstream URL: {url!r}")
    require(
        not any(ch.isspace() or ord(ch) < 0x20 or ord(ch) == 0x7F for ch in url),
        f"Refusing upstream URL with whitespace or control characters: {url!r}",
    )
    parsed = urllib.parse.urlsplit(url)
    require(
        parsed.scheme == "https"
        and bool(parsed.netloc)
        and not parsed.username
        and not parsed.password
        and "@" not in parsed.netloc,
        f"Refusing non-HTTPS or credentialed upstream URL: {url}",
    )
    try:
        raw_port = parsed.port
    except ValueError as error:
        raise BumpLockError(f"Invalid port in upstream URL: {url}") from error
    require(raw_port is None or raw_port == 443, f"Refusing non-443 port in upstream URL: {url}")
    raw_host = parsed.hostname or ""
    require("%" not in raw_host, f"Refusing IPv6 zone identifier in upstream URL: {url}")
    hostname = raw_host.lower().rstrip(".")
    require(bool(hostname), f"Refusing upstream URL without hostname: {url}")
    target = urllib.parse.urlunsplit(("", "", parsed.path or "/", parsed.query, ""))
    return hostname, 443, target


def _require_https(url: str) -> None:
    _validate_https_url(url)


def _require_public_ip(ip_text: str, hostname: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address:
    require("%" not in ip_text, f"Refusing scoped address {ip_text} resolved for {hostname}")
    try:
        ip = ipaddress.ip_address(ip_text)
    except ValueError as error:
        raise BumpLockError(f"Invalid IP address {ip_text!r} resolved for {hostname}") from error
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    is_disallowed = (
        not ip.is_global
        or ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
        or (isinstance(ip, ipaddress.IPv4Address) and ip in _CGNAT_NET)
    )
    require(not is_disallowed, f"Refusing non-public address {ip_text} resolved for {hostname}")
    return ip


def resolve_public_addresses(
    hostname: str,
    port: int,
    *,
    resolver: Callable[..., list[object]] | None = None,
) -> list[tuple[int, str, int]]:
    try:
        literal = ipaddress.ip_address(hostname)
    except ValueError:
        literal = None
    if literal is not None:
        validated = _require_public_ip(hostname, hostname)
        family = socket.AF_INET6 if validated.version == 6 else socket.AF_INET
        return [(family, str(validated), port)]

    active_resolver = resolver if resolver is not None else socket.getaddrinfo
    try:
        infos = active_resolver(hostname, port, type=socket.SOCK_STREAM)
    except OSError as error:
        raise BumpLockError(f"DNS resolution failed for {hostname}: {error}") from error
    require(bool(infos), f"DNS resolution returned no addresses for {hostname}")

    validated_addrs: list[tuple[int, str, int]] = []
    seen: set[tuple[int, str, int]] = set()
    for info in infos:
        sockaddr = info[4]  # type: ignore[index]
        ip_text = str(sockaddr[0])
        validated = _require_public_ip(ip_text, hostname)
        family = socket.AF_INET6 if validated.version == 6 else socket.AF_INET
        entry = (family, str(validated), port)
        if entry not in seen:
            seen.add(entry)
            validated_addrs.append(entry)
    return validated_addrs


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """HTTPS connection pinned directly to a pre-validated IP with SNI/cert verification for hostname."""

    def __init__(
        self,
        *,
        hostname: str,
        pinned_ip: str,
        port: int,
        family: int,
        timeout: int,
        context: ssl.SSLContext,
    ) -> None:
        super().__init__(hostname, port=port, timeout=timeout, context=context)
        self.tls_hostname = hostname
        self.pinned_ip = pinned_ip
        self.address_family = family

    def connect(self) -> None:
        raw_sock = socket.socket(self.address_family, socket.SOCK_STREAM)
        raw_sock.settimeout(self.timeout)
        try:
            raw_sock.connect((self.pinned_ip, self.port))
            self.sock = self._context.wrap_socket(raw_sock, server_hostname=self.tls_hostname)
        except Exception:
            raw_sock.close()
            raise


def _default_ssl_context() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = True
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    return ctx


def fetch_url_bytes(
    url: str,
    *,
    accept: str | None = None,
    timeout: int = 30,
    max_redirects: int = MAX_REDIRECTS,
    max_bytes: int = MAX_RESPONSE_BYTES,
    resolver: Callable[..., list[object]] | None = None,
    connection_factory: Callable[..., object] | None = None,
) -> bytes:
    active_factory = connection_factory if connection_factory is not None else _PinnedHTTPSConnection
    ssl_ctx = _default_ssl_context() if connection_factory is None else None
    current_url = url
    redirects = 0

    while True:
        hostname, port, target = _validate_https_url(current_url)
        addresses = resolve_public_addresses(hostname, port, resolver=resolver)
        host_header = f"[{hostname}]" if ":" in hostname else hostname
        headers = {
            "User-Agent": USER_AGENT,
            "Host": host_header,
            "Accept-Encoding": "identity",
            "Connection": "close",
        }
        if accept:
            headers["Accept"] = accept

        response = None
        conn = None
        last_error: Exception | None = None
        for family, pinned_ip, addr_port in addresses:
            candidate = None
            try:
                candidate = active_factory(
                    hostname=hostname,
                    pinned_ip=pinned_ip,
                    port=addr_port,
                    family=family,
                    timeout=timeout,
                    context=ssl_ctx,
                )
                candidate.request("GET", target, headers=headers, skip_host=True, skip_accept_encoding=True)  # type: ignore[union-attr]
                response = candidate.getresponse()  # type: ignore[union-attr]
                conn = candidate
                break
            except ssl.SSLError as error:
                if candidate is not None:
                    candidate.close()  # type: ignore[union-attr]
                raise BumpLockError(f"TLS verification failed fetching {current_url}: {error}") from error
            except (OSError, http.client.HTTPException) as error:
                if candidate is not None:
                    candidate.close()  # type: ignore[union-attr]
                last_error = error

        if response is None or conn is None:
            raise BumpLockError(f"Failed fetching {current_url}: {last_error}")

        try:
            status = int(response.status)
            if status in REDIRECT_STATUSES:
                require(
                    redirects < max_redirects,
                    f"Too many redirects (>{max_redirects}) fetching {url}",
                )
                locations = response.headers.get_all("Location") if hasattr(response, "headers") else None
                if locations is None:
                    loc = response.getheader("Location")
                    locations = [loc] if loc is not None else []
                require(
                    len(locations) == 1 and isinstance(locations[0], str) and bool(locations[0].strip()),
                    f"Redirect HTTP {status} missing unique Location header fetching {current_url}",
                )
                current_url = urllib.parse.urljoin(current_url, locations[0].strip())
                redirects += 1
                continue
            if status != 200:
                raise BumpLockError(f"HTTP {status} fetching {current_url}")
            data = response.read(max_bytes + 1)
            require(
                len(data) <= max_bytes,
                f"Response exceeded {max_bytes} byte limit fetching {current_url}",
            )
            return data
        finally:
            response.close()
            conn.close()  # type: ignore[union-attr]


def parse_git_upload_pack_refs(payload: bytes) -> dict[str, object]:
    """Parse Git smart-HTTP v1 info/refs?service=git-upload-pack pkt-line output."""
    packets: list[bytes | None] = []
    offset = 0
    total = len(payload)
    while offset < total:
        require(offset + 4 <= total, "Truncated Git pkt-line length prefix")
        length_hex = payload[offset : offset + 4]
        try:
            length = int(length_hex.decode("ascii"), 16)
        except (UnicodeDecodeError, ValueError) as error:
            raise BumpLockError(f"Invalid Git pkt-line length prefix: {length_hex!r}") from error
        offset += 4
        if length in (0, 1, 2):
            packets.append(None)
            continue
        require(length >= 4 and offset + (length - 4) <= total, "Invalid or truncated Git pkt-line payload")
        packets.append(payload[offset : offset + length - 4])
        offset += length - 4

    require(
        len(packets) >= 2 and packets[0] is not None and packets[0].rstrip(b"\n") == b"# service=git-upload-pack"
        and packets[1] is None,
        "Unexpected Git smart-HTTP advertisement header",
    )

    refs: dict[str, str] = {}
    symrefs: dict[str, str] = {}
    for pkt in packets[2:]:
        if pkt is None:
            break
        line = pkt.rstrip(b"\n")
        if b"\x00" in line:
            line, caps_raw = line.split(b"\x00", 1)
            for cap in caps_raw.decode("utf-8", errors="replace").split():
                if cap.startswith("symref=") and ":" in cap:
                    src, dst = cap.removeprefix("symref=").split(":", 1)
                    if src and dst:
                        symrefs[src] = dst
        decoded = line.decode("utf-8", errors="replace")
        parts = decoded.split(" ", 1)
        if len(parts) != 2:
            continue
        sha, refname = parts
        if refname == "capabilities^{}":
            continue
        if SHA1_RE.fullmatch(sha):
            refs[refname] = sha
    return {"refs": refs, "symrefs": symrefs}


def fetch_git_refs(
    remote_url: str,
    *,
    fetcher: Callable[..., bytes] | None = None,
) -> dict[str, object]:
    """Fetch refs via Git smart-HTTP using the same validated HTTPS transport."""
    _validate_https_url(remote_url)
    active_fetcher = fetcher if fetcher is not None else fetch_url_bytes
    discovery_url = f"{remote_url.rstrip('/')}/info/refs?service=git-upload-pack"
    raw = active_fetcher(discovery_url, accept="application/x-git-upload-pack-advertisement")
    return parse_git_upload_pack_refs(raw)


def resolve_git_ref(
    remote_url: str,
    ref: str,
    *,
    fetcher: Callable[..., bytes] | None = None,
) -> str:
    advert = fetch_git_refs(remote_url, fetcher=fetcher)
    refs = advert["refs"]
    assert isinstance(refs, dict)
    if ref.startswith("refs/tags/") and f"{ref}^{{}}" in refs:
        return str(refs[f"{ref}^{{}}"])
    if ref in refs:
        return str(refs[ref])
    raise BumpLockError(f"Ref {ref} not found at {remote_url}")


def resolve_github_head(
    repo: str,
    branch: str,
    *,
    fetcher: Callable[..., bytes] | None = None,
    git_ls_remote: bool = True,
) -> str:
    active_fetcher = fetcher if fetcher is not None else fetch_url_bytes
    api_url = f"https://api.github.com/repos/{repo}/commits/{urllib.parse.quote(branch, safe='')}"
    last_error: Exception | None = None
    try:
        raw = active_fetcher(api_url, accept="application/vnd.github.sha").decode("utf-8").strip()
        if SHA1_RE.fullmatch(raw):
            return raw
        # Fallback if a mock/proxy returned JSON instead of plain SHA.
        parsed = json.loads(raw)
        if isinstance(parsed, dict) and isinstance(parsed.get("sha"), str) and SHA1_RE.fullmatch(parsed["sha"]):
            return parsed["sha"]
        raise BumpLockError(f"Unexpected commit response from {api_url}: {raw!r}")
    except (BumpLockError, UnicodeDecodeError, json.JSONDecodeError) as error:
        last_error = error

    if git_ls_remote:
        remote_url = f"https://github.com/{repo}.git"
        ref = f"refs/heads/{branch}"
        try:
            return resolve_git_ref(remote_url, ref, fetcher=active_fetcher)
        except BumpLockError as git_error:
            raise BumpLockError(
                f"Unable to resolve HEAD for {repo}@{branch}: API failed ({last_error}); "
                f"smart-HTTP git fallback failed ({git_error})"
            ) from git_error
    raise BumpLockError(f"Unable to resolve HEAD for {repo}@{branch}: {last_error}")


def _extract_build_date(build: dict[str, object]) -> str:
    date_val = build.get("date")
    if isinstance(date_val, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", date_val):
        return date_val
    ts = build.get("datetime")
    if isinstance(ts, (int, float)) and not isinstance(ts, bool):
        return datetime.datetime.fromtimestamp(ts, tz=datetime.timezone.utc).strftime("%Y-%m-%d")
    return ""


def _build_sort_key(build: dict[str, object]) -> tuple[int, str, str]:
    ts = build.get("datetime")
    ts_int = int(ts) if isinstance(ts, (int, float)) and not isinstance(ts, bool) else 0
    return (ts_int, _extract_build_date(build), str(build.get("filename", "")))


def select_latest_lineage_build(
    payload: object,
    *,
    device: str = DEFAULT_DEVICE,
    lineage_version: str = DEFAULT_LINEAGE_VERSION,
) -> dict[str, object]:
    if isinstance(payload, dict) and isinstance(payload.get("response"), list):
        builds = payload["response"]
    elif isinstance(payload, list):
        builds = payload
    else:
        raise BumpLockError("LineageOS builds API response must be a JSON list")

    candidates = [
        row for row in builds
        if isinstance(row, dict)
        and str(row.get("type", "")).lower() == "nightly"
        and str(row.get("version", "")) == lineage_version
    ]
    require(bool(candidates), f"No {lineage_version} nightly builds found for device {device}")
    latest = max(candidates, key=_build_sort_key)

    date_str = _extract_build_date(latest)
    require(bool(date_str), "Selected LineageOS build is missing date/datetime")
    compact_date = date_str.replace("-", "")

    files = latest.get("files") if isinstance(latest.get("files"), list) else []
    ota_entry: dict[str, object] | None = None
    manifest_entry: dict[str, object] | None = None
    for entry in files:
        if not isinstance(entry, dict):
            continue
        fname = str(entry.get("filename", ""))
        ftype = str(entry.get("type", "")).lower()
        if fname == "build-manifest.xml" or ftype in ("manifest", "build-manifest"):
            manifest_entry = entry
        elif fname.endswith(".zip") and ota_entry is None:
            ota_entry = entry

    ota_filename = str(
        (ota_entry or {}).get("filename")
        or latest.get("filename")
        or f"lineage-{lineage_version}-{compact_date}-nightly-{device}-signed.zip"
    )
    ota_url = str(
        (ota_entry or {}).get("url")
        or latest.get("url")
        or f"https://mirrorbits.lineageos.org/full/{device}/{compact_date}/{ota_filename}"
    )
    ota_bytes_raw = (ota_entry or {}).get("size", latest.get("size"))
    ota_bytes = int(ota_bytes_raw) if isinstance(ota_bytes_raw, int) and not isinstance(ota_bytes_raw, bool) else None
    ota_sha256 = str((ota_entry or {}).get("sha256") or latest.get("sha256") or "") or None
    if ota_sha256 is not None:
        require(SHA256_RE.fullmatch(ota_sha256) is not None, f"Invalid OTA sha256 from API: {ota_sha256!r}")

    manifest_url = str(
        (manifest_entry or {}).get("url")
        or f"https://mirrorbits.lineageos.org/full/{device}/{compact_date}/build-manifest.xml"
    )
    manifest_sha256 = str((manifest_entry or {}).get("sha256") or "") or None
    if manifest_sha256 is not None:
        require(
            SHA256_RE.fullmatch(manifest_sha256) is not None,
            f"Invalid build-manifest.xml sha256 from API: {manifest_sha256!r}",
        )

    sdk_raw = latest.get("os_sdk_level")
    if sdk_raw is None and isinstance(latest.get("api"), int):
        sdk_raw = latest["api"]
    patch_level = latest.get("os_patch_level")
    return {
        "device": device,
        "date": date_str,
        "type": "nightly",
        "version": lineage_version,
        "apiUrl": DEFAULT_LINEAGE_API.format(device=device),
        "otaFilename": ota_filename,
        "otaUrl": ota_url,
        "otaBytes": ota_bytes,
        "publishedOtaSha256": ota_sha256,
        "osSdkLevel": int(sdk_raw) if isinstance(sdk_raw, int) and not isinstance(sdk_raw, bool) else None,
        "osPatchLevel": str(patch_level) if isinstance(patch_level, str) and patch_level else None,
        "buildManifestUrl": manifest_url,
        "buildManifestSha256": manifest_sha256,
        "buildManifestSha256VerifiedAgainstApi": manifest_sha256 is not None,
    }


def parse_manifest_xml(xml_bytes: bytes) -> dict[str, object]:
    try:
        root = ET.fromstring(xml_bytes)
    except ET.ParseError as error:
        raise BumpLockError(f"Malformed manifest XML: {error}") from error
    require(root.tag == "manifest", f"Expected <manifest> root element, got <{root.tag}>")

    remotes = [dict(el.attrib) for el in root.findall("remote")]
    defaults = [dict(el.attrib) for el in root.findall("default")]
    projects: list[dict[str, object]] = []
    for el in root.findall("project"):
        name = el.attrib.get("name", "")
        require(bool(name), "Manifest <project> missing name attribute")
        path = el.attrib.get("path") or name
        children = [{"tag": child.tag, "attrib": dict(child.attrib)} for child in list(el)]
        attrib = dict(el.attrib)
        attrib["path"] = path
        projects.append({"attrib": attrib, "children": children})
    return {"remotes": remotes, "defaults": defaults, "projects": projects}


def _project_revisions(parsed: dict[str, object]) -> dict[str, str]:
    result: dict[str, str] = {}
    projects = parsed["projects"]
    assert isinstance(projects, list)
    for proj in projects:
        attrib = proj["attrib"]
        assert isinstance(attrib, dict)
        path = str(attrib["path"])
        rev = str(attrib.get("revision", ""))
        result[path] = rev
    return result


def _render_element(tag: str, attrib: dict[str, str], children: list[dict[str, object]] = (), indent: str = "  ") -> str:
    attrs = "".join(f' {key}="{_escape_xml(val)}"' for key, val in attrib.items())
    if not children:
        return f"{indent}<{tag}{attrs} />"
    lines = [f"{indent}<{tag}{attrs}>"]
    for child in children:
        cattrs = "".join(f' {k}="{_escape_xml(v)}"' for k, v in child["attrib"].items())  # type: ignore[index]
        lines.append(f"{indent}  <{child['tag']}{cattrs} />")
    lines.append(f"{indent}</{tag}>")
    return "\n".join(lines)


def _escape_xml(value: str) -> str:
    return (
        value.replace("&", "&amp;")
        .replace('"', "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
    )


def build_platform_and_devices_manifests(
    upstream_xml: bytes,
    *,
    vendor_head: str,
    vendor_repo: str = DEFAULT_VENDOR_REPO,
    vendor_path: str = DEFAULT_VENDOR_PATH,
    branch: str = DEFAULT_LINEAGE_BRANCH,
) -> dict[str, object]:
    require(SHA1_RE.fullmatch(vendor_head) is not None, f"Invalid vendor HEAD SHA: {vendor_head!r}")
    parsed = parse_manifest_xml(upstream_xml)
    projects = parsed["projects"]
    defaults = parsed["defaults"]
    remotes = parsed["remotes"]
    assert isinstance(projects, list) and isinstance(defaults, list) and isinstance(remotes, list)

    default_remote = str(defaults[0].get("remote", "")) if defaults else ""
    platform_projects: list[dict[str, object]] = []
    device_projects: list[dict[str, object]] = []
    manifest_commit: str | None = None

    for proj in projects:
        attrib = dict(proj["attrib"])  # type: ignore[arg-type]
        name = str(attrib["name"])
        path = str(attrib["path"])
        if path in OBSOLETE_DEVICE_PATHS:
            continue
        if name == "LineageOS/android" and path == "android":
            rev = str(attrib.get("revision", ""))
            if SHA1_RE.fullmatch(rev):
                manifest_commit = rev
        if name in OFFICIAL_DEVICE_REPOS:
            device_projects.append({"attrib": attrib, "children": proj["children"]})
        else:
            platform_projects.append({"attrib": attrib, "children": proj["children"]})

    device_projects.append({
        "attrib": {
            "name": vendor_repo,
            "path": vendor_path,
            "revision": vendor_head,
            "remote": "github",
            "upstream": f"refs/heads/{branch}",
        },
        "children": [],
    })

    used_remotes = {
        str(p["attrib"].get("remote") or default_remote)  # type: ignore[union-attr]
        for p in platform_projects
    } | {default_remote}
    kept_remotes = [r for r in remotes if r.get("name") in used_remotes]

    platform_lines = ["<manifest>"]
    for remote in kept_remotes:
        platform_lines.append(_render_element("remote", remote))
    for default in defaults:
        platform_lines.append(_render_element("default", default))
    for proj in platform_projects:
        platform_lines.append(_render_element("project", proj["attrib"], proj["children"]))  # type: ignore[arg-type]
    platform_lines.append("</manifest>\n")
    platform_xml_bytes = "\n".join(platform_lines).encode("utf-8")

    device_lines = ["<manifest>"]
    for proj in device_projects:
        device_lines.append(_render_element("project", proj["attrib"], proj["children"]))  # type: ignore[arg-type]
    device_lines.append("</manifest>\n")
    devices_xml_bytes = "\n".join(device_lines).encode("utf-8")

    device_repos_lock = []
    for proj in device_projects:
        attrib = proj["attrib"]
        assert isinstance(attrib, dict)
        name = str(attrib["name"])
        device_repos_lock.append({
            "repo": name,
            "path": str(attrib["path"]),
            "revision": str(attrib.get("revision", "")),
            "branch": branch,
            "source": (
                "public-vendor-repository; not included in official build manifest"
                if name == vendor_repo
                else "official-tokay-build-manifest"
            ),
        })

    return {
        "manifestCommit": manifest_commit,
        "platformXml": platform_xml_bytes,
        "platformManifestSha256": sha256_bytes(platform_xml_bytes),
        "devicesXml": devices_xml_bytes,
        "devicesManifestSha256": sha256_bytes(devices_xml_bytes),
        "deviceRepositories": device_repos_lock,
        "platformRevisions": _project_revisions({"projects": platform_projects}),
        "deviceRevisions": _project_revisions({"projects": device_projects}),
    }


def _manifest_projects_by_path(parsed: dict[str, object]) -> dict[str, dict[str, str]]:
    defaults = parsed["defaults"]
    projects = parsed["projects"]
    assert isinstance(defaults, list) and isinstance(projects, list)
    default_remote = str(defaults[0].get("remote", "")) if defaults else ""
    result: dict[str, dict[str, str]] = {}
    for proj in projects:
        attrib = proj["attrib"]
        assert isinstance(attrib, dict)
        path = str(attrib["path"])
        result[path] = {
            "name": str(attrib["name"]),
            "path": path,
            "remote": str(attrib.get("remote") or default_remote),
            "revision": str(attrib.get("revision", "")),
            "upstream": str(attrib.get("upstream", "")),
        }
    return result


def _effective_git_ref(raw_rev: str) -> str:
    cleaned = raw_rev.strip()
    if not cleaned:
        return ""
    if cleaned.startswith("refs/"):
        return cleaned
    return f"refs/heads/{cleaned}"


def _project_remote_url(
    remote_name: str,
    project_name: str,
    remotes_by_name: dict[str, dict[str, str]],
) -> str | None:
    fetch = str(remotes_by_name.get(remote_name, {}).get("fetch", "")).strip()
    if fetch in ("..", "../"):
        return f"https://github.com/{project_name}.git"
    if fetch.startswith("https://"):
        return f"{fetch.rstrip('/')}/{project_name}"
    return None


def build_kernel_manifest(
    upstream_kernel_xml: bytes,
    *,
    kernel_head: str,
    kernel_manifest_repo: str = DEFAULT_KERNEL_MANIFEST_REPO,
    current_projects: dict[str, dict[str, str]] | None = None,
    retain_current_pins: bool = False,
    ref_resolver: Callable[[str, str, str], str] | None = None,
) -> dict[str, object]:
    require(SHA1_RE.fullmatch(kernel_head) is not None, f"Invalid kernel manifest HEAD SHA: {kernel_head!r}")
    parsed = parse_manifest_xml(upstream_kernel_xml)
    projects = parsed["projects"]
    defaults = parsed["defaults"]
    remotes = parsed["remotes"]
    assert isinstance(projects, list) and isinstance(defaults, list) and isinstance(remotes, list)

    default_remote = str(defaults[0].get("remote", "")) if defaults else ""
    default_rev = str(defaults[0].get("revision", "")) if defaults else ""
    remotes_by_name = {str(r["name"]): r for r in remotes if r.get("name")}

    updated_projects: list[dict[str, object]] = []
    lock_repos: list[dict[str, str]] = []
    unresolved: list[dict[str, str]] = []
    for proj in projects:
        attrib = dict(proj["attrib"])  # type: ignore[arg-type]
        name = str(attrib["name"])
        path = str(attrib["path"])
        remote_name = str(attrib.get("remote") or default_remote)
        remote_rev = str(remotes_by_name.get(remote_name, {}).get("revision", ""))
        raw_rev = str(attrib.get("revision", "")).strip()
        inherited_rev = raw_rev or remote_rev or default_rev
        explicit_upstream = str(attrib.get("upstream", "")).strip()
        effective_ref = explicit_upstream or (
            _effective_git_ref(inherited_rev) if inherited_rev and not SHA1_RE.fullmatch(inherited_rev) else ""
        )

        if name == kernel_manifest_repo:
            attrib["revision"] = kernel_head
            if effective_ref and not explicit_upstream:
                attrib["upstream"] = effective_ref
        elif SHA1_RE.fullmatch(raw_rev):
            attrib["revision"] = raw_rev
        else:
            retained = False
            if retain_current_pins and current_projects is not None and path in current_projects:
                cur = current_projects[path]
                cur_rev = str(cur.get("revision", ""))
                cur_upstream = str(cur.get("upstream", ""))
                if (
                    cur.get("name") == name
                    and str(cur.get("remote", "")) == remote_name
                    and SHA1_RE.fullmatch(cur_rev) is not None
                    and (cur_upstream == effective_ref or (not cur_upstream and not effective_ref))
                ):
                    attrib["revision"] = cur_rev
                    if effective_ref:
                        attrib["upstream"] = effective_ref
                    retained = True

            if not retained:
                resolved_sha: str | None = None
                failure_reason: str | None = None
                if not effective_ref:
                    failure_reason = "missing revision, remote revision, and default revision"
                elif ref_resolver is None:
                    failure_reason = f"unpinned ref {effective_ref} requires resolver"
                else:
                    remote_url = _project_remote_url(remote_name, name, remotes_by_name)
                    if remote_url is None:
                        failure_reason = f"unsupported fetch URL for remote {remote_name!r}"
                    else:
                        try:
                            candidate = ref_resolver(remote_url, name, effective_ref).strip()
                            if SHA1_RE.fullmatch(candidate):
                                resolved_sha = candidate
                            else:
                                failure_reason = f"resolver returned invalid commit SHA {candidate!r}"
                        except BumpLockError as error:
                            failure_reason = str(error)

                if resolved_sha is not None:
                    attrib["revision"] = resolved_sha
                    attrib["upstream"] = effective_ref
                else:
                    unresolved.append({
                        "path": path,
                        "name": name,
                        "remote": remote_name,
                        "ref": effective_ref,
                        "reason": failure_reason or "unresolved revision",
                    })

        updated_projects.append({"attrib": attrib, "children": proj["children"]})
        lock_repos.append({
            "name": name,
            "path": path,
            "revision": str(attrib.get("revision", "")),
            "remote": remote_name,
            "upstream": str(attrib.get("upstream", "")),
        })

    lines = ["<manifest>"]
    for remote in remotes:
        lines.append(_render_element("remote", remote))
    for default in defaults:
        lines.append(_render_element("default", default))
    for proj in updated_projects:
        lines.append(_render_element("project", proj["attrib"], proj["children"]))  # type: ignore[arg-type]
    lines.append("</manifest>\n")
    kernel_xml_bytes = "\n".join(lines).encode("utf-8")

    return {
        "manifestCommit": kernel_head,
        "kernelXml": kernel_xml_bytes,
        "kernelManifestSha256": sha256_bytes(kernel_xml_bytes),
        "upstreamManifestSha256": sha256_bytes(upstream_kernel_xml),
        "repositories": lock_repos,
        "revisions": _project_revisions({"projects": updated_projects}),
        "unresolvedProjects": unresolved,
    }


def _repo_path_from_url(url: str) -> str:
    # Map e.g. https://github.com/LineageOS/android_frameworks_av -> frameworks/av
    slug = url.rstrip("/").rsplit("/", 1)[-1]
    if slug.startswith("android_"):
        slug = slug[len("android_"):]
    return slug.replace("_", "/")


def _extract_inline_script_targets(script_path: Path, rel_path: str) -> list[dict[str, object]]:
    source = script_path.read_text(encoding="utf-8")
    tree = ast.parse(source, filename=rel_path)
    constants: dict[str, str] = {}
    for node in tree.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
            value = node.value
            if isinstance(value, ast.Constant) and isinstance(value.value, str):
                constants[name] = value.value
            elif (
                isinstance(value, ast.Call)
                and isinstance(value.func, ast.Name)
                and value.func.id == "Path"
                and len(value.args) == 1
                and isinstance(value.args[0], ast.Constant)
                and isinstance(value.args[0].value, str)
            ):
                constants[name] = value.args[0].value

    entries: list[dict[str, object]] = []
    if rel_path == "image/apply-localapp-install-policy.py":
        for key in ("TARGET", "EXISTING"):
            full = constants.get(key)
            if full and full.startswith("frameworks/base/"):
                entries.append({
                    "repository": "frameworks/base",
                    "path": full.removeprefix("frameworks/base/"),
                    "source": rel_path,
                    "pinnedRevision": None,
                    "layeredOn": None,
                })
    elif rel_path == "image/apply-vendor-exclusions.py":
        full = constants.get("TARGET")
        if full and full.startswith(DEFAULT_VENDOR_PATH + "/"):
            entries.append({
                "repository": DEFAULT_VENDOR_PATH,
                "path": full.removeprefix(DEFAULT_VENDOR_PATH + "/"),
                "source": rel_path,
                "pinnedRevision": None,
                "layeredOn": None,
            })
    return entries


def scan_taku_patches(repo_root: Path = ROOT) -> dict[str, object]:
    """Scan all active Taku patch manifests, camera lock, and inline patch scripts."""
    entries: list[dict[str, object]] = []
    unmapped: list[str] = []

    for manifest_path in sorted((repo_root / "image").glob("*/manifest.json")):
        rel = manifest_path.relative_to(repo_root).as_posix()
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            unmapped.append(rel)
            continue
        if isinstance(data.get("repositories"), list):
            for repo_entry in data["repositories"]:
                if not isinstance(repo_entry, dict):
                    continue
                repo_path = repo_entry.get("repository") or repo_entry.get("path")
                if not isinstance(repo_path, str) or not repo_path:
                    unmapped.append(rel)
                    continue
                rev = repo_entry.get("upstreamCommit") or repo_entry.get("revision")
                for file_entry in repo_entry.get("files", []):
                    if isinstance(file_entry, dict) and isinstance(file_entry.get("path"), str):
                        entries.append({
                            "repository": repo_path,
                            "path": file_entry["path"],
                            "source": rel,
                            "pinnedRevision": rev if isinstance(rev, str) else None,
                            "layeredOn": file_entry.get("layeredOn"),
                        })
        else:
            repo_path = data.get("repository") or MANIFEST_DEFAULT_REPOS.get(rel)
            if not isinstance(repo_path, str) or not repo_path:
                unmapped.append(rel)
                continue
            rev = data.get("upstreamCommit") or data.get("revision")
            for file_entry in data.get("files", []):
                if isinstance(file_entry, dict) and isinstance(file_entry.get("path"), str):
                    entries.append({
                        "repository": repo_path,
                        "path": file_entry["path"],
                        "source": rel,
                        "pinnedRevision": rev if isinstance(rev, str) else None,
                        "layeredOn": file_entry.get("layeredOn"),
                    })

    cam_lock = repo_root / CAMERA_UPSTREAM_LOCK
    if cam_lock.is_file():
        data = json.loads(cam_lock.read_text(encoding="utf-8"))
        repo_path = _repo_path_from_url(str(data.get("repository", "")))
        rev = data.get("commit")
        for file_entry in data.get("files", []):
            if isinstance(file_entry, dict) and isinstance(file_entry.get("path"), str):
                entries.append({
                    "repository": repo_path,
                    "path": file_entry["path"],
                    "source": CAMERA_UPSTREAM_LOCK,
                    "pinnedRevision": rev if isinstance(rev, str) else None,
                    "layeredOn": None,
                })
        binder_ref = data.get("binderApiReference")
        if isinstance(binder_ref, dict) and isinstance(binder_ref.get("repository"), str):
            ref_repo = _repo_path_from_url(binder_ref["repository"])
            ref_rev = binder_ref.get("commit")
            for hdr in binder_ref.get("headers", []):
                if isinstance(hdr, dict) and isinstance(hdr.get("path"), str):
                    entries.append({
                        "repository": ref_repo,
                        "path": hdr["path"],
                        "source": f"{CAMERA_UPSTREAM_LOCK}#binderApiReference",
                        "pinnedRevision": ref_rev if isinstance(ref_rev, str) else None,
                        "layeredOn": None,
                    })

    for rel in INLINE_PATCH_SCRIPTS:
        script_path = repo_root / rel
        if script_path.is_file():
            entries.extend(_extract_inline_script_targets(script_path, rel))

    return {"entries": entries, "unmappedManifests": sorted(set(unmapped))}


def build_conflict_report(
    patch_scan: dict[str, object],
    current_revisions: dict[str, str],
    new_revisions: dict[str, str],
) -> dict[str, object]:
    entries = patch_scan["entries"]
    unmapped = patch_scan["unmappedManifests"]
    assert isinstance(entries, list) and isinstance(unmapped, list)

    by_repo_file: dict[tuple[str, str], list[dict[str, object]]] = {}
    by_repo: dict[str, list[dict[str, object]]] = {}
    for entry in entries:
        repo = str(entry["repository"])
        path = str(entry["path"])
        by_repo_file.setdefault((repo, path), []).append(entry)
        by_repo.setdefault(repo, []).append(entry)

    overlaps: list[dict[str, object]] = []
    for (repo, path), touches in sorted(by_repo_file.items()):
        sources = sorted({str(t["source"]) for t in touches})
        if len(sources) < 2:
            continue
        cur_rev = current_revisions.get(repo)
        new_rev = new_revisions.get(repo)
        changed = cur_rev != new_rev if (cur_rev and new_rev) else None
        layered = any(bool(t.get("layeredOn")) for t in touches)
        risk = "high" if changed else "medium"
        overlaps.append({
            "repository": repo,
            "path": path,
            "patches": sources,
            "layered": layered,
            "upstreamChanged": changed,
            "risk": risk,
        })

    patched_repos: list[dict[str, object]] = []
    for repo in sorted(by_repo):
        repo_entries = by_repo[repo]
        cur_rev = current_revisions.get(repo)
        new_rev = new_revisions.get(repo)
        changed = cur_rev != new_rev if (cur_rev and new_rev) else None
        repo_overlaps = [o for o in overlaps if o["repository"] == repo]
        patch_sources = sorted({str(e["source"]) for e in repo_entries})
        pinned_revs = sorted({str(e["pinnedRevision"]) for e in repo_entries if e.get("pinnedRevision")})
        if repo_overlaps and changed:
            risk = "high"
        elif changed or repo_overlaps:
            risk = "medium"
        else:
            risk = "none"
        patched_repos.append({
            "repository": repo,
            "currentRevision": cur_rev,
            "newRevision": new_rev,
            "pinnedPatchRevisions": pinned_revs,
            "upstreamChanged": changed,
            "patchCount": len(patch_sources),
            "fileCount": len({str(e["path"]) for e in repo_entries}),
            "overlapCount": len(repo_overlaps),
            "risk": risk,
            "patches": patch_sources,
        })

    moved_patched = [r["repository"] for r in patched_repos if r["upstreamChanged"] is True]
    high_risk_overlaps = [o for o in overlaps if o["risk"] == "high"]
    return {
        "patchedRepositories": patched_repos,
        "overlappingFiles": overlaps,
        "unmappedManifests": unmapped,
        "summary": {
            "patchedRepositoryCount": len(patched_repos),
            "movedPatchedRepositories": moved_patched,
            "overlappingFileCount": len(overlaps),
            "highRiskOverlapCount": len(high_risk_overlaps),
            "note": (
                "Manifest preflight identifies moved patched repositories and overlapping "
                "Taku patch files. Exact three-way conflict checks require fetching upstream "
                "commits or running image/apply-*.py --verify-only."
            ),
        },
    }


def _extract_build_id(text: str) -> str | None:
    match = BUILD_ID_RE.search(text)
    return match.group(0) if match else None


def _build_id_sort_key(build_id: str) -> tuple[int, int, str]:
    match = BUILD_ID_RE.fullmatch(build_id)
    if not match:
        return (0, 0, build_id)
    return (int(match.group("yymmdd")), int(match.group("rev")), build_id)


def parse_makefile_assignments(text: str) -> dict[str, str]:
    """Parse simple Make assignments (supporting trailing backslash continuations)."""
    logical_lines: list[str] = []
    buffer = ""
    for raw_line in text.splitlines():
        line = raw_line.split("#", 1)[0].rstrip()
        if line.endswith("\\"):
            buffer += line[:-1] + " "
            continue
        logical_lines.append(buffer + line)
        buffer = ""
    if buffer:
        logical_lines.append(buffer)

    values: dict[str, str] = {}
    for line in logical_lines:
        match = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*(?::=|\?=|=)\s*(.*?)\s*$", line)
        if match:
            values[match.group(1)] = match.group(2).strip()
    return values


def resolve_makefile_var(assignments: dict[str, str], key: str, *, max_depth: int = 5) -> str | None:
    value = assignments.get(key)
    if value is None:
        return None
    for _ in range(max_depth):
        if "$(" not in value:
            return value.strip()
        replaced = _MAKE_VAR_REF_RE.sub(lambda m: assignments.get(m.group(1), m.group(0)), value)
        if replaced == value:
            break
        value = replaced
    return value.strip() if "$(" not in value else None


def parse_vendor_baseline(lineage_device_mk: str, board_config_common_mk: str) -> str:
    """Derive source-lock vendorBaseline from pinned lineage_<device>.mk and BoardConfigCommon.mk."""
    fp_match = re.search(r"\bBuildFingerprint=([^\s\\]+)", lineage_device_mk)
    desc_match = re.search(r'\bBuildDesc="([^"]+)"', lineage_device_mk)
    source_text = fp_match.group(1) if fp_match else (desc_match.group(1) if desc_match else "")
    build_id = _extract_build_id(source_text)
    require(build_id is not None, "Could not parse vendor build ID from BuildFingerprint/BuildDesc")

    assignments = parse_makefile_assignments(board_config_common_mk)
    vendor_spl = resolve_makefile_var(assignments, "VENDOR_SECURITY_PATCH")
    require(
        isinstance(vendor_spl, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", vendor_spl) is not None,
        f"Could not resolve VENDOR_SECURITY_PATCH from BoardConfigCommon.mk: {vendor_spl!r}",
    )
    assert isinstance(vendor_spl, str)
    try:
        datetime.date.fromisoformat(vendor_spl)
    except ValueError as error:
        raise BumpLockError(f"Invalid VENDOR_SECURITY_PATCH calendar date: {vendor_spl!r}") from error
    return f"{build_id} / SPL {vendor_spl} as declared by pinned device tree"


def parse_device_bazelrc_gki_build(text: str) -> str:
    """Extract the signed prebuilt GKI build number from google/common/device.bazelrc."""
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        match = re.search(r'KLEAF_DOWNLOAD_BUILD_NUMBER_MAP=(?:"([^"]+)"|(\S+))', line)
        if not match:
            continue
        raw_map = match.group(1) or match.group(2)
        pairs: dict[str, str] = {}
        for item in raw_map.split(","):
            if "=" in item:
                k, v = item.split("=", 1)
                pairs[k.strip()] = v.strip()
        b4k = pairs.get("gki_prebuilts")
        b16k = pairs.get("gki_prebuilts_aarch64_16k")
        require(
            isinstance(b4k, str) and b4k.isdigit() and b4k == b16k,
            f"Mismatched or missing signed GKI build numbers in device.bazelrc: {pairs!r}",
        )
        assert b4k is not None
        return b4k
    raise BumpLockError("KLEAF_DOWNLOAD_BUILD_NUMBER_MAP not found in device.bazelrc")


def parse_root_workspace_fips140(text: str) -> dict[str, str]:
    """Extract FIPS140 prebuilt build number and target from root.WORKSPACE."""
    for block in _DOWNLOAD_ARTIFACTS_RE.findall(text):
        if re.search(r'\bname\s*=\s*"gki_prebuilt_fips140"', block) is None:
            continue
        build_match = re.search(r'\bbuild_number\s*=\s*"(\d+)"', block)
        target_match = re.search(r'\btarget\s*=\s*"([^"]+)"', block)
        require(build_match is not None and target_match is not None, "Incomplete gki_prebuilt_fips140 block in root.WORKSPACE")
        assert build_match is not None and target_match is not None
        return {"fips140Build": build_match.group(1), "fips140Target": target_match.group(1)}
    raise BumpLockError("gki_prebuilt_fips140 declaration not found in root.WORKSPACE")


def refresh_build_metadata(
    *,
    device: str,
    current_source_lock: dict[str, object],
    current_kernel_lock: dict[str, object],
    current_devices_revs: dict[str, str],
    current_kernel_revs: dict[str, str],
    device_repositories: list[dict[str, str]],
    kernel_repositories: list[dict[str, str]],
    fetcher: Callable[..., bytes],
) -> dict[str, object]:
    """Refresh vendorBaseline, build.gkiSourceTag, and prebuiltInputs from selected revisions."""
    unresolved: list[dict[str, str]] = []

    vendor_baseline: str | None = None
    caimito_entry = next((r for r in device_repositories if r.get("path") == "device/google/caimito"), None)
    cur_caimito_rev = current_devices_revs.get("device/google/caimito")
    cur_vendor_baseline = current_source_lock.get("vendorBaseline")
    if caimito_entry is None:
        unresolved.append({"file": "source-lock.json", "field": "vendorBaseline", "reason": "device/google/caimito missing from device manifest"})
    elif (
        caimito_entry.get("revision") == cur_caimito_rev
        and isinstance(cur_vendor_baseline, str)
        and bool(cur_vendor_baseline.strip())
    ):
        vendor_baseline = cur_vendor_baseline
    else:
        caimito_repo = str(caimito_entry.get("repo", ""))
        caimito_rev = str(caimito_entry.get("revision", ""))
        if not caimito_repo or SHA1_RE.fullmatch(caimito_rev) is None:
            unresolved.append({"file": "source-lock.json", "field": "vendorBaseline", "reason": f"invalid caimito revision {caimito_rev!r}"})
        else:
            try:
                mk_url = f"https://raw.githubusercontent.com/{caimito_repo}/{caimito_rev}/lineage_{device}.mk"
                bc_url = f"https://raw.githubusercontent.com/{caimito_repo}/{caimito_rev}/BoardConfigCommon.mk"
                mk_text = fetcher(mk_url).decode("utf-8")
                bc_text = fetcher(bc_url).decode("utf-8")
                vendor_baseline = parse_vendor_baseline(mk_text, bc_text)
            except (BumpLockError, UnicodeDecodeError, ValueError) as error:
                unresolved.append({"file": "source-lock.json", "field": "vendorBaseline", "reason": str(error)})

    cur_build = current_kernel_lock.get("build") if isinstance(current_kernel_lock.get("build"), dict) else {}
    gki_source_tag: str | None = None
    gki_entry = next((r for r in kernel_repositories if r.get("path") == "common/gki"), None)
    cur_gki_rev = current_kernel_revs.get("common/gki")
    cur_gki_tag = cur_build.get("gkiSourceTag") if isinstance(cur_build, dict) else None
    if gki_entry is not None:
        upstream_ref = str(gki_entry.get("upstream", "")).strip()
        if upstream_ref.startswith("refs/tags/") and len(upstream_ref) > len("refs/tags/"):
            gki_source_tag = upstream_ref.removeprefix("refs/tags/")
        elif (
            gki_entry.get("revision") == cur_gki_rev
            and isinstance(cur_gki_tag, str)
            and bool(cur_gki_tag.strip())
        ):
            gki_source_tag = cur_gki_tag
        else:
            unresolved.append({
                "file": "kernel-source-lock.json",
                "field": "build.gkiSourceTag",
                "reason": f"common/gki has no refs/tags/ upstream ({upstream_ref!r})",
            })
    elif "common/gki" in current_kernel_revs:
        unresolved.append({
            "file": "kernel-source-lock.json",
            "field": "build.gkiSourceTag",
            "reason": "common/gki missing from kernel manifest",
        })
    elif isinstance(cur_gki_tag, str) and bool(cur_gki_tag.strip()):
        gki_source_tag = cur_gki_tag

    prebuilt_inputs: dict[str, object] | None = None
    devices_entry = next((r for r in kernel_repositories if r.get("path") == "private/devices"), None)
    cur_kdev_rev = current_kernel_revs.get("private/devices")
    cur_prebuilts = current_kernel_lock.get("prebuiltInputs")
    if devices_entry is None:
        unresolved.append({"file": "kernel-source-lock.json", "field": "prebuiltInputs", "reason": "private/devices missing from kernel manifest"})
    elif (
        devices_entry.get("revision") == cur_kdev_rev
        and isinstance(cur_prebuilts, dict)
    ):
        prebuilt_inputs = dict(cur_prebuilts)
    else:
        kdev_repo = str(devices_entry.get("name", ""))
        kdev_rev = str(devices_entry.get("revision", ""))
        if not kdev_repo or SHA1_RE.fullmatch(kdev_rev) is None:
            unresolved.append({"file": "kernel-source-lock.json", "field": "prebuiltInputs", "reason": f"invalid private/devices revision {kdev_rev!r}"})
        else:
            try:
                bazelrc_url = f"https://raw.githubusercontent.com/{kdev_repo}/{kdev_rev}/google/common/device.bazelrc"
                workspace_url = f"https://raw.githubusercontent.com/{kdev_repo}/{kdev_rev}/google/common/workspace/root.WORKSPACE"
                bazelrc_bytes = fetcher(bazelrc_url)
                workspace_bytes = fetcher(workspace_url)
                signed_gki_build = parse_device_bazelrc_gki_build(bazelrc_bytes.decode("utf-8"))
                fips = parse_root_workspace_fips140(workspace_bytes.decode("utf-8"))
                prebuilt_inputs = {
                    **(cur_prebuilts if isinstance(cur_prebuilts, dict) else {}),
                    "signedGkiBuild": signed_gki_build,
                    "signedGkiTargets": ["kernel_aarch64", "kernel_aarch64_16k"],
                    "fips140Build": fips["fips140Build"],
                    "fips140Target": fips["fips140Target"],
                    "source": "declared by pinned upstream device.bazelrc and root.WORKSPACE",
                    "declarations": [
                        {"url": bazelrc_url, "sha256": sha256_bytes(bazelrc_bytes)},
                        {"url": workspace_url, "sha256": sha256_bytes(workspace_bytes)},
                    ],
                    "downloadedOutputSha256": "recorded after successful build in kernel-artifacts.json",
                }
            except (BumpLockError, UnicodeDecodeError, ValueError) as error:
                unresolved.append({"file": "kernel-source-lock.json", "field": "prebuiltInputs", "reason": str(error)})

    return {
        "vendorBaseline": vendor_baseline,
        "gkiSourceTag": gki_source_tag,
        "prebuiltInputs": prebuilt_inputs,
        "unresolvedMetadata": unresolved,
    }


def resolve_default_branch(repo: str, *, fetcher: Callable[..., bytes] | None = None) -> str | None:
    remote_url = f"https://github.com/{repo}.git"
    try:
        advert = fetch_git_refs(remote_url, fetcher=fetcher)
    except BumpLockError:
        return None
    symrefs = advert["symrefs"]
    assert isinstance(symrefs, dict)
    head_ref = symrefs.get("HEAD")
    if isinstance(head_ref, str) and head_ref.startswith("refs/heads/"):
        return head_ref.removeprefix("refs/heads/")
    return None


def fetch_adevtool_index(
    adevtool_url: str,
    *,
    fetcher: Callable[..., bytes] | None = None,
) -> str:
    active_fetcher = fetcher if fetcher is not None else fetch_url_bytes
    try:
        return active_fetcher(adevtool_url).decode("utf-8")
    except BumpLockError:
        if adevtool_url != DEFAULT_ADEVTOOL_INDEX_URL:
            raise
        branch = resolve_default_branch(DEFAULT_ADEVTOOL_REPO, fetcher=active_fetcher)
        if not branch:
            raise
        fallback_url = (
            f"https://raw.githubusercontent.com/{DEFAULT_ADEVTOOL_REPO}/"
            f"{urllib.parse.quote(branch, safe='')}/{DEFAULT_ADEVTOOL_INDEX_PATH}"
        )
        return active_fetcher(fallback_url).decode("utf-8")


def parse_adevtool_tokay_builds(yaml_text: str, *, device: str = DEFAULT_DEVICE) -> list[dict[str, str | None]]:
    """Extract tokay firmware build IDs from GrapheneOS adevtool build-index-main.yml without PyYAML."""
    found: dict[str, dict[str, str | None]] = {}
    dates_by_build: dict[str, str] = {}
    desc_by_build: dict[str, str] = {}
    stack: list[tuple[int, str]] = []
    device_re = re.compile(rf"(?<![A-Za-z0-9]){re.escape(device)}(?![A-Za-z0-9])")

    for raw_line in yaml_text.splitlines():
        line = raw_line.split("#", 1)[0].rstrip()
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip(" "))
        stripped = line.strip()
        is_list_item = stripped.startswith("- ")
        content = stripped[2:].strip() if is_list_item else stripped

        while stack and indent <= stack[-1][0]:
            stack.pop()

        key: str | None = None
        val = ""
        if ":" in content:
            k_part, v_part = content.split(":", 1)
            k_clean = k_part.strip().strip("'\"")
            if k_clean and "://" not in content[: len(k_part) + 3]:
                key = k_clean
                val = v_part.strip().strip("'\"")

        context_tokens = [tok for _, tok in stack]
        if key is not None:
            context_tokens.append(key)
        context_text = " ".join(context_tokens)
        full_text = f"{context_text} {content}"

        if key in ("security_patch", "securityPatch", "date"):
            date_match = ISO_DATE_RE.search(val)
            if date_match:
                spl = date_match.group(0)
                for match in BUILD_ID_RE.finditer(context_text):
                    bid = match.group(0)
                    if bid not in dates_by_build or spl > dates_by_build[bid]:
                        dates_by_build[bid] = spl
                    if bid in found and (found[bid]["securityPatch"] is None or spl > str(found[bid]["securityPatch"])):
                        found[bid]["securityPatch"] = spl
        elif key == "desc" and val:
            for match in BUILD_ID_RE.finditer(context_text):
                bid = match.group(0)
                desc_by_build.setdefault(bid, val)
                if bid in found and found[bid]["description"] is None:
                    found[bid]["description"] = val

        if device_re.search(full_text):
            date_match = ISO_DATE_RE.search(val)
            inline_spl = date_match.group(0) if date_match else None
            for match in BUILD_ID_RE.finditer(full_text):
                bid = match.group(0)
                spl = inline_spl or dates_by_build.get(bid)
                record = found.setdefault(bid, {"securityPatch": None, "description": desc_by_build.get(bid)})
                if spl and (record["securityPatch"] is None or spl > str(record["securityPatch"])):
                    record["securityPatch"] = spl

        if key is not None and not val:
            stack.append((indent, key))
        elif key is not None and val and re.fullmatch(r"[\[{].*", val):
            stack.append((indent, key))

    for bid, record in found.items():
        if record["securityPatch"] is None and bid in dates_by_build:
            record["securityPatch"] = dates_by_build[bid]
        if record["description"] is None and bid in desc_by_build:
            record["description"] = desc_by_build[bid]

    return [
        {
            "buildId": bid,
            "securityPatch": found[bid]["securityPatch"],
            "description": found[bid]["description"],
        }
        for bid in sorted(found, key=_build_id_sort_key)
    ]


def evaluate_adevtool_firmware(
    yaml_text: str,
    current_vendor_baseline: str,
    *,
    device: str = DEFAULT_DEVICE,
) -> dict[str, object]:
    current_build_id = _extract_build_id(current_vendor_baseline)
    builds = parse_adevtool_tokay_builds(yaml_text, device=device)
    latest = builds[-1] if builds else None
    update_available = False
    message = f"No {device} firmware builds parsed from adevtool build-index"
    if latest is not None:
        latest_id = str(latest["buildId"])
        if current_build_id is None:
            message = f"Latest Google {device} firmware in adevtool: {latest_id} (current vendorBaseline has no parseable build ID)"
        elif _build_id_sort_key(latest_id) > _build_id_sort_key(current_build_id):
            update_available = True
            detail = latest.get("securityPatch") and f"SPL {latest['securityPatch']}" or latest.get("description")
            note = f" ({detail})" if detail else ""
            message = (
                f"FIRMWARE UPDATE AVAILABLE: Google {device} {current_build_id} -> {latest_id}{note}. "
                "Plan vendor/firmware rebase with ARB monotonicity verification."
            )
        else:
            message = f"Firmware up-to-date against adevtool: current {current_build_id}, latest {latest_id}"
    return {
        "device": device,
        "currentBuildId": current_build_id,
        "latestBuildId": latest["buildId"] if latest else None,
        "latestSecurityPatch": latest["securityPatch"] if latest else None,
        "latestDescription": latest["description"] if latest else None,
        "buildsFound": len(builds),
        "updateAvailable": update_available,
        "message": message,
    }


def _diff_revisions(
    old: dict[str, str],
    new: dict[str, str],
    *,
    ignore_unpinned_downgrade: bool = False,
) -> dict[str, list[dict[str, str | None]]]:
    changed: list[dict[str, str | None]] = []
    added: list[dict[str, str | None]] = []
    removed: list[dict[str, str | None]] = []
    for path in sorted(set(old) | set(new)):
        ov = old.get(path)
        nv = new.get(path)
        if ov is None:
            added.append({"path": path, "revision": nv})
        elif nv is None:
            removed.append({"path": path, "revision": ov})
        elif ov != nv:
            if ignore_unpinned_downgrade and SHA1_RE.fullmatch(ov) and not SHA1_RE.fullmatch(nv):
                continue
            changed.append({"path": path, "from": ov, "to": nv})
    return {"changed": changed, "added": added, "removed": removed}


def run_bump(
    *,
    repo_root: Path = ROOT,
    device: str = DEFAULT_DEVICE,
    lineage_version: str = DEFAULT_LINEAGE_VERSION,
    lineage_branch: str = DEFAULT_LINEAGE_BRANCH,
    vendor_repo: str = DEFAULT_VENDOR_REPO,
    vendor_path: str = DEFAULT_VENDOR_PATH,
    kernel_manifest_repo: str = DEFAULT_KERNEL_MANIFEST_REPO,
    check_adevtool: bool = False,
    adevtool_url: str = DEFAULT_ADEVTOOL_INDEX_URL,
    builds_json_path: Path | None = None,
    build_manifest_xml_path: Path | None = None,
    vendor_head_override: str | None = None,
    kernel_head_override: str | None = None,
    kernel_manifest_xml_path: Path | None = None,
    adevtool_file_path: Path | None = None,
    write_draft: bool = False,
    draft_dir: Path = DEFAULT_DRAFT_DIR,
    fetcher: Callable[..., bytes] | None = None,
    ref_resolver: Callable[[str, str, str], str] | None = None,
    resolved_on: str | None = None,
) -> dict[str, object]:
    active_fetcher = fetcher if fetcher is not None else fetch_url_bytes
    if ref_resolver is not None:
        active_ref_resolver: Callable[[str, str, str], str] | None = ref_resolver
    elif fetcher is None:
        active_ref_resolver = lambda remote_url, _name, ref: resolve_git_ref(remote_url, ref, fetcher=active_fetcher)
    else:
        active_ref_resolver = None
    image_dir = repo_root / "image"
    current_source_lock = json.loads((image_dir / "source-lock.json").read_text(encoding="utf-8"))
    current_kernel_lock = json.loads((image_dir / "kernel-source-lock.json").read_text(encoding="utf-8"))
    current_platform_revs = _project_revisions(parse_manifest_xml((image_dir / "manifests/platform.xml").read_bytes()))
    current_devices_revs = _project_revisions(parse_manifest_xml((image_dir / "manifests/devices.xml").read_bytes()))
    current_kernel_parsed = parse_manifest_xml((image_dir / "manifests/kernel.xml").read_bytes())
    current_kernel_revs = _project_revisions(current_kernel_parsed)
    current_kernel_projects = _manifest_projects_by_path(current_kernel_parsed)

    if builds_json_path is not None:
        builds_payload = json.loads(builds_json_path.read_text(encoding="utf-8"))
    else:
        api_url = DEFAULT_LINEAGE_API.format(device=device)
        builds_payload = json.loads(active_fetcher(api_url, accept="application/json").decode("utf-8"))
    upstream_build = select_latest_lineage_build(builds_payload, device=device, lineage_version=lineage_version)

    if build_manifest_xml_path is not None:
        upstream_build_xml = build_manifest_xml_path.read_bytes()
    else:
        upstream_build_xml = active_fetcher(str(upstream_build["buildManifestUrl"]))
    actual_build_manifest_sha = sha256_bytes(upstream_build_xml)
    if upstream_build["buildManifestSha256"] is not None:
        require(
            actual_build_manifest_sha == upstream_build["buildManifestSha256"],
            f"build-manifest.xml SHA-256 mismatch: expected {upstream_build['buildManifestSha256']}, got {actual_build_manifest_sha}",
        )
    else:
        upstream_build["buildManifestSha256"] = actual_build_manifest_sha
        upstream_build["buildManifestSha256VerifiedAgainstApi"] = False

    vendor_head = (
        vendor_head_override.strip()
        if vendor_head_override is not None
        else resolve_github_head(vendor_repo, lineage_branch, fetcher=active_fetcher)
    )
    require(SHA1_RE.fullmatch(vendor_head) is not None, f"Invalid vendor HEAD SHA: {vendor_head!r}")

    kernel_head = (
        kernel_head_override.strip()
        if kernel_head_override is not None
        else resolve_github_head(kernel_manifest_repo, lineage_branch, fetcher=active_fetcher)
    )
    require(SHA1_RE.fullmatch(kernel_head) is not None, f"Invalid kernel manifest HEAD SHA: {kernel_head!r}")

    kernel_xml_url = DEFAULT_KERNEL_MANIFEST_XML_URL.format(repo=kernel_manifest_repo, revision=kernel_head)
    if kernel_manifest_xml_path is not None:
        upstream_kernel_xml = kernel_manifest_xml_path.read_bytes()
    else:
        upstream_kernel_xml = active_fetcher(kernel_xml_url)

    kernel_same_commit = current_kernel_lock.get("manifestCommit") == kernel_head
    manifests = build_platform_and_devices_manifests(
        upstream_build_xml,
        vendor_head=vendor_head,
        vendor_repo=vendor_repo,
        vendor_path=vendor_path,
        branch=lineage_branch,
    )
    kernel_manifest = build_kernel_manifest(
        upstream_kernel_xml,
        kernel_head=kernel_head,
        kernel_manifest_repo=kernel_manifest_repo,
        current_projects=current_kernel_projects,
        retain_current_pins=kernel_same_commit,
        ref_resolver=active_ref_resolver,
    )
    unresolved_kernel_projects = list(kernel_manifest["unresolvedProjects"])  # type: ignore[arg-type]

    current_all_revs = {**current_platform_revs, **current_devices_revs}
    new_all_revs = {**manifests["platformRevisions"], **manifests["deviceRevisions"]}  # type: ignore[dict-item]
    platform_diff = _diff_revisions(current_platform_revs, manifests["platformRevisions"])  # type: ignore[arg-type]
    devices_diff = _diff_revisions(current_devices_revs, manifests["deviceRevisions"])  # type: ignore[arg-type]
    kernel_diff = _diff_revisions(
        current_kernel_revs,
        kernel_manifest["revisions"],  # type: ignore[arg-type]
        ignore_unpinned_downgrade=kernel_same_commit,
    )

    refreshed_metadata = refresh_build_metadata(
        device=device,
        current_source_lock=current_source_lock,
        current_kernel_lock=current_kernel_lock,
        current_devices_revs=current_devices_revs,
        current_kernel_revs=current_kernel_revs,
        device_repositories=manifests["deviceRepositories"],  # type: ignore[arg-type]
        kernel_repositories=kernel_manifest["repositories"],  # type: ignore[arg-type]
        fetcher=active_fetcher,
    )
    unresolved_metadata = list(refreshed_metadata["unresolvedMetadata"])  # type: ignore[arg-type]
    new_vendor_baseline = refreshed_metadata["vendorBaseline"]
    new_gki_source_tag = refreshed_metadata["gkiSourceTag"]
    new_prebuilt_inputs = refreshed_metadata["prebuiltInputs"]

    patch_scan = scan_taku_patches(repo_root)
    conflict_report = build_conflict_report(patch_scan, current_all_revs, new_all_revs)

    firmware_alert: dict[str, object] | None = None
    if check_adevtool or adevtool_file_path is not None:
        adevtool_text = (
            adevtool_file_path.read_text(encoding="utf-8")
            if adevtool_file_path is not None
            else fetch_adevtool_index(adevtool_url, fetcher=active_fetcher)
        )
        firmware_alert = evaluate_adevtool_firmware(
            adevtool_text,
            str(current_source_lock.get("vendorBaseline", "")),
            device=device,
        )

    today = resolved_on or datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")
    new_manifest_commit = manifests["manifestCommit"] or current_source_lock.get("manifestCommit")
    new_source_lock = {
        **current_source_lock,
        "manifestCommit": new_manifest_commit,
        "platformManifestSha256": manifests["platformManifestSha256"],
        "devicesManifestSha256": manifests["devicesManifestSha256"],
        "repositories": manifests["deviceRepositories"],
        "resolvedOn": today,
        "upstreamBuild": upstream_build,
    }
    if new_vendor_baseline is not None:
        new_source_lock["vendorBaseline"] = new_vendor_baseline
    else:
        new_source_lock.pop("vendorBaseline", None)

    cur_build = current_kernel_lock.get("build") if isinstance(current_kernel_lock.get("build"), dict) else {}
    new_build = dict(cur_build)
    if new_gki_source_tag is not None:
        new_build["gkiSourceTag"] = new_gki_source_tag
    else:
        new_build.pop("gkiSourceTag", None)

    new_kernel_lock = {
        **current_kernel_lock,
        "manifestCommit": kernel_manifest["manifestCommit"],
        "kernelManifestSha256": kernel_manifest["kernelManifestSha256"],
        "repositories": kernel_manifest["repositories"],
        "resolvedOn": today,
        "upstreamManifest": {
            "url": kernel_xml_url,
            "sha256": kernel_manifest["upstreamManifestSha256"],
            "revision": kernel_head,
        },
        **({"build": new_build} if new_build else {}),
    }
    if new_prebuilt_inputs is not None:
        new_kernel_lock["prebuiltInputs"] = new_prebuilt_inputs
    else:
        new_kernel_lock.pop("prebuiltInputs", None)

    has_lock_updates = bool(
        platform_diff["changed"]
        or platform_diff["added"]
        or platform_diff["removed"]
        or devices_diff["changed"]
        or devices_diff["added"]
        or devices_diff["removed"]
        or kernel_diff["changed"]
        or kernel_diff["added"]
        or kernel_diff["removed"]
        or current_source_lock.get("manifestCommit") != new_source_lock.get("manifestCommit")
        or current_kernel_lock.get("manifestCommit") != new_kernel_lock.get("manifestCommit")
        or (new_vendor_baseline is not None and new_vendor_baseline != current_source_lock.get("vendorBaseline"))
        or (new_gki_source_tag is not None and new_gki_source_tag != cur_build.get("gkiSourceTag"))
        or (new_prebuilt_inputs is not None and new_prebuilt_inputs != current_kernel_lock.get("prebuiltInputs"))
    )

    draft_files: list[str] = []
    report: dict[str, object] = {
        "schema": "taku.lineage-lock-bump-report/1",
        "mode": "write" if write_draft else "check",
        "checkedOn": today,
        "device": device,
        "lineageVersion": lineage_version,
        "updatesAvailable": has_lock_updates,
        "current": {
            "manifestCommit": current_source_lock.get("manifestCommit"),
            "upstreamBuildDate": (current_source_lock.get("upstreamBuild") or {}).get("date"),
            "vendorBaseline": current_source_lock.get("vendorBaseline"),
            "vendorRevision": current_devices_revs.get(vendor_path),
            "kernelManifestCommit": current_kernel_lock.get("manifestCommit"),
            "gkiSourceTag": cur_build.get("gkiSourceTag"),
            "signedGkiBuild": (current_kernel_lock.get("prebuiltInputs") or {}).get("signedGkiBuild")
            if isinstance(current_kernel_lock.get("prebuiltInputs"), dict) else None,
        },
        "upstream": {
            "manifestCommit": new_source_lock["manifestCommit"],
            "upstreamBuild": upstream_build,
            "vendorBaseline": new_vendor_baseline,
            "vendorHead": vendor_head,
            "kernelManifestCommit": kernel_head,
            "gkiSourceTag": new_gki_source_tag,
            "prebuiltInputs": new_prebuilt_inputs,
            "platformManifestSha256": manifests["platformManifestSha256"],
            "devicesManifestSha256": manifests["devicesManifestSha256"],
            "kernelManifestSha256": kernel_manifest["kernelManifestSha256"],
        },
        "diffs": {
            "platform": platform_diff,
            "devices": devices_diff,
            "kernel": kernel_diff,
        },
        "unresolvedKernelProjects": unresolved_kernel_projects,
        "unresolvedMetadata": unresolved_metadata,
        "conflictPreflight": conflict_report,
        "firmwareAlert": firmware_alert,
        "draftDir": str(draft_dir) if write_draft else None,
        "draftFiles": draft_files,
    }

    if write_draft:
        if unresolved_kernel_projects:
            detail = "; ".join(
                f"{item['path']} ({item['name']} ref={item['ref'] or '<none>'}): {item['reason']}"
                for item in unresolved_kernel_projects
            )
            raise BumpLockError(f"Refusing to write draft with unresolved kernel project revisions: {detail}")
        for repo_entry in kernel_manifest["repositories"]:  # type: ignore[union-attr]
            rev = str(repo_entry.get("revision", ""))
            require(
                SHA1_RE.fullmatch(rev) is not None,
                f"Refusing to write draft with unpinned kernel project {repo_entry.get('path')}: {rev!r}",
            )
        if unresolved_metadata:
            detail = "; ".join(
                f"{item['file']}:{item['field']}: {item['reason']}"
                for item in unresolved_metadata
            )
            raise BumpLockError(f"Refusing to write draft with unresolved build metadata: {detail}")
        target = draft_dir if draft_dir.is_absolute() else (repo_root / draft_dir)
        manifests_out = target / "manifests"
        manifests_out.mkdir(parents=True, exist_ok=True)
        files_to_write = {
            target / "source-lock.json": (json.dumps(new_source_lock, indent=2) + "\n").encode("utf-8"),
            target / "kernel-source-lock.json": (json.dumps(new_kernel_lock, indent=2) + "\n").encode("utf-8"),
            manifests_out / "platform.xml": manifests["platformXml"],
            manifests_out / "devices.xml": manifests["devicesXml"],
            manifests_out / "kernel.xml": kernel_manifest["kernelXml"],
        }
        for path, payload in files_to_write.items():
            assert isinstance(payload, bytes)
            path.write_bytes(payload)
            draft_files.append(str(path))
        report_path = target / "bump-report.json"
        draft_files.append(str(report_path))
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    return report


def format_text_report(report: dict[str, object]) -> str:
    cur = report["current"]
    up = report["upstream"]
    diffs = report["diffs"]
    conflict = report["conflictPreflight"]
    fw = report.get("firmwareAlert")
    assert isinstance(cur, dict) and isinstance(up, dict) and isinstance(diffs, dict) and isinstance(conflict, dict)
    summary = conflict["summary"]
    assert isinstance(summary, dict)

    lines = [
        f"LineageOS lock bump report ({report['mode']}) — {report['device']} / {report['lineageVersion']}",
        f"  Updates available: {report['updatesAvailable']}",
        f"  Build: {cur.get('upstreamBuildDate')} -> {(up.get('upstreamBuild') or {}).get('date')}",
        f"  Manifest commit: {cur.get('manifestCommit')} -> {up.get('manifestCommit')}",
        f"  Vendor HEAD: {cur.get('vendorRevision')} -> {up.get('vendorHead')}",
        f"  Kernel manifest: {cur.get('kernelManifestCommit')} -> {up.get('kernelManifestCommit')}",
        f"  Diff counts: platform={len(diffs['platform']['changed'])}c/{len(diffs['platform']['added'])}a/{len(diffs['platform']['removed'])}r, "
        f"devices={len(diffs['devices']['changed'])}c/{len(diffs['devices']['added'])}a/{len(diffs['devices']['removed'])}r, "
        f"kernel={len(diffs['kernel']['changed'])}c/{len(diffs['kernel']['added'])}a/{len(diffs['kernel']['removed'])}r",
        f"  Patched repos moved ({len(summary['movedPatchedRepositories'])}): "
        + (", ".join(summary["movedPatchedRepositories"]) or "none"),
        f"  Overlapping patch files: {summary['overlappingFileCount']} (high risk: {summary['highRiskOverlapCount']})",
    ]
    for overlap in conflict["overlappingFiles"]:
        lines.append(
            f"    [{overlap['risk'].upper()}] {overlap['repository']}:{overlap['path']} <- "
            + ", ".join(overlap["patches"])
        )
    if conflict["unmappedManifests"]:
        lines.append("  Unmapped manifests: " + ", ".join(conflict["unmappedManifests"]))
    if report.get("unresolvedKernelProjects"):
        lines.append(
            "  Unresolved kernel projects: "
            + ", ".join(str(item["path"]) for item in report["unresolvedKernelProjects"])  # type: ignore[union-attr]
        )
    if report.get("unresolvedMetadata"):
        lines.append(
            "  Unresolved metadata: "
            + ", ".join(f"{item['file']}:{item['field']}" for item in report["unresolvedMetadata"])  # type: ignore[union-attr]
        )
    if isinstance(fw, dict):
        prefix = "ALERT: " if fw.get("updateAvailable") else "Firmware: "
        lines.append(f"  {prefix}{fw['message']}")
    if report.get("draftFiles"):
        lines.append(f"  Draft files written under {report['draftDir']}:")
        for fpath in report["draftFiles"]:
            lines.append(f"    - {fpath}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Read-only check mode (default; safe for CI cron)")
    mode.add_argument("--write", action="store_true", help="Write draft updated lock/manifest files to --draft-dir")
    parser.add_argument("--draft-dir", type=Path, default=DEFAULT_DRAFT_DIR, help="Output directory for --write drafts")
    parser.add_argument("--report", type=Path, help="Optional JSON report output path")
    parser.add_argument("--format", choices=("json", "text"), default="json", help="Stdout report format")
    parser.add_argument("--device", default=DEFAULT_DEVICE)
    parser.add_argument("--lineage-version", default=DEFAULT_LINEAGE_VERSION)
    parser.add_argument("--lineage-branch", default=DEFAULT_LINEAGE_BRANCH)
    parser.add_argument("--vendor-repo", default=DEFAULT_VENDOR_REPO)
    parser.add_argument("--vendor-path", default=DEFAULT_VENDOR_PATH)
    parser.add_argument("--kernel-manifest-repo", default=DEFAULT_KERNEL_MANIFEST_REPO)
    parser.add_argument("--check-adevtool", action="store_true", help="Fetch GrapheneOS adevtool build-index-main.yml and compare Google tokay firmware")
    parser.add_argument("--adevtool-url", default=DEFAULT_ADEVTOOL_INDEX_URL)
    parser.add_argument("--adevtool-file", type=Path, help="Offline path to build-index-main.yml (implies firmware check)")
    parser.add_argument("--builds-json", type=Path, help="Offline LineageOS builds API JSON")
    parser.add_argument("--build-manifest-xml", type=Path, help="Offline build-manifest.xml")
    parser.add_argument("--vendor-head", help="Offline override for TheMuppets HEAD commit SHA")
    parser.add_argument("--kernel-head", help="Offline override for kernel manifest HEAD commit SHA")
    parser.add_argument("--kernel-manifest-xml", type=Path, help="Offline kernel manifest default.xml")
    parser.add_argument("--fail-on-firmware-update", action="store_true", help="Exit 2 in --check mode when adevtool reports newer firmware")
    parser.add_argument("--no-exit-on-update", action="store_true", help="Always exit 0 in --check mode when checks succeed, even if updates exist")
    args = parser.parse_args(argv)

    write_draft = bool(args.write)
    try:
        report = run_bump(
            repo_root=ROOT,
            device=args.device,
            lineage_version=args.lineage_version,
            lineage_branch=args.lineage_branch,
            vendor_repo=args.vendor_repo,
            vendor_path=args.vendor_path,
            kernel_manifest_repo=args.kernel_manifest_repo,
            check_adevtool=args.check_adevtool,
            adevtool_url=args.adevtool_url,
            builds_json_path=args.builds_json,
            build_manifest_xml_path=args.build_manifest_xml,
            vendor_head_override=args.vendor_head,
            kernel_head_override=args.kernel_head,
            kernel_manifest_xml_path=args.kernel_manifest_xml,
            adevtool_file_path=args.adevtool_file,
            write_draft=write_draft,
            draft_dir=args.draft_dir,
        )
    except (BumpLockError, OSError, json.JSONDecodeError, ValueError) as error:
        print(f"bump-lineage-lock: {error}", file=sys.stderr)
        return 1

    if args.report is not None:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    fw = report.get("firmwareAlert")
    if isinstance(fw, dict) and fw.get("updateAvailable"):
        print(f"ALERT: {fw['message']}", file=sys.stderr)

    if args.format == "text":
        sys.stdout.write(format_text_report(report))
    else:
        sys.stdout.write(json.dumps(report, indent=2) + "\n")

    if not write_draft and not args.no_exit_on_update:
        if report["updatesAvailable"] or (
            args.fail_on_firmware_update and isinstance(fw, dict) and fw.get("updateAvailable")
        ):
            return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
