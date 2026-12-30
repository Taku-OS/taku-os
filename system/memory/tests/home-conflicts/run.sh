#!/bin/bash
# Compile the production Kotlin feed in an isolated test package. No Gradle, RN or NDK needed.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
T=system/memory/tests/home-conflicts
H=system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed
N=system/agent-app/modules/taku-shared/android/src/main/java/org/agentos/agent/shared/nsh
A=system/assistant/src/org/agentos/assistant
O=system/memory/out/tests/home-conflicts
serial=${1:?specify an isolated emulator serial}
[[ "$serial" = emulator-* && "$("$ADB" -s "$serial" shell getprop ro.hardware | tr -d '\r')" = ranchu ]]
mkdir -p "$O/dex" "$O/java"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$O/java" "$H/../MainMutation.java" \
  "$A/FigurinePackage.java" system/assistant/broker/org/agentos/lab/{ComposerInput,MailArgumentPrivacy}.java
"$JDK/bin/jar" --create --file "$O/main.jar" -C "$O/java" .
COR="$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar"
"$KOTLINC" -jvm-target 17 -classpath "$ANDROID_JAR:$COR:$O/main.jar" \
  "$H"/{FeedCard,FeedComposer,FeedDesign,FeedEventStreams,FeedEvents,FeedPresentation,FeedRepository,FeedSource,FeedStore,MemoryFeed,MemoryInvitation,FeedActions,HomeFeedProvider}.kt \
  "$N"/{NshProject,NshProjectReports,NshReceipts}.kt \
  "$A"/{ComposerState,ComposerPreferences,ComposerPlugins,ComposerQuote,LegacyMenuFrame,PanelProtocol,AgentGatewayProtocol,GatewayAdmission,ConnectorsRequest}.kt \
  "$H"/../{TakuCallerAccess,MainThread,assistant/HomeComposer}.kt "$T"/*.kt -d "$O/feed.jar"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$O/dex" "$O/feed.jar" "$O/main.jar" "$KOTLIN_LIB/kotlin-stdlib.jar" "$COR"
manifest="$T/AndroidManifest.xml"
# On a disposable AVD without a launcher or Feed stub the test package can
# also supply the real authority for production notification capability checks.
if [[ "${2:-}" = --live-feed ]]; then
  manifest="$O/AndroidManifest.xml"
  sed 's/org.agentos.memoryhomechecks.feed/org.agentos.agent.home-feed/' "$T/AndroidManifest.xml" > "$manifest"
fi
"$TOOLS/aapt2" link --manifest "$manifest" -I "$ANDROID_JAR" -o "$O/test.apk"
(cd "$O/dex"; zip -q ../test.apk classes.dex)
python3 scripts/aosp-test-keys.py out/development-signing
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem --out "$O/checks.apk" "$O/test.apk"
"$ADB" -s "$serial" install --no-incremental -r "$O/checks.apk"
runner=org.agentos.memoryhomechecks/org.agentos.agent.home.feed.HomeChecks
for mode in regressions read-draft; do
  "$ADB" -s "$serial" shell am instrument -w -e mode "$mode" "$runner" | tee "$O/$mode.log"
  grep -q 'INSTRUMENTATION_CODE: -1' "$O/$mode.log"
done
