#!/usr/bin/env python3
"""Configure and verify the trusted release IME certificate in TakuAssistant."""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Mapping

DEVELOPMENT_IME_CERT_SHA256 = "2052b7ae36605273c880885288dc6c09e1511d2d10d40539af891e2ffcd61c3c"
IME_REPLIES_REL = "taku-ime-overlay/vendor/taku/system/assistant/res/values/ime_replies.xml"
_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
_RESOURCE_HDR_RE = re.compile(r"^\s*resource\s+0x[0-9a-fA-F]+\s+array/ime_reply_signers\b")
_NEXT_SECTION_RE = re.compile(r"^\s*(?:resource\s+0x[0-9a-fA-F]+\b|type\s+\S+|Package\s+name=)")
_ARRAY_HDR_RE = re.compile(r"\(array\)\s+size=(\d+)\s*$")


def validate_release_cert_sha256(raw: str) -> str:
    if not isinstance(raw, str):
        raise ValueError("IME signer certificate SHA-256 must be a string")
    digest = raw.strip()
    if not _HEX64_RE.fullmatch(digest):
        raise ValueError("IME signer certificate must be 64 lowercase hex characters")
    if digest == DEVELOPMENT_IME_CERT_SHA256:
        raise ValueError(
            "Refusing public development IME certificate; generate an independent release ime key"
        )
    return digest


def render_ime_replies_xml(cert_sha256: str) -> str:
    digest = validate_release_cert_sha256(cert_sha256)
    return (
        "<resources>\n"
        "    <!-- Generated release IME knownSigner certificate (TAKU_IME_SIGNER_SHA256). -->\n"
        f'    <string-array name="ime_reply_signers"><item>{digest}</item></string-array>\n'
        "</resources>\n"
    )


def parse_ime_replies_xml(xml_text: str) -> list[str]:
    root = ET.fromstring(xml_text)
    arrays = [el for el in root.findall("string-array") if el.attrib.get("name") == "ime_reply_signers"]
    if len(arrays) != 1:
        raise ValueError(f"Expected exactly one ime_reply_signers string-array, found {len(arrays)}")
    return [(item.text or "").strip() for item in arrays[0].findall("item")]


def parse_aapt2_ime_reply_signers(aapt2_output: str) -> list[str]:
    lines = aapt2_output.splitlines()
    start = None
    for idx, line in enumerate(lines):
        if _RESOURCE_HDR_RE.match(line):
            if start is not None:
                raise ValueError("Duplicate array/ime_reply_signers resource entries")
            start = idx + 1
    if start is None:
        raise ValueError("Missing array/ime_reply_signers resource in TakuAssistant APK")

    collected: list[str] = []
    configs_seen = 0
    i = start
    while i < len(lines):
        line = lines[i]
        if _NEXT_SECTION_RE.match(line):
            break
        match = _ARRAY_HDR_RE.search(line)
        if match:
            configs_seen += 1
            expected_size = int(match.group(1))
            if expected_size <= 0:
                raise ValueError("Empty array/ime_reply_signers config entry in TakuAssistant APK")
            j = i + 1
            while j < len(lines) and not lines[j].strip():
                j += 1
            if j >= len(lines) or _NEXT_SECTION_RE.match(lines[j]):
                raise ValueError("Truncated array/ime_reply_signers values in aapt2 output")
            parsed = json.loads(lines[j].strip())
            if not isinstance(parsed, list) or len(parsed) != expected_size or not all(
                isinstance(item, str) for item in parsed
            ):
                raise ValueError("Malformed array/ime_reply_signers values in aapt2 output")
            collected.extend(item.strip() for item in parsed)
            i = j + 1
            continue
        i += 1

    if configs_seen == 0 or not collected:
        raise ValueError("Missing array/ime_reply_signers items in TakuAssistant APK")
    return collected


def inspect_apk_ime_signers(
    apk_path: Path, aapt2: Path, env: Mapping[str, str] | None = None
) -> list[str]:
    completed = subprocess.run(
        [str(aapt2), "dump", "resources", str(apk_path)],
        env=dict(env) if env is not None else None,
        check=True,
        capture_output=True,
        text=True,
    )
    return parse_aapt2_ime_reply_signers(completed.stdout)


def resolve_requested_signer(
    results_dir: Path | None, env: Mapping[str, str] | None = None
) -> str | None:
    environ = os.environ if env is None else env
    raw_env = environ.get("TAKU_IME_SIGNER_SHA256")
    env_val = raw_env.strip() if isinstance(raw_env, str) and raw_env.strip() else None

    run_val = None
    if results_dir is not None:
        run_input_path = results_dir / "run-input.json"
        if run_input_path.is_file():
            run_input = json.loads(run_input_path.read_text(encoding="utf-8"))
            raw_run = run_input.get("imeSignerSha256")
            if raw_run is not None:
                if not isinstance(raw_run, str) or not raw_run.strip():
                    raise ValueError("Invalid imeSignerSha256 in run-input.json")
                run_val = raw_run.strip()

    if env_val is not None and run_val is not None and env_val != run_val:
        raise ValueError(
            "Conflicting IME signer SHA-256 between TAKU_IME_SIGNER_SHA256 and run-input.json"
        )
    selected = env_val if env_val is not None else run_val
    if selected is None:
        return None
    return validate_release_cert_sha256(selected)


