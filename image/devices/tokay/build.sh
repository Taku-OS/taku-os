#!/bin/bash
# Runs only inside the dedicated amd64 Linux builder. No device operations.
set -euo pipefail
# Preserve the existing positional build mode while accepting a cache option.
build_args=()
while (( $# )); do
    if [[ "$1" == "--kernel-cache-dir" ]]; then
        [[ $# -ge 2 && -n "$2" ]] || { echo 'Missing kernel cache directory' >&2; exit 2; }
        export TAKU_KERNEL_CACHE_DIR="$2"
        shift 2
    else
        build_args+=("$1")
        shift
    fi
done
if (( ${#build_args[@]} )); then set -- "${build_args[@]}"; fi
if [[ -n "${TAKU_KERNEL_CACHE_DIR:-}" && "$TAKU_KERNEL_CACHE_DIR" != /* ]]; then
    export TAKU_KERNEL_CACHE_DIR="$PWD/$TAKU_KERNEL_CACHE_DIR"
fi
cd /src
exec 9>.taku-builder.lock
flock -n 9 || { echo 'Another builder owns this generated checkout' >&2; exit 1; }
phase() {
    python3 - "$1" <<'PY'
import datetime,json,pathlib,sys
p=pathlib.Path('/results/status.json')
state={'phase':sys.argv[1],'updatedAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'romBuilt':False,'physicalDeviceVerified':False}
tmp=p.with_suffix('.tmp');tmp.write_text(json.dumps(state,indent=2)+'\n');tmp.replace(p)
PY
}
timing() {
    python3 /taku/image/build_timing.py /results "$@"
}
timing start
fifo_guard=
finish() {
    code=$?
    if [ -n "$fifo_guard" ]; then kill "$fifo_guard" 2>/dev/null || true; wait "$fifo_guard" 2>/dev/null || true; fi
    timing finish "$code"
    if [ "$code" -ne 0 ]; then phase "failed-exit-$code"; fi
}
trap finish EXIT
# Hardened user (default) or userdebug (dev / release-preview); a recorded candidate keeps its variant.
variant="${TAKU_BUILD_VARIANT:-$(python3 -c "import json; print(json.load(open('/results/run-input.json')).get('buildVariant', 'user'))")}"
[[ "$variant" = user || "$variant" = userdebug ]] || { echo "Unsupported build variant: $variant" >&2; exit 2; }
TAKU_RELEASE_HARDENED=$(python3 /taku/image/release_variant.py resolve --run-input /results/run-input.json --build-variant "$variant")
export TAKU_RELEASE_HARDENED
TAKU_PREINSTALL_ACP=$(python3 -c "import json; print('false' if json.load(open('/results/run-input.json')).get('acpPreinstall') is False else 'true')")
export TAKU_PREINSTALL_ACP
if [[ ( "$variant" != userdebug || "$TAKU_RELEASE_HARDENED" != false ) && ( -e /taku/out/pixel-camera-runtime || -L /taku/out/pixel-camera-runtime ) ]]; then
    echo 'The Pixel camera runtime requires the dev variant (TAKU_BUILD_VARIANT=userdebug TAKU_RELEASE_HARDENED=false)' >&2
    exit 2
fi
if [ -z "${TAKU_PREINSTALL_TRYON:-}" ]; then
    TAKU_PREINSTALL_TRYON=$(python3 -c "import json; print('true' if json.load(open('/results/run-input.json')).get('tryonPreinstall') else 'false')")
fi
[[ "$TAKU_PREINSTALL_TRYON" = true || "$TAKU_PREINSTALL_TRYON" = false ]] || { echo "Unsupported TAKU_PREINSTALL_TRYON: $TAKU_PREINSTALL_TRYON" >&2; exit 2; }
export TAKU_PREINSTALL_TRYON
if [[ "$TAKU_PREINSTALL_TRYON" = true && "$variant" != userdebug ]]; then
    echo 'TAKU_PREINSTALL_TRYON=true requires TAKU_BUILD_VARIANT=userdebug' >&2
    exit 2
fi
export GIT_TERMINAL_PROMPT=0
git config --global user.name 'Taku Image Builder'
git config --global user.email 'taku-image@example.invalid'
git config --global credential.helper ''
git config --global http.version HTTP/1.1
git config --global http.lowSpeedLimit 1024
git config --global http.lowSpeedTime 60

integrate_pixel_camera() {
    local integrator=/taku/system/camera-pipeline/pixel/integration/runtime.py
    if [ -f "$integrator" ]; then
        python3 "$integrator" integrate --source-root /src "$@" > /results/pixel-camera-framework.json
    fi
}

integrate_taku() {
    phase integrate
    # Only the local emulator product may disable ADB authentication or force debugging.
    python3 /taku/image/release_variant.py scan /taku
    if [ -f /taku/image/carrier-defaults/manifest.json ]; then
        python3 /taku/image/carrier_defaults.py apply --source-root /src --results /results
    fi
    if [ -f /taku/image/google-services.lock.json ]; then
        python3 /taku/image/google_services.py --source /src/vendor/gapps
    fi
    if [ -f /taku/image/google-apps.lock.json ]; then
        python3 /taku/image/google_apps.py --source /src/vendor/taku-google-apps
    fi
    python3 /taku/system/inputmethod/prepare-rom.py --verify-only
    if [ -f /taku/adapters/network-client/rom-jni-lock.json ]; then
        python3 /taku/adapters/network-client/prepare-rom.py --verify-only
    fi
    if [ -f /taku/system/audio-engine/rom-input-lock.json ]; then
        python3 /taku/system/audio-engine/prepare-rom.py
    fi
    mkdir -p vendor/taku
    # Snapshots may predate cached Ninja outputs. Refresh changed inputs only.
    rsync -a --checksum --no-times --delete /taku/ vendor/taku/
    python3 /taku/image/ime_signer.py apply --source-root /src --results-dir /results
    integrate_pixel_camera
    python3 - <<'PY'
from pathlib import Path
p=Path('device/google/caimito/lineage_tokay.mk')
line='$(call inherit-product, vendor/taku/image/devices/tokay/product.mk)'
legacy='$(call inherit-product, vendor/taku/image/taku.mk)'
s=p.read_text().replace(legacy, line)
if line not in s:s+='\n# Taku development runtime integration\n'+line+'\n'
# This isolated builder targets the user's personal Pixel, not a commercial ROM.
personal='TAKU_PREINSTALL_PERSONAL_PROXY := true'
if personal not in s:s=s.replace(line,personal+'\n'+line)
if p.read_text()!=s:p.write_text(s)
PY
    # BoardConfig reservation and lineage_tokay.mk recovery trust: both variants, since the
    # Nightly userdebug dev build (TAKU_RELEASE_HARDENED=false) is release-signed too.
    python3 /taku/image/devices/tokay/board_config.py apply --source-root /src
    updater_integrator=/taku/image/apply-updater-patches.py
    if [ -f /taku/image/product-branding.json ]; then
        updater_integrator=/taku/image/apply-product-branding.py
    fi
    python3 "$updater_integrator" --source-root /src --results-dir /results
    python3 /taku/image/core/integrate.py --source-root /src --results-dir /results
    python3 /taku/image/apply-vendor-exclusions.py --source-root /src --results-dir /results
    if [ -f /taku/image/aperture/menu-capture.patch ]; then
        python3 /taku/image/apply-aperture-menu-capture.py --source-root /src
    fi
}

if [[ "${1:-}" = "--incremental" || "${1:-}" = "--updater-only" || "${1:-}" = "--google-apps-only" || "${1:-}" = "--telephony-only" ]]; then
    phase incremental-check
    python3 /taku/image/check-incremental.py
    integrate_taku
elif [[ "${1:-}" = "--resume" || "${1:-}" = "--verify-only" ]]; then
    phase resume-check
    python3 /taku/image/resume-check.py
    python3 /taku/image/devices/tokay/board_config.py verify-source --source-root /src
    python3 /taku/image/ime_signer.py verify-source --source-root /src --results-dir /results
    integrate_pixel_camera --verify-only
    python3 /taku/image/core/integrate.py --source-root /src --results-dir /results --verify-only
    python3 /taku/image/apply-vendor-exclusions.py --source-root /src --results-dir /results --verify-only
    if [ -f /taku/image/aperture/menu-capture.patch ]; then
        python3 /taku/image/apply-aperture-menu-capture.py --source-root /src --verify-only
    fi
else
manifest_commit=$(python3 - <<'PY'
import hashlib,json,pathlib,re
root=pathlib.Path('/taku/image')
lock=json.loads((root/'source-lock.json').read_text())
if not re.fullmatch('[0-9a-f]{40}',lock['manifestCommit']):raise SystemExit('Manifest commit must be pinned')
if hashlib.sha256((root/'manifests/platform.xml').read_bytes()).hexdigest()!=lock['platformManifestSha256']:
    raise SystemExit('Platform manifest does not match source lock')
if hashlib.sha256((root/'manifests/devices.xml').read_bytes()).hexdigest()!=lock['devicesManifestSha256']:
    raise SystemExit('Device manifest does not match source lock')
print(lock['manifestCommit'])
PY
)
phase initialize
python3 /taku/image/init-source-manifest.py --source-root /src \
    --url https://github.com/LineageOS/android.git --commit "$manifest_commit" \
    --manifest /taku/image/manifests/platform.xml
mkdir -p .repo/local_manifests
cp /taku/image/manifests/devices.xml .repo/local_manifests/taku-devices.xml
phase prepare-cache
python3 /taku/image/prepare-reference-cache.py --source-root /src --reference-root /previous --empty-reference-parent /previous
timing sync
phase source-sync
# Let all in-flight checkouts finish on an error; fail-fast can leave Git locks.
# --force-sync allows pinned manifest updates to switch upstream remotes (e.g. AOSP to LineageOS forks).
repo sync --detach --force-sync -c -j4 --optimized-fetch --no-clone-bundle
repo manifest -r -o /results/resolved-manifest.xml

timing kernel
phase kernel-build
bash /taku/image/build-kernel.sh
timing prepare

integrate_taku
fi

# Machine resources come from this run's host-selected profile (run-input.json),
# not from the sealed product snapshot; see tooling/build-machines/.
run_input_value() {
    python3 - "$1" <<'PY'
import json, sys
value = json.load(open('/results/run-input.json')).get(sys.argv[1])
if value is None:
    sys.exit('run-input.json lacks machine setting ' + sys.argv[1])
print(int(value) if isinstance(value, bool) else value)
PY
}
TAKU_R8_SERIAL_GC=$(run_input_value r8SerialGc); export TAKU_R8_SERIAL_GC
# The workaround carries these into Soong's isolated bootstrap environment;
# shell exports alone do not reach soong_build.
GOMEMLIMIT=$(run_input_value soongGoMemoryLimitGiB)GiB; export GOMEMLIMIT
GOMAXPROCS=$(run_input_value soongGoMaxProcs); export GOMAXPROCS
# Pass this exact host compatibility setting through both isolated Go builders
# and the main Ninja filter. Arbitrary GODEBUG settings remain filtered.
export GODEBUG=asyncpreemptoff=1
python3 /taku/image/apply-build-workarounds.py --source-root /src --results-dir /results

verify_artifacts() {
    python3 /taku/image/ime_signer.py verify-apk --product out/target/product/tokay \
        --aapt2 "$PWD/out/host/linux-x86/bin/aapt2" --results-dir /results
    if [ -f /taku/image/carrier-defaults/manifest.json ]; then
        python3 /taku/image/carrier_defaults.py verify-apk --source-root /src --product out/target/product/tokay --results /results
    fi
    phase verify-artifacts
    if [ -f /taku/image/island/manifest.json ]; then
        python3 /taku/image/verify-island-artifacts.py --product out/target/product/tokay \
            --aapt2 "$PWD/out/host/linux-x86/bin/aapt2" --output /results/island-artifacts.json
    fi
    if [ -f /taku/system/audio-engine/rom-input-lock.json ]; then
        python3 /taku/system/audio-engine/verify-rom.py out/target/product/tokay \
            --aapt2 "$PWD/out/host/linux-x86/bin/aapt2" --output /results/audio-rom.json
    fi
    # Restricted runtime snapshots bind these proofs inside verify-artifacts (system-ai-rom.json,
    # which includes the privileged permission audit). Do not repeat or overwrite them here.
    if python3 -c "import json,sys; sys.exit(bool(json.load(open('/results/run-input.json')).get('runtimeIntegration')))"; then
        # The glob must match exactly one target-files package; anything else fails here.
        python3 /taku/image/privapp_permissions.py \
            --target-files out/target/product/tokay/obj/PACKAGING/target_files_intermediates/*.zip \
            --aapt2 "$PWD/out/host/linux-x86/bin/aapt2" --output /results/privapp-permissions.json
        python3 /taku/system/ai/verify-rom.py out/target/product/tokay \
            --aapt2 "$PWD/out/host/linux-x86/bin/aapt2" --output /results/system-ai-rom.json
    fi
    if [ -f /taku/system/camera-pipeline/pixel/integration/runtime.py ]; then
        python3 /taku/system/camera-pipeline/pixel/integration/runtime.py verify-image \
            --product out/target/product/tokay
    fi
    python3 /taku/image/verify-artifacts.py out/target/product/tokay /results
}
if [[ "${1:-}" = "--verify-only" ]]; then
    verify_artifacts
    exit 0
fi

export BUILD_USERNAME=taku
export BUILD_HOSTNAME=pixel9-builder
export BUILD_NUMBER=$(python3 -c "import json; print(json.load(open('/results/run-input.json'))['buildNumber'])")
# The pinned Google BoardConfig uses --flags 3 unless WITH_AVB is enabled.
# Keep the bootloader's real vbmeta measurement for source-bound OTA acceptance.
# userdebug/root capabilities remain configured independently by the product.
# Both dev and release-preview require it (docs/release-variants.md).
export WITH_AVB=true
jobs=$(run_input_value ninjaJobs)
# Use Soong's supported C++ Ninja executor for both bootstrap and compilation.
# The long-running Go Siso process trapped in Rosetta's signal handling, and
# The reviewed workaround retains only the fixed Go compatibility setting.
export SOONG_NINJA=ninja
# Keep concurrency in m -j; inherited executor-specific flags must not leak.
unset SOONG_UI_NINJA_ARGS
# Kernel distribution was built and checked above from the pinned manifest.
# Avoid Lineage lunch fetching a second, floating kernel source tree.
export SKIP_KERNEL_BUILD=true
timing aosp_build
# Written into the top product node after its last inherit-product (every mode, so a
# resumed candidate cannot keep another variant's product configuration).
python3 /taku/image/release_variant.py apply-product device/google/caimito/lineage_tokay.mk \
    --hardened "$TAKU_RELEASE_HARDENED"
set +u
source build/envsetup.sh
source vendor/lineage/vars/aosp_target_release
lunch "lineage_tokay-${aosp_target_release}-${variant}"
[ "$TARGET_BUILD_VARIANT" = "$variant" ] || { echo "Expected $variant target" >&2; exit 1; }
release_vars=()
# Values as Kati resolved them (WITH_AVB included), not this script's own exports.
for name in TARGET_BUILD_VARIANT TAKU_RELEASE_VARIANT PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG WITH_ADB_INSECURE \
        WITH_AVB BOARD_AVB_ENABLE BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS; do
    val=$(get_build_var "$name") || { echo "get_build_var $name failed" >&2; exit 1; }
    release_vars+=(--var "$name=$val")
done
python3 /taku/image/release_variant.py check-build-vars --hardened "$TAKU_RELEASE_HARDENED" \
    --build-variant "$variant" "${release_vars[@]}" --output /results/release-variant.json
board_vars=()
for name in WITHOUT_RESERVED_SIZE BOARD_PRODUCTIMAGE_PARTITION_RESERVED_SIZE \
        BOARD_SYSTEMIMAGE_PARTITION_RESERVED_SIZE BOARD_SYSTEM_EXTIMAGE_PARTITION_RESERVED_SIZE \
        BOARD_SUPER_PARTITION_SIZE BOARD_SUPER_PARTITION_ERROR_LIMIT \
        PRODUCT_EXTRA_RECOVERY_KEYS PRODUCT_EXTRA_OTA_KEYS; do
    val=$(get_build_var "$name") || { echo "get_build_var $name failed" >&2; exit 1; }
    board_vars+=(--var "$name=$val")
done
python3 /taku/image/devices/tokay/board_config.py check-build-vars \
    "${board_vars[@]}" --output /results/tokay-board-config.json
phase compile
# Android envsetup functions intentionally use optional, unset shell variables.
# Binfmt's Rosetta interpreter can be outside the container mount namespace.
# The FIFO handoff is also valid on native Linux; do not infer it from a host path.
python3 /taku/image/ninja-fifo-guard.py "$PWD/out/.ninja_fifo" "$$" > /results/ninja-fifo-guard.log 2>&1 &
fifo_guard=$!
if [[ "${1:-}" = "--updater-only" ]]; then
    m -j"$jobs" Updater
    python3 "$updater_integrator" --source-root /src --results-dir /results \
        --apk /src/out/target/product/tokay/system_ext/priv-app/Updater/Updater.apk
    phase updater-apk-verified
    exit 0
fi
if [[ "${1:-}" = "--google-apps-only" ]]; then
    m -j"$jobs" $(python3 /taku/image/google_apps.py --modules)
    python3 /taku/image/google_apps.py --preview-product out/target/product/tokay --results /results
    phase google-apps-preview-verified
    exit 0
fi
if [[ "${1:-}" = "--telephony-only" ]]; then
    m -j"$jobs" TeleService Updater
    python3 /taku/image/apply-product-branding.py --source-root /src --results-dir /results --apk /src/out/target/product/tokay/system_ext/priv-app/Updater/Updater.apk
    python3 /taku/image/carrier_defaults.py verify-apk --source-root /src --product out/target/product/tokay --results /results
    phase telephony-preview-verified
    exit 0
fi
if [ -f /src/vendor/taku/pixel-camera-runtime/product.mk ]; then
    phase camera-policy
    m -j"$jobs" system_ext_sepolicy.cil
    phase compile
fi
python3 /taku/image/bootanimation/invalidate.py --source-root /src
m -j"$jobs" target-files-package bacon
set -u

if [ -f /taku/image/product-branding.json ]; then
    python3 /taku/image/product_branding.py --stage-full-ota out/target/product/tokay --build-number "$BUILD_NUMBER"
fi
verify_artifacts
