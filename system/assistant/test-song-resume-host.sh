#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
out="$(mktemp -d "${TMPDIR:-/tmp}/song-resume.XXXXXXXX")"
trap 'rm -rf "$out"' EXIT
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$out/json.jar"
src=system/assistant/src/org/agentos/assistant
compile_jvm "$out/classes" "$out/json.jar:$ANDROID_JAR" \
    "$src"/{AudioSessionBridge,MicrophoneAacRecorder,WatchNotifications}.kt \
    system/assistant/tests/song-resume/*.kt
"$JDK/bin/java" -cp "$out/classes:$out/json.jar:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
    org.agentos.assistant.SongResumeTestKt "$out"
