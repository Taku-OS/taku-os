#!/bin/bash
set -eu
cd "$(dirname "$0")/../.."
source ../../scripts/android-env.sh
source ../../scripts/kotlin-env.sh
dest=out/bench/speaker
mkdir -p "$dest"
"$KOTLINC" tests/speakers/VoiceBench.kt src/org/agentos/audio/{RecordingVad,SpeechSlices,ModelResources}.kt -jvm-target 17 -include-runtime -classpath "$ANDROID_JAR:out/sdk/classes.jar" -d "$dest/voice.jar"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$dest/voice.zip" "$dest/voice.jar" out/sdk/classes.jar
