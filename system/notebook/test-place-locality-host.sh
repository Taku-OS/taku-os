#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out=$(mktemp -d)
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 -B scripts/fetch-host-json.py "$task_json"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out" \
  system/notebook/src/org/agentos/notebook/PlaceLocality.java \
  system/notebook/src/org/agentos/notebook/NotebookPlaceCache.java \
  system/notebook/tests/org/agentos/notebook/PlaceLocalityTest.java \
  system/notebook/tests/org/agentos/notebook/NotebookPlaceCacheTest.java
"$JDK/bin/java" -cp "$task_out" org.agentos.notebook.PlaceLocalityTest
"$JDK/bin/java" -cp "$task_out:$task_json" org.agentos.notebook.NotebookPlaceCacheTest
