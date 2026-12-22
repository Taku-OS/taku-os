#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Explicit compatibility target for the recorded Pixel Proactivity 8 host. Build only.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
APP="$ROOT/system/shopping-observer"
source "$ROOT/scripts/android-env.sh"
source "$APP/build-common.sh"
OUT="$ROOT/out/shopping-observer-pixel-compat"
python3 "$HERE/generate.py"
find "$APP/core" "$APP/src" "$ROOT/system/proactivity/client/org" "$ROOT/system/proactivity/contract/org" \
 "$ROOT/system/tryon/common/org" "$ROOT/system/tryon/contract/org" \( -name '*.java' -o -name '*.kt' \) \
 ! -path '*/org/agentos/proactivity/api/ProactivityClient.java' ! -path '*/org/agentos/shopping/ReminderConnection.java' > "$OUT/sources.txt"
find "$HERE/src" "$OUT/src" \( -name '*.java' -o -name '*.kt' \) >> "$OUT/sources.txt"
build_observer_apk "$ROOT" "$OUT" "$OUT/AndroidManifest.xml"
if [ -n "${TAKU_OBSERVER_KEYSTORE:-}" ]; then
  task_store_pass="${TAKU_OBSERVER_STORE_PASS:?Set TAKU_OBSERVER_STORE_PASS for the supplied development keystore}"
  task_key_pass="${TAKU_OBSERVER_KEY_PASS:-$task_store_pass}"
  export task_store_pass task_key_pass
  "$TOOLS/apksigner" sign --ks "$TAKU_OBSERVER_KEYSTORE" --ks-key-alias "${TAKU_OBSERVER_KEY_ALIAS:-shopping}" \
    --ks-pass env:task_store_pass --key-pass env:task_key_pass --out "$OUT/TakuShoppingObserver.apk" "$OUT/aligned.apk"
else
  SIGNING="$ROOT/out/development-signing"
  python3 "$ROOT/scripts/aosp-test-keys.py" "$SIGNING"
  "$TOOLS/apksigner" sign --key "$SIGNING/platform.pk8" --cert "$SIGNING/platform.x509.pem" \
    --out "$OUT/TakuShoppingObserver.apk" "$OUT/aligned.apk"
fi
"$TOOLS/apksigner" verify "$OUT/TakuShoppingObserver.apk"
echo "Built $OUT/TakuShoppingObserver.apk; no device, credentials or model accessed."
