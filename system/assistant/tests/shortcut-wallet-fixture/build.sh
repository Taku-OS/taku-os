#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
repo=../../../..
source "$repo/scripts/android-env.sh"
source "$repo/scripts/compile-jvm.sh"

signing="$repo/out/development-signing"
python3 "$repo/scripts/aosp-test-keys.py" "$signing"

out="$repo/out/shortcut-wallet-fixture"
rm -rf "$out"
mkdir -p "$out/dex" "$out/generated" "$out/classes"

"$TOOLS/aapt2" compile --dir res -o "$out/resources.zip"
"$TOOLS/aapt2" link -o "$out/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$out/generated" "$out/resources.zip"
compile_jvm "$out/classes" "$ANDROID_JAR" src/org/taku/walletfixture/*.kt \
    "$out/generated/org/taku/walletfixture/R.java"
"$JDK/bin/jar" --create --file "$out/classes.jar" -C "$out/classes" .
JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$out/dex" \
    "$out/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$out/dex" && zip -q ../unsigned.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
JAVA_HOME="$JDK" "$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$out/TakuWalletFixture.apk" "$out/aligned.apk"
JAVA_HOME="$JDK" "$TOOLS/apksigner" verify "$out/TakuWalletFixture.apk"
printf '%s\n' "Built $out/TakuWalletFixture.apk."
