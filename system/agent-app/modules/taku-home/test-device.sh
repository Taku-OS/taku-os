#!/bin/bash
# The web card gate in the real renderer. Needs a running emulator with this build of Taku Cards, Assistant and Home, so
# it is not part of `npm run verify`:   ANDROID_SERIAL=emulator-5554 npm run check:web-cards-device
set -euo pipefail
cd "$(dirname "$0")/../../android"
case "${ANDROID_SERIAL:-}" in emulator-*) ;; *) echo "Set ANDROID_SERIAL to an emulator; this test writes and removes cards." >&2; exit 2 ;; esac
./gradlew -q :taku-home:assembleDebugAndroidTest
adb install -r -t "$(ls ../modules/taku-home/android/build/outputs/apk/androidTest/debug/*.apk)" >/dev/null
out=$(adb shell am instrument -w -e class org.agentos.agent.home.rig.WebAdmissionTest org.agentos.agent.home.test/androidx.test.runner.AndroidJUnitRunner)
echo "$out"
grep -q '^OK (' <<<"$out"
