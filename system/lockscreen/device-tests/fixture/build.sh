#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
output=out/lockscreen-notification-demo
fixture=system/lockscreen/device-tests/fixture
mkdir -p "$output/classes" "$output/dex" "$output/gen"
"$TOOLS/aapt2" compile --dir "$fixture/res" -o "$output/resources.zip"
"$TOOLS/aapt2" link -o "$output/resources.apk" -I "$ANDROID_JAR" --manifest "$fixture/AndroidManifest.xml" --java "$output/gen" "$output/resources.zip"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$output/classes" "$fixture/Demo.java" "$output/gen/org/taku/demo/notifications/R.java"
"$JDK/bin/jar" --create --file "$output/classes.jar" -C "$output/classes" .
"$TOOLS/d8" --min-api 31 --lib "$ANDROID_JAR" --output "$output/dex" "$output/classes.jar"
cp "$output/resources.apk" "$output/unsigned.apk"
(cd "$output/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$output/unsigned.apk" "$output/aligned.apk"
if [[ ! -f "$output/demo.keystore" ]]; then
 "$JDK/bin/keytool" -genkeypair -keystore "$output/demo.keystore" -storepass android -keypass android -alias demo -dname 'CN=Notification Demo' -keyalg RSA -validity 3650 >/dev/null 2>&1
fi
"$TOOLS/apksigner" sign --ks "$output/demo.keystore" --ks-pass pass:android --out "$output/NotificationDemo.apk" "$output/aligned.apk"
"$TOOLS/apksigner" verify "$output/NotificationDemo.apk"
echo "Built $output/NotificationDemo.apk (independent test certificate, no installation)."
