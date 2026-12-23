#!/bin/bash
# Saved conversations keep the provider they are resumed with, and Magpie finds no reason to move them.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/codex-thread-providers-host"
rm -rf "$task_out"
mkdir -p "$task_out/classes"
# Android's SQLite is only compiled against; the test keeps the threads table in memory.
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/CodexThreadProviders.java \
 system/assistant/tests/codex-thread-providers/org/agentos/lab/CodexThreadProvidersTest.java
"$JDK/bin/java" -cp "$task_out/classes" org.agentos.lab.CodexThreadProvidersTest
