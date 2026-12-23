#!/bin/bash
# Product C: lineage_taku_gsi_arm64 (Vanilla Taku GSI + DSU trial package).
# Inside an isolated pinned platform checkout; /taku is a sealed input snapshot,
# /results a fresh output directory. No Google mounts and no Pixel inputs.
set -eo pipefail
cd /src
export GIT_OPTIONAL_LOCKS=0
# Same sealed development input as the emulator (image/emulator/prepare-input.py).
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
test -f vendor/lineage/build/target/product/lineage_gsi_arm64.mk
# The public GSI is a debuggable developer preview that keeps ADB authentication.
if [ "${TAKU_RELEASE_HARDENED:-false}" != "false" ]; then
    echo "The GSI is a dev-only product; TAKU_RELEASE_HARDENED must be false" >&2
    exit 1
fi
# taku-core.mk defaults to true (dropping the dev packages); this product is always dev.
export TAKU_RELEASE_HARDENED=false
if [ "${TAKU_INCLUDE_GOOGLE_APPS:-false}" != "false" ]; then
    echo "The GSI is Vanilla; TAKU_INCLUDE_GOOGLE_APPS must be false" >&2
    exit 1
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
python3 /taku/image/release_variant.py scan /taku
mkdir -p vendor/taku
rsync -a --checksum --no-times --delete /taku/ vendor/taku/
python3 /taku/image/ime_signer.py apply --source-root /src --results-dir /results
python3 /taku/image/ime_signer.py verify-source --source-root /src --results-dir /results
python3 /taku/image/core/integrate.py --source-root /src --results-dir /results
python3 /taku/image/core/integrate.py --source-root /src --results-dir /results --verify-only
# dev block (debuggable) after the last inherit-product of the top node.
python3 /taku/image/release_variant.py apply-product vendor/taku/image/gsi/lineage_taku_gsi_arm64.mk --hardened false
export SKIP_KERNEL_BUILD=true WITH_AVB=true
export BUILD_USERNAME=taku BUILD_HOSTNAME=taku-gsi-builder
export BUILD_NUMBER="${TAKU_GSI_BUILD_NUMBER:?Set a unique GSI build number}"
export SOONG_NINJA=ninja TAKU_R8_SERIAL_GC=1
unset SOONG_UI_NINJA_ARGS
python3 /taku/image/apply-build-workarounds.py --source-root /src --results-dir /results
source build/envsetup.sh
source vendor/lineage/vars/aosp_target_release
TARGET_PRODUCT=lineage_taku_gsi_arm64 TARGET_RELEASE="$aosp_target_release" TARGET_BUILD_VARIANT=userdebug \
    build/soong/soong_ui.bash --dumpvar-mode TARGET_PRODUCT
lunch "lineage_taku_gsi_arm64-${aosp_target_release}-userdebug"
release_vars=()
for name in TARGET_BUILD_VARIANT TAKU_RELEASE_VARIANT PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG WITH_ADB_INSECURE \
        WITH_AVB BOARD_AVB_ENABLE BOARD_AVB_MAKE_VBMETA_IMAGE_ARGS; do
    release_vars+=(--var "$name=$(get_build_var "$name")")
done
python3 /taku/image/release_variant.py check-build-vars --hardened false \
    "${release_vars[@]}" --output /results/release-variant.json
# Merged layout: no separate system_ext/product partitions in a GSI.
for name in TARGET_COPY_OUT_SYSTEM_EXT TARGET_COPY_OUT_PRODUCT; do
    echo "$name=$(get_build_var "$name")"
done > /results/gsi-layout.txt
grep -qx 'TARGET_COPY_OUT_SYSTEM_EXT=system/system_ext' /results/gsi-layout.txt
grep -qx 'TARGET_COPY_OUT_PRODUCT=system/product' /results/gsi-layout.txt
# APEXes must mount without /data; the artifact gate re-checks the image.
compressed_apex="$(get_build_var PRODUCT_COMPRESSED_APEX)"
echo "PRODUCT_COMPRESSED_APEX=$compressed_apex" >> /results/gsi-layout.txt
if [ "$compressed_apex" != false ]; then
    echo "The GSI must disable compressed APEXes (PRODUCT_COMPRESSED_APEX=$compressed_apex, expected false)" >&2
    exit 1
fi
rm -rf out/taku-gsi
python3 /taku/image/bootanimation/invalidate.py --source-root /src
m -j"${TAKU_GSI_JOBS:-24}" droid checkvintf simg2img debugfs
product=out/target/product/generic_arm64
tools=out/host/linux-x86/bin
python3 /taku/image/ime_signer.py verify-apk --results-dir /results --aapt2 "$tools/aapt2" \
    --apk "$product/system/system_ext/priv-app/TakuAssistant/TakuAssistant.apk"
# System-side VINTF consistency; vendor compatibility is checked on Cuttlefish.
"$tools/checkvintf" --check-one --dirmap "/system:$product/system" > /results/checkvintf-system.log 2>&1
python3 /taku/image/verify-island-artifacts.py --product "$product" \
    --aapt2 "$tools/aapt2" --output /results/island-artifacts.json
python3 /taku/system/ai/verify-rom.py --assistant-pair \
    "$product/system/system_ext/priv-app/TakuAssistant/TakuAssistant.apk" \
    "$product/system/system_ext/app/TakuAgent/TakuAgent.apk" \
    --aapt2 "$tools/aapt2" --output /results/assistant-pair.json
python3 /taku/image/gsi/package-dsu.py --system-image "$product/system.img" --simg2img "$tools/simg2img" \
    --build-number "$BUILD_NUMBER" --keep-raw out/taku-gsi/system.raw.img --output /results/dsu
# Core gate (modules, platform signer, 16 KB ELF alignment, no vendor/odm) + GSI layer.
gsi_gate_args=(--product "$product" --debugfs "$tools/debugfs"
    --raw-system-image out/taku-gsi/system.raw.img --output /results/gsi-artifacts.json)
if [ "$TAKU_PREINSTALL_TRYON" = "true" ]; then
    gsi_gate_args+=(--tryon-preinstall)
fi
python3 /taku/image/gsi/verify-gsi-artifacts.py "${gsi_gate_args[@]}"
cp "$product/system/build.prop" /results/build.prop
cp /taku/emulator-input.json /results/
echo TAKU_GSI_BUILD_COMPLETE
