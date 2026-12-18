#!/system/bin/sh
set -eu

usage() {
  echo "Usage: sh $0 --check-env | --title TITLE --model MODEL.glb [--reference REFERENCE.jpg]" >&2
  exit 2
}

KIT=$(CDPATH= cd "$(dirname "$0")" && pwd)
BUILDER="$KIT/../native-project.sh"
# The viewer shares the menu template's copy of Hanken Grotesk; three.js ships with its license.
FONTS="$KIT/../menu-app/template/fonts"
THREE_LICENSE="$KIT/../licenses/three.txt"
. "$KIT/../build-environment.sh"

MODE=build TITLE= MODEL= REFERENCE=
case "${1:-}" in
  --check-env) [ "$#" -eq 1 ] || usage; MODE=check;;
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

# Compiled to run once on the phone: the validator and the icon renderer it calls. The app packages none of them.
set -- "$KIT/src/FigurineInput.java" "$KIT/src/GlbScene.java" "$KIT/src/FigurineIcon.java" "$KIT/src/IconShader.java"
for prerequisite in "$@" "$KIT/AndroidManifest.xml" "$KIT/src/MainActivity.java" \
  "$KIT/src/ViewerAssets.java" "$KIT/src/StlSaver.java" "$KIT/src/StlExports.java" \
  "$KIT/src/FigurineSettings.java" "$KIT/src/AgentExports.java" "$KIT/src/AgentProvider.java" \
  "$KIT/res/mipmap-anydpi-v26/ic_launcher.xml" \
  "$KIT/res/values/figurine_theme.xml" "$KIT/res/drawable/figurine_icon_foreground.xml" \
  "$KIT/res/drawable-nodpi/figurine_icon_background.png" "$KIT/res/drawable-nodpi/figurine_icon_plinth.png" \
  "$KIT/res/drawable-nodpi/figurine_icon_subject.png" "$KIT/res/drawable-nodpi/figurine_icon_monochrome.png" \
  "$KIT/template/index.html" \
  "$KIT/template/main.js" "$KIT/template/stage.js" "$KIT/template/strings.js" "$KIT/template/viewer.css" \
  "$KIT/template/vendor/three/build/three.module.min.js" "$KIT/template/vendor/three/build/three.core.min.js" \
  "$KIT/template/vendor/three/addons/loaders/GLTFLoader.js" "$KIT/template/vendor/three/addons/utils/BufferGeometryUtils.js" \
  "$KIT/template/vendor/three/addons/controls/OrbitControls.js" \
  "$KIT/template/vendor/three/addons/environments/RoomEnvironment.js" \
  "$KIT/template/vendor/three/addons/exporters/STLExporter.js" "$FONTS/HankenGrotesk.woff2" "$FONTS/HankenGrotesk-OFL.txt" "$THREE_LICENSE" "$BUILDER"; do
  [ -f "$prerequisite" ] && [ -r "$prerequisite" ] || missing_path rom_file "$prerequisite"
done

figurine_view_unsupported() {
  echo "FIGURINE_VIEW_STATUS=$1_unsupported" >&2
  exit 76
}

