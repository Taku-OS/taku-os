#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
src=system/assistant/src/org/agentos/assistant
tests=system/assistant/tests/song-gateway
out="$(mktemp -d "${TMPDIR:-/tmp}/song-gateway.XXXXXXXX")"
trap 'rm -rf "$out"' EXIT
json="$out/json.jar"
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$json"
javac --release 17 -cp "$json" -d "$out" \
    "$src"/{AgentOpenAccessPolicy,MediaDownload,PinnedMediaConnection,SongFailure,SongGateway}.java \
    "$tests/android/content/Context.java" "$tests"/libcore/net/http/*.java "$tests"/org/agentos/assistant/*.java
java -ea -cp "$out:$json" org.agentos.assistant.SongGatewayTest
