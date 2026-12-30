#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
source ../../scripts/android-env.sh
bash tests/build-fakes.sh "$work"
"$JDK/bin/javac" --release 17 -cp "$(cat "$work/classpath")" -d "$work" src/org/agentos/recording/*.java tests/*.java
"$JDK/bin/java" -cp "$work" org.agentos.recording.RecordingTest "$work"
PATH="$JDK/bin:$PATH" bash tests/android-scenarios.sh "$work"
python3 -B tests/contracts.py
