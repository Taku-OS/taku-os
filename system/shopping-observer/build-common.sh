#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Both APK targets supply their manifest and sources.txt, then sign with their own key.
build_observer_apk() {
  local root="$1" out="$2" manifest="$3"
  local design="$root/system/design-system" notice file
  local sources=()
  source "$root/scripts/compile-jvm.sh"

  mkdir -p "$out/classes" "$out/dex" "$out/generated" "$out/assets/licenses"
  find "$out/classes" "$out/dex" "$out/generated" -type f -delete
  cp "$design/licenses/"*.txt "$out/assets/licenses/"
  for notice in LICENSE NOTICE; do
    file="$KOTLIN_LIB/../license/$notice.txt"
    [ -f "$file" ] || file="$root/system/assistant/assets/licenses/Kotlin-$notice.txt"
    cp "$file" "$out/assets/licenses/Kotlin-$notice.txt"
  done

  # Match Soong's static library resources, with app-local overrides taking precedence.
  "$TOOLS/aapt2" compile --dir "$design/res" -o "$out/design-res.zip"
  "$TOOLS/aapt2" compile --dir "$design/generated/android/res" -o "$out/design-generated.zip"
  "$TOOLS/aapt2" compile --dir "$root/system/shopping-observer/res" -o "$out/resources.zip"
  "$TOOLS/aapt2" link -o "$out/resources.apk" -I "$ANDROID_JAR" --manifest "$manifest" \
    --java "$out/generated" -A "$out/assets" "$out/design-res.zip" \
    --auto-add-overlay -R "$out/design-generated.zip" -R "$out/resources.zip"

  printf '%s\n' "$root/system/ai/client/org/agentos/ai/AiClient.java" >> "$out/sources.txt"
  find "$out/generated" -name '*.java' >> "$out/sources.txt"
  find "$design/android/src" "$design/android/glass" "$design/generated/android/src" \
    -name '*.kt' >> "$out/sources.txt"
  while IFS= read -r file; do sources+=("$file"); done < "$out/sources.txt"
  compile_jvm "$out/classes" "$ANDROID_JAR" "${sources[@]}"
  "$JDK/bin/jar" --create --file "$out/classes.jar" -C "$out/classes" .
  "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$out/dex" \
    "$out/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
  cp "$out/resources.apk" "$out/unsigned.apk"
  (cd "$out/dex" && zip -q ../unsigned.apk classes*.dex)
  "$TOOLS/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
}
