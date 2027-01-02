#!/bin/bash
# Both encrypted stores on a host JVM: upgrade, switch, deletion, lock and tamper checks against real SQLite (Robolectric).
# Compiles this checkout into a directory of its own, so it needs no earlier build and runs side by side. No device, nothing installed.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
M=system/memory
O=$(mktemp -d "${TMPDIR:-/tmp}/taku-memory-storage.XXXXXX")
trap 'rm -rf "$O"' EXIT
LIBRARIES=$(python3 $M/tests/storage/fetch_dependencies.py "$M/downloads/storage-tests")
MARKDOWN_CP=$(python3 scripts/prepare-markdown.py)
mkdir "$O/product"
bash $M/compile.sh "$O/product"
mkdir -p "$O/classes/com/android/tools" "$O/assets"
echo 'sdk=36' > "$O/classes/robolectric.properties"
printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.memory"><uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/><application/></manifest>\n' > "$O/AndroidManifest.xml"
cat > "$O/classes/com/android/tools/test_config.properties" <<CONFIG
android_resource_apk=$O/product/resources.apk
android_merged_manifest=$O/AndroidManifest.xml
android_merged_assets=$O/assets
android_custom_package=org.agentos.memory
CONFIG
PRODUCT="$O/product/classes:$O/product/ort/classes.jar:$MARKDOWN_CP"
"$JDK/bin/javac" -nowarn -cp "$PRODUCT:$LIBRARIES:$ANDROID_JAR" -d "$O/classes" \
 system/notebook/transfer/LibraryTransfer.java $M/tests/storage/org/agentos/*/*.java
# One process per class: work a store leaves on its background threads must not reach the next class.
for test in notebook.SensitiveTextTest notebook.NotebookStorageTest memory.MemoryStorageTest memory.SaveSyncTest; do
 "$JDK/bin/java" --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED -cp "$O/classes:$PRODUCT:$LIBRARIES:$ANDROID_JAR" \
  org.junit.runner.JUnitCore "org.agentos.$test" > "$O/$test.log" 2>&1 || { grep -A 12 -E '^[0-9]+\) ' "$O/$test.log" >&2 || tail -n 40 "$O/$test.log" >&2; exit 1; }
 echo "$test: $(grep '^OK' "$O/$test.log")"
done
