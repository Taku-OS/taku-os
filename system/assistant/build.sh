#!/bin/bash
set -euo pipefail
cd "$(python3 -c 'import os,sys;print(os.path.dirname(os.path.realpath(sys.argv[1])))' "$0")"
if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != "--apk-only" ]; }; then
  echo "Usage: $0 [--apk-only]" >&2
  exit 2
fi
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
source ../../scripts/task-broker.sh
if [ "${1:-}" = "--apk-only" ]; then
  bash ./build-audio-client.sh
else
  [ -f ../audio-engine/out/audio-client.jar ] || bash ../audio-engine/build.sh
fi
AUDIO_CP=../audio-engine/out/audio-client.jar
node ../agent-app/scripts/export-reply-contract.ts
build_dirs=(out/classes out/dex out/generated)
if [ "${1:-}" != "--apk-only" ]; then
  build_dirs+=(out/broker-classes out/broker-dex)
fi
python3 - "${build_dirs[@]}" <<'CLEAN'
import shutil
import sys
from pathlib import Path

for name in sys.argv[1:]:
    path = Path(name)
    if path.is_symlink():
        path.unlink()
    elif path.exists():
        shutil.rmtree(path)
    path.mkdir(parents=True)
CLEAN
SIGNING=../../out/development-signing
python3 ../../scripts/aosp-test-keys.py "$SIGNING"
"$TOOLS/aapt2" compile --dir res -o out/resources.zip
# The shared design system (system/design-system): its fonts, generated colors, dimensions, text
# appearances and icons. Overlays, so its fonts may repeat the identical copies in res/font.
"$TOOLS/aapt2" compile --dir ../design-system/res -o out/design-system-res.zip
"$TOOLS/aapt2" compile --dir ../design-system/generated/android/res -o out/design-system-generated.zip
version_args=()
if [ -n "${TAKU_ASSISTANT_VERSION_CODE:-}" ]; then
  [[ "$TAKU_ASSISTANT_VERSION_CODE" =~ ^[1-9][0-9]*$ ]] && [ "$TAKU_ASSISTANT_VERSION_CODE" -le 2100000000 ] || {
    echo 'TAKU_ASSISTANT_VERSION_CODE must be an integer from 1 to 2100000000.' >&2; exit 2;
  }
  version_args=(--version-code "$TAKU_ASSISTANT_VERSION_CODE" --replace-version)
fi
"$TOOLS/aapt2" link -o out/resources.apk -I "$ANDROID_JAR" --manifest AndroidManifest.xml ${version_args[@]+"${version_args[@]}"} --java out/generated -A assets -A out/reply-assets out/resources.zip \
 --auto-add-overlay -R out/design-system-res.zip -R out/design-system-generated.zip
compile_jvm out/classes "$ANDROID_JAR:$AUDIO_CP" out/generated/org/agentos/assistant/R.java \
 src/org/agentos/assistant/*.java src/org/agentos/assistant/*.kt broker/org/agentos/lab/UiCardRequest.kt \
 ../design-system/android/src/org/agentos/design/*.kt ../design-system/android/glass/org/agentos/design/glass/*.kt \
 ../design-system/generated/android/src/org/agentos/design/*.kt \
 broker/org/agentos/lab/ComposerInput.java broker/org/agentos/lab/MailArgumentPrivacy.java broker/org/agentos/lab/SensitiveAppPolicy.java broker/org/agentos/lab/OneTimeCodeFilter.java \
 broker/org/agentos/lab/{AppBudgetStore,ContentWellbeingPolicy,ContentSignals,AppUsageWindow,AppUsageProbe}.java \
 broker/org/agentos/lab/LiveTaskProgress.java broker/org/agentos/lab/LocalAppUpload.java \
 ../../tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 ../surfaces/contract/org/agentos/surfaces/*.java ../surfaces/wire/org/agentos/surfaces/*.java ../surfaces/client/org/agentos/surfaces/client/*.java
"$JDK/bin/jar" --create --file out/classes.jar -C out/classes .
# audio-client.jar is built with -include-runtime (same kotlinc), so it already carries the
# Kotlin stdlib the app classes need; adding kotlin-stdlib.jar again defines every class twice.
JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output out/dex out/classes.jar "$AUDIO_CP"
cp out/resources.apk out/unsigned.apk
(cd out/dex && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 out/unsigned.apk out/aligned.apk
JAVA_HOME="$JDK" "$TOOLS/apksigner" sign --key "$SIGNING/platform.pk8" --cert "$SIGNING/platform.x509.pem" --out out/AgentOSAssistant.apk out/aligned.apk
if [ "${1:-}" = "--apk-only" ]; then exit 0; fi
compile_jvm out/broker-classes "$ANDROID_JAR:$TASK_BROKER_LIBRARIES" "${TASK_BROKER_SOURCES[@]}"
"$JDK/bin/jar" --create --file out/broker-classes.jar -C out/broker-classes .
# javac resolves java.* from JDK 17: fail on platform members ART lacks (e.g. Redirect.DISCARD).
python3 scripts/check-android-api.py "$ANDROID_JAR" out/broker-classes.jar
JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output out/broker-dex out/broker-classes.jar "$KOTLIN_LIB/kotlin-stdlib.jar" \
 "${TASK_BROKER_LIBRARY_JARS[@]}"
"$JDK/bin/jar" --create --file out/task-broker.jar -C out/broker-dex classes.dex \
 -C assets licenses/Kotlin-LICENSE.txt -C assets licenses/Kotlin-NOTICE.txt -C assets licenses/commonmark.txt
# The parser reads its HTML entity table as a classpath resource; the dex step drops it.
python3 ../../scripts/package-markdown-resources.py out/task-broker.jar
