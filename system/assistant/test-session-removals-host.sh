#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/session-removals-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
fixtures="$(mktemp -d "${TMPDIR:-/tmp}/taku-session-removals.XXXXXXXX")"
trap 'rm -rf -- "$fixtures"' EXIT
test_java=("$JDK/bin/java" "-Djava.io.tmpdir=$fixtures" -cp "$task_out/classes:$task_json")
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/broker/org/agentos/lab/BoundedCommand.java \
 system/assistant/broker/org/agentos/lab/SessionRemovals.java \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/tests/session-removals/org/agentos/lab/SessionRemovalsTest.java \
 system/assistant/tests/session-removals/org/agentos/lab/SessionRemovalsRoundRobinTest.java
if [ "${1:-}" = round-robin ]; then
 "${test_java[@]}" org.agentos.lab.SessionRemovalsRoundRobinTest | tee "$task_out/result-round-robin.txt"
 exit
fi
"${test_java[@]}" org.agentos.lab.SessionRemovalsTest "$@" | tee "$task_out/result${1:+-$1}.txt"
if [ "$#" = 0 ]; then
 "${test_java[@]}" org.agentos.lab.SessionRemovalsRoundRobinTest | tee "$task_out/result-round-robin.txt"
fi
