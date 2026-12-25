#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-contacts.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
python3 -B scripts/fetch-host-json.py "$task_out/json.jar"
mkdir -p "$task_out/classes"
# Keep the semantics independently compilable without Android or JSON.
"$JDK/bin/javac" --release 17 -d "$task_out/classes" system/assistant/src/org/agentos/assistant/ContactsLogic.java
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/src/org/agentos/assistant/ContactsStore.java \
 system/assistant/src/org/agentos/assistant/ContactsProvider.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/tests/contacts/org/agentos/assistant/ContactsLogicTest.java \
 system/assistant/broker/org/agentos/lab/ContactsBridge.java \
 system/assistant/broker/org/agentos/lab/OffDevicePolicy.java \
 system/assistant/tests/contacts/org/agentos/lab/ContactsBridgeTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.ContactsLogicTest
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.lab.ContactsBridgeTest
# Compile the production store against the SDK first, then replace only the resolver/batch boundary.
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" -d "$task_out/classes" \
 system/assistant/tests/contacts/framework/android/{content,provider}/*.java \
 system/assistant/tests/photos/framework/android/net/Uri.java \
 system/assistant/tests/photos/framework/android/content/{Context,ContentUris}.java \
 system/assistant/tests/contacts/org/agentos/assistant/ContactsStoreTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_out/json.jar:$ANDROID_JAR" org.agentos.assistant.ContactsStoreTest
