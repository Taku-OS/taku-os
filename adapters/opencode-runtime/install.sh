#!/bin/bash
# Development emulator / device installer for the OpenCode ACP runtime.
#
# The pinned upstream ARM64 build is dynamically linked against musl
# (interpreter /lib/ld-musl-aarch64.so.1, NEEDED libstdc++.so.6), which Android
# does not ship. This installer therefore requires a musl loader and libstdc++
# for aarch64 and installs a small wrapper at the acp.binary path that launches
# the real binary through that loader. It fails closed without them, and the
# on-device `--version` run is the gate: if the loader/libstdc++ pair does not
# actually run OpenCode on the target, installation reports failure.
# Credentials are intentionally never copied or embedded.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd -P)"
cd "$dir"

source ../../scripts/android-env.sh
SERIAL="${TAKU_SERIAL:?Set TAKU_SERIAL to an authorized Taku emulator or device serial}"
BINARY="${OPENCODE_LOCAL_BINARY:-$dir/downloads/opencode}"
LOADER="${OPENCODE_MUSL_LOADER:-$dir/downloads/ld-musl-aarch64.so.1}"
LIBSTDCXX="${OPENCODE_LIBSTDCXX:-$dir/downloads/libstdc++.so.6}"
EXPECTED_EXE_SHA="750ab6d1e3b4dd9f1abe2bcd821fd45c972df17330779ec533cb04d9cbbd082f"

for f in "$BINARY" "$LOADER" "$LIBSTDCXX"; do
  if [ ! -s "$f" ]; then
    echo "Missing required file: $f" >&2
    echo "Run bootstrap.sh, extract the verified binary, and supply an aarch64 musl loader + libstdc++." >&2
    exit 1
  fi
done
actual_sha="$(shasum -a 256 "$BINARY" | awk '{print $1}')"
if [ "$actual_sha" != "$EXPECTED_EXE_SHA" ]; then
  echo "OpenCode executable SHA-256 mismatch: expected=$EXPECTED_EXE_SHA actual=$actual_sha" >&2
  exit 1
fi

wrapper="$(mktemp)"
trap 'rm -f "$wrapper"' EXIT
cat > "$wrapper" <<'WRAP'
#!/system/bin/sh
exec /data/local/agentos/acp/opencode-runtime/ld-musl-aarch64.so.1 \
  --library-path /data/local/agentos/acp/opencode-runtime \
  /data/local/agentos/acp/opencode-runtime/opencode "$@"
WRAP

"$ADB" -s "$SERIAL" root
"$ADB" -s "$SERIAL" wait-for-device
"$ADB" -s "$SERIAL" shell 'mkdir -p /data/local/agentos/acp/bin /data/local/agentos/acp/opencode-profile /data/local/agentos/acp/opencode-runtime; chmod 755 /data/local/agentos/acp /data/local/agentos/acp/bin /data/local/agentos/acp/opencode-runtime; chmod 700 /data/local/agentos/acp/opencode-profile'
"$ADB" -s "$SERIAL" push "$BINARY" /data/local/agentos/acp/opencode-runtime/opencode
"$ADB" -s "$SERIAL" push "$LOADER" /data/local/agentos/acp/opencode-runtime/ld-musl-aarch64.so.1
"$ADB" -s "$SERIAL" push "$LIBSTDCXX" /data/local/agentos/acp/opencode-runtime/libstdc++.so.6
"$ADB" -s "$SERIAL" push "$wrapper" /data/local/agentos/acp/bin/opencode
"$ADB" -s "$SERIAL" shell 'chmod 755 /data/local/agentos/acp/bin/opencode /data/local/agentos/acp/opencode-runtime/opencode /data/local/agentos/acp/opencode-runtime/ld-musl-aarch64.so.1; chmod 644 /data/local/agentos/acp/opencode-runtime/libstdc++.so.6; /data/local/agentos/acp/bin/opencode --version'
echo 'OpenCode ACP binary installed. Sign in on-device; no credentials were copied.'
