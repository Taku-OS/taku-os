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
"""
from __future__ import annotations

import argparse
import ast
import datetime
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
from typing import Callable
import urllib.error
import urllib.parse
import urllib.request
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


class BumpLockError(ValueError):
    pass


def require(condition: object, message: str) -> None:
    if not condition:
        raise BumpLockError(message)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _require_https(url: str) -> None:
    parsed = urllib.parse.urlsplit(url)
    require(
        parsed.scheme == "https" and bool(parsed.netloc) and not parsed.username and not parsed.password,
        f"Refusing non-HTTPS or credentialed upstream URL: {url}",
    )


def fetch_url_bytes(url: str, *, accept: str | None = None, timeout: int = 30) -> bytes:
    _require_https(url)
    headers = {"User-Agent": USER_AGENT}
    if accept:
        headers["Accept"] = accept
    request = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.read()
    except urllib.error.HTTPError as error:
        raise BumpLockError(f"HTTP {error.code} fetching {url}") from error
    except urllib.error.URLError as error:
        raise BumpLockError(f"Failed fetching {url}: {error.reason}") from error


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
        proc = subprocess.run(
            ["git", "ls-remote", "--refs", remote_url, ref],
            capture_output=True,
            text=True,
            env={"PATH": "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin", "GIT_TERMINAL_PROMPT": "0"},
            timeout=30,
        )
        if proc.returncode == 0:
            for line in proc.stdout.splitlines():
                parts = line.split()
                if len(parts) == 2 and parts[1] == ref and SHA1_RE.fullmatch(parts[0]):
                    return parts[0]
        raise BumpLockError(
            f"Unable to resolve HEAD for {repo}@{branch}: API failed ({last_error}); "
            f"git ls-remote failed ({proc.stderr.strip() or proc.returncode})"
        )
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


def build_kernel_manifest(
    upstream_kernel_xml: bytes,
    *,
    kernel_head: str,
    kernel_manifest_repo: str = DEFAULT_KERNEL_MANIFEST_REPO,
) -> dict[str, object]:
    require(SHA1_RE.fullmatch(kernel_head) is not None, f"Invalid kernel manifest HEAD SHA: {kernel_head!r}")
    parsed = parse_manifest_xml(upstream_kernel_xml)
    projects = parsed["projects"]
    defaults = parsed["defaults"]
    remotes = parsed["remotes"]
    assert isinstance(projects, list) and isinstance(defaults, list) and isinstance(remotes, list)

    updated_projects: list[dict[str, object]] = []
    lock_repos: list[dict[str, str]] = []
    for proj in projects:
        attrib = dict(proj["attrib"])  # type: ignore[arg-type]
        if attrib.get("name") == kernel_manifest_repo:
            attrib["revision"] = kernel_head
        updated_projects.append({"attrib": attrib, "children": proj["children"]})
        lock_repos.append({
            "name": str(attrib["name"]),
            "path": str(attrib["path"]),
            "revision": str(attrib.get("revision", "")),
            "remote": str(attrib.get("remote") or (defaults[0].get("remote", "") if defaults else "")),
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


def resolve_default_branch(repo: str) -> str | None:
    remote_url = f"https://github.com/{repo}.git"
    proc = subprocess.run(
        ["git", "ls-remote", "--symref", remote_url, "HEAD"],
        capture_output=True,
        text=True,
        env={"PATH": "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin", "GIT_TERMINAL_PROMPT": "0"},
        timeout=30,
    )
    if proc.returncode != 0:
        return None
    for line in proc.stdout.splitlines():
        match = re.match(r"^ref:\s+refs/heads/(\S+)\s+HEAD$", line.strip())
        if match:
            return match.group(1)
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
        branch = resolve_default_branch(DEFAULT_ADEVTOOL_REPO)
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
    resolved_on: str | None = None,
) -> dict[str, object]:
    active_fetcher = fetcher if fetcher is not None else fetch_url_bytes
    image_dir = repo_root / "image"
    current_source_lock = json.loads((image_dir / "source-lock.json").read_text(encoding="utf-8"))
    current_kernel_lock = json.loads((image_dir / "kernel-source-lock.json").read_text(encoding="utf-8"))
    current_platform_revs = _project_revisions(parse_manifest_xml((image_dir / "manifests/platform.xml").read_bytes()))
    current_devices_revs = _project_revisions(parse_manifest_xml((image_dir / "manifests/devices.xml").read_bytes()))
    current_kernel_revs = _project_revisions(parse_manifest_xml((image_dir / "manifests/kernel.xml").read_bytes()))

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
    )

    current_all_revs = {**current_platform_revs, **current_devices_revs}
    new_all_revs = {**manifests["platformRevisions"], **manifests["deviceRevisions"]}  # type: ignore[dict-item]
    platform_diff = _diff_revisions(current_platform_revs, manifests["platformRevisions"])  # type: ignore[arg-type]
    devices_diff = _diff_revisions(current_devices_revs, manifests["deviceRevisions"])  # type: ignore[arg-type]
    kernel_same_commit = current_kernel_lock.get("manifestCommit") == kernel_head
    kernel_diff = _diff_revisions(
        current_kernel_revs,
        kernel_manifest["revisions"],  # type: ignore[arg-type]
        ignore_unpinned_downgrade=kernel_same_commit,
    )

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
    }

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
        },
        "upstream": {
            "manifestCommit": new_source_lock["manifestCommit"],
            "upstreamBuild": upstream_build,
            "vendorHead": vendor_head,
            "kernelManifestCommit": kernel_head,
            "platformManifestSha256": manifests["platformManifestSha256"],
            "devicesManifestSha256": manifests["devicesManifestSha256"],
            "kernelManifestSha256": kernel_manifest["kernelManifestSha256"],
        },
        "diffs": {
            "platform": platform_diff,
            "devices": devices_diff,
            "kernel": kernel_diff,
        },
        "conflictPreflight": conflict_report,
        "firmwareAlert": firmware_alert,
        "draftDir": str(draft_dir) if write_draft else None,
        "draftFiles": draft_files,
    }

    if write_draft:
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
