#!/bin/bash
set -euo pipefail
# Notebook is a library inside Taku Memory. Keep the old package only for migration tests.
# It is always built from the team's last release with the plain version 8 library: the sources here encrypt it.
LEGACY_SOURCE=509cd6b1e6704094c450ae75286350f374deb5e6
if [[ "${1:-}" != "--legacy-fixture" ]]; then
    if [[ $# != 0 ]]; then echo 'Use --legacy-fixture [old.apk] only for migration tests.' >&2; exit 2; fi
    exec bash "$(dirname "$0")/../memory/build.sh"
fi
shift
[ "$#" -le 1 ] || { echo 'Usage: build.sh [installed-or-ROM-notebook.apk]' >&2; exit 2; }
base_apk="${1:-}"
case "$base_apk" in ""|/*) ;; *) base_apk="$PWD/$base_apk" ;; esac
signing="${TAKU_NOTEBOOK_SIGNING_DIR:-}"
case "$signing" in ""|/*) ;; *) signing="$PWD/$signing" ;; esac
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
if [ -z "$signing" ]; then
    signing=../../out/development-signing
    python3 ../../scripts/aosp-test-keys.py "$signing"
fi
mkdir -p out
work=$(mktemp -d out/.notebook-build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex" "$work/shared-assets/licenses" "$work/source"
git -C ../.. archive "$LEGACY_SOURCE" system/notebook system/design-system system/ai/client system/assistant/assets/licenses \
    | tar -x -C "$work/source"
legacy="$work/source/system"
# The files Android.bp lists in "assets", at the same paths.
cp "$legacy/design-system/generated/tokens.css" "$work/shared-assets/"
cp "$legacy"/design-system/licenses/*.txt "$legacy"/assistant/assets/licenses/Kotlin-*.txt "$work/shared-assets/licenses/"
version_args=()
if [ -n "${TAKU_NOTEBOOK_VERSION_CODE:-}" ]; then
    [[ "$TAKU_NOTEBOOK_VERSION_CODE" =~ ^[1-9][0-9]*$ ]] || { echo 'Invalid Notebook versionCode' >&2; exit 2; }
    version_args=(--replace-version --version-code "$TAKU_NOTEBOOK_VERSION_CODE")
fi
"$TOOLS/aapt2" compile --dir "$legacy/notebook/res" -o "$work/resources.zip"
"$TOOLS/aapt2" compile --dir "$legacy/design-system/res" -o "$work/design-system-res.zip"
"$TOOLS/aapt2" compile --dir "$legacy/design-system/generated/android/res" -o "$work/design-system-generated.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest "$legacy/notebook/AndroidManifest.xml" \
    -A "$legacy/notebook/assets" -A "$work/shared-assets" ${version_args[@]+"${version_args[@]}"} --java "$work/generated" "$work/resources.zip" \
    --auto-add-overlay -R "$work/design-system-res.zip" -R "$work/design-system-generated.zip"
compile_jvm "$work/classes" "$ANDROID_JAR" "$legacy"/notebook/src/org/agentos/notebook/*.java \
    "$legacy"/ai/client/org/agentos/ai/{AiClient,NotebookSocialSource}.java \
    "$work/generated/org/agentos/notebook/R.java" \
    "$legacy"/design-system/android/src/org/agentos/design/*.kt "$legacy"/design-system/android/glass/org/agentos/design/glass/*.kt \
    "$legacy"/design-system/generated/android/src/org/agentos/design/*.kt
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
(cd "$work/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
apk="$work/TakuNotebook.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$apk" "$work/aligned.apk"
"$TOOLS/apksigner" verify "$apk"

if [ -n "$base_apk" ]; then
    version_code() {
        "$TOOLS/aapt2" dump badging "$1" | sed -n "s/^package:.* versionCode='\([0-9][0-9]*\)'.*/\1/p"
    }
    signer_digest() {
        "$TOOLS/apksigner" verify --print-certs "$1" \
            | awk -F ': ' '/^(Signer #[0-9]+|V3\.[01] Signer:) certificate SHA-256 digest: / {print $NF}'
    }
    if [ "$("$TOOLS/aapt2" dump packagename "$base_apk")" != "$("$TOOLS/aapt2" dump packagename "$apk")" ]; then
        echo 'Upgrade APK package name must match the base APK package name.' >&2
        exit 1
    fi
    base_version=$(version_code "$base_apk")
    version=$(version_code "$apk")
    if [ -z "$base_version" ] || [ -z "$version" ] || [ "$version" -le "$base_version" ]; then
        echo 'Upgrade versionCode must be greater than the base APK versionCode.' >&2
        exit 1
    fi
    base_signer=$(signer_digest "$base_apk")
    signer=$(signer_digest "$apk")
    if [[ ! "$signer" =~ ^[0-9a-f]{64}$ ]] || [ "$signer" != "$base_signer" ]; then
        echo 'Upgrade signer must match the base APK signer.' >&2
        exit 1
    fi
fi

mv -f "$apk" out/TakuNotebook.apk
