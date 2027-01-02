#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Cross-compile the pinned NSH v0.10.1 Rust bundler JNI library for Android arm64-v8a.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
NDK="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK" ]]; then
  NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  echo "Android NDK not found under $SDK/ndk" >&2
  exit 1
fi

HOST_TAG="darwin-x86_64"
if [[ "$(uname -s)" == "Linux" ]]; then
  HOST_TAG="linux-x86_64"
fi
LLVM_ROOT="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
LLVM_BIN="$LLVM_ROOT/bin"
SYSROOT="$LLVM_ROOT/sysroot"
API_LEVEL="${NSH_ANDROID_API:-35}"
LINKER="$LLVM_BIN/aarch64-linux-android${API_LEVEL}-clang"
AR_BIN="$LLVM_BIN/llvm-ar"
RANLIB_BIN="$LLVM_BIN/llvm-ranlib"
if [[ ! -x "$LINKER" ]]; then
  LINKER="$(ls "$LLVM_BIN"/aarch64-linux-android*-clang 2>/dev/null | sort -V | tail -n 1)"
fi
if [[ ! -x "$LINKER" ]]; then
  echo "aarch64 Android clang linker not found in $LLVM_BIN" >&2
  exit 1
fi

TOOLCHAIN="${RUST_TOOLCHAIN:-stable}"
TARGET="aarch64-linux-android"
OUT_DIR="$ROOT/../prebuilt/arm64-v8a"
mkdir -p "$OUT_DIR"

PATCH_ARGS=()
if [[ -n "${NSH_SOURCE_DIR:-}" && -d "$NSH_SOURCE_DIR/crates/nsh-bundler" ]]; then
  PATCH_ARGS+=(
    --config "patch.\"https://github.com/longbridge/nsh\".nsh-bundler.path=\"$NSH_SOURCE_DIR/crates/nsh-bundler\""
    --config "patch.\"https://github.com/longbridge/nsh\".nsh-core.path=\"$NSH_SOURCE_DIR/crates/nsh-core\""
    --config "patch.\"https://github.com/longbridge/nsh\".nsh-base.path=\"$NSH_SOURCE_DIR/crates/nsh-base\""
  )
fi
LOCK_ARGS=()
if [[ ${#PATCH_ARGS[@]} -eq 0 ]]; then
  LOCK_ARGS+=(--locked)
fi

cd "$ROOT"
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$LINKER" \
CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR_BIN" \
CC_aarch64_linux_android="$LINKER" \
AR_aarch64_linux_android="$AR_BIN" \
RANLIB_aarch64_linux_android="$RANLIB_BIN" \
BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android="--sysroot=$SYSROOT -I$SYSROOT/usr/include -I$SYSROOT/usr/include/aarch64-linux-android" \
CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
  rustup run "$TOOLCHAIN" cargo build "${LOCK_ARGS[@]}" --release --target "$TARGET" "${PATCH_ARGS[@]}"

cp -f "$ROOT/target/$TARGET/release/libtaku_nsh_compiler.so" "$OUT_DIR/libtaku_nsh_compiler.so"
ls -lh "$OUT_DIR/libtaku_nsh_compiler.so"