def _ime_replies_path(source_root: Path) -> Path:
    cur = source_root
    for part in Path(IME_REPLIES_REL).parts:
        cur = cur / part
        if cur.is_symlink():
            raise ValueError(f"Refusing symlink in IME overlay: {cur}")
    return cur


def apply_to_source(
    source_root: Path, cert_sha256: str, results_dir: Path | None = None
) -> dict[str, object]:
    digest = validate_release_cert_sha256(cert_sha256)
    target = _ime_replies_path(source_root)
    rendered = render_ime_replies_xml(digest).encode("utf-8")
    changed = not target.exists() or target.read_bytes() != rendered
    if changed:
        target.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as tmp:
            tmp.write(rendered)
        Path(tmp.name).replace(target)
    report: dict[str, object] = {
        "schema": "taku.ime-signer/1",
        "imeSignerSha256": digest,
        "path": IME_REPLIES_REL,
        "changed": changed,
    }
    if results_dir is not None:
        results_dir.mkdir(parents=True, exist_ok=True)
        out = results_dir / "ime-signer.json"
        tmp_out = out.with_name(out.name + ".tmp")
        tmp_out.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        tmp_out.replace(out)
    return report


def verify_source(source_root: Path, expected_sha256: str) -> list[str]:
    expected = validate_release_cert_sha256(expected_sha256)
    target = _ime_replies_path(source_root)
    if target.read_bytes() != render_ime_replies_xml(expected).encode():
        raise ValueError("Generated IME overlay differs from the recorded signer")
    items = parse_ime_replies_xml(target.read_text(encoding="utf-8"))
    if DEVELOPMENT_IME_CERT_SHA256 in items:
        raise ValueError("Source ime_replies.xml still references the public development IME certificate")
    if items != [expected]:
        raise ValueError(f"Source ime_replies.xml {items!r} does not match expected {[expected]!r}")
    return items


def verify_apk(
    apk_path: Path, aapt2: Path, expected_sha256: str, env: Mapping[str, str] | None = None
) -> dict[str, object]:
    expected = validate_release_cert_sha256(expected_sha256)
    signers = inspect_apk_ime_signers(apk_path, aapt2, env)
    if DEVELOPMENT_IME_CERT_SHA256 in signers:
        raise ValueError("TakuAssistant APK still trusts the public development IME certificate")
    if signers != [expected]:
        raise ValueError(
            f"TakuAssistant ime_reply_signers {signers!r} does not match expected {[expected]!r}"
        )
    return {
        "schema": "taku.ime-signer/1",
        "imeSignerSha256": expected,
        "apk": str(apk_path),
        "signers": signers,
        "verified": True,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    for cmd in ("apply", "verify-source"):
        p = sub.add_parser(cmd)
        p.add_argument("--source-root", type=Path, required=True)
        p.add_argument("--results-dir", type=Path)
        p.add_argument("--cert-sha256")

    pv = sub.add_parser("verify-apk")
    target = pv.add_mutually_exclusive_group(required=True)
    target.add_argument("--product", type=Path)
    target.add_argument("--apk", type=Path)
    pv.add_argument("--aapt2", type=Path, required=True)
    pv.add_argument("--results-dir", type=Path)
    pv.add_argument("--cert-sha256")

    args = parser.parse_args(argv)
    try:
        cert = (
            validate_release_cert_sha256(args.cert_sha256)
            if args.cert_sha256 is not None
            else resolve_requested_signer(args.results_dir)
        )
        if cert is None:
            # A reused source volume may have been built with a release signer.
            if args.command == "apply":
                _ime_replies_path(args.source_root).unlink(missing_ok=True)
            elif args.command == "verify-source" and _ime_replies_path(args.source_root).exists():
                raise ValueError("Unexpected release IME overlay on a development build")
            return 0
        if args.command == "apply":
            result = apply_to_source(args.source_root, cert, args.results_dir)
        elif args.command == "verify-source":
            result = {"schema": "taku.ime-signer/1", "imeSignerSha256": cert, "signers": verify_source(args.source_root, cert)}
        else:
            apk = args.apk or (args.product / "system_ext/priv-app/TakuAssistant/TakuAssistant.apk")
            result = verify_apk(apk, args.aapt2, cert)
            if args.results_dir is not None:
                out = args.results_dir / "ime-signer.json"
                out.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(result))
        return 0
    except (ValueError, ET.ParseError, subprocess.CalledProcessError, OSError) as err:
        print(f"ime_signer: {err}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
