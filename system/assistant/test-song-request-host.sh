#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
out="$(mktemp -d "${TMPDIR:-/tmp}/song-request.XXXXXXXX")"
trap 'python3 -c "import shutil, sys; shutil.rmtree(sys.argv[1])" "$out"' EXIT
json="$out/json.jar"
PYTHONDONTWRITEBYTECODE=1 python3 scripts/fetch-host-json.py "$json"
src=system/assistant/src/org/agentos/assistant
tests=system/assistant/tests/song-request
javac --release 17 -cp "$json" -d "$out" "$src"/{SongRecognition,SongAttachment,SongFailure}.java \
    "$tests"/android/{Manifest,content/{Context,Intent,pm/PackageManager},net/Uri,os/*}.java \
    "$tests"/org/agentos/assistant/*.java
java -ea -Djava.io.tmpdir="$out" -cp "$out:$json" org.agentos.assistant.SongRequestTest
