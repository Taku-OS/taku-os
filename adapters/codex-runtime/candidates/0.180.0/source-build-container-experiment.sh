#!/bin/bash
# Compile inside a disposable Linux builder matching the host CPU.
set -euo pipefail
arch=${TAKU_CODEX_HOST_ARCH:?}
[[ "$(uname -m)" = "$arch" ]]
export TARGET=aarch64-unknown-linux-musl DEBIAN_FRONTEND=noninteractive
export RUSTUP_TOOLCHAIN=1.99.1
rustup toolchain install "$RUSTUP_TOOLCHAIN" --profile minimal --no-self-update --target "$TARGET"
rustc -vV | grep -Fx "host: ${arch}-unknown-linux-gnu"
rm -f /etc/apt/sources.list.d/debian.sources
cat > /etc/apt/sources.list <<'SOURCES'
deb [check-valid-until=no] https://snapshot.debian.org/archive/debian/20261029T000000Z bookworm main
deb [check-valid-until=no] https://snapshot.debian.org/archive/debian/20261029T000000Z bookworm-updates main
deb [check-valid-until=no] https://snapshot.debian.org/archive/debian-security/20261029T000000Z bookworm-security main
SOURCES
apt-get update -qq
apt-get install -y --no-install-recommends sudo ca-certificates curl musl-tools pkg-config libcap-dev \
  g++ clang libc++-dev libc++abi-dev lld xz-utils perl make python3 cmake git
target_strip=strip
tool_path=/tmp/cross-tools
mkdir "$tool_path"
if [[ "$arch" = x86_64 ]]; then
  dpkg --add-architecture arm64
  apt-get update -qq
  apt-get install -y --no-install-recommends musl-dev:arm64 gcc-aarch64-linux-gnu binutils-aarch64-linux-gnu
  target_strip=aarch64-linux-gnu-strip
  ln -s /usr/bin/aarch64-linux-gnu-objcopy "$tool_path/objcopy"
fi
tar -xf /artifacts/zig.tar.xz -C /tmp
export PATH="/tmp/zig-linux-${arch}-0.14.0:$PATH"
export GITHUB_ENV=/tmp/taku-env GITHUB_WORKSPACE=/src RUNNER_TEMP=/src/.tools CARGO_HOME=/src/.cargo-home
mkdir -p "$CARGO_HOME" "$RUNNER_TEMP"
: > "$GITHUB_ENV"
OPENSSL_BUILD_JOBS="$CARGO_BUILD_JOBS" BUILD_CC=gcc PATH="$tool_path:$PATH" \
  bash /src/.github/scripts/install-musl-build-tools.sh
while IFS= read -r line; do export "$line"; done < "$GITHUB_ENV"
export HOST_CC=gcc HOST_CXX=g++ HOST_AR=ar
export RUSTY_V8_ARCHIVE=/artifacts/librusty_v8_ptrcomp_sandbox_release_aarch64-unknown-linux-musl.a.gz
export RUSTY_V8_SRC_BINDING_PATH=/artifacts/src_binding_ptrcomp_sandbox_release_aarch64-unknown-linux-musl.rs
export CARGO_NET_GIT_FETCH_WITH_CLI=true AWS_LC_SYS_NO_JITTER_ENTROPY=1
export STABLE_GIT_COMMIT=cc8ab2ea5654c15673ca3095fee461c88429a0c3

# V8 uses the checked prebuilt archive. Export only the locked Rust bindings
# from Git to avoid fetching Chromium development submodules.
v8_rev=90a65f887a0c0f048f3784afbcb320b373c8a2e0
v8_url=https://github.com/openai-oss-forks/rusty_v8.git
grep -Fq "git+$v8_url?rev=$v8_rev#$v8_rev" /src/codex-rs/Cargo.lock
git init -q /tmp/v8
git -C /tmp/v8 fetch --depth=1 "$v8_url" "$v8_rev"
[[ "$(git -C /tmp/v8 rev-parse FETCH_HEAD)" = "$v8_rev" ]]
mkdir -p /tmp/vendor/v8
git -C /tmp/v8 archive "$v8_rev" | tar xf - -C /tmp/vendor/v8
python3 - <<'PY'
import hashlib, json, pathlib
root = pathlib.Path('/tmp/vendor/v8')
files = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest()
         for p in root.rglob('*') if p.is_file() and not p.is_symlink()}
(root / '.cargo-checksum.json').write_text(json.dumps(dict(files=files, package=None)))
PY
cat > "$CARGO_HOME/config.toml" <<CONFIG
[source.rusty-v8]
git = "$v8_url"
rev = "$v8_rev"
replace-with = "v8-pinned"
[source.v8-pinned]
directory = "/tmp/vendor"
CONFIG

cd /src/codex-rs
export CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_DEBUG=0
export CARGO_PROFILE_RELEASE_CODEGEN_UNITS=64 CARGO_PROFILE_RELEASE_OPT_LEVEL=2 CARGO_PROFILE_RELEASE_STRIP=symbols
cargo fetch --locked --target "$TARGET"
cargo build --frozen --target "$TARGET" --release --bin bwrap
"$target_strip" --strip-debug --strip-unneeded "target/$TARGET/release/bwrap"
export CODEX_BWRAP_SHA256="$(sha256sum "target/$TARGET/release/bwrap" | cut -d ' ' -f 1)"
# Debian's musl GCC specs pass a dynamic loader even to static links. lld
# preserves that invalid INTERP header unless explicitly told to omit it.
cargo rustc --config 'profile.release.package.codex-tui.opt-level=0' -p codex-cli --frozen --target "$TARGET" --release --bin codex -- \
  -C link-arg=-fuse-ld=lld -C link-arg=-Wl,--threads=3,--no-dynamic-linker
cp "target/$TARGET/release/codex" /out/codex-aarch64-unknown-linux-musl
"$target_strip" --strip-debug --strip-unneeded /out/codex-aarch64-unknown-linux-musl
cp /artifacts/codex-code-mode-host /out/
for binary in /out/codex-*; do
  readelf -h "$binary" | grep -E 'Machine:.*AArch64'
  if readelf -l "$binary" | grep -q INTERP || readelf -d "$binary" | grep -q NEEDED; then
    echo 'Expected a static ARM64 executable' >&2
    exit 1
  fi
done
timeout 120 python3 -B /candidate/smoke.py /out /fixture
sha256sum /out/codex-*
