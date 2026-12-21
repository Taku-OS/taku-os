#!/bin/bash
# Install prebuilt Claude Code & DSH ARM64 runtimes to /data/local/agentos/ on a selected device.
set -euo pipefail

ADAPTER_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$ADAPTER_DIR/../.." && pwd)"
source "$ROOT_DIR/scripts/android-env.sh"

SERIAL="${TAKU_SERIAL:?Set TAKU_SERIAL to the target emulator or device serial (e.g. emulator-5680)}"
ARCHIVE="$ADAPTER_DIR/downloads/taku-runtimes-arm64.tar.gz"

if [ ! -s "$ARCHIVE" ]; then
  echo "Missing $ARCHIVE — run 'bash adapters/multi-runtime/bootstrap.sh' first." >&2
  exit 1
fi

"$ADB" -s "$SERIAL" root >/dev/null
"$ADB" -s "$SERIAL" wait-for-device
"$ADB" -s "$SERIAL" push "$ARCHIVE" /data/local/tmp/taku-runtimes-arm64.tar.gz
"$ADB" -s "$SERIAL" shell '
set -e
mkdir -p /data/local/agentos/bin /data/local/agentos/home /data/local/agentos/tmp
# Other ACP deployments keep their executables and conversation state here.
for name in bun claude dsh musl; do
  rm -rf "/data/local/agentos/runtimes/$name"
done
tar -xzf /data/local/tmp/taku-runtimes-arm64.tar.gz -C /data/local/agentos
rm -f /data/local/tmp/taku-runtimes-arm64.tar.gz
for name in bun claude dsh musl; do
  chown -R root:root "/data/local/agentos/runtimes/$name"
done
chown root:root /data/local/agentos/bin/bun /data/local/agentos/bin/claude \
  /data/local/agentos/bin/claude-acp /data/local/agentos/bin/dsh /data/local/agentos/bin/dsh-acp
chmod 755 /data/local/agentos/bin/bun /data/local/agentos/bin/claude \
  /data/local/agentos/bin/claude-acp /data/local/agentos/bin/dsh /data/local/agentos/bin/dsh-acp
echo "bun:    $(/data/local/agentos/bin/bun --version)"
echo "claude: $(/data/local/agentos/bin/claude --version)"
'
echo "Installed prebuilt multi-runtime binaries to /data/local/agentos/ on $SERIAL. No credentials included."
