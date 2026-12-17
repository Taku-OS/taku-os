#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out=$(mktemp -d)
trap 'rm -rf "$task_out"' EXIT
"$JDK/bin/javac" --release 17 -d "$task_out" \
  system/notebook/src/org/agentos/notebook/PlaceLocality.java \
  system/notebook/tests/org/agentos/notebook/PlaceLocalityTest.java
"$JDK/bin/java" -cp "$task_out" org.agentos.notebook.PlaceLocalityTest
