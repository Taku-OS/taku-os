#!/system/bin/sh
set -eu

usage() {
  echo "Usage: sh $0 --check-env | --offer PACKAGE | --title TITLE --model MODEL.glb [--reference REFERENCE.jpg]" >&2
  exit 2
}

KIT=$(CDPATH= cd "$(dirname "$0")" && pwd)
BUILDER="$KIT/../native-project.sh"
# The viewer shares the menu template's copy of Hanken Grotesk; three.js ships with its license.
FONTS="$KIT/../menu-app/template/fonts"
THREE_LICENSE="$KIT/../licenses/three.txt"
. "$KIT/../build-environment.sh"

# The island's ready card is the only way to the app. The Assistant answers which switch hides it.
assistant() {
  reply=$(content call --user 0 --uri content://org.agentos.assistant.agent-gateway \
    --method "$1" --arg "$2" 2>&1) || true
  case "$reply" in
    *'"ok":true'*) return 0;;
    *FIGURINE_NOTIFICATIONS_OFF*) echo 'FIGURINE_DELIVERY_OFF=notifications' >&2; return 78;;
    *FIGURINE_ISLAND_OFF*) echo 'FIGURINE_DELIVERY_OFF=island' >&2; return 78;;
  esac
  echo "The Assistant could not show the ready card: $reply" >&2
  return 1
}

offer_figurine() {
  offer="{\"package\":\"$1\""
  case "${CODEX_THREAD_ID:-}" in
    ''|*[!A-Za-z0-9_.:/-]*) ;;
    *) offer="$offer,\"owner\":\"$CODEX_THREAD_ID\"" ;;
  esac
  assistant nativeFigurineReady "$offer}" && printf 'taku-figurine-app:%s\n' "$1"
}

MODE=build TITLE= MODEL= REFERENCE= OFFER_PACKAGE=
case "${1:-}" in
  --check-env) [ "$#" -eq 1 ] || usage; MODE=check;;
  --offer)
    # The Assistant validates the package name; this keeps it a plain JSON string.
    [ "$#" -eq 2 ] && [ -n "$2" ] || usage
    case "$2" in *[!a-z0-9.]*) usage;; esac
    MODE=offer OFFER_PACKAGE=$2;;
  *)
    [ "$#" -gt 0 ] || usage
    while [ "$#" -gt 0 ]; do
      case "$1" in
        --title) [ "$#" -ge 2 ] || usage; TITLE=$2; shift 2;;
        --model) [ "$#" -ge 2 ] && [ -f "$2" ] || usage; MODEL=$2; shift 2;;
        --reference) [ "$#" -ge 2 ] && [ -f "$2" ] || usage; REFERENCE=$2; shift 2;;
        *) usage;;
      esac
    done
    [ -n "$TITLE" ] && [ -n "$MODEL" ] || usage;;
esac
if [ "$MODE" = offer ]; then
  offer_figurine "$OFFER_PACKAGE" || exit $?
  exit 0
fi

for prerequisite in "$KIT/AndroidManifest.xml" "$KIT/src/FigurineInput.java" "$KIT/src/MainActivity.java" \
  "$KIT/src/ViewerAssets.java" "$KIT/src/StlSaver.java" "$KIT/res/mipmap-anydpi-v26/ic_launcher.xml" \
  "$KIT/res/values/figurine_theme.xml" "$KIT/icon/fallback_foreground.xml" "$KIT/template/index.html" \
  "$KIT/template/main.js" "$KIT/template/stage.js" "$KIT/template/strings.js" "$KIT/template/viewer.css" \
  "$KIT/template/vendor/three/build/three.module.min.js" "$KIT/template/vendor/three/build/three.core.min.js" \
  "$KIT/template/vendor/three/addons/loaders/GLTFLoader.js" "$KIT/template/vendor/three/addons/utils/BufferGeometryUtils.js" \
  "$KIT/template/vendor/three/addons/controls/OrbitControls.js" \
  "$KIT/template/vendor/three/addons/environments/RoomEnvironment.js" \
  "$KIT/template/vendor/three/addons/exporters/STLExporter.js" "$FONTS/HankenGrotesk.woff2" "$FONTS/HankenGrotesk-OFL.txt" "$THREE_LICENSE" "$BUILDER"; do
  [ -f "$prerequisite" ] && [ -r "$prerequisite" ] || missing_path rom_file "$prerequisite"
done
if [ "$MODE" = check ]; then
  check_build_environment "$KIT/.." -n
  # Checked before the paid generation, so nobody pays for an app the island cannot offer.
  assistant nativeFigurineDelivery '{}' || { echo 'APP_KIT_STATUS=delivery_unavailable' >&2; exit 78; }
  report_build_ready
  exit 0
fi

check_build_environment "$KIT/.."
. "$BUILDER"

