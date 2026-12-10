#!/bin/bash
# Host checks of the eval harness itself: the phone-hardware fakes and the scorer.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"; repo="$(cd "$here/../.." && pwd)"
KOTLINC="${KOTLINC:-$repo/out/toolchains/kotlin-2.3.20/kotlinc/bin/kotlinc}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
mkdir -p "$here/out/tests"
"$KOTLINC" "$here/kt/fakes/android_media.kt" "$here/kt/fakes/android_os.kt" "$here/kt/tests/FakeAudioTrackTest.kt" -include-runtime -jvm-target 17 -nowarn -d "$here/out/tests/fakes.jar"
"$JAVA_HOME/bin/java" -cp "$here/out/tests/fakes.jar" FakeAudioTrackTestKt
python3 "$here/py/test_harness.py"
python3 "$here/py/test_review_contracts.py"
