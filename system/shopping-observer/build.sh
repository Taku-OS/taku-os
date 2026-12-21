#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ./build-common.sh
task_out="$PWD/out/build"
mkdir -p "$task_out" out/signing
# Development builds get an ignored, locally generated signer. Production uses Soong's platform
# certificate and its own UID. CI can inject a signer without copying a key into source control.
task_keystore="${TAKU_OBSERVER_KEYSTORE:-$PWD/out/signing/shopping.jks}"
task_alias="${TAKU_OBSERVER_KEY_ALIAS:-shopping}"
task_store_pass="${TAKU_OBSERVER_STORE_PASS:-taku-development-only}"
task_key_pass="${TAKU_OBSERVER_KEY_PASS:-$task_store_pass}"
if [ ! -f "$task_keystore" ]; then
 if [ -n "${TAKU_OBSERVER_KEYSTORE:-}" ]; then echo 'Injected observer keystore is missing.' >&2; exit 1; fi
 "$JDK/bin/keytool" -genkeypair -alias "$task_alias" -keyalg RSA -keysize 2048 -validity 3650 \
  -dname 'CN=Taku Shopping Observer Development' -keystore "$task_keystore" \
  -storepass "$task_store_pass" -keypass "$task_key_pass" >/dev/null 2>&1
fi
find core src ../proactivity/client/org ../proactivity/contract/org ../tryon/common/org ../tryon/contract/org \
 \( -name '*.java' -o -name '*.kt' \) -print > "$task_out/sources.txt"
build_observer_apk "$(cd ../.. && pwd)" "$task_out" AndroidManifest.xml
export task_store_pass task_key_pass
JAVA_HOME="$JDK" "$TOOLS/apksigner" sign --ks "$task_keystore" --ks-key-alias "$task_alias" \
 --ks-pass env:task_store_pass --key-pass env:task_key_pass \
 --out out/TakuShoppingObserver.apk "$task_out/aligned.apk"
JAVA_HOME="$JDK" "$TOOLS/apksigner" verify out/TakuShoppingObserver.apk
echo 'Built out/TakuShoppingObserver.apk. No device changed.'
