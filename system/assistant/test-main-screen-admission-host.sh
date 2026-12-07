#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$PWD/out/main-screen-admission-host"
mkdir -p "$out/classes"
"$JDK/bin/javac" --release 17 -d "$out/classes" \
  system/assistant/broker/org/agentos/lab/MainScreenAdmission.java \
  system/assistant/tests/main-screen/org/agentos/lab/MainScreenAdmissionTest.java
"$JDK/bin/java" -cp "$out/classes" org.agentos.lab.MainScreenAdmissionTest | tee "$out/result.txt"
