#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ../../../scripts/android-env.sh
out=$(mktemp -d "${TMPDIR:-/tmp}/visits.XXXXXXXX")
trap 'rm -rf "$out"' EXIT
"$JDK/bin/javac" --release 17 -d "$out" src/org/agentos/environment/arrival/{VisitDetector,VisitLabel,SamplingRetry}.java tests/VisitDetectorTest.java
"$JDK/bin/java" -cp "$out" org.agentos.environment.arrival.VisitDetectorTest
