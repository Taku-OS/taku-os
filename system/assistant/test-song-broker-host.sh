#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out="$(mktemp -d "${TMPDIR:-/tmp}/song-broker.XXXXXXXX")"
trap 'python3 -c "import shutil, sys; shutil.rmtree(sys.argv[1])" "$out"' EXIT
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$out/json.jar"
src=system/assistant/broker/org/agentos/lab
test=system/assistant/tests/song-broker/org/agentos/lab
"$JDK/bin/javac" --release 17 -cp "$out/json.jar" -d "$out" \
  "$src"/{SongBridge,SongAccess,OffDevicePolicy}.java "$test/SongBridgeTest.java"
"$JDK/bin/java" -cp "$out:$out/json.jar" org.agentos.lab.SongBridgeTest "$out"
