#!/bin/bash
# Inside an isolated pinned platform checkout; /taku is a sealed input snapshot.
set -eo pipefail
cd /src
export GIT_OPTIONAL_LOCKS=0
test -f /taku/emulator-input.json
python3 - /taku/image/source-lock.json /taku/image/manifests/platform.xml frameworks/base vendor/lineage <<'PY'
import hashlib, json, re, subprocess, sys, xml.etree.ElementTree as ET
from pathlib import Path
lock = json.loads(Path(sys.argv[1]).read_text())
manifest = Path(sys.argv[2])
if hashlib.sha256(manifest.read_bytes()).hexdigest() != lock['platformManifestSha256']:
    raise SystemExit('Platform manifest does not match source-lock.json')
projects = {p.attrib.get('path') or p.attrib['name']: p.attrib.get('revision', '')
            for p in ET.parse(manifest).iter('project')}
for repo in sys.argv[3:]:
    expected = projects.get(repo, '')
    if not re.fullmatch(r'[0-9a-f]{40}', expected):
        raise SystemExit(f'Missing pinned revision for {repo} in platform.xml')
    actual = subprocess.check_output(['git', '-c', 'safe.directory=*', '-C', repo, 'rev-parse', 'HEAD'], text=True).strip()
    if actual != expected:
        raise SystemExit(f'{repo}: expected pinned {expected}, got {actual}')
PY
# WITH_ADB_INSECURE is allowed only here, so this product can never be release-preview.
if [ "${TAKU_RELEASE_HARDENED:-false}" != "false" ]; then
    echo "The emulator is a dev-only product; TAKU_RELEASE_HARDENED must be false" >&2
    exit 1
fi
# taku-core.mk defaults to true (dropping the dev packages); this product is always dev.
export TAKU_RELEASE_HARDENED=false
arch="${TAKU_EMULATOR_ARCH:-arm64}"
case "$arch" in
    arm64)
        target_product=lineage_taku_emu_arm64 target_device=taku_emu64a abi=arm64-v8a
        board=/taku/image/devices/emu64a/BoardConfig.mk default_google_apps=true omitted_modules=() ;;
    x86_64)
        # The locked Google services/apps and these Taku modules are ARM64-only native code;
        # a custom Goldfish x86_64 image has no ARM translation (see image/core/taku-core.mk).
        target_product=lineage_taku_emu_x86_64 target_device=taku_emu64x abi=x86_64
        board=/taku/image/emulator/BoardConfig.x86_64.mk default_google_apps=false
        omitted_modules=(taku-appkit-native-tools TakuInputMethod TakuAudioEngine taku-magpie-runtime
            taku-codex-runtime taku-code-mode-host taku-acp-runtimes) ;;
    *) echo "Invalid TAKU_EMULATOR_ARCH=$arch (expected arm64 or x86_64)" >&2; exit 1 ;;
esac
include_google_apps="${TAKU_INCLUDE_GOOGLE_APPS:-$default_google_apps}"
if [ "$include_google_apps" != "true" ] && [ "$include_google_apps" != "false" ]; then
    echo "Invalid TAKU_INCLUDE_GOOGLE_APPS=$include_google_apps (expected true or false)" >&2
    exit 1
fi
if [ "$arch" = x86_64 ] && [ "$include_google_apps" = true ]; then
    echo 'The locked Google services/apps are ARM64-only; x86_64 requires TAKU_INCLUDE_GOOGLE_APPS=false' >&2
    exit 1
fi
if [ "$include_google_apps" = "true" ]; then
    # Required read-only mounts, verified against this snapshot before product discovery.
    python3 /taku/image/google_services.py --source /src/vendor/gapps
    python3 /taku/image/google_apps.py --source /src/vendor/taku-google-apps
fi
sealed_tryon=$(python3 -c "import json; print('true' if json.load(open('/taku/emulator-input.json')).get('tryonPreinstall') else 'false')")
if [ -n "${TAKU_PREINSTALL_TRYON:-}" ]; then
    if [ "$TAKU_PREINSTALL_TRYON" != "true" ] && [ "$TAKU_PREINSTALL_TRYON" != "false" ]; then
        echo "Invalid TAKU_PREINSTALL_TRYON=$TAKU_PREINSTALL_TRYON (expected true or false)" >&2
        exit 1
    fi
    if [ "$TAKU_PREINSTALL_TRYON" != "$sealed_tryon" ]; then
        echo "TAKU_PREINSTALL_TRYON=$TAKU_PREINSTALL_TRYON conflicts with sealed emulator-input.json (tryonPreinstall=$sealed_tryon)" >&2
        exit 1
    fi
else
    TAKU_PREINSTALL_TRYON="$sealed_tryon"
fi
export TAKU_PREINSTALL_TRYON
if [ "$TAKU_PREINSTALL_TRYON" = "true" ]; then
    python3 -c "import runpy; runpy.run_path('/taku/system/tryon/app/prepare-native-deps.py')['soong_inputs']('/taku')"
fi
python3 - <<'PY'
import hashlib,json
from pathlib import Path
root=Path('/taku')
manifest=json.loads((root/'emulator-input.json').read_text())
assert manifest['schema']=='taku.emulator-input/1'
for record in manifest['files']:
    p=root/record['path']
    assert p.is_file() and not p.is_symlink(), str(p)
    assert hashlib.sha256(p.read_bytes()).hexdigest()==record['sha256'], str(p)
