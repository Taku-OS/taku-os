#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -eu
cd "$(dirname "$0")/../.."
source ../../scripts/android-env.sh
source ../../scripts/kotlin-env.sh
mkdir -p out/bench
"$KOTLINC" tests/asr/Bench.kt src/org/agentos/audio/{SpeechSlices,RecordingVad,StreamingRecognizer,ModelResources}.kt \
    contract/org/agentos/audio/AudioContract.kt -jvm-target 17 -include-runtime \
    -classpath "$ANDROID_JAR:out/sdk/classes.jar" -d out/bench/cli.jar
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output out/bench/cli.zip out/bench/cli.jar out/sdk/classes.jar
