#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
source scripts/android-env.sh
module=system/localapp-installer
lib="$module/downloads/apksig.jar"
python3 scripts/prepare-image-assets.py --asset "$lib"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
cat > "$scratch/AndroidManifest.xml" <<'MANIFEST'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.localapp.test">
    <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="36"/><application/>
</manifest>
MANIFEST
"$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$scratch/AndroidManifest.xml" -o "$scratch/unsigned.apk"
printf %s local-app-integrity-fixture > "$scratch/probe"
(cd "$scratch" && zip -q -0 unsigned.apk probe)
for identity in a b; do
    "$JDK/bin/keytool" -genkeypair -alias device -dname CN=Fixture -keyalg RSA -validity 1 \
        -storetype PKCS12 -keystore "$scratch/$identity" -storepass temporary-test >/dev/null 2>&1
done
mkdir "$scratch/classes"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$lib" -d "$scratch/classes" \
    "$module"/src/org/agentos/localinstaller/{ApkPolicy,ApprovalDecision,DeviceIdentity}.java \
    "$module"/tests/{ApkPolicyTest,ApprovalDecisionTest}.java
"$JDK/bin/java" -cp "$scratch/classes:$lib:$ANDROID_JAR" org.agentos.localinstaller.ApkPolicyTest "$scratch"
"$JDK/bin/java" -cp "$scratch/classes" org.agentos.localinstaller.ApprovalDecisionTest
