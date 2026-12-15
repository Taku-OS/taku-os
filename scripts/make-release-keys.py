#!/usr/bin/env python3
"""Generate a private Taku OS release key set (docs/release-signing.md).

Creates, in a new directory outside this repository:
  NAME.x509.pem / NAME.pk8           APK keys (releasekey, platform, shared, media, ...)
  apex/BASE.pem, apex/BASE.x509.pem,
  apex/BASE.pk8                       APEX payload and container keys
  avb.pem                             AVB signing key
  public-certificates.json           public certificate SHA-256s (safe to share)

With --target-files, the key names are taken from that build's signing metadata, so the set
matches exactly what image/sign-release.py will ask for. Private keys are written unencrypted
with mode 0600 in a 0700 directory: keep the directory on encrypted, access-controlled storage
(or import the keys into an HSM) and back it up. Losing these keys means devices can no longer
receive updates; leaking them is equivalent to shipping test keys.
"""
from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
import ssl
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_KEYS = ("releasekey", "platform", "shared", "media", "networkstack", "sdk_sandbox", "bluetooth", "nfc", "ime")
DEFAULT_SUBJECT = "/C=US/O=Taku OS/OU=Release/CN=Taku OS Release"
DAYS = 10950  # 30 years: platform certificates can't be rotated on installed devices without a wipe.


def signing_module():
    spec = importlib.util.spec_from_file_location("sign_release", ROOT / "image/sign-release.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def openssl(*args: str) -> None:
    subprocess.run(["openssl", *args], check=True, stdout=subprocess.DEVNULL)


def private_key(path: Path, bits: int) -> None:
    openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", f"rsa_keygen_bits:{bits}", "-out", str(path))
    os.chmod(path, 0o600)


def certificate_pair(stem: Path, subject: str, bits: int) -> str:
    """stem.x509.pem and stem.pk8 (unencrypted PKCS#8 DER, as AOSP signapk expects)."""
    pem = stem.with_name(stem.name + ".key.pem")
    private_key(pem, bits)
    try:
        openssl("req", "-new", "-x509", "-sha256", "-days", str(DAYS), "-key", str(pem),
                "-subj", subject, "-out", str(stem.with_name(stem.name + ".x509.pem")))
        openssl("pkcs8", "-topk8", "-nocrypt", "-inform", "PEM", "-outform", "DER",
                "-in", str(pem), "-out", str(stem.with_name(stem.name + ".pk8")))
        os.chmod(stem.with_name(stem.name + ".pk8"), 0o600)
    finally:
        pem.unlink(missing_ok=True)
    text = stem.with_name(stem.name + ".x509.pem").read_text()
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(text)).hexdigest()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("output", type=Path, help="New directory for the keys (outside this repository)")
    parser.add_argument("--target-files", type=Path, help="A build's *-target_files*.zip to derive the key names from")
    parser.add_argument("--subject", default=DEFAULT_SUBJECT, help=f"Certificate subject (default {DEFAULT_SUBJECT!r})")
    parser.add_argument("--bits", type=int, default=4096, choices=(2048, 4096))
    parser.add_argument("--add-missing", action="store_true",
                        help="Preserve existing release keys and generate only missing ones")
    args = parser.parse_args(argv)
    output = args.output.absolute()
    resolved = output.resolve()
    if resolved == ROOT or ROOT in resolved.parents:
        print("make-release-keys: never create release keys inside the repository", file=sys.stderr)
        return 1
    if output.is_symlink():
        print(f"make-release-keys: refusing symlink key directory {output}", file=sys.stderr)
        return 1
    if output.exists() and any(output.iterdir()) and not args.add_missing:
        print(f"make-release-keys: {output} is not empty; refusing to overwrite keys", file=sys.stderr)
        return 1
    if args.target_files:
        plan = signing_module().read_plan(args.target_files)
        if plan["problems"]:
            print("make-release-keys: " + "; ".join(plan["problems"]), file=sys.stderr)
            return 1
        names, apex, avb = plan["keys"], plan["apex"], bool(plan["avbPartitions"])
    else:
        names, apex, avb = list(DEFAULT_KEYS), [], True
    sign = signing_module()
    apex_base = sign.apex_base
    os.umask(0o077)
    output.mkdir(parents=True, exist_ok=True)
    os.chmod(output, 0o700)
    certificates = {}
    for name in names:
        cert_file = output / f"{name}.x509.pem"
        pk8_file = output / f"{name}.pk8"
        if cert_file.exists() or pk8_file.exists():
            if cert_file.is_symlink() or pk8_file.is_symlink() or not cert_file.is_file() or not pk8_file.is_file():
                print(f"make-release-keys: incomplete or linked existing key pair for {name}", file=sys.stderr)
                return 1
            certificates[name] = sign.certificate_sha256(cert_file.read_text())
        else:
            certificates[name] = certificate_pair(output / name, args.subject, args.bits)
    if apex:
        apex_dir = output / "apex"
        if apex_dir.is_symlink():
            print(f"make-release-keys: refusing symlink apex directory {apex_dir}", file=sys.stderr)
            return 1
        apex_dir.mkdir(mode=0o700, exist_ok=True)
        os.chmod(apex_dir, 0o700)
        for name in apex:
            base = apex_base(name)
            payload_pem = apex_dir / f"{base}.pem"
            cert_file = apex_dir / f"{base}.x509.pem"
            pk8_file = apex_dir / f"{base}.pk8"
            existing = [p.exists() for p in (payload_pem, cert_file, pk8_file)]
            if any(existing):
                if not all(existing) or any(p.is_symlink() or not p.is_file() for p in (payload_pem, cert_file, pk8_file)):
                    print(f"make-release-keys: incomplete or linked existing APEX key set for {name}", file=sys.stderr)
                    return 1
                certificates[f"apex/{base}"] = sign.certificate_sha256(cert_file.read_text())
            else:
                private_key(payload_pem, args.bits)
                certificates[f"apex/{base}"] = certificate_pair(apex_dir / base, args.subject, args.bits)
    if avb:
        avb_file = output / "avb.pem"
        if avb_file.exists():
            if avb_file.is_symlink() or not avb_file.is_file():
                print(f"make-release-keys: invalid existing avb.pem", file=sys.stderr)
                return 1
        else:
            private_key(avb_file, 4096)
    summary = {"schema": "taku.release-keys/1", "subject": args.subject, "certificates": certificates,
               "apex": apex, "avb": avb}
    (output / "public-certificates.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps({"ok": True, "keys": str(output), "certificates": len(certificates)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
