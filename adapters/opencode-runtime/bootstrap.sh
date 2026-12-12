#!/bin/bash
# Download (if needed) and verify the pinned OpenCode ARM64 musl release archive.
# No credentials are imported; the user signs in on the device.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd -P)"
archive="${1:-$dir/downloads/opencode-linux-arm64-musl.tar.gz}"
url="https://github.com/anomalyco/opencode/releases/download/v2.5.1/opencode-linux-arm64-musl.tar.gz"
expected_sha="befa94dd732dbb13cfc10c01bb5c84cba25885ee82b4fa8edf656d6958ff96d7"

if [ ! -s "$archive" ]; then
  mkdir -p "$(dirname "$archive")"
  curl -fL "$url" -o "$archive"
fi

actual_sha="$(shasum -a 256 "$archive" | awk '{print $1}')"
if [ "$actual_sha" != "$expected_sha" ]; then
  echo "SHA-256 mismatch: expected=$expected_sha actual=$actual_sha" >&2
  exit 1
fi
printf '%s\n' "Verified OpenCode v2.5.1 ARM64 musl archive ($actual_sha). No credentials imported."
