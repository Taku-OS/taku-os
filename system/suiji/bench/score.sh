#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
json=$(cd ../.. && python3 scripts/pinned_json_jar.py)
"$TAKU_KOTLINC" src/{Journal,Summaries,Cleaning}.kt bench/Validate.kt -cp "$json" -include-runtime -d out/validate.jar
python3 -B bench/measure.py >/dev/null
"$JAVA_HOME/bin/java" -cp "out/validate.jar:$json" org.agentos.suiji.ValidateKt
python3 -B bench/measure.py
