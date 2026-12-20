#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$task_javac" --release 17 -d "$task_out" core/org/agentos/shopping/*.java \
  ../tryon/contract/org/taku/tryon/contract/LiveTryOnContract.java \
  src/org/agentos/shopping/VisionAnswer.java tests/host/org/agentos/shopping/*.java
for test in SnapshotParserTest ProductTypeAnswerTest ProductTypeCachePolicyTest ObservationPolicyTest VisionAnswerTest ScreenshotCropTest LiveFrameTargetTest LiveFrameImageCoreTest OutfitPickGeometryTest LiveFrameCapturePolicyTest LiveFrameContinuityTest LiveFrameReadThrottleTest WindowReadDiagnosticTest AdmissionPolicyTest MainThreadRequestTest ExplicitTryOnPolicyTest OfferOcclusionGuardTest; do
  "$task_java" -cp "$task_out" "org.agentos.shopping.$test"
done
bash tests/test-observation-history-host.sh
bash tests/test-window-snapshot-host.sh
bash tests/test-reminder-host.sh
python3 tests/test-live-progress-host.py
python3 tests/test-preview-guard-host.py
python3 tests/test-observer-boundaries-host.py
python3 -B ../tryon/tests/presentation/test-island-v2.py
