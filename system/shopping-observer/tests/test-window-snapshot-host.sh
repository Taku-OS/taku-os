#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/.."
task_out="$(mktemp -d)"
trap 'rm -rf "$task_out"' EXIT
window_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
window_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
find tests/window-host-stubs tests/window-host -name '*.java' -print > "$task_out/sources.txt"
printf '%s\n' core/org/agentos/shopping/*.java \
  ../tryon/contract/org/taku/tryon/contract/LiveTryOnContract.java \
  src/org/agentos/shopping/WindowSnapshot.java src/org/agentos/shopping/LiveFrameWindow.java \
  >> "$task_out/sources.txt"
"$window_javac" --release 17 -d "$task_out" @"$task_out/sources.txt"
"$window_java" -cp "$task_out" org.agentos.shopping.WindowSnapshotReadTest
