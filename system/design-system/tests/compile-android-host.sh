#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Compiles the Android design-system library (generated tokens, components and the liquid glass
# renderer) against the platform android.jar, then a Java caller, so Kotlin and Java can use it as
# shipped; runs the menu rules, one menu per window, the sheet's keyboard rule, the selection rules and the corner-smoothing geometry on the JVM; links the resources as a static library. Host only: no APK, no device. Needs a
# JDK, the Android SDK (android-env.sh) and kotlinc (kotlin-env.sh).
set -euo pipefail
cd "$(dirname "$0")/../../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
work=$(mktemp -d "${TMPDIR:-/tmp}/taku-design-system-android.XXXXXX")
trap 'rm -rf "$work"' EXIT
sources=()
while IFS= read -r -d '' file; do sources+=("$file"); done < <(
  find system/design-system/android/src system/design-system/android/glass system/design-system/generated/android/src -name '*.kt' -print0 | sort -z)
# MenuStackCheck.kt, KeyboardFitCheck.kt and SelectionCheck.kt check internal API, so they compile with the library as one module.
compile_jvm "$work/classes" "$ANDROID_JAR" "${sources[@]}" system/design-system/tests/android/MenuStackCheck.kt \
  system/design-system/tests/android/KeyboardFitCheck.kt system/design-system/tests/android/SelectionCheck.kt
"$JDK/bin/javac" --release 17 -Xlint:all -Werror \
  -cp "$work/classes:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$work/java" \
  system/design-system/tests/android/JavaCaller.java system/design-system/tests/android/MenuRulesCheck.java \
  system/design-system/tests/android/SmoothCornersCheck.java
"$JDK/bin/java" -cp "$work/classes:$work/java:$KOTLIN_LIB/kotlin-stdlib.jar" MenuRulesCheck
"$JDK/bin/java" -cp "$work/classes:$work/java:$KOTLIN_LIB/kotlin-stdlib.jar" SmoothCornersCheck
"$JDK/bin/java" -cp "$work/classes:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.design.MenuStackCheck
"$JDK/bin/java" -cp "$work/classes:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.design.KeyboardFitCheck
"$JDK/bin/java" -cp "$work/classes:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.design.SelectionCheck
# Resources as Soong's android_library links them: a static library, never an APK.
"$TOOLS/aapt2" compile --dir system/design-system/res -o "$work/res.zip"
"$TOOLS/aapt2" compile --dir system/design-system/generated/android/res -o "$work/generated-res.zip"
"$TOOLS/aapt2" link --static-lib -o "$work/res.apk" -I "$ANDROID_JAR" \
  --manifest system/design-system/AndroidManifest.xml "$work/res.zip" "$work/generated-res.zip"
echo "Design-system Android library: ${#sources[@]} Kotlin files and a Java caller compile against $(basename "$(dirname "$ANDROID_JAR")"); resources link"
