#!/system/bin/sh
set -eu

if [ "$#" -ne 1 ] || { [ "$1" != --check-env ] && [ ! -f "$1" ]; }; then
  echo "Usage: sh $0 --check-env | PATH_TO_MENU_JSON" >&2
  exit 2
fi

KIT=$(CDPATH= cd "$(dirname "$0")" && pwd)
BUILDER="$KIT/../native-project.sh"
. "$KIT/../build-environment.sh"

for prerequisite in "$KIT/AndroidManifest.xml" "$KIT/template/index.html" \
  "$KIT/src/MenuData.java" "$KIT/src/MenuDishArtwork.java" \
  "$KIT/src/MainActivity.java" "$KIT/src/RecommendationLinks.java" \
  "$KIT/template/menu.css" "$KIT/template/menu.js" \
  "$KIT/template/fonts/SpaceGrotesk.woff2" "$KIT/template/fonts/HankenGrotesk.woff2" \
  "$BUILDER"; do
  [ -f "$prerequisite" ] && [ -r "$prerequisite" ] || missing_path rom_file "$prerequisite"
done
if [ "$1" = --check-env ]; then
  check_build_environment "$KIT/.." -n
  report_build_ready
  exit 0
fi

check_build_environment "$KIT/.."
. "$BUILDER"

case "$1" in
  /*) INPUT="$1" ;;
  *) INPUT="$PWD/$1" ;;
esac
export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"
uptime_ms() {
  awk 'NR == 1 { printf "%.0f\n", $1 * 1000 }' /proc/uptime 2>/dev/null
}

report_step_time() {
  now_ms=$(uptime_ms) || now_ms=
  if [ -n "$step_start_ms" ] && [ -n "$now_ms" ]; then
    printf 'Menu timing: %s %s ms\n' "$1" "$((now_ms - step_start_ms))" >&2
  fi
  step_start_ms=$now_ms
}

build_start_ms=$(uptime_ms) || build_start_ms=
step_start_ms=$build_start_ms

for command in dalvikvm app_process; do
  command -v "$command" >/dev/null || { echo "Missing Android build tool: $command" >&2; exit 1; }
done

TARGET_SDK=$(getprop ro.build.version.sdk)
case "$TARGET_SDK" in
  ''|*[!0-9]*) echo 'Could not read the device Android API level' >&2; exit 1;;
esac
if [ "$TARGET_SDK" -lt 36 ]; then
  echo 'The Menu App requires Android API 36 or later' >&2
  exit 1
fi

ID=$(od -An -N16 -v -tx1 /dev/urandom | tr -d '[:space:]')
case "$ID" in ''|*[!0-9a-f]*) echo 'Could not generate a valid menu ID' >&2; exit 1;; esac
if [ "${#ID}" -ne 32 ]; then
  echo 'Could not generate a 128-bit menu ID' >&2
  exit 1
fi
PACKAGE="org.agentos.generated.menu.m$ID"
umask 077
mkdir -p "$root/light-app-lab/generated"
PROJECT="$root/light-app-lab/generated/$PACKAGE"
mkdir "$PROJECT"
CLEANUP_INSTALL=false
cleanup() {
  if [ "$CLEANUP_INSTALL" = true ]; then
    pm uninstall --user current "$PACKAGE" >&2 || true
  fi
  rm -rf "$PROJECT"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

mkdir -p "$PROJECT/assets" "$PROJECT/src" "$PROJECT/validation/classes" "$PROJECT/validation/dex"
cp -R "$KIT/template/." "$PROJECT/assets/"
dalvikvm -Xmx512m -Djava.io.tmpdir="$PROJECT/validation" \
  -cp "$toolchain_dir/ecj.jar" org.eclipse.jdt.internal.compiler.batch.Main -proc:none -16 \
  -cp "$toolchain_dir/android.classes.jar" -d "$PROJECT/validation/classes" \
  "$KIT/src/MenuData.java" "$KIT/src/MenuDishArtwork.java" "$KIT/src/RecommendationLinks.java" >&2
dalvikvm -Xmx512m -cp "$toolchain_dir/d8.dex" com.android.tools.r8.D8 --lib "$toolchain_dir/android.jar" \
  --min-api 36 --output "$PROJECT/validation/dex" \
  $(find "$PROJECT/validation/classes" -name '*.class') >&2
chmod a-w "$PROJECT/validation/dex/classes.dex"
report_step_time prepare-validator
CLASSPATH="$PROJECT/validation/dex/classes.dex" app_process /system/bin \
  org.agentos.generated.menu.MenuData "$INPUT" "$PROJECT" >&2
report_step_time prepare-assets

sed -e "s/package=\"org\.agentos\.generated\.menu\"/package=\"$PACKAGE\"/" \
  -e "s/android:targetSdkVersion=\"[0-9][0-9]*\"/android:targetSdkVersion=\"$TARGET_SDK\"/" \
  "$KIT/AndroidManifest.xml" > "$PROJECT/AndroidManifest.xml"
for source in MainActivity RecommendationLinks; do
  sed "s/^package org\.agentos\.generated\.menu;/package $PACKAGE;/" \
    "$KIT/src/$source.java" > "$PROJECT/src/$source.java"
done
build_native_project --install-only "$PROJECT" >&2
CLEANUP_INSTALL=true
report_step_time package-and-install

APK_PACKAGE=$(LD_LIBRARY_PATH="$native_dir/lib" "$native_dir/aapt" dump badging "$PROJECT/build/app.apk" | \
  sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [ "$APK_PACKAGE" != "$PACKAGE" ]; then
  echo 'The generated APK package does not match' >&2
  exit 1
fi
pm list packages --user current "$PACKAGE" | grep -Fxq "package:$PACKAGE" || {
  echo 'The generated menu APK was not found after installation' >&2
  exit 1
}
RESOLVED=$(cmd package resolve-activity --brief --user current \
  -a org.agentos.generated.menu.OPEN -c android.intent.category.DEFAULT -p "$PACKAGE" | tail -n 1)
case "$RESOLVED" in
  "$PACKAGE/.MainActivity"|"$PACKAGE/$PACKAGE.MainActivity") ;;
  *) echo 'The installed menu cannot be opened from Chat' >&2; exit 1;;
esac
CLEANUP_INSTALL=false
report_step_time verify-installation
step_start_ms=$build_start_ms
report_step_time total
printf 'taku-menu-app:%s\n' "$PACKAGE"
