#!/bin/bash
# Both encrypted stores on a host JVM: upgrade, switch, deletion, lock and tamper checks against real SQLite (Robolectric).
# Runs the classes the last system/memory/build.sh produced. No device, nothing installed.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
M=system/memory
O=$M/out/storage-tests
[ -f "$M/out/resources.apk" ] && [ -d "$M/out/classes/org/agentos/memory" ] || { echo "Run system/memory/build.sh first" >&2; exit 1; }
LIBRARIES=$(python3 $M/tests/storage/fetch_dependencies.py "$M/downloads/storage-tests")
MARKDOWN_CP=$(python3 scripts/prepare-markdown.py)
rm -rf "$O" && mkdir -p "$O/classes/com/android/tools" "$O/assets"
echo 'sdk=36' > "$O/classes/robolectric.properties"
printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.memory"><uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/><application/></manifest>\n' > "$O/AndroidManifest.xml"
cat > "$O/classes/com/android/tools/test_config.properties" <<CONFIG
android_resource_apk=$PWD/$M/out/resources.apk
android_merged_manifest=$PWD/$O/AndroidManifest.xml
android_merged_assets=$PWD/$O/assets
android_custom_package=org.agentos.memory
CONFIG
PRODUCT="$M/out/classes:$M/out/ort/classes.jar:$MARKDOWN_CP"
"$JDK/bin/javac" -nowarn -cp "$PRODUCT:$LIBRARIES:$ANDROID_JAR" -d "$O/classes" \
 system/notebook/transfer/LibraryTransfer.java $M/tests/storage/org/agentos/*/*.java
# One process per class: work a store leaves on its background threads must not reach the next class.
for test in notebook.SensitiveTextTest notebook.NotebookStorageTest memory.MemoryStorageTest memory.SaveSyncTest; do
 "$JDK/bin/java" --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED -cp "$O/classes:$PRODUCT:$LIBRARIES:$ANDROID_JAR" \
  org.junit.runner.JUnitCore "org.agentos.$test" > "$O/$test.log" 2>&1 || { grep -A 12 -E '^[0-9]+\) ' "$O/$test.log" >&2; exit 1; }
 echo "$test: $(grep '^OK' "$O/$test.log")"
done
