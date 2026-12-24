#!/bin/bash
# For existing split installations only. Sign using the old Notebook signing identity.
set -euo pipefail
cd "$(dirname "$0")/../../.."
source scripts/android-env.sh
T=system/notebook/transfer
O=system/notebook/out/transfer
mkdir -p "$O/classes" "$O/dex"
signing="${TAKU_NOTEBOOK_SIGNING_DIR:-out/development-signing}"
if [[ -z "${TAKU_NOTEBOOK_SIGNING_DIR:-}" ]]; then python3 scripts/aosp-test-keys.py "$signing"; fi
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$O/classes" "$T/LibraryTransfer.java"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$O/dex" "$O/classes/org/agentos/notebook/LibraryTransfer.class"
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$T/AndroidManifest.xml" --replace-version \
    --version-code "${TAKU_TRANSFER_VERSION_CODE:-53}" -o "$O/unsigned.apk"
(cd "$O/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$O/unsigned.apk" "$O/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$O/TakuNotebookTransfer.apk" "$O/aligned.apk"