# Before anything is paid for, the Assistant must serve figurine apps to the chat's card (delivery
# contract 1: figurine/read, figurine/view and figurine/island) and the chat must show that card,
# or the figurine would have nowhere to appear. A missing tool, an older Assistant, a timeout or
# any other answer counts as an Assistant that cannot.
check_figurine_delivery() {
  command -v content >/dev/null && command -v timeout >/dev/null || figurine_view_unsupported assistant
  reply=$(timeout 5 content call --user 0 --uri content://org.agentos.assistant.agent-gateway \
    --method nativeFigurineDelivery --arg '{}' </dev/null 2>/dev/null) || figurine_view_unsupported assistant
  # The gateway's envelope is one line of JSON. It is parsed whole, so a name only counts as an
  # action inside result.actions, and anything that is not one JSON object answers "assistant".
  delivery=$(printf '%s\n' "$reply" | sed -n 's/^Result: Bundle\[{result=\(.*\)}\]$/\1/p' | awk '
    { s = s (NR > 1 ? "\n" : "") $0 }
    function space() { while (pos <= n && index(" \t\r\n", substr(s, pos, 1))) pos++ }
    # Decodes one JSON string; Android writes each slash as \/. Other escapes stay as written, so
    # they never equal an expected name.
    function string_at(   out, c, e) {
      pos++
      while (pos <= n) {
        c = substr(s, pos, 1)
        if (c == "\"") { pos++; return out }
        if (c != "\\") { out = out c; pos++; continue }
        e = substr(s, pos + 1, 1)
        if (e == "/" || e == "\"" || e == "\\") { out = out e; pos += 2 }
        else if (e != "" && index("bfnrt", e)) { out = out "\\" e; pos += 2 }
        else if (e == "u" && substr(s, pos + 2, 4) ~ /^[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]$/) {
          out = out "\\u" substr(s, pos + 2, 4); pos += 6
        } else break
      }
      bad = 1
    }
    # Records each value at its path (keys and indexes joined by SUBSEP) as kind[path] and text[path].
    function value_at(path,   c, key, member, i) {
      space(); c = substr(s, pos, 1)
      if (c == "{") {
        kind[path] = "object"; pos++; space()
        if (substr(s, pos, 1) == "}") { pos++; space(); return }
        while (!bad) {
          if (substr(s, pos, 1) != "\"") { bad = 1; return }
          key = string_at(); member = path SUBSEP key
          if (bad || index(key, SUBSEP) || (member in kind)) { bad = 1; return }
          space(); if (substr(s, pos, 1) != ":") { bad = 1; return }
          pos++; value_at(member); if (bad) return
          c = substr(s, pos, 1); pos++
          if (c == "}") { space(); return }
          if (c != ",") { bad = 1; return }
          space()
        }
      } else if (c == "[") {
        kind[path] = "array"; size[path] = 0; pos++; space()
        if (substr(s, pos, 1) == "]") { pos++; space(); return }
        while (!bad) {
          value_at(path SUBSEP (++i)); if (bad) return
          size[path] = i; c = substr(s, pos, 1); pos++
          if (c == "]") { space(); return }
          if (c != ",") { bad = 1; return }
        }
      } else if (c == "\"") {
        text[path] = string_at(); kind[path] = "string"
      } else if (substr(s, pos, 4) == "true" || substr(s, pos, 4) == "null") {
        kind[path] = substr(s, pos, 4); pos += 4
      } else if (substr(s, pos, 5) == "false") {
        kind[path] = "false"; pos += 5
      } else if (match(substr(s, pos), /^-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?/)) {
        kind[path] = "number"; text[path] = substr(s, pos, RLENGTH); pos += RLENGTH
      } else bad = 1
      space()
    }
    function has_action(name,   list, i) {
      list = SUBSEP "result" SUBSEP "actions"
      for (i = 1; i <= size[list]; i++) if (kind[list SUBSEP i] == "string" && text[list SUBSEP i] == name) return 1
      return 0
    }
    END {
      n = length(s); pos = 1
      if (n) value_at("")
      result = SUBSEP "result"
      if (!n || bad || pos <= n || kind[""] != "object" || kind[SUBSEP "ok"] != "true" || kind[result] != "object") {
        print "assistant"
      } else if (kind[result SUBSEP "chatCard"] == "false") {
        print "chat"
      } else if (kind[result SUBSEP "chatCard"] == "true" && kind[result SUBSEP "contractVersion"] == "number" &&
        text[result SUBSEP "contractVersion"] == "1" && kind[result SUBSEP "ready"] == "true" &&
        kind[result SUBSEP "actions"] == "array" &&
        has_action("figurine/read") && has_action("figurine/view") && has_action("figurine/island")) {
        print "ready"
      } else print "assistant"
    }') || figurine_view_unsupported assistant
  case "$delivery" in
    ready) echo 'FIGURINE_VIEW_STATUS=ready';;
    chat) figurine_view_unsupported chat;;
    *) figurine_view_unsupported assistant;;
  esac
}

if [ "$MODE" = check ]; then
  reject_directory_overrides
  check_figurine_delivery
  check_build_environment "$KIT/.." -n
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

for command in dalvikvm app_process; do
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

