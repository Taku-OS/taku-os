#!/bin/bash
# Run only against a matching local Memory development build on a disposable AVD.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
serial=${1:?specify an isolated emulator}
[[ "$serial" = emulator-* && "$("$ADB" -s "$serial" shell getprop ro.hardware | tr -d '\r')" = ranchu ]]
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
mkdir -p "$d/classes"
cat > "$d/AndroidManifest.xml" <<'MANIFEST'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.memory.reviewtests" android:versionCode="1">
<uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/>
<application android:hasCode="true"/>
<instrumentation android:name="org.agentos.memory.PersonalLibraryTests" android:targetPackage="org.agentos.memory"/>
</manifest>
MANIFEST
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:system/memory/out/classes.jar" -d "$d/classes" system/memory/tests/personal-library/PersonalLibraryTests.java
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath system/memory/out/classes.jar --output "$d" "$d"/classes/org/agentos/memory/*.class
"$TOOLS/aapt2" link --manifest "$d/AndroidManifest.xml" -I "$ANDROID_JAR" -o "$d/test.apk"
(cd "$d" && zip -q test.apk classes.dex)
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem "$d/test.apk"
"$ADB" -s "$serial" install --no-incremental -r "$d/test.apk"
"$ADB" -s "$serial" shell am instrument -w org.agentos.memory.reviewtests/org.agentos.memory.PersonalLibraryTests | tee "$d/results"
grep -q 'INSTRUMENTATION_RESULT: result=PASS' "$d/results"
