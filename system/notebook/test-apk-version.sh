#!/bin/bash
# Build disposable APKs to check the version actually written by aapt2. No device.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
export TAKU_KOTLINC="$KOTLINC"

work=$(mktemp -d "${TMPDIR:-/tmp}/taku-notebook-version.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/system"/{notebook,ai/client,design-system,assistant/assets/licenses} "$work/scripts"
cp -R system/notebook/{build.sh,AndroidManifest.xml,assets,res,src} "$work/system/notebook/"
cp -R system/ai/client/org "$work/system/ai/client/"
cp -R system/design-system/{android,generated,licenses,res} "$work/system/design-system/"
cp system/assistant/assets/licenses/Kotlin-*.txt "$work/system/assistant/assets/licenses/"
cp scripts/{android-env,compile-jvm,kotlin-env}.sh "$work/scripts/"

# Verify and reuse only the pinned public development keys. The test builds with no
# caller-provided signing directory or implicit version override.
mkdir "$work/signing"
for name in platform.pk8 platform.x509.pem; do
    if [ -f "out/development-signing/$name" ]; then
        cp "out/development-signing/$name" "$work/signing/"
    fi
done
python3 scripts/aosp-test-keys.py "$work/signing"
export TAKU_NOTEBOOK_SIGNING_DIR="$work/signing"
unset TAKU_NOTEBOOK_VERSION_CODE

manifest_version=$(python3 - "$work/system/notebook/AndroidManifest.xml" <<'PY'
import sys
from xml.etree import ElementTree

print(ElementTree.parse(sys.argv[1]).getroot().attrib['{http://schemas.android.com/apk/res/android}versionCode'])
PY
)

assert_apk_version() {
    local apk=$1 expected=$2 actual
    actual=$("$TOOLS/aapt2" dump badging "$apk" | sed -n "s/^package:.* versionCode='\([0-9][0-9]*\)'.*/\1/p")
    if [ "$actual" != "$expected" ]; then
        echo "Expected versionCode $expected in $apk, got ${actual:-<missing>}." >&2
        exit 1
    fi
    echo "Notebook APK versionCode $actual verified."
}

apk="$work/system/notebook/out/TakuNotebook.apk"
bash "$work/system/notebook/build.sh" --legacy-fixture
assert_apk_version "$apk" "$manifest_version"
override=$((manifest_version + 29))
TAKU_NOTEBOOK_VERSION_CODE="$override" bash "$work/system/notebook/build.sh" --legacy-fixture
assert_apk_version "$apk" "$override"
