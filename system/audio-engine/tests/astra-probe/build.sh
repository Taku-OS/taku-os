#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Build the engine first. This APK references its installed classes and does not package another engine.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
S=system/audio-engine
P="$S/tests/astra-probe"
O="$S/out/astra-probe"
A="$S/out/classes.jar"
N="$S/out/network/okhttp-4.12.0.jar:$S/out/network/okio-jvm-3.6.0.jar"
mkdir -p "$O/dex"
"$KOTLINC" "$P/AstraProbe.kt" -jvm-target 17 -Xfriend-paths="$PWD/$A" -classpath "$ANDROID_JAR:$A:$N" -d "$O/classes.jar"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$A" \
    --classpath "$S/out/network/okhttp-4.12.0.jar" --classpath "$S/out/network/okio-jvm-3.6.0.jar" \
    --output "$O/dex" "$O/classes.jar"
"$TOOLS/aapt2" link -o "$O/unsigned.apk" -I "$ANDROID_JAR" --manifest "$P/AndroidManifest.xml"
(cd "$O/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$O/unsigned.apk" "$O/aligned.apk"
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem \
    --out "$O/AstraProbe.apk" "$O/aligned.apk"
"$TOOLS/apksigner" verify "$O/AstraProbe.apk"
echo "Test-only APK: $O/AstraProbe.apk. Install via adb install -t -r."
