#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
src=system/assistant/src/org/agentos/assistant
song_tests=system/assistant/tests/song-gateway
tests=system/assistant/tests/tryon-devkit
out="$(mktemp -d "${TMPDIR:-/tmp}/tryon-devkit.XXXXXXXX")"
trap 'rm -rf "$out"' EXIT
json="$out/json.jar"
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$json"
javac --release 17 -cp "$json" -d "$out" \
    "$src/TryOnDevkitGateway.java" \
    "$tests/android/content/Context.java" \
    "$song_tests/org/agentos/assistant/TakuAuthManager.java" \
    "$tests/org/agentos/assistant/TryOnDevkitGatewayTest.java"
java -ea -cp "$out:$json" org.agentos.assistant.TryOnDevkitGatewayTest
