#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Try-on is an application on the OS, so its host checks cover only where it meets the OS: API
# argument and credential-write gates, credential pipes, manifest/source boundaries and the system
# preview host. No SDK, dependency download, Android runtime, camera, credentials or cloud.
set -euo pipefail
MODULE_ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$MODULE_ROOT/../.." && pwd)"
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ]; then JDK="$(dirname "$(dirname "$(command -v javac)")")"; fi
OUT="$REPO_ROOT/out/tryon/host-tests"
mkdir -p "$OUT"
SOURCES=("$MODULE_ROOT/app/src/org/taku/tryon/api/ApiArguments.java" "$MODULE_ROOT/app/src/org/taku/tryon/api/CredentialWriteGate.java" "$MODULE_ROOT/contract/org/taku/cosplay/api/CosplayContract.java")
find "$MODULE_ROOT/tests/host/api" -name '*.java' > "$OUT/fixtures.txt"
"$JDK/bin/javac" --release 17 -encoding UTF-8 -d "$OUT" "${SOURCES[@]}" @"$OUT/fixtures.txt"
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.ApiArgumentsTest
"$JDK/bin/java" -cp "$OUT" org.taku.tryon.api.CredentialWriteGateTest

python3 "$MODULE_ROOT/tests/check-boundaries.py"
python3 "$MODULE_ROOT/tests/api-pipes/test-credential-pipes.py"
python3 "$MODULE_ROOT/tests/presentation/test-system-host.py"
python3 "$MODULE_ROOT/tests/presentation/test-host-failure.py"

# Keep checksum/cache rejection coverage for the modified build dependency downloader.
python3 "$MODULE_ROOT/tests/test-native-deps.py"
