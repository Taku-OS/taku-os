#!/bin/bash
# Download and package pinned prebuilt ARM64 runtimes for Claude Code & DSH (no source compilation).
set -euo pipefail

ADAPTER_DIR="$(cd "$(dirname "$0")" && pwd)"
DL_DIR="$ADAPTER_DIR/downloads"
STAGE_DIR="$DL_DIR/stage"

# Pinned upstream prebuilt artifacts (linux-arm64-musl)
CLAUDE_VERSION="${CLAUDE_VERSION:-2.1.345}"
CLAUDE_URL="https://downloads.claude.ai/claude-code-releases/${CLAUDE_VERSION}/linux-arm64-musl/claude"
CLAUDE_SHA256="3040a189f7deb9aa8b3b7736479083e78614e676e8031d62d61c62fcf77948a8"

BUN_VERSION="${BUN_VERSION:-1.4.5}"
BUN_URL="https://github.com/oven-sh/bun/releases/download/bun-v${BUN_VERSION}/bun-linux-aarch64-musl.zip"
BUN_SHA256="d655765d3a0c0fdf707e27c7aa1a4f2c84f1bbc1f759db7e6e3d3c5be414396c"

ALPINE_BASE="https://dl-cdn.alpinelinux.org/alpine/latest-stable/main/aarch64"
MUSL_APK="musl-1.2.6-r7.apk"
MUSL_SHA256="1940044c6e276d36caa76b930eed6b091509c0e016c8bad63ca7f39937bc25ec"
LIBGCC_APK="libgcc-15.2.0-r9.apk"
LIBGCC_SHA256="d6f0e4e381dc6b91d80d5d9b4754737d31b91397e708a02709eb4bec4fc0c30d"
LIBSTDCPP_APK="libstdc++-15.2.0-r9.apk"
LIBSTDCPP_SHA256="c43039a3fcb19da9d81497b1a6143e77815ad84ec473ca3b63e11de58704775"

CLAUDE_ACP_PKG="@agentclientprotocol/claude-agent-acp@0.115.0"
DSH_PKG="@deepseek-ai/dsh@0.3.0-rc.2"
DSH_ACP_PKG="@deepseek-ai/dsh-acp-app@0.1.2-alpha.2"

verify_sha256() {
  local file="$1" expected="$2" actual
  actual=$(shasum -a 256 "$file" | awk '{print $1}')
  if [ "$actual" != "$expected" ]; then
    echo "SHA-256 mismatch for $file: expected $expected, got $actual" >&2
    exit 1
  fi
}

fetch_pinned() {
  local url="$1" dest="$2" expected_sha="$3"
  if [ -f "$dest" ]; then
    local actual
    actual=$(shasum -a 256 "$dest" | awk '{print $1}')
    if [ "$actual" = "$expected_sha" ]; then
      echo "Cached (verified): $(basename "$dest")"
      return 0
    fi
    rm -f "$dest"
  fi
  echo "Downloading $(basename "$dest")..."
  curl -fL "$url" -o "$dest.tmp"
  verify_sha256 "$dest.tmp" "$expected_sha"
  mv "$dest.tmp" "$dest"
}

mkdir -p "$DL_DIR/musl-root" "$DL_DIR/bun-dist" "$DL_DIR/claude-acp-pkg" "$DL_DIR/dsh-acp-pkg"

fetch_pinned "$CLAUDE_URL" "$DL_DIR/claude-bin" "$CLAUDE_SHA256"
fetch_pinned "$BUN_URL" "$DL_DIR/bun-linux-aarch64-musl.zip" "$BUN_SHA256"
fetch_pinned "$ALPINE_BASE/$MUSL_APK" "$DL_DIR/$MUSL_APK" "$MUSL_SHA256"
fetch_pinned "$ALPINE_BASE/$LIBGCC_APK" "$DL_DIR/$LIBGCC_APK" "$LIBGCC_SHA256"
fetch_pinned "$ALPINE_BASE/$LIBSTDCPP_APK" "$DL_DIR/$LIBSTDCPP_APK" "$LIBSTDCPP_SHA256"

for apk in "$MUSL_APK" "$LIBGCC_APK" "$LIBSTDCPP_APK"; do
  tar -xzf "$DL_DIR/$apk" -C "$DL_DIR/musl-root" 2>/dev/null || true
done
unzip -qo "$DL_DIR/bun-linux-aarch64-musl.zip" -d "$DL_DIR/bun-dist"

echo "Installing JS ACP adapters ($CLAUDE_ACP_PKG, $DSH_PKG, $DSH_ACP_PKG)..."
npm install --prefix "$DL_DIR/claude-acp-pkg" --ignore-scripts --min-release-age=0 \
  --no-audit --no-fund --os=linux --cpu=arm64 --libc=musl "$CLAUDE_ACP_PKG"
npm install --prefix "$DL_DIR/dsh-acp-pkg" --ignore-scripts --min-release-age=0 \
  --no-audit --no-fund --os=linux --cpu=arm64 --libc=musl "$DSH_PKG" "$DSH_ACP_PKG"

rm -rf "$STAGE_DIR"
mkdir -p "$STAGE_DIR/runtimes/musl/lib" "$STAGE_DIR/runtimes/bun" \
  "$STAGE_DIR/runtimes/claude" "$STAGE_DIR/runtimes/dsh" "$STAGE_DIR/bin"

cp -a "$DL_DIR/musl-root/lib/ld-musl-aarch64.so.1" \
  "$DL_DIR/musl-root/lib/libc.musl-aarch64.so.1" \
  "$DL_DIR/musl-root/usr/lib/libgcc_s.so.1" \
  "$DL_DIR/musl-root/usr/lib/libstdc++.so.6" \
  "$DL_DIR/musl-root/usr/lib/libstdc++.so.6.0.34" \
  "$STAGE_DIR/runtimes/musl/lib/"
cp -a "$DL_DIR/bun-dist/bun-linux-aarch64-musl/bun" "$STAGE_DIR/runtimes/bun/bun"
cp -a "$DL_DIR/claude-bin" "$STAGE_DIR/runtimes/claude/claude"
cp -a "$DL_DIR/claude-acp-pkg/node_modules" "$STAGE_DIR/runtimes/claude/node_modules"
cp -a "$DL_DIR/dsh-acp-pkg/node_modules" "$STAGE_DIR/runtimes/dsh/node_modules"
cp -a "$ADAPTER_DIR/bin/"* "$STAGE_DIR/bin/"

chmod 755 "$STAGE_DIR/bin/"* "$STAGE_DIR/runtimes/bun/bun" \
  "$STAGE_DIR/runtimes/claude/claude" "$STAGE_DIR/runtimes/musl/lib/ld-musl-aarch64.so.1"

COPYFILE_DISABLE=1 tar -czf "$DL_DIR/taku-runtimes-arm64.tar.gz" -C "$STAGE_DIR" runtimes bin
echo "Packaged: $DL_DIR/taku-runtimes-arm64.tar.gz"
