#!/bin/bash
# Standalone JDK gate for every bundled skill. The main reply suite passes its real contract too.
set -euo pipefail
cd "$(dirname "$0")/../.."
task_json="$(python3 scripts/pinned_json_jar.py)"
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 17 -cp "$task_json" -d "$task_out" \
    system/assistant/broker/org/agentos/lab/HarnessCatalog.java \
    system/assistant/tests/harness-catalog/android/app/ActivityThread.java \
    system/assistant/tests/harness-catalog/android/content/pm/*.java \
    system/assistant/tests/harness-catalog/android/util/Log.java \
    system/assistant/tests/harness-catalog/org/agentos/lab/HarnessCatalogAssetTest.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$task_out:$task_json" org.agentos.lab.HarnessCatalogAssetTest \
    "$PWD/system/assistant/assets/skills" "$@"
