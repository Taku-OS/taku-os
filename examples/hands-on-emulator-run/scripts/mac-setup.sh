#!/bin/bash
# Taku OS ARM64 emulator setup for a rented Apple Silicon Mac (M1+).
# Downloads only from github.com/Taku-OS and dl.google.com, verifies every file, then boots.
#
#   bash mac-setup.sh            # preflight + install + boot
#   bash mac-setup.sh --check    # preflight only (run this first, right after renting)
#   bash mac-setup.sh --no-boot  # install everything, don't start the emulator
#
# Re-running is safe: finished downloads are reused after their checksum passes.
set -euo pipefail

# ---- pinned versions (checked 2026-12-10) -------------------------------------------
# The tag's own start.py rejects the tag's image (VerifiedBootParams.textproto), so pin the fixed one from main.
START_PY_URL="https://raw.githubusercontent.com/Taku-OS/taku-os/a53742f8b624f72a8a830ed13bbbf2215771a0c3/image/emulator/start.py"
START_PY_SHA256="74143bbd501d5f8f431e1c3ea29ebb35c9675284b582932d887763cb06a24335"
EMU_URL="https://dl.google.com/android/repository/emulator-darwin_aarch64-17110731.zip"
EMU_SHA1="3021ce634bac69d983560e1df57e0dc931d4c275"                               # emulator 37.4.3
PT_URL="https://dl.google.com/android/repository/platform-tools_r37.0.4-darwin.zip"
PT_SHA1="d3a7b6bec229a1f6d4a820ca5b22eefbafdeb08f"                                # platform-tools 37.0.4

WORK="$HOME/taku"
SDK="$HOME/Library/Android/sdk"
AVD_HOME="$HOME/.taku-avd"

# Default is v1.4.0, the build these runs were verified on. v1.4.4 boot-loops
# (fixed on main by #200, after that release): TAKU_VERSION=1.4.4 opts in.
case "${TAKU_VERSION:-1.4.0}" in
  1.4.0)
    TAKU_TAG="v1.4.0-20261118070714"
    IMG_SHA256="1f086efaa4e658079ae83366af4cecb942a11b735964454b7a637caedbf3323d"
    IMG_FILE="TakuOS-1.4.0-emulator-arm64-images.tar.gz"
    IMG_DIR_NAME="taku-emu-140"
    AVD_NAME="TakuOS_140" ;;
  1.4.4)
    TAKU_TAG="v1.4.4-20261202140001"
    IMG_SHA256="af28a1908e9ea73ece6c32204e733dcf056129d36fd74aae2997b244af29100f"
    IMG_FILE="TakuOS-emulator-arm64-images.tar.gz"
    IMG_DIR_NAME="taku-emu"
    AVD_NAME="TakuOS_144" ;;
  *) echo "Unknown TAKU_VERSION=$TAKU_VERSION (known: 1.4.0, 1.4.4)" >&2; exit 1 ;;
esac
IMG_URL="https://github.com/Taku-OS/taku-os/releases/download/${TAKU_TAG}/TakuOS-emulator-arm64-images.tar.gz"
PORT=5580
SERIAL="emulator-$PORT"
LOG="$WORK/setup.log"

MODE="${1:-all}"
mkdir -p "$WORK"
exec > >(tee -a "$LOG") 2>&1