PACKAGE_PREFIX=org.agentos.localapp.figurine.f
# A figurine ID is 32 lowercase hexadecimal digits: 128 random bits.
figurine_id() {
  case "$1" in ''|*[!0-9a-f]*) return 1;; esac
  [ "${#1}" -eq 32 ]
}

ID=$(od -An -N16 -v -tx1 /dev/urandom | tr -d '[:space:]')
if ! figurine_id "$ID"; then
  echo 'Could not generate a 128-bit figurine ID' >&2
  exit 1
fi
PACKAGE="$PACKAGE_PREFIX$ID"
umask 077
READY="$root/light-app-lab/figurine"
mkdir -p "$root/light-app-lab/generated" "$READY"
# A staged APK nobody installed within a day goes, with its owner record and the Assistant's island
# record; an installed figurine keeps its copy. While the installed packages cannot be read, every
# staged APK stays.
if INSTALLED=$(pm list packages "$PACKAGE_PREFIX" 2>/dev/null); then
  find "$READY" -maxdepth 1 -type f -name "$PACKAGE_PREFIX*.apk" -mtime +0 | while IFS= read -r staged; do
    name=${staged##*/}
    name=${name%.apk}
    [ "$staged" = "$READY/$name.apk" ] && figurine_id "${name#"$PACKAGE_PREFIX"}" || continue
    # grep exits 1 only when the package is not installed; any other failure keeps the APK.
    status=0
    printf '%s\n' "$INSTALLED" | grep -qxF "package:$name" || status=$?
    if [ "$status" -eq 1 ]; then rm -f "$staged" "$READY/$name.owner" "$READY/$name.island" "$READY/$name.island.new"; fi
  done
fi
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
  -cp "$toolchain_dir/android.classes.jar" -d "$PROJECT/validation/classes" "$@" >&2
dalvikvm -Xmx512m -cp "$toolchain_dir/d8.dex" com.android.tools.r8.D8 --lib "$toolchain_dir/android.jar" \
  --min-api 36 --output "$PROJECT/validation/dex" \
  $(find "$PROJECT/validation/classes" -name '*.class') >&2
chmod a-w "$PROJECT/validation/dex/classes.dex"
CLASSPATH="$PROJECT/validation/dex/classes.dex" app_process /system/bin \
  org.agentos.generated.figurine.FigurineInput "$TITLE" "$MODEL" "$REFERENCE" "$PROJECT" >&2

sed -e "s/package=\"org\.agentos\.generated\.figurine\"/package=\"$PACKAGE\"/" \
  -e "s/android:authorities=\"org\.agentos\.generated\.figurine\.agent\"/android:authorities=\"$PACKAGE.agent\"/" \
  -e "s/android:targetSdkVersion=\"[0-9][0-9]*\"/android:targetSdkVersion=\"$TARGET_SDK\"/" \
  "$KIT/AndroidManifest.xml" > "$PROJECT/AndroidManifest.xml"
for source in MainActivity ViewerAssets StlSaver StlExports FigurineSettings AgentExports AgentProvider; do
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
# The installer records the building thread as the app's owner, whichever View installs it.
case "${CODEX_THREAD_ID:-}" in
  ''|*[!A-Za-z0-9_.:/-]*) ;;
  *) printf '%s' "$CODEX_THREAD_ID" > "$READY/$PACKAGE.owner";;
esac
mv "$PROJECT/build/aligned.apk" "$READY/$PACKAGE.apk"
printf 'taku-figurine-app:%s\n' "$PACKAGE"

# Installation waits for the user's View on the chat card. The island only reminds them, so the
# receipt never waits on the reminder: it runs on its own for a bounded time, with no input and no
# output of its own, and a device without the tools for it simply shows none. Its shell rebinds its
# own standard streams before running it: a redirection on the command alone lets a shell such as
# dash keep a saved copy of the caller's pipes until the command ends, holding the caller open.
if command -v content >/dev/null && command -v timeout >/dev/null; then
  (
    exec </dev/null >/dev/null 2>&1
    timeout 20 content call --user 0 --uri content://org.agentos.assistant.agent-gateway \
      --method nativeFigurineReady --arg "{\"package\":\"$PACKAGE\"}"
  ) &
fi
