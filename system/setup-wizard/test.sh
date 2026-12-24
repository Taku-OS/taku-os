#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh
work=$(mktemp -d "${TMPDIR:-/tmp}/taku-setup-test.XXXXXX")
trap 'rm -rf "$work"' EXIT
python3 -B tests/SetupDotsTest.py
python3 -B tests/SetupLocalesTest.py
src=src/org/agentos/setupwizard
compile_jvm "$work/classes" "$ANDROID_JAR" "$src/SetupFlow.kt" "$src/SetupRecovery.kt" "$src/SetupHistory.kt" "$src/SetupWheel.kt" "$src/AndroidSetup.kt" "$src/SetupSettings.kt" \
    "$src/FinishDrag.kt" "$src/SetupTiming.kt" "$src/WifiJoinRules.kt" "$src/CaptivePortalRules.kt" tests/WifiJoinRulesTest.kt \
    "$src/SimRules.kt" tests/SimRulesTest.kt \
    tests/SetupFlowTest.kt tests/FinishGestureTest.kt tests/SetupTimingTest.kt
"$JDK/bin/java" -cp "$work/classes:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.setupwizard.SetupFlowTestKt
compile_jvm "$work/handle" "$ANDROID_JAR" "$src/CredentialHandle.kt" tests/CredentialHandleTest.kt
"$JDK/bin/java" -cp "$work/handle:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.setupwizard.CredentialHandleTestKt