absolute() {
  case "$1" in
    /*) printf '%s\n' "$1" ;;
    *) printf '%s/%s\n' "$PWD" "$1" ;;
  esac
}
MODEL=$(absolute "$MODEL")
[ -z "$REFERENCE" ] || REFERENCE=$(absolute "$REFERENCE")
export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"

for command in dalvikvm app_process content; do
  command -v "$command" >/dev/null || { echo "Missing Android build tool: $command" >&2; exit 1; }
done

TARGET_SDK=$(getprop ro.build.version.sdk)
case "$TARGET_SDK" in
  ''|*[!0-9]*) echo 'Could not read the device Android API level' >&2; exit 1;;
esac
if [ "$TARGET_SDK" -lt 36 ]; then
  echo 'The Figurine App requires Android API 36 or later' >&2
  exit 1
fi

ID=$(od -An -N16 -v -tx1 /dev/urandom | tr -d '[:space:]')
case "$ID" in ''|*[!0-9a-f]*) echo 'Could not generate a valid figurine ID' >&2; exit 1;; esac
if [ "${#ID}" -ne 32 ]; then
  echo 'Could not generate a 128-bit figurine ID' >&2
  exit 1
fi
PACKAGE="org.agentos.localapp.figurine.f$ID"
umask 077
READY="$root/light-app-lab/figurine"
mkdir -p "$root/light-app-lab/generated" "$READY"
# Ready cards leave the island after eight hours; a package nobody installed within a day goes too.
find "$READY" -name 'org.agentos.localapp.figurine.f*.apk' -mtime +0 -delete
PROJECT="$root/light-app-lab/generated/$PACKAGE"
mkdir "$PROJECT"
trap 'rm -rf "$PROJECT"' EXIT
trap 'exit 1' HUP INT TERM

mkdir -p "$PROJECT/assets/viewer/fonts" "$PROJECT/src" "$PROJECT/res" "$PROJECT/validation/classes" \
  "$PROJECT/validation/dex"
cp -R "$KIT/template/." "$PROJECT/assets/viewer/"
cp "$FONTS/HankenGrotesk.woff2" "$FONTS/HankenGrotesk-OFL.txt" "$PROJECT/assets/viewer/fonts/"
cp "$THREE_LICENSE" "$PROJECT/assets/viewer/vendor/three/LICENSE"
cp -R "$KIT/res/." "$PROJECT/res/"
dalvikvm -Xmx512m -Djava.io.tmpdir="$PROJECT/validation" \
  -cp "$toolchain_dir/ecj.jar" org.eclipse.jdt.internal.compiler.batch.Main -proc:none -16 \
  -cp "$toolchain_dir/android.classes.jar" -d "$PROJECT/validation/classes" "$KIT/src/FigurineInput.java" >&2
dalvikvm -Xmx512m -cp "$toolchain_dir/d8.dex" com.android.tools.r8.D8 --lib "$toolchain_dir/android.jar" \
  --min-api 36 --output "$PROJECT/validation/dex" \
  $(find "$PROJECT/validation/classes" -name '*.class') >&2
chmod a-w "$PROJECT/validation/dex/classes.dex"
CLASSPATH="$PROJECT/validation/dex/classes.dex" app_process /system/bin \
  org.agentos.generated.figurine.FigurineInput "$TITLE" "$MODEL" "$REFERENCE" "$PROJECT" >&2
if [ -z "$REFERENCE" ]; then
  mkdir -p "$PROJECT/res/drawable"
  cp "$KIT/icon/fallback_foreground.xml" "$PROJECT/res/drawable/figurine_icon_foreground.xml"
fi

sed -e "s/package=\"org\.agentos\.generated\.figurine\"/package=\"$PACKAGE\"/" \
  -e "s/android:targetSdkVersion=\"[0-9][0-9]*\"/android:targetSdkVersion=\"$TARGET_SDK\"/" \
  "$KIT/AndroidManifest.xml" > "$PROJECT/AndroidManifest.xml"
for source in MainActivity ViewerAssets StlSaver; do
  sed "s/^package org\.agentos\.generated\.figurine;/package $PACKAGE;/" \
    "$KIT/src/$source.java" > "$PROJECT/src/$source.java"
done
package_native_project "$PROJECT" >&2

APK_PACKAGE=$(LD_LIBRARY_PATH="$native_lib" "$native_dir/aapt" dump badging "$PROJECT/build/aligned.apk" | \
  sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [ "$APK_PACKAGE" != "$PACKAGE" ]; then
  echo 'The generated APK package does not match' >&2
  exit 1
fi
APK="$READY/$PACKAGE.apk"
mv "$PROJECT/build/aligned.apk" "$APK"

# Installation waits for the user's View. A package the island cannot show yet stays for --offer
# until the daily sweep above, so the paid generation is never lost to a switched-off card.
offer_figurine "$PACKAGE" || {
  status=$?
  printf 'taku-figurine-app-held:%s\n' "$PACKAGE"
  exit "$status"
}
