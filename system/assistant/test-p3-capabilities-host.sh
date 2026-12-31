#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-p3-capabilities.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Parsers/validation are pure Java; providers compile against the actual SDK, never device services.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/{CalculatorLogic,UpdaterLogic,BackupLogic}.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/{P3AppStatus,CalculatorStore,CalculatorProvider,UpdaterStore,UpdaterProvider,BackupStore,BackupProvider,NativeAppAccess,UiConfirmationVouchers}.java \
 system/assistant/broker/org/agentos/lab/{SensitiveActionConfirmation,SmsConfirmation,OffDevicePolicy,P3CapabilityBridge,CalculatorBridge,UpdaterBridge,BackupBridge}.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/p3-capabilities/org/agentos/assistant/*.java \
 system/assistant/tests/p3-capabilities/org/agentos/lab/*.java
for name in CalculatorLogicTest UpdaterLogicTest BackupLogicTest BackupStoreTest; do
 "$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" "org.agentos.assistant.$name"
done
for name in CalculatorBridgeTest UpdaterBridgeTest BackupBridgeTest; do
 "$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" "org.agentos.lab.$name"
done