say()  { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()   { printf '    \033[32mOK\033[0m  %s\n' "$*"; }
die()  { printf '    \033[31mFAIL\033[0m %s\n' "$*"; exit 1; }

# ---- 1. preflight --------------------------------------------------------------------
say "Preflight"
[ "$(uname -s)" = "Darwin" ] || die "not macOS"
[ "$(uname -m)" = "arm64" ]  || die "CPU is $(uname -m); Taku's ARM64 image needs Apple Silicon"
ok "macOS $(sw_vers -productVersion), $(sysctl -n machdep.cpu.brand_string)"

# The Android emulator needs Apple's Hypervisor.framework. Most Mac *VMs* don't expose it.
[ "$(sysctl -n kern.hv_support 2>/dev/null || echo 0)" = "1" ] \
  || die "kern.hv_support=0: no hypervisor. This Mac is likely a VM; ask the host for a bare-metal Mac"
ok "Hypervisor available (kern.hv_support=1)"

RAM_GB=$(( $(sysctl -n hw.memsize) / 1073741824 ))
[ "$RAM_GB" -ge 16 ] && ok "RAM ${RAM_GB} GB" || echo "    WARN RAM ${RAM_GB} GB (16 GB recommended); will boot with 3 GB guest RAM"

FREE_GB=$(df -g "$HOME" | awk 'NR==2{print $4}')
[ "$FREE_GB" -ge 30 ] || die "only ${FREE_GB} GB free on \$HOME; need 30+"
ok "Disk free ${FREE_GB} GB"

if xcode-select -p >/dev/null 2>&1 && python3 -c 'import sys; assert sys.version_info >= (3,8)' 2>/dev/null; then
  ok "python3 $(python3 -c 'import platform; print(platform.python_version())')"
elif command -v brew >/dev/null && brew list python@3.12 >/dev/null 2>&1; then
  ok "python3 from Homebrew"
else
  die "python3 missing. Run:  xcode-select --install   (or: brew install python@3.12), then re-run"
fi
command -v curl >/dev/null && command -v shasum >/dev/null && command -v unzip >/dev/null || die "curl/shasum/unzip missing"
ok "curl, shasum, unzip"

[ "$MODE" = "--check" ] && { say "Preflight passed. Run again without --check to install."; exit 0; }

# keep the Mac awake while we work (stopped automatically when this script exits)
caffeinate -dimsu -w $$ &

fetch() {  # fetch URL FILE ALGO HASH
  local url=$1 file=$2 algo=$3 want=$4 got
  if [ -f "$file" ] && [ "$(shasum -a "$algo" "$file" | cut -d' ' -f1)" = "$want" ]; then
    ok "$(basename "$file") already downloaded, checksum matches"; return
  fi
  echo "    downloading $url"
  curl -fL --retry 5 -C - --progress-bar -o "$file" "$url"
  got=$(shasum -a "$algo" "$file" | cut -d' ' -f1)
  echo "    SHA-$algo expected $want"
  echo "    SHA-$algo actual   $got"
  [ "$got" = "$want" ] || { rm -f "$file"; die "checksum mismatch for $(basename "$file"); deleted, re-run to retry"; }
  ok "checksum verified"
}

# ---- 2. Android SDK (emulator + platform-tools) -------------------------------------
say "Android SDK -> $SDK"
mkdir -p "$SDK" "$WORK/dl"
fetch "$PT_URL"  "$WORK/dl/platform-tools.zip" 1 "$PT_SHA1"
fetch "$EMU_URL" "$WORK/dl/emulator.zip"       1 "$EMU_SHA1"
[ -x "$SDK/platform-tools/adb" ]   || unzip -q -o "$WORK/dl/platform-tools.zip" -d "$SDK"
[ -x "$SDK/emulator/emulator" ]    || unzip -q -o "$WORK/dl/emulator.zip" -d "$SDK"
xattr -dr com.apple.quarantine "$SDK" 2>/dev/null || true
ADB="$SDK/platform-tools/adb"
"$ADB" version | head -2
"$SDK/emulator/emulator" -version | head -1
"$SDK/emulator/emulator" -accel-check || die "emulator acceleration check failed"
ok "SDK ready"

# ---- 3. Taku OS ARM64 image ----------------------------------------------------------
say "Taku OS image ${TAKU_TAG}"
fetch "$IMG_URL" "$WORK/dl/$IMG_FILE" 256 "$IMG_SHA256"
if [ ! -f "$WORK/$IMG_DIR_NAME/images.json" ]; then
  mkdir -p "$WORK/$IMG_DIR_NAME"
  echo "    extracting (about 1 minute)..."
  tar -xzf "$WORK/dl/$IMG_FILE" -C "$WORK/$IMG_DIR_NAME"
fi
# the tarball may wrap everything in one folder; start.py needs the folder holding images.json
IMAGES_DIR=$(dirname "$(find "$WORK/$IMG_DIR_NAME" -maxdepth 3 -name images.json | head -1)")
[ -f "$IMAGES_DIR/images.json" ] || die "images.json not found after extracting"
ok "image unpacked at $IMAGES_DIR"
fetch "$START_PY_URL" "$WORK/start.py" 256 "$START_PY_SHA256"
ok "start.py from main @ a53742f"

[ "$MODE" = "--no-boot" ] && { say "Installed. Boot later with: bash $0"; exit 0; }

# ---- 4. boot + verify ----------------------------------------------------------------
say "Booting Taku OS (first boot takes a few minutes)"
GUEST_RAM=4096; [ "$RAM_GB" -lt 16 ] && GUEST_RAM=3072
if "$ADB" devices | grep -q "^$SERIAL"; then
  ok "$SERIAL already running"
else
  python3 "$WORK/start.py" --images "$IMAGES_DIR" --avd-home "$AVD_HOME" \
          --name "$AVD_NAME" --port "$PORT" --sdk "$SDK"
fi
"$ADB" -s "$SERIAL" wait-for-device
for i in $(seq 1 90); do
  [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 5
done

say "Verify (Taku quickstart step 6)"
for p in sys.boot_completed ro.product.vendor.device ro.taku.product.name ro.taku.product.version \
         ro.build.version.incremental ro.build.version.sdk; do
  printf '    %-30s %s\n' "$p" "$("$ADB" -s "$SERIAL" shell getprop "$p" | tr -d '\r')"
done
if [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed | tr -d '\r')" != "1" ]; then
  "$ADB" -s "$SERIAL" logcat -d > "$WORK/boot-logcat.txt" 2>&1 || true
  grep -m3 -E "FATAL EXCEPTION IN SYSTEM|not in privileged" "$WORK/boot-logcat.txt" || true
  die "boot did not complete in 7.5 min; full log in $WORK/boot-logcat.txt"
fi
mkdir -p "$WORK/shots"
"$ADB" -s "$SERIAL" exec-out screencap -p > "$WORK/shots/first-boot.png"
ok "Taku OS booted. Screenshot: $WORK/shots/first-boot.png"

cat <<EOF

Next:
  1. On the emulator, open Taku and sign in with ChatGPT (as in the recorded runs) or connect another model, on the device.
  2. Smoke test in Taku Home:
     Read this device's Android version and SELinux state, and report their actual values. Read only; do not change settings.
  adb:  $ADB -s $SERIAL ...
  log:  $LOG
EOF
