#!/bin/bash
# Requires build.sh and build-tests.sh outputs. Run on an isolated emulator with the Feed fixture.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
serial=${1:?specify an isolated emulator serial}
[[ "$serial" = emulator-* && "$("$ADB" -s "$serial" shell getprop ro.hardware | tr -d '\r')" = ranchu ]]
T=system/memory/tests/notification-delivery
O=system/memory/out/tests/notification-delivery
mkdir -p "$O/classes" "$O/dex"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:system/memory/out/classes.jar" -d "$O/classes" "$T/DeliveryChecks.java"
"$JDK/bin/jar" --create --file "$O/checks.jar" -C "$O/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath system/memory/out/classes.jar --output "$O/dex" "$O/checks.jar"
"$TOOLS/aapt2" link --manifest "$T/AndroidManifest.xml" -I "$ANDROID_JAR" -o "$O/test.apk"
(cd "$O/dex"; zip -q ../test.apk classes.dex)
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem --out "$O/signed.apk" "$O/test.apk"
"$ADB" -s "$serial" install --no-incremental -r system/memory/out/tests/TakuHomeFeedStub.apk
"$ADB" -s "$serial" install --no-incremental -r "$O/signed.apk"
"$ADB" -s "$serial" shell am instrument -w org.agentos.notificationchecks/org.agentos.memory.DeliveryChecks |tee "$O/result.log"
grep -q 'INSTRUMENTATION_CODE: -1' "$O/result.log"
