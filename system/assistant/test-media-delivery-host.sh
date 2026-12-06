#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/media-delivery-host"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/MediaDownload.java \
 system/assistant/src/org/agentos/assistant/MediaImageRows.java \
 system/assistant/tests/media-delivery/org/agentos/assistant/MediaDownloadTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.assistant.MediaDownloadTest
