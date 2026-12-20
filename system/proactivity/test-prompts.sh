#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json-20240303.jar"
python3 -B ../../scripts/fetch-host-json.py "$task_json"
mkdir -p "$task_out/registry"
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$task_javac" --release 17 -cp "$task_json" -d "$task_out" \
  contract/org/agentos/proactivity/api/*.java ../surfaces/contract/org/agentos/surfaces/SurfaceSpec.java \
  src/org/agentos/proactivity/PromptPresentation.java src/org/agentos/proactivity/RegistryStore.java \
  tests/host/android/content/Context.java tests/host/android/util/AtomicFile.java tests/PromptContractTest.java
"$task_java" -cp "$task_out:$task_json" org.agentos.proactivity.PromptContractTest "$task_out/registry"
python3 -B tests/test-live-choice-host.py "$task_json"
