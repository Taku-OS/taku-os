#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
if [[ -z "${TAKU_KOTLINC:-}" && -x /opt/homebrew/opt/kotlin/libexec/bin/kotlinc ]]; then
  TAKU_KOTLINC=/opt/homebrew/opt/kotlin/libexec/bin/kotlinc
fi
source scripts/kotlin-env.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
json=$(python3 scripts/pinned_json_jar.py)
"$KOTLINC" system/suiji/src/{Journal,Store,Summaries,Cleaning,AudioCorrection}.kt system/suiji/tests/*.kt -cp "$json" -include-runtime -d "$tmp/test.jar"
"$JDK/bin/java" -cp "$tmp/test.jar:$json" org.agentos.suiji.TestsKt
