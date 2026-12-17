#!/bin/bash
# Run from repo root with the built Assistant/Broker, matching APKs installed,
# and an empty Memory database on an offline, disposable userdebug emulator.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
: "${ANDROID_SERIAL:?Select the isolated emulator}"
[[ "$ANDROID_SERIAL" == emulator-* && "$("$ADB" -s "$ANDROID_SERIAL" shell id -u | tr -d '\r')" == 0 ]]
test "$("$ADB" -s "$ANDROID_SERIAL" shell getprop ro.build.type | tr -d '\r')" = userdebug
test "$("$ADB" -s "$ANDROID_SERIAL" shell getenforce | tr -d '\r')" = Enforcing
# A running system Broker owns this socket. Never run the fixture on top of one.
if "$ADB" -s "$ANDROID_SERIAL" shell cat /proc/net/unix | grep -F '@taku-agent-native'; then
    echo "Use an isolated emulator without a resident Broker" >&2
    exit 1
fi
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
here=system/assistant/tests/memory-chat-device
broker=system/assistant/out
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$broker/broker-classes.jar:$ANDROID_JAR" -d "$build/classes" \
    "$here/MemoryChatTurn.java" system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java
"$JDK/bin/jar" --create --file "$build/classes.jar" -C "$build/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$build/chat-turn.jar" "$build/classes.jar"
"$ADB" -s "$ANDROID_SERIAL" push "$build/chat-turn.jar" "$broker/task-broker.jar" /data/local/tmp/
"$ADB" -s "$ANDROID_SERIAL" shell chmod 444 /data/local/tmp/chat-turn.jar /data/local/tmp/task-broker.jar
PATH="$SDK/platform-tools:$PATH" python3 -u "$here/check.py" "${1:-system/assistant/out/memory-chat}"