PY
mkdir -p vendor/taku "device/taku/$target_device"
rsync -a --checksum --no-times --delete /taku/ vendor/taku/
printf 'TAKU_INCLUDE_GOOGLE_APPS := %s\n' "$include_google_apps" > vendor/taku/image/emulator/build-options.mk
# Product discovery already finds vendor/taku/image/emulator/AndroidProducts.mk.
# Only the board needs a device directory; a second product registration is invalid.
cp "$board" "device/taku/$target_device/BoardConfig.mk"
python3 /taku/image/emulator/prepare-audio.py --source-root /src
python3 /taku/image/core/integrate.py --source-root /src --results-dir /results
python3 /taku/image/core/integrate.py --source-root /src --results-dir /results --verify-only
export SKIP_KERNEL_BUILD=true WITH_AVB=true
export BUILD_USERNAME=taku BUILD_HOSTNAME=taku-emulator-builder
export BUILD_NUMBER="${TAKU_EMULATOR_BUILD_NUMBER:?Set a unique emulator build number}"
export SOONG_NINJA=ninja TAKU_R8_SERIAL_GC=1 GOMEMLIMIT=80GiB GOMAXPROCS=24 GODEBUG=asyncpreemptoff=1
unset SOONG_UI_NINJA_ARGS
python3 /taku/image/apply-build-workarounds.py --source-root /src --results-dir /results
source build/envsetup.sh
source vendor/lineage/vars/aosp_target_release
# Avoid lunch's roomservice fallback on a local product-configuration error.
TARGET_PRODUCT="$target_product" TARGET_RELEASE="$aosp_target_release" TARGET_BUILD_VARIANT=userdebug \
    build/soong/soong_ui.bash --dumpvar-mode TARGET_PRODUCT
lunch "${target_product}-${aosp_target_release}-userdebug"
python3 /taku/image/bootanimation/invalidate.py --source-root /src
m -j"${TAKU_EMULATOR_JOBS:-24}" droid apksigner
product="out/target/product/$target_device"
python3 /taku/image/privapp_permissions.py --product "$product" \
    --aapt2 out/host/linux-x86/bin/aapt2 --output /results/privapp-permissions.json
if [ -f /taku/system/taku-surf/Android.bp ]; then
    test -s "$product/system_ext/app/TakuSurf/TakuSurf.apk"
    test -s "$product/system_ext/overlay/TakuSurfBrowserOverlay.apk"
fi
if [ "$TAKU_PREINSTALL_TRYON" = "true" ]; then
    test -s "$product/system_ext/app/TakuTryOn/TakuTryOn.apk"
fi
python3 /taku/image/emulator/verify-abi.py --product "$product" --abi "$abi" --omitted "${omitted_modules[@]}"
python3 /taku/image/emulator/prepare-audio.py --product "$product" > /results/emulator-audio.json
python3 /taku/image/verify-island-artifacts.py --product "$product" \
    --aapt2 out/host/linux-x86/bin/aapt2 --output /results/island-artifacts.json
python3 /taku/system/ai/verify-rom.py --assistant-pair \
    "$product/system_ext/priv-app/TakuAssistant/TakuAssistant.apk" "$product/system_ext/app/TakuAgent/TakuAgent.apk" \
    --aapt2 out/host/linux-x86/bin/aapt2 --output /results/assistant-pair.json
extra_tar_files=(assistant-pair.json emulator-audio.json privapp-permissions.json)
if [ "$arch" = arm64 ]; then
    # Same Core gate as the phones (modules, platform signer, 16 KB ELF alignment,
    # no vendor/odm leakage) plus the emulator device layer.
    device_gate_args=(--product "$product" --output /results/device-artifacts.json)
    if [ "$TAKU_PREINSTALL_TRYON" = "true" ]; then
        device_gate_args+=(--tryon-preinstall)
    fi
    python3 /taku/image/devices/emu64a/verify-device-artifacts.py "${device_gate_args[@]}"
    extra_tar_files+=(device-artifacts.json)
fi
if [ "$include_google_apps" = "true" ]; then
    python3 /taku/image/emulator/verify-default-apps.py --product "$product" \
        --tools out/host/linux-x86/bin --output /results/default-apps.json
    extra_tar_files+=(default-apps.json)
fi
mkdir -p /results/images
for name in system-qemu.img vendor-qemu.img ramdisk-qemu.img kernel-ranchu userdata.img encryptionkey.img \
    advancedFeatures.ini kernel_cmdline.txt VerifiedBootParams.textproto; do
    if [ ! -f "$product/$name" ]; then
        echo "Missing required emulator image file: $product/$name" >&2
        exit 1
    fi
    cp --sparse=always "$product/$name" /results/images/
done
cp "$product/system/build.prop" /results/images/build.prop
cp "$product/system_ext/priv-app/SystemUI/SystemUI.apk" /results/SystemUI.apk
cp "$product/system_ext/app/TakuAgent/TakuAgent.apk" /results/TakuAgent.apk
cp /taku/emulator-input.json /results/
python3 - "$include_google_apps" "$target_product" "$abi" "${omitted_modules[@]}" <<'PY'
import hashlib,json,sys
from pathlib import Path
root=Path('/results/images')
files=[{'path':p.name,'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()}
       for p in sorted(root.iterdir()) if p.is_file()]
distribution='internal-test-only' if sys.argv[1]=='true' else 'open-source'
Path('/results/images.json').write_text(json.dumps({'schema':'taku.emulator-images/1',
    'product':sys.argv[2],'abi':sys.argv[3],'distribution':distribution,
    'omittedArm64OnlyModules':sys.argv[4:],'files':files,'deviceVerified':False},indent=2)+'\n')
PY
tar -I 'gzip -1' -cf /results/images.tar.gz -C /results images images.json island-artifacts.json "${extra_tar_files[@]}" emulator-input.json
echo TAKU_EMULATOR_BUILD_COMPLETE
