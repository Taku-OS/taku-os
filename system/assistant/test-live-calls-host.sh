#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Host checks for the Live Talk call records (Spec B 2.8); no device. Runs in its own temporary directory.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
JSON_JAR=$(python3 "../../scripts/pinned_json_jar.py")
mkdir -p "$out/classes"
compile_jvm "$out/classes" "$JSON_JAR" src/org/agentos/assistant/LiveCallRepository.kt tests/live-calls/LiveCallRepositoryTest.kt
"$JDK/bin/java" -cp "$out/classes:$JSON_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.LiveCallRepositoryTestKt
