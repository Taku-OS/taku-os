#!/bin/bash
# Host checks for Surf's Android-free rules: omnibox input, provider access and session reach.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
compile_jvm "$task_out" "$ANDROID_JAR" \
 system/taku-surf/src/org/taku/surf/SurfState.kt \
 system/taku-surf/src/org/taku/surf/SurfAccess.kt \
 system/taku-surf/tests/org/taku/surf/SurfRulesTest.kt
"$JDK/bin/java" -cp "$task_out:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" org.taku.surf.SurfRulesTest
