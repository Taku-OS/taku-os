#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
src=system/assistant/src/org/agentos/assistant
test=system/assistant/tests/song-audio/org/agentos/assistant
out="$(mktemp -d "${TMPDIR:-/tmp}/song-audio.XXXXXXXX")"
trap 'python3 -c "import shutil, sys; shutil.rmtree(sys.argv[1])" "$out"' EXIT
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$out" \
  "$src"/{SongFailure,SongAudioPcm,SongAudioDecoder}.java "$test/SongAudioTest.java"
"$JDK/bin/java" -cp "$out:$ANDROID_JAR" org.agentos.assistant.SongAudioTest
